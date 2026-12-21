#!/usr/bin/env python3
"""Real-device FakeIP regression. Explicit USB device and consent only.
Requires the independent test VPN already running, FakeIP enabled, Wi-Fi on.
Does not change VPN rules or system DNS; restores original Wi-Fi in finally.
"""
import argparse
import ipaddress
import secrets
import struct
import subprocess
import time

p = argparse.ArgumentParser()
p.add_argument("--adb", required=True)
p.add_argument("--port", type=int, required=True)
p.add_argument("--serial", required=True)
p.add_argument("--allow-wifi-switch", action="store_true", required=True)
a = p.parse_args()
base = [a.adb, "-P", str(a.port), "-s", a.serial]
host = "www.google.com"
def adb(*args, raw=None, timeout=20):
    return subprocess.run(base + list(args), input=raw, capture_output=True, timeout=timeout)
def shell(command, timeout=20):
    r = adb("shell", command, timeout=timeout)
    return r.returncode, r.stdout.decode(errors="replace").strip()
def verify_vpn():
    _, s = shell("dumpsys connectivity")
    assert "ni{VPN CONNECTED extra: VPN:com.v2ray.ang.directtest}" in s, "independent test VPN is not active"
def query():
    ident = secrets.randbelow(65536)
    q = struct.pack("!HHHHHH", ident, 0x100, 1, 0, 0, 0)
    q += b"".join(bytes([len(label)]) + label.encode() for label in host.split(".")) + b"\0"
    q += struct.pack("!HH", 1, 1)
    r = adb("shell", "-T", "toybox nc -u -w 2 -q 2 10.10.14.2 53", raw=q, timeout=6)
    if len(r.stdout) != len(q) + 16:
        raise AssertionError("unexpected DNS response length")
    msgid, flags, qd, an, _, _ = struct.unpack("!HHHHHH", r.stdout[:12])
    assert msgid == ident and flags & 0x8000 and flags & 15 == 0 and qd == 1 and an == 1
    _, typ, cls, ttl, size = struct.unpack("!HHHIH", r.stdout[-16:-4])
    assert typ == 1 and cls == 1 and size == 4 and ttl > 0
    ip = ipaddress.ip_address(r.stdout[-4:])
    assert ip in ipaddress.ip_network("198.18.0.0/15"), "FakeIP not returned"
    return str(ip)
def http(ip=None):
    opt = f"--resolve {host}:443:{ip}" if ip else ""
    code, result = shell(f"curl -4 -sS -I --connect-timeout 4 --max-time 7 {opt} -o /dev/null -w '%{{http_code}}' https://{host}/", timeout=10)
    return code == 0 and result == "200"
def switch(on):
    code, _ = shell("svc wifi " + ("enable" if on else "disable"))
    assert code == 0
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        _, cfg = shell("settings get global wifi_on")
        _, link = shell("ip -4 addr show wlan0")
        if cfg == ("1" if on else "0") and (("inet " in link) == on):
            time.sleep(3) # network monitor debounces actual handover
            verify_vpn()
            return
        time.sleep(.5)
    raise AssertionError("Wi-Fi switch not confirmed")

devices = subprocess.run(base[:3] + ["devices", "-l"], capture_output=True, text=True, check=True).stdout
assert any(l.startswith(a.serial + " ") and "usb:" in l for l in devices.splitlines()), "USB device required"
assert shell("settings get global wifi_on")[1] == "1", "start with Wi-Fi on"
verify_vpn()
old = query()
assert http(old), "baseline HTTPS failed before switching"
print("BASELINE PASS", flush=True)
try:
    switch(False)
    cached = http(old)
    system = http()
    fresh = query()
    fresh_ok = http(fresh)
    print(f"WIFI→CELLULAR cached={'PASS' if cached else 'FAIL'} normal={'PASS' if system else 'FAIL'} fresh={'PASS' if fresh_ok else 'FAIL'} mapping_stable={old == fresh}", flush=True)
    switch(True)
    restored = http(fresh)
    fresh2 = query()
    restored_fresh = http(fresh2)
    print(f"CELLULAR→WIFI cached={'PASS' if restored else 'FAIL'} fresh={'PASS' if restored_fresh else 'FAIL'} mapping_stable={fresh == fresh2}", flush=True)
    assert cached and system and fresh_ok and restored and restored_fresh and old == fresh == fresh2, "handover regression"
finally:
    if shell("settings get global wifi_on")[1] != "1":
        shell("svc wifi enable")
