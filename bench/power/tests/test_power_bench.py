#!/usr/bin/env python3
"""Offline unit tests for bench/power. Never invokes adb or touches a device."""

from __future__ import annotations

import json
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

sys.dont_write_bytecode = True

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

import power_bench as pb  # noqa: E402
from traffic_gen import TrafficServer  # noqa: E402

MIB = 1024 * 1024
BYTES_45M = 45 * MIB

BATTERY_FIXTURE = """Current Battery Service state:
  AC powered: false
  USB powered: false
  Wireless powered: false
  Max charging current: 0
  Max charging voltage: 0
  Charge counter: 3000000
  status: 3
  health: 2
  present: true
  level: 50
  scale: 100
  voltage: 4000
  temperature: 250
  technology: Li-ion
"""

ROUTE_TUN = "192.168.1.10 dev tun0 table 1021 src 10.10.10.1 uid 2000\n    cache\n"
ROUTE_WLAN = "192.168.1.10 dev wlan0 src 192.168.1.5 uid 2000\n    cache\n"

TOP_FIXTURE = """Tasks: 1 total,   1 running,   0 sleeping,   0 stopped,   0 zombie
  PID USER         PR  NI VIRT  RES  SHR S[%CPU] %MEM     TIME+ ARGS
12345 u0_a123      20   0 1.1G 120M  80M S  1.5  2.4   0:01.23 com.v2ray.ang
"""

TOP_TWO_PROCESSES = """Tasks: 2 total,   2 running,   0 sleeping,   0 stopped,   0 zombie
  PID USER         PR  NI VIRT  RES  SHR S[%CPU] %MEM     TIME+ ARGS
  100 u0_a123      20   0 1.1G 120M  80M S  1.5  2.4   0:01.23 com.v2ray.ang.fdroid
  101 u0_a123      20   0 1.1G 120M  80M S  2.5  2.4   0:01.23 com.v2ray.ang.fdroid:vpn
"""

PS_WITH_COLON = """  PID NAME
  100 com.v2ray.ang.fdroid
  101 com.v2ray.ang.fdroid:vpn
  200 com.other.package
"""

PS_WITHOUT_COLON = """  PID NAME
  100 com.v2ray.ang.fdroid
  200 com.other.package
"""

COMMON_SERIAL = "SERIAL-LOCAL-1"
COMMON_ENV = {
    "device_model": "Pixel-Test",
    "android_release": "15",
    "sdk": "35",
}


def battery_sample(
    phase: str,
    counter: int | None,
    temp_c: float = 25.0,
    charging: bool = False,
) -> dict:
    return {
        "phase": phase,
        "command_ok": True,
        "charging": charging,
        "gauge_present": counter is not None and counter > 0,
        "charge_counter_uah": counter,
        "temperature_c": temp_c,
    }


def make_round(
    condition: str,
    series: str,
    mah: float,
    valid: bool = True,
    flags: list[str] | None = None,
    label: str | None = None,
    *,
    serial: str = COMMON_SERIAL,
    env: dict | None = None,
    host: str = "192.168.1.20",
    duration_s: float = 45.0,
    rate_mib: float = 1.0,
    expected_bytes: int | None = None,
    temp_c: float = 25.0,
    route_ok: bool = True,
    route_classification: str | None = None,
    direct_verified: bool = False,
    created_at: str | None = None,
    round_id: str | None = None,
) -> dict:
    rate_bytes = int(round(rate_mib * MIB))
    if expected_bytes is None:
        expected_bytes = int(round(duration_s * rate_bytes))
    mah_per_gib = mah / (expected_bytes / float(1024**3))
    if label is None:
        label = "A" if condition == "vpn_off" else "B"
    if route_classification is None:
        route_classification = "non-tun" if condition == "vpn_off" else "tun"
    payload = {
        "schema": pb.SCHEMA,
        "kind": "round",
        "series": series,
        "label": label,
        "condition": condition,
        "serial": serial,
        "env": dict(COMMON_ENV if env is None else env),
        "target": {
            "host": host,
            "port": 12345,
            "duration_s": duration_s,
            "rate_mib": rate_mib,
            "rate_bytes_per_s": rate_bytes,
            "expected_bytes": expected_bytes,
        },
        "transfer": {"rate_bytes_per_s": rate_bytes},
        "route": {
            "ok": route_ok,
            "classification": route_classification,
            "dev": "tun0" if route_classification == "tun" else "wlan0",
            "uid_specific": True,
        },
        "direct_vs_remote_verified": direct_verified if condition == "vpn_direct" else None,
        "flags": flags if flags is not None else ([] if valid else ["charging_seen"]),
        "valid_for_energy": valid,
        "battery": {
            "mAh": mah,
            "mAh_per_GiB": mah_per_gib,
            "delta_uah": mah * 1000.0,
            "temperature_drift_c": 0.2,
            "temperature_mean_c": temp_c,
            "temperature_min_c": temp_c - 0.1,
            "temperature_max_c": temp_c + 0.1,
            "max_temp_drift_c": 2.0,
        },
    }
    if created_at is not None:
        payload["created_at"] = created_at
    if round_id is not None:
        payload["round_id"] = round_id
    return payload


