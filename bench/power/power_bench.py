#!/usr/bin/env python3
"""Root-free Android proxy short power benchmark (bench/power).

Only Python 3 standard library + adb are used. The tool:
  * compiles a tiny Java fixed-length TCP download client to dex at runtime,
  * pushes that dex to /data/local/tmp and runs it with app_process (no APK
    install, no root, no VPN configuration changes),
  * runs a paced fixed-length TCP sender on the Mac bound to an explicit LAN
    IPv4 address,
  * samples `dumpsys battery` before/during/after the transfer,
  * checks the UID 2000 route with `ip route get` and classifies TUN/non-TUN,
  * saves detailed JSON, and analyzes A/B (VPN off vs VPN + DIRECT) together
    with repeated ABBA and AA-noise runs.

It never modifies VPN settings. It cannot prove that a VPN route is DIRECT
rather than remote; that requires external verification.
"""

from __future__ import annotations

import argparse
import ipaddress
import json
import os
import re
import shlex
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Iterable

from traffic_gen import TrafficServer

SCHEMA = "v2rayng-power-bench/1"
MIB = 1024 * 1024
DEFAULT_DURATION_S = 45.0
DEFAULT_RATE_MIB = 1.0
MAX_DURATION_S = 300.0
MAX_RATE_MIB = 20.0
BATTERY_SAMPLE_INTERVAL_S = 5.0
ROUTE_UID = 2000
CONDITIONS = ("vpn_off", "vpn_direct")
DEFAULT_PROXY_PACKAGE = "com.v2ray.ang.fdroid"
PACKAGE_NAME_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+$")
REMOTE_DEX_PREFIX = "/data/local/tmp/v2rayng_power_bench_"

INVALIDATING_FLAGS = {
    "battery_read_error",
    "battery_sample_missing",
    "battery_gauge_missing",
    "charging_seen",
    "battery_temperature_missing",
    "temperature_drift",
    "battery_delta_invalid",
    "transfer_error",
    "transfer_bytes_mismatch",
    "duration_mismatch",
    "route_uid_unverified",
    "route_check_failed",
    "route_mismatch",
}

ANALYSIS_INVALIDATING_FLAGS = {
    "duplicate_round_input",
    "mixed_unsupported_series",
    "strict_abba_sequence_invalid",
    "strict_aa_sequence_invalid",
    "round_order_invalid",
    "device_mismatch_or_missing",
    "workload_mismatch_or_missing",
    "route_inconsistent",
    "cross_round_temperature_drift",
    "invalid_rounds_present",
}

PLANS: dict[str, list[tuple[str, str, str]]] = {
    # (label, condition, series)
    "AA": [
        ("A", "vpn_off", "aa"),
        ("A", "vpn_off", "aa"),
    ],
    "ABBA": [
        ("A", "vpn_off", "abba"),
        ("B", "vpn_direct", "abba"),
        ("B", "vpn_direct", "abba"),
        ("A", "vpn_off", "abba"),
    ],
    "ABBA+AA": [
        ("A", "vpn_off", "abba"),
        ("B", "vpn_direct", "abba"),
        ("B", "vpn_direct", "abba"),
        ("A", "vpn_off", "abba"),
        ("A", "vpn_off", "aa"),
        ("A", "vpn_off", "aa"),
    ],
}

DIRECT_DISCLAIMER = (
    "路由检查只能确认流量进入 TUN 接口，不能证明 V2rayNG 内是 DIRECT 还是远端；"
    "请用应用日志/上游出口等外部方式核对 DIRECT 规则。"
)

CONDITION_DISCLAIMER = (
    "direct_vs_remote_verified=false：只能报告两种测试条件的整机耗电差异，"
    "不能断言某个 App 或 DIRECT 规则真的省电。"
)


class BenchError(RuntimeError):
    """User-facing benchmark error."""


def validate_package_name(package: str) -> str:
    """Reject anything that is not a plain Android package name."""
    if (
        not isinstance(package, str)
        or not package
        or len(package) > 255
        or not PACKAGE_NAME_RE.fullmatch(package)
    ):
        raise BenchError(
            "--proxy-package must be a plain Android package name like "
            f"{DEFAULT_PROXY_PACKAGE!r}"
        )
    return package


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def append_unique(items: list[str], value: str) -> None:
    if value not in items:
        items.append(value)


def write_json(path: str | os.PathLike[str], payload: Any) -> None:
    target = Path(path)
    if target.parent and str(target.parent) not in ("", "."):
        target.parent.mkdir(parents=True, exist_ok=True)
    with target.open("w", encoding="utf-8") as handle:
        json.dump(payload, handle, ensure_ascii=False, indent=2)
        handle.write("\n")


# ---------------------------------------------------------------------------
# Toolchain and dex build
# ---------------------------------------------------------------------------


def _sdk_root() -> Path | None:
    candidates = []
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(key)
        if value:
            candidates.append(Path(value).expanduser())
    candidates.append(Path.home() / "Library" / "Android" / "sdk")
    candidates.append(Path.home() / "Android" / "Sdk")
    for candidate in candidates:
        if candidate.is_dir():
            return candidate
    return None


def find_android_jar() -> Path:
    sdk = _sdk_root()
    if sdk is not None:
        preferred = sdk / "platforms" / "android-37.0" / "android.jar"
        if preferred.is_file():
            return preferred
        platforms = sorted((sdk / "platforms").glob("android-*/android.jar"), reverse=True)
        if platforms:
            return platforms[0]
    raise BenchError(
        "android.jar not found; set ANDROID_HOME/ANDROID_SDK_ROOT or pass --android-jar"
    )


def find_d8() -> Path:
    sdk = _sdk_root()
    if sdk is not None:
        preferred = sdk / "build-tools" / "36.1.0" / "d8"
        if preferred.is_file():
            return preferred
        candidates = sorted((sdk / "build-tools").glob("*/d8"), reverse=True)
        if candidates:
            return candidates[0]
    found = shutil.which("d8")
    if found:
        return Path(found)
    raise BenchError("d8 not found; set ANDROID_HOME or pass --d8")


def find_javac() -> Path:
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / "javac"
        if candidate.is_file():
            return candidate
    found = shutil.which("javac")
    if found:
        return Path(found)
    raise BenchError("javac not found; put javac in PATH or set JAVA_HOME")


def default_adb() -> str:
    sdk = _sdk_root()
    candidates = []
    if sdk is not None:
        candidates.append(sdk / "platform-tools" / "adb")
    found = shutil.which("adb")
    if found:
        return found
    for candidate in candidates:
        if candidate.is_file():
            return str(candidate)
    return "adb"


def build_dex(
    out_dex: Path,
    work_dir: Path,
    android_jar: str | os.PathLike[str] | None = None,
    d8: str | os.PathLike[str] | None = None,
    javac: str | os.PathLike[str] | None = None,
) -> Path:
    """Compile PowerDownloadClient.java with javac and d8 into one dex file."""
    script_dir = Path(__file__).resolve().parent
    java_src = script_dir / "java" / "PowerDownloadClient.java"
    if not java_src.is_file():
        raise BenchError(f"missing Java source: {java_src}")

    android_jar_path = Path(android_jar) if android_jar else find_android_jar()
    d8_path = Path(d8) if d8 else find_d8()
    javac_path = Path(javac) if javac else find_javac()
    if not android_jar_path.is_file():
        raise BenchError(f"android.jar not found: {android_jar_path}")
    if not d8_path.is_file():
        raise BenchError(f"d8 not found: {d8_path}")
    if not javac_path.is_file():
        raise BenchError(f"javac not found: {javac_path}")

    classes_dir = work_dir / "classes"
    d8_out_dir = work_dir / "d8"
    classes_dir.mkdir(parents=True, exist_ok=True)
    d8_out_dir.mkdir(parents=True, exist_ok=True)

    compile_cmd = [
        str(javac_path),
        "-encoding",
        "UTF-8",
        "-source",
        "8",
        "-target",
        "8",
        "-Xlint:-options",
        "-d",
        str(classes_dir),
        str(java_src),
    ]
    proc = subprocess.run(compile_cmd, capture_output=True, text=True)
    if proc.returncode != 0:
        raise BenchError(
            "javac failed: " + (proc.stderr.strip() or proc.stdout.strip() or str(proc.returncode))
        )

    class_file = classes_dir / "PowerDownloadClient.class"
    d8_cmd = [
        str(d8_path),
        "--lib",
        str(android_jar_path),
        "--min-api",
        "21",
        "--output",
        str(d8_out_dir),
        str(class_file),
    ]
    proc = subprocess.run(d8_cmd, capture_output=True, text=True)
    if proc.returncode != 0:
        raise BenchError(
            "d8 failed: " + (proc.stderr.strip() or proc.stdout.strip() or str(proc.returncode))
        )
    dex_file = d8_out_dir / "classes.dex"
    if not dex_file.is_file():
        raise BenchError("d8 did not produce classes.dex")
    data = dex_file.read_bytes()
    if not data.startswith(b"dex\n") or len(data) < 100:
        raise BenchError("d8 output is not a valid dex file")
    out_dex.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(dex_file, out_dex)
    return out_dex


