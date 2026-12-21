#!/usr/bin/env python3
"""Fixed-length, paced TCP traffic generator for bench/power.

The server binds to one explicit IPv4 address (usually the Mac's Wi-Fi/LAN
address), accepts one connection, sends exactly --bytes bytes at a paced rate,
then shuts down the write side. It does not access any files or the network
beyond that single listener/connection.
"""

from __future__ import annotations

import argparse
import json
import socket
import sys
import threading
import time
from typing import Any


class TrafficServer:
    """One-shot paced TCP sender running in a background thread."""

    def __init__(
        self,
        bind_host: str,
        port: int,
        total_bytes: int,
        rate_bytes_per_s: float,
        accept_timeout: float = 20.0,
    ) -> None:
        if not bind_host:
            raise ValueError("bind_host is required")
        if not (0 <= int(port) <= 65535):
            raise ValueError("port must be 0..65535")
        if int(total_bytes) <= 0:
            raise ValueError("total_bytes must be positive")
        if float(rate_bytes_per_s) <= 0:
            raise ValueError("rate_bytes_per_s must be positive")
        if float(accept_timeout) <= 0:
            raise ValueError("accept_timeout must be positive")

        self.bind_host = bind_host
        self.requested_port = int(port)
        self.port = int(port)
        self.total_bytes = int(total_bytes)
        self.rate_bytes_per_s = float(rate_bytes_per_s)
        self.accept_timeout = float(accept_timeout)

        self._listener: socket.socket | None = None
        self._conn: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self._ready = threading.Event()
        self._stopped = threading.Event()
        self.result: dict[str, Any] = {}

    def start(self) -> int:
        self._thread = threading.Thread(
            target=self._run, name="power-bench-traffic-server", daemon=True
        )
        self._thread.start()
        if not self._ready.wait(5.0):
            raise RuntimeError("traffic server did not start in time")
        if "bind_error" in self.result:
            raise RuntimeError("traffic server bind failed: " + str(self.result["bind_error"]))
        return self.port

    def wait(self, timeout: float | None = None) -> dict[str, Any]:
        if self._thread is not None:
            self._thread.join(timeout)
            if self._thread.is_alive():
                return {
                    **self.result,
                    "ok": False,
                    "error": self.result.get("error") or "traffic server still running",
                }
        return dict(self.result)

    def stop(self) -> None:
        self._stopped.set()
        for sock in (self._conn, self._listener):
            if sock is not None:
                try:
                    sock.close()
                except OSError:
                    pass
        if self._thread is not None:
            self._thread.join(timeout=2.0)

    def _run(self) -> None:
        sent = 0
        started: float | None = None
        listener: socket.socket | None = None
        self.result = {
            "bind_host": self.bind_host,
            "port": self.requested_port,
            "total_bytes": self.total_bytes,
            "rate_bytes_per_s": self.rate_bytes_per_s,
            "sent_bytes": 0,
            "elapsed_s": None,
            "peer": None,
            "ok": False,
            "error": None,
        }
        try:
            listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            listener.bind((self.bind_host, self.requested_port))
            listener.listen(1)
            listener.settimeout(self.accept_timeout)
            self._listener = listener
            self.port = int(listener.getsockname()[1])
            self.result["port"] = self.port
            self._ready.set()

            try:
                conn, addr = listener.accept()
            except socket.timeout:
                self.result["error"] = "accept_timeout"
                return
            except OSError as exc:
                if self._stopped.is_set():
                    self.result["error"] = "stopped_before_accept"
                else:
                    self.result["error"] = f"{type(exc).__name__}: {exc}"
                return

            self._conn = conn
            self.result["peer"] = f"{addr[0]}:{addr[1]}"
            # Deterministic in-memory pattern, no file access.
            pattern = bytes(range(256)) * 256  # 64 KiB
            chunk_size = max(1024, min(65536, int(self.rate_bytes_per_s * 0.05) or 1))
            started = time.monotonic()

            with conn:
                conn.settimeout(30.0)
                while sent < self.total_bytes:
                    if self._stopped.is_set():
                        raise RuntimeError("stopped during transfer")
                    n = min(chunk_size, self.total_bytes - sent)
                    conn.sendall(pattern[:n])
                    sent += n
                    target_elapsed = sent / self.rate_bytes_per_s
                    wait_s = started + target_elapsed - time.monotonic()
                    if wait_s > 0:
                        time.sleep(wait_s)
                try:
                    conn.shutdown(socket.SHUT_WR)
                except OSError:
                    pass
            self.result["elapsed_s"] = time.monotonic() - started
            self.result["sent_bytes"] = sent
            self.result["ok"] = sent == self.total_bytes
        except Exception as exc:  # noqa: BLE001 - recorded in JSON result
            if not self._ready.is_set():
                self.result["bind_error"] = f"{type(exc).__name__}: {exc}"
                self._ready.set()
            else:
                self.result["sent_bytes"] = sent
                if started is not None:
                    self.result["elapsed_s"] = time.monotonic() - started
                self.result["error"] = f"{type(exc).__name__}: {exc}"
                self.result["ok"] = False
        finally:
            if self._conn is not None:
                try:
                    self._conn.close()
                except OSError:
                    pass
            if listener is not None:
                try:
                    listener.close()
                except OSError:
                    pass