def valid_six_rounds() -> list[dict]:
    return [
        make_round("vpn_off", "abba", 12.0, label="A"),
        make_round("vpn_direct", "abba", 10.0, label="B"),
        make_round("vpn_direct", "abba", 10.1, label="B"),
        make_round("vpn_off", "abba", 12.1, label="A"),
        make_round("vpn_off", "aa", 12.0, label="A"),
        make_round("vpn_off", "aa", 12.04, label="A"),
    ]


class ParserTests(unittest.TestCase):
    def test_parse_battery_dump(self) -> None:
        parsed = pb.parse_battery_dump(BATTERY_FIXTURE)
        self.assertEqual(parsed["charge_counter_uah"], 3_000_000)
        self.assertTrue(parsed["gauge_present"])
        self.assertEqual(parsed["temperature_c"], 25.0)
        self.assertEqual(parsed["status"], 3)
        self.assertFalse(parsed["charging"])
        self.assertFalse(parsed["powered_any"])

    def test_parse_battery_charging_states(self) -> None:
        usb = BATTERY_FIXTURE.replace("USB powered: false", "USB powered: true")
        self.assertTrue(pb.parse_battery_dump(usb)["charging"])
        charging_status = BATTERY_FIXTURE.replace("status: 3", "status: 2")
        self.assertTrue(pb.parse_battery_dump(charging_status)["charging"])

    def test_parse_battery_missing_gauge(self) -> None:
        missing = BATTERY_FIXTURE.replace("Charge counter: 3000000", "Charge counter: 0")
        parsed = pb.parse_battery_dump(missing)
        self.assertFalse(parsed["gauge_present"])
        self.assertEqual(parsed["charge_counter_uah"], 0)

    def test_parse_route_tun_and_non_tun(self) -> None:
        self.assertEqual(pb.parse_route_output(ROUTE_TUN)["classification"], "tun")
        self.assertEqual(pb.parse_route_output(ROUTE_TUN)["dev"], "tun0")
        self.assertEqual(pb.parse_route_output(ROUTE_WLAN)["classification"], "non-tun")
        self.assertEqual(pb.parse_route_output(ROUTE_WLAN)["dev"], "wlan0")
        self.assertEqual(pb.parse_route_output("Error: no route")["classification"], "unknown")

    def test_evaluate_route(self) -> None:
        make = lambda raw, uid=True: {
            "target": "192.168.1.10",
            "uid_specific": uid,
            "ok": "dev " in raw,
            "classification": pb.parse_route_output(raw)["classification"],
            "dev": pb.parse_route_output(raw)["dev"],
        }
        summary, flags = pb.evaluate_route(
            make(ROUTE_TUN), make(ROUTE_TUN), "tun"
        )
        self.assertTrue(summary["ok"])
        self.assertEqual(flags, [])

        summary, flags = pb.evaluate_route(
            make(ROUTE_WLAN), make(ROUTE_WLAN), "tun"
        )
        self.assertIn("route_mismatch", flags)
        self.assertFalse(summary["ok"])

        summary, flags = pb.evaluate_route(
            make(ROUTE_TUN, uid=False), make(ROUTE_TUN, uid=False), "tun"
        )
        self.assertIn("route_uid_unverified", flags)
        self.assertFalse(summary["ok"])

        summary, flags = pb.evaluate_route(
            make(ROUTE_TUN), make(ROUTE_WLAN), "tun"
        )
        self.assertIn("route_mismatch", flags)

    def test_parse_proxy_cpu_output(self) -> None:
        parsed = pb.parse_proxy_cpu_output(TOP_FIXTURE, 12345, "com.v2ray.ang")
        self.assertTrue(parsed["header_found"])
        self.assertEqual(parsed["percent_cpu"], 1.5)
        self.assertIn("com.v2ray.ang", parsed["matched_line"])

        unknown = pb.parse_proxy_cpu_output("garbage output", 12345, "com.v2ray.ang")
        self.assertIsNone(unknown["percent_cpu"])

    def test_parse_client_result(self) -> None:
        out = (
            "WARNING: linker noise\n"
            'POWER_BENCH_RESULT {"ok":true,"expected_bytes":10,'
            '"received_bytes":10,"elapsed_s":1.0,"error":null}\n'
        )
        parsed = pb.parse_client_result(out)
        self.assertTrue(parsed["ok"])
        self.assertEqual(parsed["received_bytes"], 10)
        self.assertIsNone(pb.parse_client_result("nothing here"))

    def test_parse_process_list_requires_same_package_colon_process(self) -> None:
        with_colon = pb.parse_process_list(PS_WITH_COLON, "com.v2ray.ang.fdroid")
        self.assertEqual(with_colon["pids"], [100, 101])
        self.assertEqual(with_colon["colon_pids"], [101])
        self.assertTrue(with_colon["includes_colon_process"])

        without_colon = pb.parse_process_list(PS_WITHOUT_COLON, "com.v2ray.ang.fdroid")
        self.assertEqual(without_colon["pids"], [100])
        self.assertEqual(without_colon["colon_pids"], [])
        self.assertFalse(without_colon["includes_colon_process"])

    def test_parse_proxy_cpu_sums_same_package_processes(self) -> None:
        parsed = pb.parse_proxy_cpu_output(
            TOP_TWO_PROCESSES,
            None,
            "com.v2ray.ang.fdroid",
            pids=[100, 101],
        )
        self.assertEqual(parsed["matched_pids"], [100, 101])
        self.assertEqual(parsed["missing_pids"], [])
        self.assertAlmostEqual(parsed["percent_cpu"], 4.0)

    def test_capture_proxy_cpu_marks_non_vpn_process(self) -> None:
        class FakeAdb:
            def __init__(self, ps_output: str) -> None:
                self.ps_output = ps_output
                self.commands: list[str] = []

            def shell(self, command: str, timeout: float = 15.0):
                self.commands.append(command)
                stdout = self.ps_output if command.startswith("ps ") else TOP_TWO_PROCESSES
                return subprocess.CompletedProcess(["adb"], 0, stdout, "")

        ps_output = PS_WITH_COLON
        adb_with = FakeAdb(ps_output)
        result = pb.capture_proxy_cpu(adb_with, "com.v2ray.ang.fdroid")
        self.assertTrue(result["available"])
        self.assertTrue(result["represents_vpn"])
        self.assertEqual(result["colon_pids"], [101])
        self.assertIn("top -b -n 1 -p 100", adb_with.commands)
        self.assertIn("top -b -n 1 -p 101", adb_with.commands)

        adb_without = FakeAdb(PS_WITHOUT_COLON)
        result_without = pb.capture_proxy_cpu(adb_without, "com.v2ray.ang.fdroid")
        self.assertFalse(result_without["represents_vpn"])
        self.assertEqual(result_without["reason"], "colon_vpn_process_missing")

    def test_proxy_package_validation_and_fdroid_default(self) -> None:
        self.assertEqual(pb.DEFAULT_PROXY_PACKAGE, "com.v2ray.ang.fdroid")
        self.assertEqual(
            pb.validate_package_name("com.v2ray.ang.fdroid"),
            "com.v2ray.ang.fdroid",
        )
        for bad in (
            "com.v2ray.ang.fdroid; rm -rf /",
            "com.v2ray.ang.fdroid$(id)",
            "com.v2ray.ang.fdroid:vpn",
            "com.v2ray ang.fdroid",
            "-a",
        ):
            with self.assertRaises(pb.BenchError):
                pb.validate_package_name(bad)
        args = pb.build_parser().parse_args(
            ["single", "--serial", "S", "--host", "192.168.1.20", "--condition", "vpn_off"]
        )
        self.assertEqual(args.proxy_package, "com.v2ray.ang.fdroid")

    def test_prepare_remote_dex_pushes_then_chmod_444(self) -> None:
        calls: list[list[str]] = []

        class RecordingAdb(pb.Adb):
            def __init__(self) -> None:
                super().__init__("adb", "SERIAL")

            def run(self, args: list[str], timeout: float = 15.0):
                calls.append(list(args))
                return subprocess.CompletedProcess(["adb", "-s", self.serial, *args], 0, "", "")

        remote = "/data/local/tmp/v2rayng_power_bench_0123456789ab.dex"
        adb = RecordingAdb()
        pb.prepare_remote_dex(adb, Path("/tmp/local.dex"), remote)
        self.assertEqual(calls[0][0], "push")
        self.assertEqual(calls[0][2], remote)
        self.assertEqual(calls[1], ["shell", f"chmod 444 -- {remote}"])


