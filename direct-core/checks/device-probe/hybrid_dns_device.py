#!/usr/bin/env python3
"""Check the existing directtest VPN DNS data path (no rules or settings changes)."""
import argparse
import ipaddress
import secrets
import struct
import subprocess

p = argparse.ArgumentParser()
p.add_argument("--adb", required=True)
p.add_argument("--port", type=int, required=True)
p.add_argument("--serial", required=True)
p.add_argument("--direct-domain", action="append", required=True)
p.add_argument("--proxy-domain", action="append", required=True)
a = p.parse_args()
base = [a.adb, "-P", str(a.port), "-s", a.serial]
fake4 = ipaddress.ip_network("198.18.0.0/15")
fake6 = ipaddress.ip_network("fd00:198:18::/96")
def run(args, **kwargs):
    return subprocess.run(base + args, capture_output=True, timeout=12, **kwargs)
def skip_name(data, off):
    while off < len(data):
        n = data[off]; off += 1
        if n == 0: return off
        if n & 0xc0 == 0xc0: return off + 1
        if n & 0xc0 or off+n > len(data): raise AssertionError("invalid name")
        off += n
    raise AssertionError("truncated name")
def query(host, typ):
    ident = secrets.randbelow(65536)
    q = struct.pack("!HHHHHH", ident, 0x100, 1, 0, 0, 0)
    q += b"".join(bytes([len(label)]) + label.encode("ascii") for label in host.split(".")) + b"\0"
    q += struct.pack("!HH", typ, 1)
    r = run(["shell", "-T", "toybox nc -u -w 2 -q 2 10.10.14.2 53"], input=q)
    d = r.stdout
    if len(d)<12: raise AssertionError("no response")
    msgid, flags, qd, an, _, _ = struct.unpack("!HHHHHH",d[:12])
    assert msgid == ident and flags & 0x8000 and qd == 1
    if flags & 15: raise AssertionError(f"DNS RCODE {flags & 15}")
    off=skip_name(d,12)+4
    addresses=[]
    for _ in range(an):
        off=skip_name(d,off)
        t,c,ttl,n=struct.unpack("!HHIH",d[off:off+10]); off+=10
        value=d[off:off+n]; off+=n
        if t==typ and c==1 and n==(4 if typ==1 else 16):
            addresses.append(ipaddress.ip_address(value))
    return addresses

c=run(["shell","dumpsys connectivity"])
assert b"ni{VPN CONNECTED extra: VPN:com.v2ray.ang.directtest}" in c.stdout, "test VPN not active"
for host in a.direct_domain + a.proxy_domain:
    expected_fake=host in a.proxy_domain
    ipv4=None
    for typ in (1,28):
        addresses=query(host,typ)
        if not addresses and typ==28 and not expected_fake:
            print(f"{host} AAAA NODATA (not a synthetic answer)",flush=True); continue
        assert addresses, f"{host} empty DNS reply"
        for ip in addresses:
            assert (ip in fake4 or ip in fake6)==expected_fake, f"{host}: wrong DNS address type"
        if typ==1: ipv4=str(addresses[0])
        print(f"{host} {'A' if typ==1 else 'AAAA'} {'FAKE' if expected_fake else 'REAL'} PASS ({len(addresses)} records)",flush=True)
    if ipv4 is not None:
        r=run(["shell",f"curl -4 -sS -I --connect-timeout 5 --max-time 8 --resolve {host}:443:{ipv4} -o /dev/null -w '%{{http_code}}' https://{host}/"])
        code=r.stdout.decode().strip()
        assert r.returncode==0 and code.isdigit() and code!="000", f"{host} HTTPS failed: {r.stderr.decode(errors='replace')}"
        print(f"{host} HTTPS HTTP {code} PASS",flush=True)
