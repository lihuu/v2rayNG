#!/usr/bin/env python3
"""A short-lived LAN TCP+UDP challenge fixture. Explicit IP and expected peer only."""
import argparse
import ipaddress
import secrets
import socket
import time
from concurrent.futures import ThreadPoolExecutor

p = argparse.ArgumentParser()
p.add_argument("--bind", required=True, help="Mac private LAN IP")
p.add_argument("--peer", required=True, help="phone private LAN IP; expected source")
p.add_argument("--timeout", type=int, default=60)
a = p.parse_args()
bind, peer = ipaddress.ip_address(a.bind), ipaddress.ip_address(a.peer)
assert bind.version == peer.version and bind.is_private and peer.is_private
assert 5 <= a.timeout <= 180
family = socket.AF_INET if bind.version == 4 else socket.AF_INET6
nonce = secrets.token_hex(16).encode("ascii")
with socket.socket(family, socket.SOCK_STREAM) as tcp, socket.socket(family, socket.SOCK_DGRAM) as udp:
    tcp.bind((str(bind), 0))
    port = tcp.getsockname()[1]
    udp.bind((str(bind), port))
    tcp.listen(4)
    deadline = time.monotonic() + a.timeout

    def same_peer(addr):
        return ipaddress.ip_address(addr[0]) == peer

    def tcp_check():
        while time.monotonic() < deadline:
            tcp.settimeout(max(.01, deadline - time.monotonic()))
            try:
                c, addr = tcp.accept()
            except TimeoutError:
                return False
            with c:
                c.settimeout(2)
                if not same_peer(addr):
                    continue
                with c.makefile("rb") as source:
                    try:
                        if source.read(len(nonce)) == nonce:
                            c.sendall(nonce)
                            return True
                    except OSError:
                        pass
        return False

    def udp_check():
        while time.monotonic() < deadline:
            udp.settimeout(max(.01, deadline - time.monotonic()))
            try:
                data, addr = udp.recvfrom(256)
            except TimeoutError:
                return False
            if same_peer(addr) and data == nonce:
                udp.sendto(nonce, addr)
                return True
        return False

    print("Run on authorized device with desired VPN state:", flush=True)
    print(f"adb shell am start -n com.v2ray.ang.directprobe/.ProbeActivity --es host {bind} --ei port {port} --es nonce {nonce.decode()}", flush=True)
    with ThreadPoolExecutor(max_workers=2) as pool:
        t, u = pool.submit(tcp_check), pool.submit(udp_check)
        tc, ud = t.result(), u.result()
    print(f"LAN fixture: TCP={'PASS' if tc else 'FAIL'} UDP={'PASS' if ud else 'FAIL'}; expected peer verified")
    print("Also verify probe app's nonce-matched TCP/UDP PASS; server receipt alone is insufficient.")
    raise SystemExit(0 if tc and ud else 1)