class MetricsAndFlagsTests(unittest.TestCase):
    def test_battery_metrics_and_normalization(self) -> None:
        samples = [
            battery_sample("pre", 3_001_000, 25.0),
            battery_sample("pre", 3_000_000, 25.0),
            battery_sample("during", 2_995_000, 25.1),
            battery_sample("during", 2_990_000, 25.1),
            battery_sample("post", 2_988_000, 25.2),
            battery_sample("post", 2_987_800, 25.2),
        ]
        metrics, flags = pb.compute_battery_metrics(samples, BYTES_45M, 2.0)
        self.assertEqual(flags, [])
        self.assertEqual(metrics["delta_uah"], 12_000)
        self.assertAlmostEqual(metrics["mAh"], 12.0)
        expected_mah_per_gib = 12.0 / (BYTES_45M / float(1024**3))
        self.assertAlmostEqual(metrics["mAh_per_GiB"], expected_mah_per_gib)
        self.assertAlmostEqual(metrics["temperature_drift_c"], 0.2)

    def test_invalid_flags(self) -> None:
        charging = [
            battery_sample("pre", 3_000_000),
            battery_sample("post", 2_988_000, charging=True),
        ]
        _, flags = pb.compute_battery_metrics(charging, BYTES_45M, 2.0)
        self.assertIn("charging_seen", flags)

        temp = [
            battery_sample("pre", 3_000_000, 24.0),
            battery_sample("post", 2_988_000, 27.0),
        ]
        _, flags = pb.compute_battery_metrics(temp, BYTES_45M, 2.0)
        self.assertIn("temperature_drift", flags)

        no_gauge = [
            battery_sample("pre", None),
            battery_sample("post", None),
        ]
        _, flags = pb.compute_battery_metrics(no_gauge, BYTES_45M, 2.0)
        self.assertIn("battery_gauge_missing", flags)
        self.assertIn("battery_delta_invalid", flags)

        negative_delta = [
            battery_sample("pre", 3_000_000),
            battery_sample("post", 3_001_000),
        ]
        metrics, flags = pb.compute_battery_metrics(negative_delta, BYTES_45M, 2.0)
        self.assertIn("battery_delta_invalid", flags)
        self.assertIsNone(metrics["mAh"])

    def test_transfer_good(self) -> None:
        server = {
            "ok": True,
            "sent_bytes": BYTES_45M,
            "elapsed_s": 45.1,
            "error": None,
        }
        client = {
            "ok": True,
            "expected_bytes": BYTES_45M,
            "received_bytes": BYTES_45M,
            "elapsed_s": 45.0,
            "error": None,
        }
        summary, flags = pb.evaluate_transfer(
            BYTES_45M, 45.0, 0, client, "POWER_BENCH_RESULT {...}", server
        )
        self.assertEqual(flags, [])
        self.assertEqual(summary["bytes_used_for_normalization"], BYTES_45M)

    def test_transfer_errors(self) -> None:
        server = {
            "ok": True,
            "sent_bytes": BYTES_45M - 1,
            "elapsed_s": 45.0,
            "error": None,
        }
        client = {
            "ok": True,
            "expected_bytes": BYTES_45M,
            "received_bytes": BYTES_45M - 1,
            "elapsed_s": 45.0,
            "error": None,
        }
        _, flags = pb.evaluate_transfer(
            BYTES_45M, 45.0, 0, client, "", server
        )
        self.assertIn("transfer_bytes_mismatch", flags)

        _, flags = pb.evaluate_transfer(BYTES_45M, 45.0, 2, None, "crash", server)
        self.assertIn("transfer_error", flags)

        slow_server = {
            "ok": True,
            "sent_bytes": BYTES_45M,
            "elapsed_s": 70.0,
            "error": None,
        }
        good_client = {
            "ok": True,
            "expected_bytes": BYTES_45M,
            "received_bytes": BYTES_45M,
            "elapsed_s": 70.0,
            "error": None,
        }
        _, flags = pb.evaluate_transfer(
            BYTES_45M, 45.0, 0, good_client, "", slow_server
        )
        self.assertIn("duration_mismatch", flags)

    def test_validate_target_and_limits(self) -> None:
        pb.validate_target("192.168.1.20", 45.0, 1.0)
        with self.assertRaises(pb.BenchError):
            pb.validate_target("127.0.0.1", 45.0, 1.0)
        with self.assertRaises(pb.BenchError):
            pb.validate_target("8.8.8.8", 45.0, 1.0)
        with self.assertRaises(pb.BenchError):
            pb.validate_target("192.168.1.20", 0.5, 1.0)
        with self.assertRaises(pb.BenchError):
            pb.validate_target("192.168.1.20", 45.0, 100.0)

    def test_plan_sequences(self) -> None:
        self.assertEqual(
            [(label, cond) for label, cond, _ in pb.PLANS["ABBA"]],
            [
                ("A", "vpn_off"),
                ("B", "vpn_direct"),
                ("B", "vpn_direct"),
                ("A", "vpn_off"),
            ],
        )
        self.assertEqual(len(pb.PLANS["AA"]), 2)
        aa_series = [s for _, _, s in pb.PLANS["ABBA+AA"]]
        self.assertEqual(aa_series.count("aa"), 2)