# ---------------------------------------------------------------------------
# adb wrapper and parsers
# ---------------------------------------------------------------------------


class Adb:
    def __init__(self, adb_path: str, serial: str) -> None:
        if not serial or serial.startswith("-"):
            raise BenchError("explicit --serial is required")
        self.adb_path = adb_path
        self.serial = serial

    def run(
        self, args: list[str], timeout: float = 15.0
    ) -> subprocess.CompletedProcess[str]:
        cmd = [self.adb_path, "-s", self.serial, *args]
        try:
            return subprocess.run(
                cmd,
                capture_output=True,
                text=True,
                errors="replace",
                timeout=timeout,
            )
        except subprocess.TimeoutExpired as exc:
            return subprocess.CompletedProcess(
                cmd, 124, exc.stdout or "", (exc.stderr or "") + f"\ntimeout after {timeout}s"
            )
        except OSError as exc:
            return subprocess.CompletedProcess(cmd, 127, "", f"{type(exc).__name__}: {exc}")

    def shell(self, command: str, timeout: float = 15.0) -> subprocess.CompletedProcess[str]:
        return self.run(["shell", command], timeout=timeout)

    def check_device(self) -> None:
        proc = self.run(["get-state"], timeout=10.0)
        state = (proc.stdout or "").strip()
        if proc.returncode != 0 or state != "device":
            detail = (proc.stderr or proc.stdout or "").strip()
            raise BenchError(
                f"adb device {self.serial!r} not ready (state={state!r}): {detail}"
            )

    def push(self, local: Path, remote: str) -> None:
        proc = self.run(["push", str(local), remote], timeout=30.0)
        if proc.returncode != 0:
            raise BenchError("adb push failed: " + (proc.stderr or proc.stdout).strip())

    def chmod_readonly(self, remote: str) -> None:
        """Newer Android app_process requires the pushed dex to be read-only."""
        proc = self.shell(f"chmod 444 -- {shlex.quote(remote)}", timeout=5.0)
        if proc.returncode != 0:
            detail = (proc.stderr or proc.stdout or "chmod failed").strip()
            raise BenchError(f"failed to chmod 444 remote dex: {detail}")

    def getprop(self, name: str) -> str | None:
        proc = self.shell(f"getprop {shlex.quote(name)}", timeout=5.0)
        if proc.returncode != 0:
            return None
        value = (proc.stdout or "").strip()
        return value or None


def _parse_bool(value: str | None) -> bool | None:
    if value is None:
        return None
    text = value.strip().lower()
    if text in ("true", "1", "yes"):
        return True
    if text in ("false", "0", "no"):
        return False
    return None


def _parse_int(value: str | None) -> int | None:
    if value is None:
        return None
    try:
        return int(value.strip())
    except (TypeError, ValueError):
        return None


def parse_battery_dump(text: str) -> dict[str, Any]:
    """Parse `dumpsys battery` into normalized fields (no fabrication)."""
    fields: dict[str, str] = {}
    for line in (text or "").splitlines():
        if ":" not in line:
            continue
        key, value = line.split(":", 1)
        key = key.strip().lower()
        if key:
            fields[key] = value.strip()

    ac = _parse_bool(fields.get("ac powered"))
    usb = _parse_bool(fields.get("usb powered"))
    wireless = _parse_bool(fields.get("wireless powered"))
    dock = _parse_bool(fields.get("dock powered"))
    powered_values = [v for v in (ac, usb, wireless, dock) if v is not None]
    powered_any = any(powered_values)
    status = _parse_int(fields.get("status"))
    level = _parse_int(fields.get("level"))
    scale = _parse_int(fields.get("scale"))
    charge_counter = _parse_int(fields.get("charge counter"))
    temp_raw = _parse_int(fields.get("temperature"))
    temperature_c = temp_raw / 10.0 if temp_raw is not None else None
    voltage_mv = _parse_int(fields.get("voltage"))

    charging = bool(powered_any or status == 2)
    return {
        "ac_powered": ac,
        "usb_powered": usb,
        "wireless_powered": wireless,
        "dock_powered": dock,
        "powered_any": powered_any,
        "status": status,
        "charging": charging,
        "level": level,
        "scale": scale,
        "charge_counter_uah": charge_counter,
        "gauge_present": charge_counter is not None and charge_counter > 0,
        "temperature_c": temperature_c,
        "voltage_mv": voltage_mv,
    }


def capture_battery(
    adb: Adb, phase: str, round_start_mono: float
) -> dict[str, Any]:
    wall = time.time()
    proc = adb.shell("dumpsys battery", timeout=8.0)
    sampled = {
        "phase": phase,
        "timestamp_epoch": wall,
        "iso_time": datetime.fromtimestamp(wall, timezone.utc).isoformat(
            timespec="milliseconds"
        ),
        "elapsed_s": round(time.monotonic() - round_start_mono, 3),
        "command_ok": proc.returncode == 0,
        "returncode": proc.returncode,
    }
    if proc.returncode != 0:
        sampled.update(
            {
                "parse_error": (proc.stderr or proc.stdout or "dumpsys battery failed").strip(),
                "raw": (proc.stdout or "") + (proc.stderr or ""),
                "ac_powered": None,
                "usb_powered": None,
                "wireless_powered": None,
                "dock_powered": None,
                "powered_any": None,
                "status": None,
                "charging": None,
                "level": None,
                "scale": None,
                "charge_counter_uah": None,
                "gauge_present": False,
                "temperature_c": None,
                "voltage_mv": None,
            }
        )
        return sampled
    parsed = parse_battery_dump(proc.stdout)
    sampled.update(parsed)
    sampled["raw"] = proc.stdout
    return sampled


DEV_RE = re.compile(r"\bdev\s+(\S+)")


def parse_route_output(text: str) -> dict[str, Any]:
    raw = text or ""
    dev = None
    for line in raw.splitlines():
        match = DEV_RE.search(line)
        if match:
            dev = match.group(1)
            break
    if dev is None:
        classification = "unknown"
    elif re.match(r"^(tun|utun)\d*", dev, flags=re.IGNORECASE):
        classification = "tun"
    else:
        classification = "non-tun"
    return {"dev": dev, "classification": classification}


def sample_route(adb: Adb, target_ipv4: str) -> dict[str, Any]:
    attempts: list[dict[str, Any]] = []
    chosen: dict[str, Any] | None = None
    uid_specific = False

    commands = [
        (f"ip route get {target_ipv4} uid {ROUTE_UID}", True),
        (f"ip route get {target_ipv4}", False),
    ]
    for command, is_uid_specific in commands:
        proc = adb.shell(command, timeout=8.0)
        parsed = parse_route_output(proc.stdout)
        attempt = {
            "command": command,
            "returncode": proc.returncode,
            "uid_specific": is_uid_specific,
            "raw_stdout": proc.stdout or "",
            "raw_stderr": proc.stderr or "",
            "dev": parsed["dev"],
            "classification": parsed["classification"],
        }
        attempts.append(attempt)
        if chosen is None and proc.returncode == 0 and parsed["dev"] is not None:
            chosen = attempt
            uid_specific = is_uid_specific
        if chosen is not None and is_uid_specific:
            break

    if chosen is None:
        last = attempts[-1]
        result = {
            "target": target_ipv4,
            "uid": ROUTE_UID,
            "timestamp": time.time(),
            "iso_time": now_iso(),
            "ok": False,
            "uid_specific": False,
            "dev": None,
            "classification": "unknown",
            "returncode": last["returncode"],
            "raw": last["raw_stdout"] + last["raw_stderr"],
            "attempts": attempts,
        }
        return result

    result = {
        "target": target_ipv4,
        "uid": ROUTE_UID,
        "timestamp": time.time(),
        "iso_time": now_iso(),
        "ok": True,
        "uid_specific": uid_specific,
        "dev": chosen["dev"],
        "classification": chosen["classification"],
        "returncode": chosen["returncode"],
        "raw": chosen["raw_stdout"],
        "command": chosen["command"],
        "attempts": attempts,
    }
    return result


