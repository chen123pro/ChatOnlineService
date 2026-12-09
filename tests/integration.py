"""Black-box Linux integration test. No external server, credentials or public network required."""
import contextlib
import json
import os
import select
import signal
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

BINARY = str(Path(sys.argv.pop(1)).resolve())
PASSWORD = "integration-password-only"
TEXT = "只有指定用户应收到这条消息"


class Client:
    def __init__(self, address, tls):
        self.sock = tls.wrap_socket(socket.create_connection(address, 8), server_hostname=address[0])
        self.frames = self.sock.makefile("rb")

    def send(self, **fields):
        self.sock.sendall(json.dumps(fields).encode() + b"\n")

    def recv(self):
        return json.loads(self.frames.readline())

    def call(self, **fields):
        self.send(**fields)
        return self.recv()

    def close(self):
        self.frames.close()
        self.sock.close()


class ServiceTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name)
        ip = os.environ.get("CHAT_TEST_IP")
        if not ip:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
                # UDP connect selects an interface without transmitting a packet.
                probe.connect(("192.0.2.1", 9))
                ip = probe.getsockname()[0]
        with socket.socket() as probe:
            probe.bind((ip, 0))
            self.address = probe.getsockname()
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                        "-subj", "/CN=integration", "-addext", "subjectAltName=IP:" + ip,
                        "-out", "cert.pem", "-keyout", "key.pem"], cwd=self.path, check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.cfg = dict(listen_ip=ip, listen_port=self.address[1], tls_certificate="cert.pem",
                        tls_private_key="key.pem", accounts_db="test.db", log_level="debug", max_connections=16)
        self.file = self.path / "server.json"
        self.tls = ssl.create_default_context(cafile=str(self.path / "cert.pem"))

    @contextlib.contextmanager
    def server(self):
        self.file.write_text(json.dumps(self.cfg))
        with (self.path / "events").open("a") as logs:
            proc = subprocess.Popen([BINARY, self.file], stderr=logs)
            try:
                end = time.monotonic() + 10
                while time.monotonic() < end:
                    if proc.poll() is not None:
                        self.fail("server failed: " + (self.path / "events").read_text())
                    try:
                        with socket.create_connection(self.address, .3):
                            break
                    except OSError:
                        time.sleep(.05)
                else:
                    self.fail("server did not start")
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
                self.assertEqual(proc.returncode, 0)

    def test_chat(self):
        with self.server(), contextlib.ExitStack() as clients:
            def connect():
                c = Client(self.address, self.tls)
                clients.callback(c.close)
                return c
            a, b, c = connect(), connect(), connect()
            tokens = {}
            for client, name in [(a, "alice"), (b, "bob"), (c, "carol")]:
                fields = dict(user=name, password=PASSWORD)
                self.assertEqual(client.call(op="register", **fields)["status"], "ok")
                tokens[name] = client.call(op="login", **fields)["token"]
            d = connect()
            self.assertEqual(d.call(op="register", user="alice", password=PASSWORD)["status"], "name_taken")
            self.assertEqual(d.call(op="login", user="alice", password="incorrect-password")["status"],
                             "invalid_credentials")
            self.assertEqual(d.call(op="login", user="alice", password=PASSWORD)["status"], "already_online")
            self.assertEqual(d.call(op="send", token=tokens["alice"], to="bob", text=TEXT)["status"], "unauthorized")
            for sender, recipient, name, target in [(a, b, "alice", "bob"), (b, a, "bob", "alice")]:
                self.assertEqual(sender.call(op="send", token=tokens[name], to=target, text=TEXT)["status"], "queued")
                self.assertEqual(recipient.recv(), dict(event="message", text=TEXT, **{"from": name}))
            self.assertFalse(select.select([c.sock], [], [], .15)[0])
            self.assertEqual(a.call(op="send", token="wrong", to="bob", text=TEXT)["status"], "unauthorized")
            self.assertEqual(a.call(op="send", token=tokens["alice"], to="absent", text=TEXT)["status"], "offline")
            b.close()
            end = time.monotonic() + 3
            while a.call(op="send", token=tokens["alice"], to="bob", text=TEXT)["status"] != "offline":
                self.assertLess(time.monotonic(), end)
                time.sleep(.05)
            self.assertIn("token", d.call(op="login", user="bob", password=PASSWORD))
        with self.server():
            a = Client(self.address, self.tls)
            try:
                new = a.call(op="login", user="alice", password=PASSWORD)["token"]
                self.assertNotEqual(new, tokens["alice"])
                self.assertEqual(a.call(op="ping", token=tokens["alice"])["status"], "unauthorized")
            finally:
                a.close()
        logs = (self.path / "events").read_text()
        for secret in [PASSWORD, TEXT, *tokens.values(), new]:
            self.assertNotIn(secret, logs)
        events = [json.loads(line) for line in logs.splitlines()]
        self.assertTrue(all({"ts", "level", "event"} <= e.keys() for e in events))
        self.assertTrue({"server_ready", "server_stopped", "message_queued", "login", "authorization_denied"}
                        <= {e["event"] for e in events})

    def test_change_password(self):
        replacement = "new-integration-password"
        credentials = dict(current_password=PASSWORD, new_password=replacement)
        with self.server(), contextlib.ExitStack() as clients:
            alice = Client(self.address, self.tls)
            clients.callback(alice.close)
            bob = Client(self.address, self.tls)
            clients.callback(bob.close)
            for client, user in [(alice, "alice"), (bob, "bob")]:
                self.assertEqual(client.call(op="register", user=user, password=PASSWORD)["status"], "ok")
            token = alice.call(op="login", user="alice", password=PASSWORD)["token"]
            self.assertEqual(bob.call(op="change_password", token=token, **credentials)["status"], "unauthorized")
            self.assertEqual(alice.call(op="change_password", token=token, current_password="wrong password",
                                        new_password=replacement)["status"], "invalid_credentials")
            for invalid in ("short", PASSWORD):
                self.assertEqual(alice.call(op="change_password", token=token, current_password=PASSWORD,
                                            new_password=invalid)["status"], "invalid_request")
            self.assertEqual(alice.call(op="change_password", token=token, user="bob", **credentials)["status"], "ok")
            self.assertEqual(alice.call(op="ping", token=token)["status"], "ok")
            self.assertIn("token", bob.call(op="login", user="bob", password=PASSWORD))

        with self.server():
            alice = Client(self.address, self.tls)
            try:
                self.assertEqual(alice.call(op="login", user="alice", password=PASSWORD)["status"],
                                 "invalid_credentials")
                self.assertIn("token", alice.call(op="login", user="alice", password=replacement))
            finally:
                alice.close()
        logs = (self.path / "events").read_text()
        for secret in [PASSWORD, replacement, token]:
            self.assertNotIn(secret, logs)

    def test_invalid_config(self):
        for key, value in [("listen_ip","0.0.0.0"), ("listen_ip","127.0.0.1"), ("listen_port",0),
                           ("listen_port",65536), ("tls_private_key","missing.pem")]:
            with self.subTest(key=key, value=value):
                self.file.write_text(json.dumps({**self.cfg, key: value}))
                p = subprocess.run([BINARY, self.file], capture_output=True, timeout=5)
                self.assertNotEqual(p.returncode, 0)
                self.assertEqual(json.loads(p.stderr)["event"], "server_failed")


if __name__ == "__main__":
    unittest.main()