class AnalysisTests(unittest.TestCase):
    def test_single_round_or_no_aa_cannot_infer(self) -> None:
        rounds = [
            make_round("vpn_off", "single", 12.0, label="A"),
            make_round("vpn_direct", "single", 10.0, label="B"),
        ]
        result = pb.analyze_rounds(rounds)
        self.assertFalse(result["ab"]["can_infer_saving"])
        self.assertFalse(result["ab"]["can_infer_difference"])
        self.assertFalse(result["noise_aa"]["valid"])
        self.assertIn("mixed_unsupported_series", result["analysis_flags"])

    def test_strict_abba_with_aa_reports_condition_difference_only(self) -> None:
        result = pb.analyze_rounds(valid_six_rounds())
        self.assertTrue(result["noise_aa"]["valid"])
        self.assertTrue(result["ab"]["can_infer_difference"])
        self.assertTrue(result["ab"]["can_report_condition_difference"])
        self.assertFalse(result["direct_vs_remote_verified"])
        self.assertFalse(result["ab"]["can_infer_saving"])
        self.assertEqual(result["ab"]["condition_lower_energy"], "vpn_direct")
        self.assertTrue(result["ab"]["all_B_below_all_A"])
        self.assertIn("整机耗电差异", result["ab"]["reason"])
        self.assertIn("不能断言", result["ab"]["reason"])

    def test_mixing_single_with_incomplete_abba_rejected(self) -> None:
        rounds = [
            make_round("vpn_off", "single", 12.0, label="A"),
            make_round("vpn_direct", "abba", 10.0, label="B"),
            make_round("vpn_direct", "abba", 10.1, label="B"),
            make_round("vpn_off", "abba", 12.1, label="A"),
            make_round("vpn_off", "aa", 12.0, label="A"),
            make_round("vpn_off", "aa", 12.02, label="A"),
        ]
        result = pb.analyze_rounds(rounds)
        self.assertFalse(result["ab"]["can_infer_difference"])
        self.assertFalse(result["ab"]["can_infer_saving"])
        self.assertFalse(result["ab"]["criteria"]["no_mixed_series"])
        self.assertFalse(result["ab"]["criteria"]["strict_abba_sequence"])

    def test_duplicate_round_input_rejected(self) -> None:
        rounds = valid_six_rounds()
        rounds.append(rounds[0])
        result = pb.analyze_rounds(rounds)
        self.assertFalse(result["ab"]["can_infer_difference"])
        self.assertIn("duplicate_round_input", result["analysis_flags"])

        with tempfile.TemporaryDirectory() as temp_dir:
            directory = Path(temp_dir)
            for index, item in enumerate(valid_six_rounds()):
                pb.write_json(directory / f"round_{index:02d}.json", item)
            loaded = pb.load_rounds([str(directory), str(directory)])
            result = pb.analyze_rounds(loaded)
            self.assertFalse(result["ab"]["can_infer_difference"])
            self.assertIn("duplicate_round_input", result["analysis_flags"])

    def test_different_device_rejected(self) -> None:
        rounds = valid_six_rounds()
        rounds[4]["serial"] = "OTHER-DEVICE"
        result = pb.analyze_rounds(rounds)
        self.assertFalse(result["ab"]["can_infer_difference"])
        self.assertFalse(result["ab"]["criteria"]["same_device"])
        self.assertIn("device_mismatch_or_missing", result["analysis_flags"])

    def test_different_workload_rejected(self) -> None:
        cases = [
            {"host": "192.168.1.99"},
            {"rate_mib": 2.0},
            {"duration_s": 30.0},
        ]
        for kwargs in cases:
            with self.subTest(kwargs=kwargs):
                rounds = valid_six_rounds()
                rounds[3] = make_round("vpn_off", "abba", 12.1, label="A", **kwargs)
                result = pb.analyze_rounds(rounds)
                self.assertFalse(result["ab"]["can_infer_difference"])
                self.assertFalse(result["ab"]["criteria"]["same_workload"])
                self.assertIn("workload_mismatch_or_missing", result["analysis_flags"])

    def test_wrong_order_and_incomplete_abba_rejected(self) -> None:
        wrong_order = [
            make_round("vpn_off", "abba", 12.0, label="A"),
            make_round("vpn_direct", "abba", 10.0, label="B"),
            make_round("vpn_off", "abba", 12.1, label="A"),
            make_round("vpn_direct", "abba", 10.1, label="B"),
            make_round("vpn_off", "aa", 12.0, label="A"),
            make_round("vpn_off", "aa", 12.02, label="A"),
        ]
        result = pb.analyze_rounds(wrong_order)
        self.assertFalse(result["ab"]["criteria"]["strict_abba_sequence"])
        self.assertFalse(result["ab"]["can_infer_difference"])

        incomplete = valid_six_rounds()[:3] + valid_six_rounds()[4:]
        result = pb.analyze_rounds(incomplete)
        self.assertFalse(result["ab"]["criteria"]["strict_abba_sequence"])
        self.assertFalse(result["ab"]["can_infer_difference"])

        aa_first = valid_six_rounds()[4:] + valid_six_rounds()[:4]
        result = pb.analyze_rounds(aa_first)
        self.assertFalse(result["ab"]["criteria"]["sequence_order"])
        self.assertFalse(result["ab"]["can_infer_difference"])

    def test_wrong_aa_condition_rejected(self) -> None:
        rounds = valid_six_rounds()
        rounds[5] = make_round("vpn_direct", "aa", 10.0, label="B")
        result = pb.analyze_rounds(rounds)
        self.assertFalse(result["ab"]["criteria"]["strict_aa_sequence"])
        self.assertFalse(result["ab"]["can_infer_difference"])

    def test_route_mismatch_or_failed_route_rejected(self) -> None:
        mismatch = valid_six_rounds()
        mismatch[1] = make_round(
            "vpn_direct",
            "abba",
            10.0,
            label="B",
            route_classification="non-tun",
        )
        result = pb.analyze_rounds(mismatch)
        self.assertFalse(result["ab"]["criteria"]["route_consistent"])
        self.assertFalse(result["ab"]["can_infer_difference"])

        failed = valid_six_rounds()
        failed[0] = make_round("vpn_off", "abba", 12.0, label="A", route_ok=False)
        result = pb.analyze_rounds(failed)
        self.assertFalse(result["ab"]["criteria"]["route_consistent"])
        self.assertFalse(result["ab"]["can_infer_difference"])

    def test_cross_round_temperature_drift_invalidates(self) -> None:
        rounds = valid_six_rounds()
        rounds[5] = make_round("vpn_off", "aa", 12.04, label="A", temp_c=28.0)
        result = pb.analyze_rounds(rounds)
        self.assertFalse(result["cross_round_temperature"]["ok"])
        self.assertFalse(result["ab"]["criteria"]["cross_round_temperature_ok"])
        self.assertFalse(result["ab"]["can_infer_difference"])
        self.assertIn("cross_round_temperature_drift", result["analysis_flags"])

    def test_wide_aa_noise_blocks_inference(self) -> None:
        rounds = [
            make_round("vpn_off", "abba", 12.0),
            make_round("vpn_direct", "abba", 10.0),
            make_round("vpn_direct", "abba", 10.0),
            make_round("vpn_off", "abba", 12.0),
            make_round("vpn_off", "aa", 8.0),
            make_round("vpn_off", "aa", 16.0),
        ]
        result = pb.analyze_rounds(rounds)
        self.assertFalse(result["ab"]["exceeds_aa_noise"])
        self.assertFalse(result["ab"]["can_infer_difference"])
        self.assertFalse(result["ab"]["can_infer_saving"])

    def test_overlapping_or_invalid_round_blocks_inference(self) -> None:
        overlapping = [
            make_round("vpn_off", "abba", 12.0),
            make_round("vpn_direct", "abba", 12.5),
            make_round("vpn_direct", "abba", 9.0),
            make_round("vpn_off", "abba", 12.1),
            make_round("vpn_off", "aa", 12.0),
            make_round("vpn_off", "aa", 12.01),
        ]
        result = pb.analyze_rounds(overlapping)
        self.assertTrue(result["ab"]["exceeds_aa_noise"])
        self.assertFalse(result["ab"]["all_B_below_all_A"])
        self.assertFalse(result["ab"]["all_B_above_all_A"])
        self.assertFalse(result["ab"]["can_infer_difference"])
        self.assertFalse(result["ab"]["can_infer_saving"])

        invalid_rounds = [
            make_round("vpn_off", "abba", 12.0),
            make_round("vpn_direct", "abba", 10.0),
            make_round("vpn_direct", "abba", 10.0, valid=False),
            make_round("vpn_off", "abba", 12.1),
            make_round("vpn_off", "aa", 12.0),
            make_round("vpn_off", "aa", 12.01),
        ]
        result = pb.analyze_rounds(invalid_rounds)
        self.assertFalse(result["ab"]["can_infer_difference"])
        self.assertFalse(result["ab"]["can_infer_saving"])
        self.assertEqual(result["groups"]["B_vpn_direct"]["valid"], 1)
        self.assertEqual(result["groups"]["B_vpn_direct"]["invalid"], 1)

    def test_analyze_json_roundtrip(self) -> None:
        rounds = valid_six_rounds()
        with tempfile.TemporaryDirectory() as temp_dir:
            directory = Path(temp_dir)
            for index, item in enumerate(rounds):
                pb.write_json(directory / f"round_{index:02d}.json", item)
            loaded = pb.load_rounds([str(directory)])
            self.assertEqual(len(loaded), 6)
            result = pb.analyze_rounds(loaded)
            self.assertTrue(result["ab"]["can_infer_difference"])
            self.assertFalse(result["ab"]["can_infer_saving"])
            out = directory / "comparison.json"
            pb.write_json(out, result)
            reloaded = json.loads(out.read_text(encoding="utf-8"))
            self.assertEqual(reloaded["kind"], "comparison")