def evaluate_route(
    pre: dict[str, Any], post: dict[str, Any], expect_route: str
) -> tuple[dict[str, Any], list[str]]:
    flags: list[str] = []
    if not pre.get("uid_specific") or not post.get("uid_specific"):
        append_unique(flags, "route_uid_unverified")
    if not pre.get("ok") or not post.get("ok"):
        append_unique(flags, "route_check_failed")
    pre_cls = pre.get("classification", "unknown")
    post_cls = post.get("classification", "unknown")
    if pre_cls == "unknown" or post_cls == "unknown":
        append_unique(flags, "route_check_failed")
    if pre_cls != post_cls:
        append_unique(flags, "route_mismatch")
    if expect_route in ("tun", "non-tun"):
        if pre_cls != expect_route or post_cls != expect_route:
            append_unique(flags, "route_mismatch")
    ok = not any(
        flag in ("route_uid_unverified", "route_check_failed", "route_mismatch")
        for flag in flags
    )
    summary = {
        "target": pre.get("target"),
        "expect": expect_route,
        "uid": ROUTE_UID,
        "pre": pre,
        "post": post,
        "classification": pre_cls if pre_cls == post_cls else "mixed",
        "dev": pre.get("dev") if pre.get("dev") == post.get("dev") else "mixed",
        "ok": ok,
        "flags": flags,
    }
    return summary, flags


def parse_process_list(raw: str, package: str) -> dict[str, Any]:
    """Find processes named package or package:<suffix> (the VPN process)."""
    package = validate_package_name(package)
    matches: list[dict[str, Any]] = []
    seen: set[int] = set()
    for line in (raw or "").splitlines():
        tokens = line.split()
        if len(tokens) < 2:
            continue
        try:
            pid = int(tokens[0])
        except ValueError:
            continue
        name = None
        for token in tokens[1:]:
            if token == package or token.startswith(package + ":"):
                name = token
                break
        if name is None:
            continue
        if pid in seen:
            continue
        seen.add(pid)
        matches.append(
            {"pid": pid, "name": name, "is_colon_process": name.startswith(package + ":")}
        )
    pids = [item["pid"] for item in matches]
    colon_pids = [item["pid"] for item in matches if item["is_colon_process"]]
    package_pids = [item["pid"] for item in matches if not item["is_colon_process"]]
    return {
        "processes": matches,
        "pids": pids,
        "package_pids": package_pids,
        "colon_pids": colon_pids,
        "includes_colon_process": bool(colon_pids),
    }


def parse_proxy_cpu_output(
    raw: str,
    pid: int | None,
    package: str | None,
    pids: list[int] | None = None,
) -> dict[str, Any]:
    """Conservatively parse %CPU from `top -b -n 1 -p PID[,PID...]` output."""
    text = raw or ""
    lines = text.splitlines()
    cpu_index: int | None = None
    header_found = False
    for line in lines:
        if "%CPU" in line:
            header_found = True
            tokens = line.split()
            for idx, token in enumerate(tokens):
                if "%CPU" in token:
                    normalized = token.replace("[", "").replace("]", "")
                    if normalized == "%CPU":
                        cpu_index = idx
                    else:
                        # Tokens like S[%CPU] combine state and header; the
                        # value is the next column in toybox top output.
                        cpu_index = idx + 1
                    break
            break

    target_pids: set[int] = set()
    if pids:
        target_pids.update(int(value) for value in pids)
    if pid is not None:
        target_pids.add(int(pid))

    per_pid: dict[str, float] = {}
    matched_lines: list[str] = []
    for line in lines:
        if "%CPU" in line:
            continue
        tokens = line.split()
        if not tokens:
            continue
        line_pid: int | None = None
        for token in tokens[:3]:
            if token.isdigit() and int(token) in target_pids:
                line_pid = int(token)
                break
        pkg_match = bool(package and package in line)
        if line_pid is None and not pkg_match:
            continue
        if line_pid is not None and line_pid in per_pid:
            continue
        percent_value: float | None = None
        if header_found and cpu_index is not None and cpu_index < len(tokens):
            candidate = tokens[cpu_index].strip("%")
            try:
                value = float(candidate)
                if 0.0 <= value <= 100.0 * max(1, os.cpu_count() or 1):
                    percent_value = value
            except ValueError:
                percent_value = None
        if line_pid is not None and percent_value is not None:
            per_pid[str(line_pid)] = percent_value
            matched_lines.append(line)
        elif not matched_lines and pkg_match and percent_value is not None:
            matched_lines.append(line)
            if len(target_pids) == 1:
                per_pid[str(next(iter(target_pids)))] = percent_value

    matched_pids = sorted(int(key) for key in per_pid)
    missing_pids = sorted(target_pids - set(matched_pids))
    percent: float | None = None
    if target_pids:
        if per_pid and not missing_pids:
            percent = sum(per_pid.values())
    elif per_pid:
        percent = sum(per_pid.values())
    elif matched_lines and header_found and cpu_index is not None:
        tokens = matched_lines[0].split()
        if cpu_index < len(tokens):
            try:
                percent = float(tokens[cpu_index].strip("%"))
            except ValueError:
                percent = None
    return {
        "percent_cpu": percent,
        "header_found": header_found,
        "matched_line": matched_lines[0] if matched_lines else None,
        "matched_lines": matched_lines,
        "matched_pids": matched_pids,
        "missing_pids": missing_pids,
        "per_pid": per_pid,
    }


def capture_proxy_cpu(adb: Adb, package: str) -> dict[str, Any]:
    if not package:
        return {
            "available": False,
            "represents_vpn": False,
            "package": package,
            "pid": None,
            "pids": [],
            "colon_pids": [],
            "percent_cpu": None,
            "reason": "disabled",
            "note": "best_effort_only",
        }
    package = validate_package_name(package)
    ps_proc = adb.shell("ps -A -o PID,NAME,ARGS", timeout=5.0)
    found = parse_process_list(ps_proc.stdout or "", package)
    if ps_proc.returncode != 0 or not found["pids"]:
        reason = "ps_failed" if ps_proc.returncode != 0 else "process_not_found"
        return {
            "available": False,
            "represents_vpn": False,
            "package": package,
            "pid": None,
            "pids": [],
            "package_pids": found["package_pids"],
            "colon_pids": found["colon_pids"],
            "includes_colon_process": found["includes_colon_process"],
            "percent_cpu": None,
            "reason": reason,
            "raw_ps": ((ps_proc.stdout or "") + (ps_proc.stderr or ""))[-1500:],
            "note": "best_effort_only; missing same-package colon VPN process cannot represent VPN CPU",
        }
    pids = sorted(found["pids"])
    commands: list[str] = []
    per_pid: dict[str, float] = {}
    raw_parts: list[str] = []
    for pid in pids:
        command = f"top -b -n 1 -p {pid}"
        commands.append(command)
        proc = adb.shell(command, timeout=8.0)
        raw_parts.append((proc.stdout or "") + (proc.stderr or ""))
        if proc.returncode != 0:
            return {
                "available": False,
                "represents_vpn": False,
                "package": package,
                "pid": pids[0] if len(pids) == 1 else None,
                "pids": pids,
                "package_pids": found["package_pids"],
                "colon_pids": found["colon_pids"],
                "includes_colon_process": found["includes_colon_process"],
                "percent_cpu": None,
                "reason": "top_failed",
                "commands": commands,
                "raw_excerpt": "\n".join(raw_parts)[-1500:],
                "note": "best_effort_only",
            }
        parsed_pid = parse_proxy_cpu_output(proc.stdout or "", pid, package)
        if parsed_pid["percent_cpu"] is None:
            break
        per_pid[str(pid)] = float(parsed_pid["percent_cpu"])
    matched_pids = sorted(int(key) for key in per_pid)
    percent = sum(per_pid.values()) if len(per_pid) == len(pids) else None
    matched_pid_set = set(matched_pids)
    colon_matched = bool(found["colon_pids"]) and all(
        int(pid) in matched_pid_set for pid in found["colon_pids"]
    )
    available = percent is not None
    represents_vpn = bool(available and found["includes_colon_process"] and colon_matched)
    reason = None
    note = "best_effort_only; null means unavailable, never estimated"
    if not available:
        reason = "parse_failed"
    elif not found["includes_colon_process"]:
        reason = "colon_vpn_process_missing"
        note = (
            "same-package colon VPN process not found; this CPU is not representative of the VPN"
        )
    elif not colon_matched:
        reason = "colon_vpn_process_not_matched"
        note = "colon VPN process absent from top output; CPU not representative of the VPN"
    return {
        "available": available,
        "represents_vpn": represents_vpn,
        "package": package,
        "pid": pids[0] if len(pids) == 1 else None,
        "pids": pids,
        "package_pids": found["package_pids"],
        "colon_pids": found["colon_pids"],
        "includes_colon_process": found["includes_colon_process"],
        "matched_pids": matched_pids,
        "percent_cpu": percent,
        "reason": reason,
        "commands": commands,
        "command": commands[-1],
        "raw_excerpt": "\n".join(raw_parts)[-1500:],
        "note": note,
    }


# ---------------------------------------------------------------------------
# Transfer result evaluation and battery metrics
# ---------------------------------------------------------------------------


