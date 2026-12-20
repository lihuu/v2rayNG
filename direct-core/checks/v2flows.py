"""Local datagram TUN -> HEV -> descriptor handoff -> DNS / VLESS peer."""
import json
import socket
import struct
import subprocess
import sys
import select
import ipaddress

from flows import Flow, udp


def query(host, kind):
    return (struct.pack("!6H", 77, 256, 1, 0, 0, 0)
            + b"".join(bytes([len(p)]) + p.encode() for p in host.split("."))
            + b"\0" + struct.pack("!HH", kind, 1))


def tcp_echo(flow, port, data):
    flow.send(port, b"", 10, 0, 2)
    syn = flow.reply(port)
    assert syn[13] & 18 == 18
    ack = (struct.unpack_from("!I", syn, 4)[0] + 1) & 0xffffffff
    flow.send(port, b"", 11, ack, 16)
    flow.send(port, data, 11, ack, 24)
    reply = b""
    for _ in range(10):
        segment = flow.reply(port)
        body = segment[(segment[12] >> 4) * 4:]
        reply += body
        if body:
            ack = (ack + len(body)) & 0xffffffff
            flow.send(port, b"", 11 + len(data), ack, 16)
        if len(reply) >= len(data):
            break
    flow.send(port, b"", 11 + len(data), ack, 20)
    return reply


def test_round(tun, blocked_port, blocked_socket):
    dns = Flow(tun, socket.AF_INET, 17)
    dns.port = 45101
    # A catch-all IP rule must not bypass DNS interception or FakeIP recovery.
    dns.send(53, query("denied.test", 1))
    rejected = dns.reply(53)[8:]
    assert rejected[3] & 15 and rejected[6:8] == b"\0\0"
    dns.send(53, query("named.test", 28))
    answer = dns.reply(53)[8:]
    ip6 = answer[-16:]
    assert ipaddress.ip_address(ip6) in ipaddress.ip_network("fd00:198:18::/96")
    stream = Flow(tun, socket.AF_INET, 6)
    stream.port = 45102
    request = query("fallback.test", 1)
    reply = tcp_echo(stream, 53, struct.pack("!H", len(request)) + request)
    assert struct.unpack("!H", reply[:2])[0] == len(reply) - 2
    ip4 = reply[-4:]
    assert ipaddress.ip_address(ip4) in ipaddress.ip_network("198.18.0.0/15")
    proxy = Flow(tun, socket.AF_INET, 6)
    proxy.port, proxy.dst = 45103, ip4
    assert tcp_echo(proxy, 8443, b"domain-through-vision") == b"domain-through-vision"
    # Vision explicitly refuses UDP/443. The flow must be dropped without a
    # reply and without reaching the proxy; TCP/443 must still work.
    quic = Flow(tun, socket.AF_INET, 17)
    quic.port, quic.dst = 45106, ip4
    for probe in (b"vision-udp443-probe", b"vision-udp443-probe-2"):
        quic.send(443, probe)
        try:
            quic.reply(443, timeout=0.35)
            raise AssertionError("Vision UDP/443 was forwarded or answered")
        except TimeoutError:
            pass
    fallback = Flow(tun, socket.AF_INET, 6)
    fallback.port, fallback.dst = 45107, ip4
    assert tcp_echo(fallback, 443, b"tcp-fallback-443") == b"tcp-fallback-443"
    packet = Flow(tun, socket.AF_INET6, 17)
    packet.port, packet.dst = 45104, ip6
    packet.send(8444, b"named-outbound")
    assert packet.reply(8444)[8:] == b"udp:named-outbound"
    udp(tun, socket.AF_INET)
    # A port/network-only rule precedes the catch-all direct CIDR. NativePlan
    # must hand this flow to Go instead of taking the unconditional fast path.
    blocked = Flow(tun, socket.AF_INET, 17)
    blocked.port = 45105
    blocked.send(blocked_port, b"port-condition-reject")
    blocked_socket.settimeout(0.4)
    try:
        data, _ = blocked_socket.recvfrom(4096)
        raise AssertionError(f"port condition rule was bypassed: {data!r}")
    except socket.timeout:
        pass
    finally:
        blocked_socket.settimeout(None)
    print("DNS TCP/UDP, reject, FakeIP v4/v6, Vision TCP, UDP443 reject, TCP443 fallback, selected XUDP, port/network handoff and native Direct passed")


