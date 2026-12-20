"""Exercise a live HEV instance over a datagram socket pair and loopback only."""
import contextlib
import socket
import json
import subprocess
import select
import struct
import sys
import time


def checksum(data):
    data += b'\0' * (len(data) % 2)
    n = sum(struct.unpack('!%dH' % (len(data) // 2), data))
    while n >> 16:
        n = (n & 65535) + (n >> 16)
    return n ^ 65535


class Flow:
    def __init__(self, tun, family, protocol):
        self.tun = tun
        self.family = family
        self.proto = protocol
        self.host = '127.0.0.1' if family == socket.AF_INET else '::1'
        client = '10.10.14.2' if family == socket.AF_INET else 'fd00::2'
        self.src = socket.inet_pton(family, client)
        self.dst = socket.inet_pton(family, self.host)
        self.port = 40201 if family == socket.AF_INET else 40202

    def send(self, port, payload, seq=0, ack=0, flags=0):
        pack = struct.pack
        if self.proto == 17:
            head = pack('!HHHH', self.port, port, 8 + len(payload), 0)
            offset = 6
        else:
            head = pack('!HHIIBBHHH', self.port, port, seq, ack, 80, flags, 65535, 0, 0)
            offset = 16
        size = len(head) + len(payload)
        pseudo = self.src + self.dst + pack('!HH', self.proto, size)
        value = checksum(pseudo + head + payload) or 65535
        head = head[:offset] + pack('!H', value) + head[offset + 2:]
        if self.family == socket.AF_INET:
            ip = pack('!BBHHHBBH', 69, 0, 20 + size, 1, 0, 64, self.proto, 0) + self.src + self.dst
            ip = ip[:10] + pack('!H', checksum(ip)) + ip[12:]
        else:
            ip = pack('!IHBB', 6 << 28, size, self.proto, 64) + self.src + self.dst
        prefix = pack('!I', self.family) if sys.platform == 'darwin' else b''
        self.tun.send(prefix + ip + head + payload)

    def reply(self, port, timeout=3):
        until = time.monotonic() + timeout
        while time.monotonic() < until:
            remaining = until - time.monotonic()
            if remaining <= 0:
                break
            if not select.select([self.tun], [], [], remaining)[0]:
                break
            packet = self.tun.recv(65536)
            if sys.platform == 'darwin':
                packet = packet[4:]
            ipv4 = packet[0] >> 4 == 4
            if ipv4 != (self.family == socket.AF_INET):
                continue
            if packet[9 if ipv4 else 6] != self.proto:
                continue
            start = (packet[0] & 15) * 4 if ipv4 else 40
            body = packet[start:]
            if struct.unpack_from('!HH', body) != (port, self.port):
                continue
            assert packet[12 if ipv4 else 8:start] == self.dst + self.src
            return body
        raise TimeoutError('no matching reply')


def udp(tun, family):
    flow = Flow(tun, family, 17)
    with contextlib.ExitStack() as stack:
        servers = []
        for _ in range(2):
            server = stack.enter_context(socket.socket(family, socket.SOCK_DGRAM))
            server.bind((flow.host, 0))
            server.settimeout(2)
            servers.append(server)
        for i in (0, 1, 0, 1):
            server = servers[i]
            port = server.getsockname()[1]
            content = bytes([i]) + b'direct\x00udp'
            flow.send(port, content)
            incoming, peer = server.recvfrom(4096)
            assert incoming == content
            server.sendto(b'echo' + content, peer)
            assert flow.reply(port)[8:] == b'echo' + content
        print(flow.host, 'UDP same source, two destinations passed')


def tcp(tun, family):
    flow = Flow(tun, family, 6)
    with socket.socket(family, socket.SOCK_STREAM) as listener:
        listener.bind((flow.host, 0))
        listener.listen()
        listener.settimeout(3)
        port = listener.getsockname()[1]
        flow.send(port, b'', 10, 0, 2)
        syn = flow.reply(port)
        assert syn[13] & 18 == 18
        ack = (struct.unpack_from('!I', syn, 4)[0] + 1) & 0xffffffff
        flow.send(port, b'', 11, ack, 16)
        content = b'direct\x00tcp'
        flow.send(port, content, 11, ack, 24)
        with listener.accept()[0] as server:
            server.settimeout(3)
            assert server.recv(len(content), socket.MSG_WAITALL) == content
            seq = 11 + len(content)
            flow.send(port, b'', seq, ack, 17)
            assert server.recv(1) == b''
            server.sendall(b'after-fin')
            for _ in range(6):
                segment = flow.reply(port)
                data = segment[(segment[12] >> 4) * 4:]
                if data:
                    assert data == b'after-fin'
                    flow.send(port, b'', seq + 1, (ack + len(data)) & 0xffffffff, 16)
                    print(flow.host, 'TCP direct and half-close passed')
                    return
            raise AssertionError('no TCP reply')


def rejected(tun, family):
    with socket.socket(family, socket.SOCK_DGRAM) as datagrams, \
         socket.socket(family, socket.SOCK_STREAM) as streams:
        flow = Flow(tun, family, 17)
        datagrams.bind((flow.host, 0))
        streams.bind((flow.host, 0))
        streams.listen()
        flow.send(datagrams.getsockname()[1], b'reject')
        flow.proto = 6
        port = streams.getsockname()[1]
        flow.send(port, b'', 55, 0, 2)
        # lwIP passes the accepted connection to policy only after SYN/ACK.
        syn = flow.reply(port)
        assert syn[13] & 18 == 18
        ack = (struct.unpack_from('!I', syn, 4)[0] + 1) & 0xffffffff
        flow.send(port, b'', 56, ack, 16)
        flow.send(port, b'blocked', 56, ack, 24)
        assert not select.select([datagrams, streams], [], [], .4)[0], 'reject leaked traffic'
        print(flow.host, 'reject passed')


def run(compiler, runner, action):
    config = dict(version=1, mtu=1500, default='reject', rules=[
        dict(cidr=cidr, network='any', action=action)
        for cidr in ['127.0.0.1/32', '::1/128']
    ] + [dict(cidr=cidr, network='any', action='direct')
         for cidr in ['0.0.0.0/0', '::/0']])
    compiled = subprocess.check_output([compiler], input=json.dumps(config).encode())
    with contextlib.ExitStack() as stack:
        tun, fd = socket.socketpair(socket.AF_UNIX, socket.SOCK_DGRAM)
        stack.callback(tun.close)
        stack.callback(fd.close)
        tun.settimeout(3)
        proc = subprocess.Popen([runner, str(fd.fileno()), compiled.decode(), action],
                                pass_fds=(fd.fileno(),), stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        try:
            if not select.select([proc.stdout], [], [], 8)[0] or proc.stdout.readline() != b'ready\n':
                raise RuntimeError('worker did not start')
            for family in [socket.AF_INET, socket.AF_INET6]:
                if action == 'direct':
                    udp(tun, family)
                    tcp(tun, family)
                else:
                    rejected(tun, family)
            assert proc.poll() is None, 'worker died'
        finally:
            proc.stdin.close()
            try:
                rc = proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
                raise
            if rc:
                raise RuntimeError(f'worker exited {rc}')


if __name__ == '__main__':
    if not __debug__:
        sys.exit('Enable Python assertions')
    for mode in ('direct', 'reject'):
        run(sys.argv[1], sys.argv[2], mode)
