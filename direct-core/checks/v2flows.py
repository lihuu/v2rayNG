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


def test_round(tun):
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
    packet = Flow(tun, socket.AF_INET6, 17)
    packet.port, packet.dst = 45104, ip6
    packet.send(8444, b"named-outbound")
    assert packet.reply(8444)[8:] == b"udp:named-outbound"
    udp(tun, socket.AF_INET)
    print("DNS TCP/UDP, reject, FakeIP v4/v6, Vision default TCP, selected XUDP and native Direct passed")


def run():
    settings = dict(version=2, mtu=1500, default="primary", outbounds=json.load(sys.stdin),
                    dns={"upstream": "127.0.0.1:1", "ttl": 60},
                    rules=[{"domain": "denied.test", "outbound": "reject"},
                           {"domain": "named.test", "outbound": "second"},
                           {"cidr": "0.0.0.0/0", "outbound": "direct"},
                           {"cidr": "::/0", "outbound": "direct"}])
    tun, fd = socket.socketpair(socket.AF_UNIX, socket.SOCK_DGRAM)
    with tun, fd:
        tun.settimeout(5)
        proc = subprocess.Popen([sys.argv[1], str(fd.fileno())], pass_fds=[fd.fileno()],
                                stdout=subprocess.PIPE, stdin=subprocess.PIPE)
        try:
            proc.stdin.write(json.dumps(settings).encode() + b"\n")
            proc.stdin.flush()
            for _ in range(2):
                assert select.select([proc.stdout], [], [], 8)[0]
                assert proc.stdout.readline() == b"ready\n"
                test_round(tun)
                proc.stdin.write(b"\n")
                proc.stdin.flush()
            assert proc.wait(timeout=8) == 0
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait()


if __name__ == "__main__":
    if not __debug__:
        sys.exit("Enable Python assertions")
    run()