def parse_client_result(stdout: str) -> dict[str, Any] | None:
    result = None
    for line in (stdout or "").splitlines():
        marker = "POWER_BENCH_RESULT "
        if marker in line:
            chunk = line.split(marker, 1)[1].strip()
            try:
                parsed = json.loads(chunk)
                if isinstance(parsed, dict):
                    result = parsed
            except json.JSONDecodeError:
                continue
    return result


def evaluate_transfer(
    expected_bytes: int,
    duration_s: float,
    client_exit: int | None,
    client_result: dict[str, Any] | None,
    client_raw: str,
    server_result: dict[str, Any],
) -> tuple[dict[str, Any], list[str]]:
    flags: list[str] = []
    warnings: list[str] = []

    received = client_result.get("received_bytes") if client_result else None
    client_ok = bool(client_result and client_result.get("ok"))
    server_sent = server_result.get("sent_bytes")
    server_ok = bool(server_result.get("ok")) and server_sent == expected_bytes
    client_elapsed = client_result.get("elapsed_s") if client_result else None
    server_elapsed = server_result.get("elapsed_s")
    server_error = server_result.get("error")

    if client_result is None or client_exit != 0 or not client_ok:
        append_unique(flags, "transfer_error")
    if not server_ok or server_error:
        append_unique(flags, "transfer_error")
    if received != expected_bytes or server_sent != expected_bytes:
        append_unique(flags, "transfer_bytes_mismatch")

    tolerance = max(3.0, duration_s * 0.15)
    duration_checked = False
    for elapsed in (client_elapsed, server_elapsed):
        if isinstance(elapsed, (int, float)):
            duration_checked = True
            if abs(float(elapsed) - duration_s) > tolerance:
                append_unique(flags, "duration_mismatch")
    if not duration_checked:
        append_unique(flags, "duration_mismatch")

    if client_result and client_result.get("error"):
        warnings.append("client_error: " + str(client_result.get("error")))
    if server_error:
        warnings.append("server_error: " + str(server_error))

    bytes_used = None
    if received == expected_bytes == server_sent:
        bytes_used = expected_bytes
    elif isinstance(received, int) and received > 0:
        bytes_used = received
    elif isinstance(server_sent, int) and server_sent > 0:
        bytes_used = server_sent

    summary = {
        "expected_bytes": expected_bytes,
        "rate_bytes_per_s": None,  # filled by caller
        "duration_s": duration_s,
        "client_exit_code": client_exit,
        "client_received_bytes": received,
        "client_elapsed_s": client_elapsed,
        "client_ok": client_ok,
        "client_result": client_result,
        "client_raw_excerpt": (client_raw or "")[-2000:],
        "server_sent_bytes": server_sent,
        "server_elapsed_s": server_elapsed,
        "server_ok": server_ok,
        "server_error": server_error,
        "server_result": server_result,
        "bytes_used_for_normalization": bytes_used,
    }
    return summary, flags


def compute_battery_metrics(
    samples: list[dict[str, Any]],
    bytes_for_normalization: int | None,
    max_temp_drift_c: float,
) -> tuple[dict[str, Any], list[str]]:
    flags: list[str] = []
    if not samples:
        append_unique(flags, "battery_sample_missing")
        append_unique(flags, "battery_read_error")
    elif len(samples) < 2:
        append_unique(flags, "battery_sample_missing")

    for sample in samples:
        if not sample.get("command_ok") or sample.get("parse_error"):
            append_unique(flags, "battery_read_error")
        if not sample.get("gauge_present"):
            append_unique(flags, "battery_gauge_missing")
        if sample.get("charging"):
            append_unique(flags, "charging_seen")

    temps = [
        float(sample["temperature_c"])
        for sample in samples
        if isinstance(sample.get("temperature_c"), (int, float))
    ]
    if not temps:
        append_unique(flags, "battery_temperature_missing")
        temp_drift = None
    else:
        temp_drift = max(temps) - min(temps)
        if temp_drift > max_temp_drift_c:
            append_unique(flags, "temperature_drift")

    pre = [s for s in samples if s.get("phase") == "pre"]
    post = [s for s in samples if s.get("phase") == "post"]
    if not pre or not post:
        append_unique(flags, "battery_sample_missing")

    delta_uah = None
    if pre and post:
        last_pre = pre[-1]
        first_post = post[0]
        pre_counter = last_pre.get("charge_counter_uah")
        post_counter = first_post.get("charge_counter_uah")
        if isinstance(pre_counter, int) and isinstance(post_counter, int):
            # Consumed charge is positive when the counter decreases.
            delta_uah = pre_counter - post_counter
            if delta_uah <= 0:
                append_unique(flags, "battery_delta_invalid")
        else:
            append_unique(flags, "battery_delta_invalid")

    mah = delta_uah / 1000.0 if delta_uah is not None and delta_uah > 0 else None
    mah_per_gib = None
    if mah is not None and bytes_for_normalization and bytes_for_normalization > 0:
        gib = bytes_for_normalization / float(1024**3)
        if gib > 0:
            mah_per_gib = mah / gib

    gauge_present = bool(samples) and all(bool(s.get("gauge_present")) for s in samples)
    charging_seen = any(bool(s.get("charging")) for s in samples)
    metrics = {
        "sample_count": len(samples),
        "gauge_present": gauge_present,
        "charging_seen": charging_seen,
        "temperature_drift_c": round(temp_drift, 4) if temp_drift is not None else None,
        "temperature_min_c": round(min(temps), 4) if temps else None,
        "temperature_max_c": round(max(temps), 4) if temps else None,
        "temperature_mean_c": round(statistics.fmean(temps), 4) if temps else None,
        "max_temp_drift_c": max_temp_drift_c,
        "delta_uah": delta_uah,
        "mAh": mah,
        "mAh_per_GiB": mah_per_gib,
        "bytes_used_for_normalization": bytes_for_normalization,
        "samples": samples,
    }
    return metrics, flags


# ---------------------------------------------------------------------------
# Round execution
# ---------------------------------------------------------------------------


def resolve_expect_route(condition: str, expect_route: str) -> str:
    if expect_route != "auto":
        if expect_route not in ("tun", "non-tun"):
            raise BenchError("--expect-route must be auto, tun or non-tun")
        return expect_route
    return "non-tun" if condition == "vpn_off" else "tun"


def validate_target(host: str, duration_s: float, rate_mib: float) -> None:
    try:
        ip = ipaddress.ip_address(host)
    except ValueError as exc:
        raise BenchError(f"--host must be an explicit IPv4 address: {exc}") from exc
    if ip.version != 4:
        raise BenchError("--host must be IPv4")
    if ip.is_loopback:
        raise BenchError("--host must be the Mac's LAN IPv4, not loopback")
    if ip.is_unspecified or ip.is_multicast or ip.is_reserved:
        raise BenchError("--host must be a concrete LAN IPv4 address")
    if not ip.is_private:
        raise BenchError("--host must be a private/LAN IPv4 address (Wi-Fi LAN only)")
    if not (1.0 <= duration_s <= MAX_DURATION_S):
        raise BenchError(f"--duration must be within 1..{MAX_DURATION_S:g} seconds")
    if not (0 < rate_mib <= MAX_RATE_MIB):
        raise BenchError(f"--rate-mib must be within (0, {MAX_RATE_MIB:g}]")