def wait_for_ready(proc, diag_lines):
    while True:
        assert select.select([proc.stdout], [], [], 8)[0]
        line = proc.stdout.readline()
        if not line:
            raise AssertionError("runner exited before ready")
        line = line.strip()
        if line == b"ready":
            return
        if line.startswith(b"diag "):
            diag_lines.append(line[5:].decode("ascii"))
            continue
        raise AssertionError(f"unexpected runner output: {line!r}")


def parse_diag(text):
    result = {}
    for token in text.split():
        key, sep, value = token.partition("=")
        assert sep and key and key.replace("_", "").isalnum() and key.islower()
        assert value.isdigit() and key not in result
        result[key] = int(value)
    return result


def run():
    blocked_socket = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    blocked_socket.bind(("127.0.0.1", 0))
    blocked_port = blocked_socket.getsockname()[1]
    settings = dict(version=2, mtu=1500, default="primary", outbounds=json.load(sys.stdin),
                    dns={"upstream": "127.0.0.1:1", "ttl": 60},
                    rules=[{"domain": "denied.test", "outbound": "reject"},
                           {"domain": "named.test", "outbound": "second"},
                           {"port": str(blocked_port), "network": "udp", "outbound": "reject"},
                           {"cidr": "0.0.0.0/0", "outbound": "direct"},
                           {"cidr": "::/0", "outbound": "direct"}])
    tun, fd = socket.socketpair(socket.AF_UNIX, socket.SOCK_DGRAM)
    with blocked_socket, tun, fd:
        tun.settimeout(5)
        proc = subprocess.Popen([sys.argv[1], str(fd.fileno())], pass_fds=[fd.fileno()],
                                stdout=subprocess.PIPE, stdin=subprocess.PIPE)
        try:
            proc.stdin.write(json.dumps(settings).encode() + b"\n")
            proc.stdin.flush()
            diag_lines = []
            for _ in range(2):
                wait_for_ready(proc, diag_lines)
                test_round(tun, blocked_port, blocked_socket)
                proc.stdin.write(b"\n")
                proc.stdin.flush()
            while True:
                if not select.select([proc.stdout], [], [], 8)[0]:
                    raise AssertionError("runner did not exit after diagnostics")
                line = proc.stdout.readline()
                if not line:
                    break
                line = line.strip()
                if line.startswith(b"diag "):
                    diag_lines.append(line[5:].decode("ascii"))
                elif line != b"ready":
                    raise AssertionError(f"unexpected trailing output: {line!r}")
            assert proc.wait(timeout=8) == 0
            assert len(diag_lines) == 2, f"expected 2 diagnostic rounds, got {len(diag_lines)}"
            for raw_diag in diag_lines:
                diag = parse_diag(raw_diag)
                assert diag.get("proxy_udp_vision443_reject", 0) >= 1, diag
                assert diag.get("proxy_udp_err_vision443", 0) >= 1, diag
                assert diag.get("route_udp_proxy", 0) >= 1, diag
                assert diag.get("proxy_tcp_dial_ok", 0) >= 2, diag
                assert diag.get("serve_tcp", 0) >= 3, diag
                assert diag.get("dns_fake_answer", 0) >= 2, diag
                assert diag.get("dns_refused", 0) >= 1, diag
                assert diag.get("dns_queries_udp", 0) >= 1, diag
                assert diag.get("dns_queries_tcp", 0) >= 1, diag
                assert diag.get("bridge_serve_errors", 0) >= 1, diag
                assert diag.get("tun_in_packets", 0) > 0, diag
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait()


if __name__ == "__main__":
    if not __debug__:
        sys.exit("Enable Python assertions")
    run()