class LoopbackAndDexTests(unittest.TestCase):
    def _compile_client(self, work_dir: Path) -> Path:
        javac = pb.find_javac()
        classes = work_dir / "classes"
        classes.mkdir(parents=True, exist_ok=True)
        source = ROOT / "java" / "PowerDownloadClient.java"
        proc = subprocess.run(
            [str(javac), "-encoding", "UTF-8", "-d", str(classes), str(source)],
            capture_output=True,
            text=True,
        )
        if proc.returncode != 0:
            raise AssertionError(proc.stderr or proc.stdout)
        return classes

    def test_local_loopback_transfer_success(self) -> None:
        total = 65536
        rate = 131072.0  # 0.5 s
        server = TrafficServer("127.0.0.1", 0, total, rate, accept_timeout=10.0)
        port = server.start()
        try:
            with tempfile.TemporaryDirectory() as temp_dir:
                classes = self._compile_client(Path(temp_dir))
                proc = subprocess.run(
                    [
                        "java",
                        "-cp",
                        str(classes),
                        "PowerDownloadClient",
                        "127.0.0.1",
                        str(port),
                        str(total),
                        "5000",
                    ],
                    capture_output=True,
                    text=True,
                    timeout=15,
                )
                self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
                result = pb.parse_client_result(proc.stdout)
                self.assertIsNotNone(result)
                self.assertTrue(result["ok"])
                self.assertEqual(result["received_bytes"], total)
                self.assertLess(abs(result["elapsed_s"] - 0.5), 0.4)
            server_result = server.wait(timeout=5.0)
            self.assertTrue(server_result["ok"], server_result)
            self.assertEqual(server_result["sent_bytes"], total)
            self.assertLess(abs(server_result["elapsed_s"] - 0.5), 0.4)
        finally:
            server.stop()

    def test_local_loopback_detects_extra_bytes(self) -> None:
        total = 32768
        server = TrafficServer("127.0.0.1", 0, total, 1_000_000.0, accept_timeout=10.0)
        port = server.start()
        try:
            with tempfile.TemporaryDirectory() as temp_dir:
                classes = self._compile_client(Path(temp_dir))
                proc = subprocess.run(
                    [
                        "java",
                        "-cp",
                        str(classes),
                        "PowerDownloadClient",
                        "127.0.0.1",
                        str(port),
                        str(total // 2),
                        "5000",
                    ],
                    capture_output=True,
                    text=True,
                    timeout=15,
                )
                self.assertNotEqual(proc.returncode, 0)
                result = pb.parse_client_result(proc.stdout)
                self.assertIsNotNone(result)
                self.assertFalse(result["ok"])
                self.assertIn("extra", result["error"])
            server_result = server.wait(timeout=5.0)
            self.assertTrue(server_result["ok"])
        finally:
            server.stop()

    def test_build_dex_compiles_real_dex(self) -> None:
        try:
            android_jar = pb.find_android_jar()
            pb.find_d8()
            pb.find_javac()
        except pb.BenchError as exc:
            self.skipTest(str(exc))
        with tempfile.TemporaryDirectory() as temp_dir:
            work = Path(temp_dir) / "work"
            out = Path(temp_dir) / "PowerDownloadClient.dex"
            dex = pb.build_dex(out, work)
            data = dex.read_bytes()
            self.assertTrue(data.startswith(b"dex\n"), data[:8])
            self.assertGreater(len(data), 500)
            self.assertIsInstance(android_jar, Path)


if __name__ == "__main__":
    unittest.main()