def run_round(
    adb: Adb,
    remote_dex: str,
    host: str,
    port: int,
    duration_s: float,
    rate_mib: float,
    condition: str,
    label: str,
    series: str,
    expect_route: str,
    max_temp_drift_c: float,
    proxy_package: str,
    env_info: dict[str, Any],
) -> dict[str, Any]:
    if condition not in CONDITIONS:
        raise BenchError(f"condition must be one of {CONDITIONS}")
    validate_package_name(proxy_package)
    validate_target(host, duration_s, rate_mib)
    if expect_route == "auto":
        expect_route = resolve_expect_route(condition, expect_route)
    rate_bytes = int(round(rate_mib * MIB))
    expected_bytes = int(round(duration_s * rate_bytes))
    if expected_bytes <= 0 or rate_bytes <= 0:
        raise BenchError("computed workload is not positive")

    flags: list[str] = []
    warnings: list[str] = []
    round_start_mono = time.monotonic()

    route_pre = sample_route(adb, host)
    samples: list[dict[str, Any]] = []
    samples.append(capture_battery(adb, "pre", round_start_mono))
    time.sleep(1.0)
    samples.append(capture_battery(adb, "pre", round_start_mono))

    server = TrafficServer(
        bind_host=host,
        port=port,
        total_bytes=expected_bytes,
        rate_bytes_per_s=float(rate_bytes),
        accept_timeout=20.0,
    )
    server_port = server.start()
    timeout_ms = int((duration_s + 15.0) * 1000)

    shell_command = (
        f"CLASSPATH={shlex.quote(remote_dex)} app_process /system/bin "
        f"PowerDownloadClient {host} {server_port} {expected_bytes} {timeout_ms}"
    )
    client_cmd = [adb.adb_path, "-s", adb.serial, "shell", shell_command]
    client_stdout = ""
    client_exit: int | None = None
    client_result: dict[str, Any] | None = None
    server_result: dict[str, Any] = {}
    proxy_cpu: dict[str, Any] = {
        "available": False,
        "package": proxy_package,
        "pid": None,
        "percent_cpu": None,
        "reason": "not_sampled",
        "note": "best_effort_only",
    }
    cpu_sampled = False
    client_killed = False
    proc: subprocess.Popen[str] | None = None

    try:
        try:
            proc = subprocess.Popen(
                client_cmd,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                errors="replace",
            )
        except OSError as exc:
            append_unique(flags, "transfer_error")
            warnings.append(f"client_launch_error: {exc}")
            client_stdout = ""
            client_exit = 127
            server.stop()
            server_result = server.wait(timeout=1.0)
        else:
            next_sample_at = min(
                BATTERY_SAMPLE_INTERVAL_S, max(1.0, duration_s / 3.0)
            )
            wall_deadline = round_start_mono + 2.5 + duration_s + 30.0
            while proc.poll() is None:
                mono = time.monotonic()
                client_elapsed = mono - round_start_mono
                if client_elapsed >= next_sample_at:
                    samples.append(
                        capture_battery(adb, "during", round_start_mono)
                    )
                    next_sample_at += BATTERY_SAMPLE_INTERVAL_S
                    if next_sample_at <= client_elapsed:
                        next_sample_at = client_elapsed + BATTERY_SAMPLE_INTERVAL_S
                if not cpu_sampled and client_elapsed >= max(0.5, duration_s / 2.0):
                    proxy_cpu = capture_proxy_cpu(adb, proxy_package)
                    cpu_sampled = True
                if mono > wall_deadline:
                    client_killed = True
                    proc.kill()
                    break
                time.sleep(0.1)
            try:
                client_stdout, _ = proc.communicate(timeout=5.0)
            except subprocess.TimeoutExpired:
                proc.kill()
                client_stdout, _ = proc.communicate()
            client_exit = proc.returncode
            client_result = parse_client_result(client_stdout)

            # Wait briefly for server completion; if the client failed before
            # connecting, stop the listener instead of waiting for timeout.
            if client_exit == 0 and client_result and client_result.get("ok"):
                server_result = server.wait(timeout=duration_s + 20.0)
                if server_result.get("error") == "traffic server still running":
                    server.stop()
                    server_result = server.wait(timeout=1.0)
            else:
                server_result = server.wait(timeout=5.0)
                if server_result.get("error") == "traffic server still running":
                    server.stop()
                    server_result = server.wait(timeout=1.0)
    finally:
        if proc is not None and proc.poll() is None:
            proc.kill()
            try:
                proc.communicate(timeout=2.0)
            except Exception:  # noqa: BLE001 - best effort reap
                pass
        server.stop()

    if client_killed:
        append_unique(flags, "transfer_error")
        warnings.append("client killed after wall deadline")

    # First post sample as close to transfer end as possible.
    samples.append(capture_battery(adb, "post", round_start_mono))
    time.sleep(1.0)
    samples.append(capture_battery(adb, "post", round_start_mono))
    route_post = sample_route(adb, host)

    transfer, transfer_flags = evaluate_transfer(
        expected_bytes=expected_bytes,
        duration_s=duration_s,
        client_exit=client_exit,
        client_result=client_result,
        client_raw=client_stdout,
        server_result=server_result,
    )
    transfer["rate_bytes_per_s"] = rate_bytes
    for flag in transfer_flags:
        append_unique(flags, flag)
    transfer.setdefault("notes", [])

    battery, battery_flags = compute_battery_metrics(
        samples,
        transfer.get("bytes_used_for_normalization"),
        max_temp_drift_c,
    )
    for flag in battery_flags:
        append_unique(flags, flag)

    route_summary, route_flags = evaluate_route(route_pre, route_post, expect_route)
    for flag in route_flags:
        append_unique(flags, flag)

    invalid_flags = [flag for flag in flags if flag in INVALIDATING_FLAGS]
    non_invalid_flags = [flag for flag in flags if flag not in INVALIDATING_FLAGS]

    if not proxy_cpu.get("available"):
        warnings.append("proxy_cpu_unavailable")
    elif not proxy_cpu.get("represents_vpn"):
        warnings.append("proxy_cpu_not_representative_of_vpn")
    notes: list[str] = [
        "单轮结果不能推断整机耗电差异，更不能推断某 App 省电；至少需要严格 ABBA 并用 AA 噪声对照。",
    ]
    if condition == "vpn_direct":
        notes.append(DIRECT_DISCLAIMER)
        notes.append(CONDITION_DISCLAIMER)
    if not route_summary.get("ok"):
        notes.append("路由核查未通过，不能用于能耗结论。")

    valid_for_energy = len(invalid_flags) == 0 and battery.get("mAh") is not None
    round_payload: dict[str, Any] = {
        "schema": SCHEMA,
        "kind": "round",
        "round_id": uuid.uuid4().hex,
        "created_at": now_iso(),
        "series": series,
        "label": label,
        "condition": condition,
        "serial": adb.serial,
        "env": env_info,
        "target": {
            "host": host,
            "port": server_port,
            "duration_s": duration_s,
            "rate_mib": rate_mib,
            "rate_bytes_per_s": rate_bytes,
            "expected_bytes": expected_bytes,
        },
        "transfer": transfer,
        "battery": battery,
        "route": route_summary,
        "proxy_cpu": proxy_cpu,
        "direct_vs_remote_verified": False if condition == "vpn_direct" else None,
        "requires_external_direct_verification": condition == "vpn_direct",
        "flags": invalid_flags,
        "non_invalid_flags": non_invalid_flags,
        "warnings": warnings,
        "valid_for_energy": valid_for_energy,
        "notes": notes,
    }
    return round_payload


# ---------------------------------------------------------------------------
# A/B / AA analysis
# ---------------------------------------------------------------------------


def _stats(values: list[float]) -> dict[str, Any]:
    if not values:
        return {
            "count": 0,
            "mean": None,
            "median": None,
            "std": None,
            "min": None,
            "max": None,
            "range": None,
        }
    return {
        "count": len(values),
        "mean": statistics.fmean(values),
        "median": statistics.median(values),
        "std": statistics.pstdev(values) if len(values) > 1 else 0.0,
        "min": min(values),
        "max": max(values),
        "range": max(values) - min(values),
    }


def _summarize_round(round_payload: dict[str, Any]) -> dict[str, Any]:
    battery = round_payload.get("battery", {})
    return {
        "label": round_payload.get("label"),
        "condition": round_payload.get("condition"),
        "series": round_payload.get("series"),
        "valid_for_energy": bool(round_payload.get("valid_for_energy")),
        "flags": round_payload.get("flags", []),
        "mAh": battery.get("mAh"),
        "mAh_per_GiB": battery.get("mAh_per_GiB"),
        "delta_uah": battery.get("delta_uah"),
        "temperature_drift_c": battery.get("temperature_drift_c"),
    }


def _round_is_valid(round_payload: dict[str, Any]) -> bool:
    battery = round_payload.get("battery") or {}
    return (
        bool(round_payload.get("valid_for_energy"))
        and not round_payload.get("flags")
        and isinstance(battery.get("mAh"), (int, float))
        and isinstance(battery.get("mAh_per_GiB"), (int, float))
    )


def _round_temperature_mean(round_payload: dict[str, Any]) -> float | None:
    battery = round_payload.get("battery") or {}
    samples = battery.get("samples") or []
    temps = [
        float(sample["temperature_c"])
        for sample in samples
        if isinstance(sample, dict)
        and isinstance(sample.get("temperature_c"), (int, float))
    ]
    if temps:
        return statistics.fmean(temps)
    for key in ("temperature_mean_c", "temperature_c"):
        value = battery.get(key)
        if isinstance(value, (int, float)):
            return float(value)
    low = battery.get("temperature_min_c")
    high = battery.get("temperature_max_c")
    if isinstance(low, (int, float)) and isinstance(high, (int, float)):
        return (float(low) + float(high)) / 2.0
    return None


def _device_key(round_payload: dict[str, Any]) -> tuple[Any, ...] | None:
    serial = round_payload.get("serial")
    if not serial:
        return None
    env = round_payload.get("env")
    if not isinstance(env, dict):
        env = {}
    return (
        str(serial),
        env.get("device_model"),
        env.get("android_release"),
        env.get("sdk"),
    )


def _workload_key(round_payload: dict[str, Any]) -> tuple[Any, ...] | None:
    target = round_payload.get("target")
    if not isinstance(target, dict):
        return None
    host = target.get("host")
    duration_s = target.get("duration_s")
    expected_bytes = target.get("expected_bytes")
    rate = target.get("rate_bytes_per_s")
    if rate is None:
        rate = target.get("rate_mib")
    if (
        not isinstance(host, str)
        or not host
        or not isinstance(duration_s, (int, float))
        or not isinstance(rate, (int, float))
        or not isinstance(expected_bytes, int)
    ):
        return None
    return (host, float(duration_s), float(rate), int(expected_bytes))