def parse_rate(rate_text: str) -> float:
    """Parse rates like '1048576' or '1MiB' (bytes per second)."""
    text = rate_text.strip()
    lower = text.lower()
    multipliers = {
        "kib": 1024.0,
        "kb": 1000.0,
        "k": 1024.0,
        "mib": 1024.0 * 1024.0,
        "mb": 1000.0 * 1000.0,
        "m": 1024.0 * 1024.0,
        "gib": 1024.0**3,
        "gb": 1000.0**3,
        "g": 1024.0**3,
        "b": 1.0,
    }
    for suffix in sorted(multipliers, key=len, reverse=True):
        if lower.endswith(suffix):
            number = lower[: -len(suffix)]
            value = float(number) * multipliers[suffix]
            if value <= 0:
                raise argparse.ArgumentTypeError("rate must be positive")
            return value
    value = float(lower)
    if value <= 0:
        raise argparse.ArgumentTypeError("rate must be positive")
    return value


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Fixed-length paced TCP sender for power benchmark loopback/Manual use"
    )
    parser.add_argument("--bind", required=True, help="explicit IPv4 address to bind")
    parser.add_argument("--port", type=int, default=0, help="TCP port, 0 chooses an ephemeral port")
    parser.add_argument("--bytes", type=int, required=True, help="exact number of bytes to send")
    parser.add_argument(
        "--rate-bytes",
        type=str,
        default="1048576",
        help="send rate, bytes/s or suffix KiB/MiB (default 1MiB/s)",
    )
    parser.add_argument("--accept-timeout", type=float, default=20.0)
    parser.add_argument("--json-out", help="optional path for JSON result")
    args = parser.parse_args(argv)

    try:
        rate = float(args.rate_bytes)
        if rate <= 0:
            raise ValueError("rate must be positive")
    except ValueError:
        rate = parse_rate(args.rate_bytes)

    server = TrafficServer(
        bind_host=args.bind,
        port=args.port,
        total_bytes=args.bytes,
        rate_bytes_per_s=rate,
        accept_timeout=args.accept_timeout,
    )
    try:
        port = server.start()
    except Exception as exc:  # noqa: BLE001
        print(f"traffic generator failed to start: {exc}", file=sys.stderr)
        return 1
    print(f"LISTENING {args.bind}:{port} bytes={args.bytes} rate={rate:.0f}B/s", flush=True)
    result = server.wait()
    text = json.dumps(result, indent=2, ensure_ascii=False)
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as handle:
            handle.write(text + "\n")
    print(text, flush=True)
    return 0 if result.get("ok") else 1


if __name__ == "__main__":
    raise SystemExit(main())
