"""Black-box Linux integration test. No external server, credentials or public network required."""
import base64
import contextlib
import json
import os
import select
import signal
import socket
import sqlite3
import ssl
import subprocess
import sys
import tempfile
import time
import unittest
from collections import deque
from pathlib import Path

BINARY = str(Path(sys.argv.pop(1)).resolve())
DB_TOOL = Path(__file__).resolve().parents[1] / "scripts" / "chat-online-db.py"
PASSWORD = "integration-password-only"
TEXT = "只有指定用户应收到这条消息"


class Client:
    def __init__(self, address, tls):
        self.sock = tls.wrap_socket(socket.create_connection(address, 8), server_hostname=address[0])
        self.frames = self.sock.makefile("rb")
        self.events = deque()

    def send(self, **fields):
        self.sock.sendall(json.dumps(fields).encode() + b"\n")

    def read_frame(self):
        return json.loads(self.frames.readline())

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

    def database_tool(self, operation, source, destination):
        result = subprocess.run(
            [sys.executable, DB_TOOL, operation, source, destination],
            capture_output=True, text=True, timeout=40,
        )
        self.assertEqual(result.returncode, 0, result.stderr)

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
            second = d.call(op="login", user="alice", password=PASSWORD)
            self.assertEqual(second["status"], "ok")
            self.assertNotEqual(second["token"], tokens["alice"])
            self.assertEqual(d.call(op="send", token=tokens["alice"], to="bob", text=TEXT)["status"], "unauthorized")
            for sender, recipient, name, target in [(a, b, "alice", "bob"), (b, a, "bob", "alice")]:
                result = sender.call(op="send", token=tokens[name], to=target, text=TEXT)
                self.assertEqual(result["status"], "queued")
                event = recipient.recv()
                self.assertEqual((event["event"], event["id"], event["from"], event["text"]),
                                 ("message", result["message_id"], name, TEXT))
                if target == "alice":
                    self.assertEqual(d.recv()["id"], result["message_id"])
            self.assertFalse(select.select([c.sock], [], [], .15)[0])
            self.assertEqual(a.call(op="send", token="wrong", to="bob", text=TEXT)["status"], "unauthorized")
            self.assertEqual(a.call(op="send", token=tokens["alice"], to="absent", text=TEXT)["status"], "not_found")
            b.close()
            end = time.monotonic() + 3
            a.call(op="friend_request", token=tokens["alice"], user="bob")
            b = connect()
            bob_token = b.call(op="login", user="bob", password=PASSWORD)["token"]
            self.assertEqual(b.call(op="friend_accept", token=bob_token, user="alice")["status"], "ok")
            b.close()
            while a.call(op="friend_status", token=tokens["alice"])["friends"] != [{"user": "bob", "online": False}]:
                self.assertLess(time.monotonic(), end)
                time.sleep(.05)
            offline = a.call(op="send", token=tokens["alice"], to="bob", text=TEXT)
            self.assertEqual(offline["status"], "queued")
            b = connect()
            self.assertIn("token", b.call(op="login", user="bob", password=PASSWORD))
            self.assertEqual(b.recv()["id"], offline["message_id"])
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

    def test_reliable_send_sync_and_receipt(self):
        capabilities = ["rid", "idempotent_send", "history_page", "account_sync", "receipts",
                        "group_info", "retractions", "attachments"]

        def login(clients, name, register=False):
            client = Client(self.address, self.tls)
            clients.callback(client.close)
            if register:
                self.assertEqual(client.call(op="register", user=name, password=PASSWORD)["status"], "ok")
            response = client.call(op="login", user=name, password=PASSWORD, capabilities=capabilities)
            self.assertEqual(set(response["capabilities"]), set(capabilities))
            return client, response["token"]

        with self.server(), contextlib.ExitStack() as clients:
            a, at = login(clients, "alice", True)
            b, bt = login(clients, "bob", True)
            intent = "f24da10d-a645-4ed7-9d6e-ae652d911190"
            fields = dict(op="send", to="bob", text=TEXT, client_msg_id=intent)
            first = a.call(token=at, rid=1, **fields)
            self.assertEqual(first["status"], "queued")
            self.assertEqual(first["rid"], 1)
            self.assertEqual(b.recv()["id"], first["message_id"])
            other_a, oat = login(clients, "alice")
            repeated = other_a.call(token=oat, rid=2, **fields)
            self.assertEqual(repeated, {**first, "rid": 2})
            changed = other_a.call(token=oat, rid=3, **{**fields, "text": "different text"})
            self.assertEqual(changed, {"status": "id_conflict", "rid": 3})
            self.assertFalse(select.select([b.sock], [], [], .15)[0])
            page = b.call(op="sync", token=bt, rid=4, after_cursor=0)
            self.assertEqual([item["id"] for item in page["events"]], [first["message_id"]])
            self.assertNotIn("client_msg_id", page["events"][0])
            tail = b.call(op="sync", token=bt, rid=5, after_cursor=page["next_cursor"])
            self.assertEqual(tail["events"], [])
            self.assertEqual(b.call(op="receipt", token=bt, rid=6, peer="alice",
                                    through_id=first["message_id"], kind="read")["status"], "ok")
            receipt = a.recv()
            self.assertEqual((receipt["event"], receipt["read"]), ("receipt", first["message_id"]))
            self.assertEqual(b.recv()["event"], "receipt")
            history = a.call(op="history", token=at, rid=7, peer="bob")
            self.assertEqual(history["read_through"], first["message_id"])
            asset = "00a2cfba-33be-4f73-827c-2afa2cb1db25"
            data = bytes(range(256)) * 15
            for offset in range(0, len(data), 3072):
                put = a.call(op="asset_put", token=at, rid=8 + offset, asset_id=asset, name="sample.bin",
                             size=len(data), offset=offset,
                             data=base64.b64encode(data[offset:offset + 3072]).decode("ascii"))
                self.assertEqual(put["status"], "ok")
            sent = a.call(op="send", token=at, rid=10, to="bob", text="sample.bin", asset_id=asset,
                          client_msg_id="d83bd540-8969-4ce7-8d03-aa49528dec41")
            self.assertEqual(sent["status"], "queued")
            message_id = sent["message_id"]
            event = b.recv()
            self.assertEqual(event["attachment"], {"name": "sample.bin", "size": len(data)})
            downloaded = bytearray()
            for offset in range(0, len(data), 3072):
                part = b.call(op="asset_get", token=bt, rid=11 + offset, offset=offset, message_id=message_id)
                downloaded.extend(base64.b64decode(part["data"]))
            self.assertEqual(downloaded, data)
            self.assertEqual(a.call(op="retract", token=at, rid=12, message_id=message_id)["status"], "ok")
            notice = b.recv()
            self.assertEqual((notice["event"], notice["target_id"]), ("retracted", message_id))
            self.assertEqual(b.call(op="asset_get", token=bt, rid=13, offset=0,
                                    message_id=message_id)["status"], "not_found")
            recovered = b.call(op="sync", token=bt, rid=14, after_cursor=first["message_id"])
            self.assertEqual(recovered["events"][0]["text"], "消息已撤回")
            self.assertEqual(recovered["events"][1]["target_id"], message_id)

            retained_fields = dict(op="send", to="bob", text="sample.bin", asset_id=asset,
                                   client_msg_id="beff01ef-4fe9-4817-9877-ba0419e42f4c")
            retained = a.call(token=at, rid=15, **retained_fields)
            self.assertEqual(retained["status"], "queued")
            backup = self.path / "online backup.db"
            self.database_tool("backup", self.path / self.cfg["accounts_db"], backup)

        restored = self.path / "restored.db"
        self.database_tool("restore", backup, restored)
        self.cfg["accounts_db"] = restored.name
        with self.server(), contextlib.ExitStack() as clients:
            a, at = login(clients, "alice")
            b, bt = login(clients, "bob")
            self.assertEqual(a.call(token=at, rid=16, **retained_fields), {**retained, "rid": 16})
            self.assertEqual(a.call(op="history", token=at, rid=17, peer="bob")["read_through"],
                             first["message_id"])
            events = b.call(op="sync", token=bt, rid=1, after_cursor=first["message_id"])["events"]
            self.assertTrue(events[0]["retracted"])
            self.assertEqual(events[1]["target_id"], message_id)
            self.assertEqual(b.call(op="asset_get", token=bt, rid=2, offset=0, message_id=message_id)["status"],
                             "not_found")
            downloaded = bytearray()
            for offset in range(0, len(data), 3072):
                part = b.call(op="asset_get", token=bt, rid=3 + offset, offset=offset,
                              message_id=retained["message_id"])
                downloaded.extend(base64.b64decode(part["data"]))
            self.assertEqual(downloaded, data)

    def test_restore_and_upgrade_legacy_database(self):
        with self.server(), contextlib.ExitStack() as clients:
            alice = Client(self.address, self.tls)
            clients.callback(alice.close)
            for user in ("alice", "bob"):
                self.assertEqual(alice.call(op="register", user=user, password=PASSWORD)["status"], "ok")
            token = alice.call(op="login", user="alice", password=PASSWORD)["token"]
            self.assertEqual(alice.call(op="friend_add", token=token, user="bob")["status"], "ok")
            room = alice.call(op="group_create", token=token, name="Legacy room")["group_id"]
            self.assertEqual(alice.call(op="group_add", token=token, group_id=room, user="bob")["status"], "ok")
            old_id = alice.call(op="send", token=token, to="bob", text=TEXT)["message_id"]

        legacy = self.path / "legacy.db"
        with contextlib.closing(sqlite3.connect(legacy)) as fixture, fixture:
            fixture.execute("ATTACH DATABASE ? AS seeded", (str(self.path / self.cfg["accounts_db"]),))
            for table in ("accounts", "friendships", "groups", "group_members", "chat_messages"):
                schema, = fixture.execute(
                    "SELECT sql FROM seeded.sqlite_master WHERE type='table' AND name=?", (table,)
                ).fetchone()
                fixture.execute(schema)
                fixture.execute(f"INSERT INTO {table} SELECT * FROM seeded.{table}")
            # Before the upgrade, offline messages had their own row ID and no history reference.
            fixture.execute("""
                CREATE TABLE pending_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, recipient TEXT NOT NULL, sender TEXT NOT NULL,
                    group_id INTEGER NOT NULL DEFAULT 0, text TEXT NOT NULL, created_at INTEGER NOT NULL
                )
            """)
            fixture.execute("""
                INSERT INTO pending_messages (id, recipient, sender, group_id, text, created_at)
                SELECT id+10, recipient, sender, group_id, text, created_at FROM seeded.pending_messages
            """)

        backup = self.path / "before-upgrade.db"
        restored = self.path / "upgrade.db"
        self.database_tool("backup", legacy, backup)
        self.database_tool("restore", backup, restored)
        self.cfg["accounts_db"] = restored.name
        with self.server(), contextlib.ExitStack() as clients:
            bob = Client(self.address, self.tls)
            clients.callback(bob.close)
            token = bob.call(op="login", user="bob", password=PASSWORD)["token"]
            pending = bob.recv()
            self.assertEqual((pending["from"], pending["text"]), ("alice", TEXT))
            self.assertNotIn("id", pending)
            self.assertEqual(bob.call(op="friends", token=token)["friends"], ["alice"])
            self.assertIn(f"{room}:Legacy room", bob.call(op="groups", token=token)["groups"])
            history = bob.call(op="history", token=token, peer="alice")["messages"]
            self.assertEqual([(item["id"], item["text"]) for item in history], [(old_id, TEXT)])
            self.assertGreater(bob.call(op="send", token=token, to="alice", text="after upgrade")["message_id"],
                               old_id)

        with contextlib.closing(sqlite3.connect(backup)) as unchanged:
            columns = [row[1] for row in unchanged.execute("PRAGMA table_info(pending_messages)")]
            self.assertNotIn("message_id", columns)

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