def _group_summary(rounds: list[dict[str, Any]]) -> dict[str, Any]:
    valid = [
        r
        for r in rounds
        if _round_is_valid(r)
        and isinstance(r.get("battery", {}).get("mAh_per_GiB"), (int, float))
    ]
    mah_values = [
        float(r["battery"]["mAh"])
        for r in valid
        if isinstance(r.get("battery", {}).get("mAh"), (int, float))
    ]
    norm_values = [float(r["battery"]["mAh_per_GiB"]) for r in valid]
    return {
        "planned": len(rounds),
        "valid": len(valid),
        "invalid": len(rounds) - len(valid),
        "mAh": _stats(mah_values),
        "mAh_per_GiB": _stats(norm_values),
        "rounds": [_summarize_round(r) for r in rounds],
    }


def analyze_rounds(rounds: Iterable[dict[str, Any]]) -> dict[str, Any]:
    all_rounds = [r for r in rounds if isinstance(r, dict) and r.get("kind") == "round"]

    analysis_flags: list[str] = []
    seen_sources: set[str] = set()
    seen_round_ids: set[str] = set()
    seen_created: set[tuple[Any, ...]] = set()
    seen_objects: set[int] = set()
    duplicate_input = False
    for item in all_rounds:
        if id(item) in seen_objects:
            duplicate_input = True
        seen_objects.add(id(item))
        source = item.get("_source")
        if source is not None:
            try:
                source_key = str(Path(source).resolve())
            except OSError:
                source_key = str(source)
            if source_key in seen_sources:
                duplicate_input = True
            seen_sources.add(source_key)
        round_id = item.get("round_id")
        if round_id:
            if str(round_id) in seen_round_ids:
                duplicate_input = True
            seen_round_ids.add(str(round_id))
        created_at = item.get("created_at")
        if created_at and item.get("serial"):
            created_key = (
                str(item.get("serial")),
                str(created_at),
                item.get("label"),
                item.get("condition"),
                item.get("series"),
            )
            if created_key in seen_created:
                duplicate_input = True
            seen_created.add(created_key)
    if duplicate_input:
        append_unique(analysis_flags, "duplicate_round_input")

    abba_rounds = [r for r in all_rounds if r.get("series") == "abba"]
    aa_rounds = [r for r in all_rounds if r.get("series") == "aa"]
    unsupported_rounds = [r for r in all_rounds if r.get("series") not in ("abba", "aa")]
    if unsupported_rounds:
        append_unique(analysis_flags, "mixed_unsupported_series")

    expected_abba = [
        ("A", "vpn_off"),
        ("B", "vpn_direct"),
        ("B", "vpn_direct"),
        ("A", "vpn_off"),
    ]
    strict_abba = len(abba_rounds) == 4 and [
        (r.get("label"), r.get("condition")) for r in abba_rounds
    ] == expected_abba
    if not strict_abba:
        append_unique(analysis_flags, "strict_abba_sequence_invalid")

    expected_aa = [("A", "vpn_off"), ("A", "vpn_off")]
    strict_aa = len(aa_rounds) == 2 and [
        (r.get("label"), r.get("condition")) for r in aa_rounds
    ] == expected_aa
    if not strict_aa:
        append_unique(analysis_flags, "strict_aa_sequence_invalid")

    series_sequence = [r.get("series") for r in all_rounds]
    order_ok = (
        not unsupported_rounds
        and series_sequence
        == ["abba"] * len(abba_rounds) + ["aa"] * len(aa_rounds)
    )
    if not order_ok:
        append_unique(analysis_flags, "round_order_invalid")

    device_keys = [_device_key(r) for r in all_rounds]
    device_ok = (
        bool(all_rounds)
        and all(key is not None for key in device_keys)
        and len(set(device_keys)) == 1
    )
    if not device_ok:
        append_unique(analysis_flags, "device_mismatch_or_missing")

    workload_keys = [_workload_key(r) for r in all_rounds]
    workload_ok = (
        bool(all_rounds)
        and all(key is not None for key in workload_keys)
        and len(set(workload_keys)) == 1
    )
    if not workload_ok:
        append_unique(analysis_flags, "workload_mismatch_or_missing")

    route_ok = bool(all_rounds)
    for item in all_rounds:
        route = item.get("route")
        condition = item.get("condition")
        expected_route = "non-tun" if condition == "vpn_off" else "tun"
        if (
            not isinstance(route, dict)
            or not route.get("ok")
            or route.get("classification") != expected_route
        ):
            route_ok = False
            break
    if not route_ok:
        append_unique(analysis_flags, "route_inconsistent")

    temp_means = [_round_temperature_mean(r) for r in all_rounds]
    known_temp_means = [value for value in temp_means if value is not None]
    temp_thresholds = []
    for item in all_rounds:
        value = (item.get("battery") or {}).get("max_temp_drift_c")
        if isinstance(value, (int, float)) and value > 0:
            temp_thresholds.append(float(value))
    cross_temp_threshold = min(temp_thresholds) if temp_thresholds else 2.0
    cross_temp_drift = None
    if len(known_temp_means) >= 2:
        cross_temp_drift = max(known_temp_means) - min(known_temp_means)
    cross_temp_ok = cross_temp_drift is None or cross_temp_drift <= cross_temp_threshold
    if not cross_temp_ok:
        append_unique(analysis_flags, "cross_round_temperature_drift")

    a_rounds = [r for r in abba_rounds if r.get("condition") == "vpn_off"]
    b_rounds = [r for r in abba_rounds if r.get("condition") == "vpn_direct"]
    noise_rounds = aa_rounds
    a_summary = _group_summary(a_rounds)
    b_summary = _group_summary(b_rounds)
    noise_summary = _group_summary(noise_rounds)

    aa_valid = (
        strict_aa
        and noise_summary["planned"] == 2
        and noise_summary["valid"] == 2
        and noise_summary["invalid"] == 0
        and route_ok
    )
    aa_range_mah = (
        noise_summary["mAh"]["range"]
        if aa_valid and noise_summary["mAh"]["range"] is not None
        else None
    )
    aa_range_norm = (
        noise_summary["mAh_per_GiB"]["range"]
        if aa_valid and noise_summary["mAh_per_GiB"]["range"] is not None
        else None
    )

    all_valid = bool(all_rounds) and all(_round_is_valid(r) for r in all_rounds)
    if not all_valid:
        append_unique(analysis_flags, "invalid_rounds_present")

    criteria = {
        "no_duplicate_inputs": not duplicate_input,
        "no_mixed_series": not unsupported_rounds,
        "strict_abba_sequence": strict_abba,
        "strict_aa_sequence": strict_aa,
        "sequence_order": order_ok,
        "same_device": device_ok,
        "same_workload": workload_ok,
        "route_consistent": route_ok,
        "cross_round_temperature_ok": cross_temp_ok,
        "no_invalid_rounds": all_valid,
        "min_two_valid_A": a_summary["valid"] >= 2,
        "min_two_valid_B": b_summary["valid"] >= 2,
        "no_invalid_ab_rounds": a_summary["invalid"] == 0
        and b_summary["invalid"] == 0
        and (a_summary["planned"] + b_summary["planned"]) == 4,
        "aa_noise_valid": aa_valid,
        "all_valid_ab_conditions_present": a_summary["valid"] > 0
        and b_summary["valid"] > 0,
    }

    diff_mah = None
    diff_norm = None
    percent_change = None
    exceeds_noise = False
    all_b_below_a = False
    all_b_above_a = False
    if a_summary["mAh"]["mean"] is not None and b_summary["mAh"]["mean"] is not None:
        diff_mah = b_summary["mAh"]["mean"] - a_summary["mAh"]["mean"]
    if (
        a_summary["mAh_per_GiB"]["mean"] is not None
        and b_summary["mAh_per_GiB"]["mean"] is not None
    ):
        diff_norm = (
            b_summary["mAh_per_GiB"]["mean"] - a_summary["mAh_per_GiB"]["mean"]
        )
        if a_summary["mAh_per_GiB"]["mean"] != 0:
            percent_change = (
                diff_norm / a_summary["mAh_per_GiB"]["mean"] * 100.0
            )
    if diff_norm is not None and aa_range_norm is not None:
        exceeds_noise = abs(diff_norm) > aa_range_norm

    a_valid_norm = [
        float(r["battery"]["mAh_per_GiB"])
        for r in a_rounds
        if _round_is_valid(r)
        and isinstance(r.get("battery", {}).get("mAh_per_GiB"), (int, float))
    ]
    b_valid_norm = [
        float(r["battery"]["mAh_per_GiB"])
        for r in b_rounds
        if _round_is_valid(r)
        and isinstance(r.get("battery", {}).get("mAh_per_GiB"), (int, float))
    ]
    if a_valid_norm and b_valid_norm:
        all_b_below_a = max(b_valid_norm) < min(a_valid_norm)
        all_b_above_a = min(b_valid_norm) > max(a_valid_norm)

    direct_vs_remote_verified = bool(b_rounds) and all(
        r.get("direct_vs_remote_verified") is True for r in b_rounds
    )
    can_infer_difference = bool(
        all(criteria.values())
        and diff_norm is not None
        and exceeds_noise
        and (all_b_below_a or all_b_above_a)
    )
    can_infer_saving = bool(
        can_infer_difference
        and direct_vs_remote_verified
        and diff_norm is not None
        and diff_norm < 0
    )
    condition_lower_energy = None
    if can_infer_difference and diff_norm is not None:
        condition_lower_energy = "vpn_direct" if diff_norm < 0 else "vpn_off"

    if can_infer_difference:
        if not direct_vs_remote_verified:
            reason = (
                "仅可报告两种测试条件（A: VPN关闭 vs B: VPN+已配置DIRECT）的整机耗电差异；"
                "direct_vs_remote_verified=false，不能断言某个 App 或 DIRECT 规则真的省电。"
            )
        elif can_infer_saving:
            reason = (
                "在 direct_vs_remote_verified=true 前提下，B 条件整机 mAh/GiB 低于 A 条件，"
                "差异超过 AA 噪声且两组无重叠；结论仍仅限本次固定负载。"
            )
        else:
            reason = (
                "A/B 整机 mAh/GiB 存在超过 AA 噪声且无重叠的差异，但方向不是 B 更低。"
            )
    else:
        failure_reasons = [
            ("no_duplicate_inputs", "存在重复输入轮次，不能重复计数。"),
            ("no_mixed_series", "混入了 single 或非严格 ABBA/AA 轮次，不能用于结论。"),
            ("strict_abba_sequence", "ABBA 轮次不完整，或标签/条件顺序不符合严格 A-B-B-A。"),
            ("strict_aa_sequence", "AA 噪声轮次不完整，或不是严格两次同条件 A-A。"),
            ("sequence_order", "输入顺序不是先完整 ABBA 再 AA 噪声。"),
            ("same_device", "轮次来自不同设备或缺少设备标识。"),
            ("same_workload", "轮次的 host/速率/时长/预期字节数不一致或缺失。"),
            ("route_consistent", "存在路由不符或未通过路由核查的轮次。"),
            ("cross_round_temperature_ok", "跨轮电池温度漂移超过阈值，结果无效。"),
            ("no_invalid_rounds", "存在无效轮次，不能用于能耗结论。"),
        ]
        reason = "条件不足，不能推断差异。"
        for key, message in failure_reasons:
            if not criteria.get(key, False):
                reason = message
                break
        else:
            if aa_range_norm is None:
                reason = "缺少至少两次完整有效的 AA 噪声对照，不能推断差异。"
            elif not criteria["min_two_valid_A"] or not criteria["min_two_valid_B"]:
                reason = "有效 A/B 重复不足（每组至少 2 次），单次或不足重复不能推断。"
            elif not criteria["no_invalid_ab_rounds"]:
                reason = "ABBA 中存在无效轮次或轮次不完整，不能用于能耗结论。"
            elif not exceeds_noise:
                reason = "A/B 差异未超过 AA 噪声范围，不能推断差异。"
            elif not (all_b_below_a or all_b_above_a):
                reason = "A 与 B 的 mAh/GiB 分布有重叠，不能推断差异。"

    return {
        "schema": SCHEMA,
        "kind": "comparison",
        "created_at": now_iso(),
        "rounds_total": len(all_rounds),
        "rounds_valid": sum(1 for r in all_rounds if _round_is_valid(r)),
        "rounds_invalid": sum(1 for r in all_rounds if not _round_is_valid(r)),
        "analysis_flags": [
            flag for flag in analysis_flags if flag in ANALYSIS_INVALIDATING_FLAGS
        ],
        "groups": {
            "A_vpn_off": a_summary,
            "B_vpn_direct": b_summary,
            "AA_noise_vpn_off": noise_summary,
        },
        "noise_aa": {
            "valid": aa_valid,
            "mAh_range": aa_range_mah,
            "mAh_per_GiB_range": aa_range_norm,
            "mAh_per_GiB": noise_summary["mAh_per_GiB"],
            "rounds": noise_summary["rounds"],
        },
        "cross_round_temperature": {
            "drift_c": cross_temp_drift,
            "threshold_c": cross_temp_threshold,
            "ok": cross_temp_ok,
        },
        "ab": {
            "n_A_valid": a_summary["valid"],
            "n_B_valid": b_summary["valid"],
            "mAh_diff_B_minus_A": diff_mah,
            "mAh_per_GiB_diff_B_minus_A": diff_norm,
            "percent_change_B_vs_A": percent_change,
            "aa_noise_range_mAh_per_GiB": aa_range_norm,
            "exceeds_aa_noise": exceeds_noise,
            "all_B_below_all_A": all_b_below_a,
            "all_B_above_all_A": all_b_above_a,
            "can_infer_difference": can_infer_difference,
            "can_report_condition_difference": can_infer_difference,
            "can_infer_saving": can_infer_saving,
            "condition_lower_energy": condition_lower_energy,
            "direct_vs_remote_verified": direct_vs_remote_verified,
            "criteria": criteria,
            "reason": reason,
        },
        "direct_vs_remote_verified": direct_vs_remote_verified,
        "notes": [
            "工具只核查 UI 路由是否为 TUN/non-TUN，不能证明 VPN 内规则为 DIRECT 还是远端，需要外部核对。",
            "direct_vs_remote_verified=false 时只能报告两种测试条件的整机耗电差异，不能断言某个 App 真的省电。",
            "严格结论要求完整 ABBA + 两次 AA、同设备/同负载/顺序正确、路由一致且无重复输入；跨轮温漂过大则无效。",
            "AA 噪声作为经验门槛；重复次数有限，结论仅适用于本次固定负载、设备与网络条件。",
        ],
    }


