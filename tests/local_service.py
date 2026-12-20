"""Shared TLS client and disposable server for local protocol tests."""

import contextlib
import json
import os
import signal
import socket
import ssl
import subprocess
import time
from collections import deque


class Client:
    def __init__(self, address, tls):
        self.sock = tls.wrap_socket(socket.create_connection(address, 8), server_hostname=address[0])
        self.frames = self.sock.makefile("rb")
        self.events = deque()

    def send(self, **fields):
        self.sock.sendall(json.dumps(fields).encode() + b"\n")

    def read_frame(self):
        frame = self.frames.readline()
        if not frame:
            raise ConnectionError("TLS peer closed the connection")
        return json.loads(frame)

    def recv(self):
        return self.events.popleft() if self.events else self.read_frame()

    def call(self, **fields):
        self.send(**fields)
        while True:
            frame = self.read_frame()
            if "event" not in frame:
                return frame
            self.events.append(frame)

    def close(self):
        self.frames.close()
        self.sock.close()


class LocalService:
    def __init__(self, path, max_connections, log_level):
        self.path = path
        ip = os.environ.get("CHAT_TEST_IP")
        if not ip:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
                # Select a local interface without transmitting a packet.
                probe.connect(("192.0.2.1", 9))
                ip = probe.getsockname()[0]
        with socket.socket() as probe:
            probe.bind((ip, 0))
            self.address = probe.getsockname()
        subprocess.run(
            ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
             "-subj", "/CN=integration", "-addext", "subjectAltName=IP:" + ip,
             "-out", "cert.pem", "-keyout", "key.pem"],
            cwd=path, check=True, timeout=15, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
        )
        self.cfg = dict(listen_ip=ip, listen_port=self.address[1], tls_certificate="cert.pem",
                        tls_private_key="key.pem", accounts_db="test.db", log_level=log_level,
                        max_connections=max_connections)
        self.file = path / "server.json"
        self.tls = ssl.create_default_context(cafile=str(path / "cert.pem"))

    @contextlib.contextmanager
    def running(self, binary):
        self.file.write_text(json.dumps(self.cfg), encoding="utf-8")
        log_file = self.path / "events"
        with log_file.open("ab") as logs:
            log_start = logs.tell()
            proc = subprocess.Popen([binary, self.file], stderr=logs)
            try:
                with log_file.open("rb") as reader:
                    reader.seek(log_start)
                    end = time.monotonic() + 10
                    startup_log = b""
                    while time.monotonic() < end:
                        startup_log += reader.read()
                        if proc.poll() is not None:
                            reason = startup_log.decode("utf-8", errors="replace")
                            raise RuntimeError(f"local server exited ({proc.returncode}): {reason.strip()}")
                        if b'"event":"server_ready"' in startup_log:
                            break
                        time.sleep(.05)
                    else:
                        raise TimeoutError("local server did not report readiness")
                yield
            finally:
                if proc.poll() is None:
                    proc.send_signal(signal.SIGTERM)
                try:
                    proc.wait(10)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
                    raise
            if proc.returncode != 0:
                raise RuntimeError(f"local server stopped with exit status {proc.returncode}")
