"""Self-test of the LAN probe server on loopback; not an Android acceptance test."""
import pathlib
import re
import socket
import subprocess
import sys
import unittest

FIXTURE = pathlib.Path(__file__).with_name("fixture.py")

class FixtureTest(unittest.TestCase):
    def check(self, send_udp):
        with subprocess.Popen([sys.executable, str(FIXTURE), "--bind", "127.0.0.1",
                               "--peer", "127.0.0.1", "--timeout", "5"],
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as proc:
            try:
                proc.stdout.readline()
                command = proc.stdout.readline()
                port, nonce = re.search(r"--ei port (\d+) --es nonce ([a-f0-9]+)", command).groups()
                address = ("127.0.0.1", int(port))
                token = nonce.encode()
                with socket.create_connection(address, 2) as client:
                    client.sendall(token)
                    with client.makefile("rb") as reader:
                        self.assertEqual(reader.read(len(token)), token)
                if send_udp:
                    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
                        client.settimeout(2)
                        client.sendto(token, address)
                        self.assertEqual(client.recvfrom(64)[0], token)
                output, _ = proc.communicate(timeout=8)
                self.assertEqual(proc.returncode, 0 if send_udp else 1, output)
                self.assertIn("TCP=PASS UDP=" + ("PASS" if send_udp else "FAIL"), output)
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait()

    def test_tcp_and_udp_echo(self):
        self.check(True)

    def test_missing_udp_must_fail(self):
        self.check(False)

if __name__ == "__main__":
    unittest.main()