def load_rounds(paths: Iterable[str]) -> list[dict[str, Any]]:
    rounds: list[dict[str, Any]] = []
    for raw_path in paths:
        path = Path(raw_path)
        if path.is_dir():
            files = sorted(p for p in path.glob("*.json") if p.is_file())
        elif path.is_file():
            files = [path]
        else:
            raise BenchError(f"input not found: {path}")
        for file_path in files:
            try:
                payload = json.loads(file_path.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError) as exc:
                raise BenchError(f"cannot read JSON {file_path}: {exc}") from exc
            if isinstance(payload, dict) and payload.get("kind") == "round":
                payload = dict(payload)
                payload["_source"] = str(file_path)
                rounds.append(payload)
    if not rounds:
        raise BenchError("no round JSON files found in inputs")
    return rounds


# ---------------------------------------------------------------------------
# CLI commands
# ---------------------------------------------------------------------------


def _common_round_args(parser: argparse.ArgumentParser, include_condition: bool) -> None:
    parser.add_argument("--serial", required=True, help="adb device serial (explicit)")
    parser.add_argument("--host", required=True, help="Mac Wi-Fi/LAN IPv4 address")
    parser.add_argument("--port", type=int, default=0, help="TCP port, 0 = ephemeral")
    parser.add_argument(
        "--duration",
        type=float,
        default=DEFAULT_DURATION_S,
        help=f"fixed transfer duration seconds (default {DEFAULT_DURATION_S:g}, max {MAX_DURATION_S:g})",
    )
    parser.add_argument(
        "--rate-mib",
        type=float,
        default=DEFAULT_RATE_MIB,
        help=f"target rate in MiB/s (default {DEFAULT_RATE_MIB:g}, max {MAX_RATE_MIB:g})",
    )
    parser.add_argument(
        "--expect-route",
        choices=("auto", "tun", "non-tun"),
        default="auto",
        help="expected route classification; auto = non-tun for vpn_off, tun for vpn_direct",
    )
    parser.add_argument(
        "--max-temp-drift-c",
        type=float,
        default=2.0,
        help="invalidate round when battery temperature range exceeds this (default 2.0 C)",
    )
    parser.add_argument(
        "--proxy-package",
        default=DEFAULT_PROXY_PACKAGE,
        help=(
            "Android package name for best-effort CPU sampling "
            f"(default {DEFAULT_PROXY_PACKAGE}; must be a plain package name)"
        ),
    )
    parser.add_argument("--adb", default=None, help="path to adb (default: SDK/PATH)")
    parser.add_argument("--android-jar", default=None)
    parser.add_argument("--d8", default=None)
    parser.add_argument("--javac", default=None)
    if include_condition:
        parser.add_argument(
            "--condition",
            choices=CONDITIONS,
            required=True,
            help="vpn_off (VPN off) or vpn_direct (VPN connected, DIRECT rule configured by user)",
        )
        parser.add_argument("--label", default=None)
        parser.add_argument(
            "--series",
            choices=("single", "abba", "aa"),
            default="single",
        )


def _make_adb(args: argparse.Namespace) -> Adb:
    adb_path = args.adb or default_adb()
    adb = Adb(adb_path, args.serial)
    adb.check_device()
    return adb


def _env_info(adb: Adb) -> dict[str, Any]:
    return {
        "device_model": adb.getprop("ro.product.model"),
        "android_release": adb.getprop("ro.build.version.release"),
        "sdk": adb.getprop("ro.build.version.sdk"),
    }


def _validate_round_args(args: argparse.Namespace) -> None:
    if args.port < 0 or args.port > 65535:
        raise BenchError("--port must be 0..65535")
    if args.max_temp_drift_c <= 0:
        raise BenchError("--max-temp-drift-c must be positive")
    validate_package_name(args.proxy_package)
    validate_target(args.host, args.duration, args.rate_mib)


def prepare_remote_dex(adb: Adb, local_dex: Path, remote_dex: str) -> None:
    """Push dex and make it read-only (required by newer Android app_process)."""
    adb.push(local_dex, remote_dex)
    adb.chmod_readonly(remote_dex)


def _build_dex_for_run(args: argparse.Namespace, work_dir: Path) -> Path:
    return build_dex(
        work_dir / "PowerDownloadClient.dex",
        work_dir,
        android_jar=args.android_jar,
        d8=args.d8,
        javac=args.javac,
    )


def _new_remote_path() -> str:
    return "/data/local/tmp/v2rayng_power_bench_" + uuid.uuid4().hex[:12] + ".dex"


def cmd_build_dex(args: argparse.Namespace) -> int:
    out = Path(args.out)
    with tempfile.TemporaryDirectory(prefix="v2rayng_power_bench_build_") as temp_dir:
        dex = build_dex(
            out,
            Path(temp_dir),
            android_jar=args.android_jar,
            d8=args.d8,
            javac=args.javac,
        )
    print(json.dumps({"ok": True, "dex": str(dex), "bytes": dex.stat().st_size}, indent=2))
    return 0


def cmd_single(args: argparse.Namespace) -> int:
    _validate_round_args(args)
    expect_route = resolve_expect_route(args.condition, args.expect_route)
    label = args.label or ("A" if args.condition == "vpn_off" else "B")
    adb = _make_adb(args)
    env_info = _env_info(adb)
    remote = _new_remote_path()
    with tempfile.TemporaryDirectory(prefix="v2rayng_power_bench_") as temp_dir:
        work_dir = Path(temp_dir)
        dex_path = _build_dex_for_run(args, work_dir)
        adb.push(dex_path, remote)
        try:
            adb.chmod_readonly(remote)
            round_payload = run_round(
                adb=adb,
                remote_dex=remote,
                host=args.host,
                port=args.port,
                duration_s=args.duration,
                rate_mib=args.rate_mib,
                condition=args.condition,
                label=label,
                series=args.series,
                expect_route=expect_route,
                max_temp_drift_c=args.max_temp_drift_c,
                proxy_package=args.proxy_package,
                env_info=env_info,
            )
        finally:
            adb.shell(f"rm -f -- {shlex.quote(remote)}", timeout=5.0)
    payload = round_payload
    if args.out:
        write_json(args.out, payload)
    print(json.dumps(payload, ensure_ascii=False, indent=2))
    return 0


def _prompt_for_condition(
    condition: str, index: int, total: int, input_fn: Callable[[str], str]
) -> None:
    if condition == "vpn_off":
        message = (
            f"[{index}/{total}] 请在手机上关闭 V2rayNG VPN（系统 VPN 必须为断开状态），"
            "并确认未连接充电器。工具不会修改 VPN 配置。准备好后按 Enter 继续..."
        )
    else:
        message = (
            f"[{index}/{total}] 请在手机上开启 V2rayNG VPN，并事先在应用内配置为 DIRECT（直连）规则；"
            "确认系统 VPN 已连接、未充电。工具不会修改 VPN 配置，且无法区分 DIRECT 与远端，"
            "请自行外部核对。准备好后按 Enter 继续..."
        )
    print(message, file=sys.stderr, flush=True)
    input_fn("")


def cmd_suite(args: argparse.Namespace) -> int:
    _validate_round_args(args)
    if args.plan not in PLANS:
        raise BenchError(f"unknown plan: {args.plan}")
    sequence = PLANS[args.plan]
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    adb = _make_adb(args)
    env_info = _env_info(adb)
    remote = _new_remote_path()
    rounds: list[dict[str, Any]] = []
    with tempfile.TemporaryDirectory(prefix="v2rayng_power_bench_") as temp_dir:
        dex_path = _build_dex_for_run(args, Path(temp_dir))
        adb.push(dex_path, remote)
        try:
            adb.chmod_readonly(remote)
            for index, (label, condition, series) in enumerate(sequence, start=1):
                expect_route = resolve_expect_route(condition, args.expect_route)
                try:
                    _prompt_for_condition(
                        condition, index, len(sequence), lambda _prompt: input()
                    )
                except EOFError as exc:
                    raise BenchError(
                        "suite 需要交互确认 VPN 状态；stdin 已结束，已中止"
                    ) from exc
                round_payload = run_round(
                    adb=adb,
                    remote_dex=remote,
                    host=args.host,
                    port=args.port,
                    duration_s=args.duration,
                    rate_mib=args.rate_mib,
                    condition=condition,
                    label=label,
                    series=series,
                    expect_route=expect_route,
                    max_temp_drift_c=args.max_temp_drift_c,
                    proxy_package=args.proxy_package,
                    env_info=env_info,
                )
                rounds.append(round_payload)
                filename = (
                    f"round_{index:02d}_{label}_{condition}_{series}.json"
                )
                write_json(out_dir / filename, round_payload)
                print(
                    f"round {index}/{len(sequence)}: {condition} "
                    f"valid={round_payload['valid_for_energy']} "
                    f"mAh={round_payload['battery'].get('mAh')} "
                    f"flags={round_payload['flags']}",
                    file=sys.stderr,
                    flush=True,
                )
        finally:
            adb.shell(f"rm -f -- {shlex.quote(remote)}", timeout=5.0)

    comparison = analyze_rounds(rounds)
    comparison["plan"] = args.plan
    comparison["sequence"] = [
        {"label": label, "condition": condition, "series": series}
        for label, condition, series in sequence
    ]
    write_json(out_dir / "summary.json", comparison)
    print(json.dumps(comparison, ensure_ascii=False, indent=2))
    return 0


def cmd_analyze(args: argparse.Namespace) -> int:
    rounds = load_rounds(args.inputs)
    if args.noise_inputs:
        noise_rounds = load_rounds(args.noise_inputs)
        for item in noise_rounds:
            tagged = dict(item)
            tagged["series"] = "aa"
            rounds.append(tagged)
    comparison = analyze_rounds(rounds)
    if args.out:
        write_json(args.out, comparison)
    print(json.dumps(comparison, ensure_ascii=False, indent=2))
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Root-free short power benchmark for Android proxy comparison (bench/power)"
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_build = sub.add_parser("build-dex", help="compile PowerDownloadClient.java to dex")
    p_build.add_argument("--out", required=True, help="output .dex path")
    p_build.add_argument("--android-jar", default=None)
    p_build.add_argument("--d8", default=None)
    p_build.add_argument("--javac", default=None)
    p_build.set_defaults(func=cmd_build_dex)

    p_single = sub.add_parser("single", help="run one fixed-length measurement round")
    _common_round_args(p_single, include_condition=True)
    p_single.add_argument("--out", help="write round JSON to this path")
    p_single.set_defaults(func=cmd_single)

    p_suite = sub.add_parser(
        "suite",
        help="run interactive AA/ABBA/ABBA+AA sequence (user switches VPN manually)",
    )
    _common_round_args(p_suite, include_condition=False)
    p_suite.add_argument("--plan", choices=sorted(PLANS), required=True)
    p_suite.add_argument("--out-dir", required=True)
    p_suite.set_defaults(func=cmd_suite)

    p_analyze = sub.add_parser("analyze", help="analyze saved round JSON files")
    p_analyze.add_argument("--inputs", nargs="+", required=True, help="round JSON files or dirs")
    p_analyze.add_argument(
        "--noise-inputs",
        nargs="+",
        default=None,
        help="optional extra round JSON files treated as AA noise",
    )
    p_analyze.add_argument("--out", help="write comparison JSON")
    p_analyze.set_defaults(func=cmd_analyze)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return int(args.func(args))
    except BenchError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        print("interrupted", file=sys.stderr)
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
