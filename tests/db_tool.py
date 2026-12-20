"""Exercise the installed backup command against isolated SQLite files."""

import os
import sqlite3
import stat
import subprocess
import sys
import tempfile
import unittest
from contextlib import closing
from pathlib import Path

DB_TOOL = Path(__file__).resolve().parents[1] / "scripts" / "chat-online-db.py"


class DatabaseToolTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name)
        self.source = self.path / "live # 'service'.db"
        self.backup = self.path / "snapshot.db"

    def tool(self, *args):
        return subprocess.run(
            [sys.executable, DB_TOOL, *args], capture_output=True, text=True, timeout=15
        )

    def create_account_table(self, writer):
        writer.execute("CREATE TABLE accounts (name TEXT, salt BLOB, hash BLOB, rounds INTEGER)")

    def test_online_wal_backup_and_restore(self):
        with closing(sqlite3.connect(self.source)) as writer:
            self.assertEqual(writer.execute("PRAGMA journal_mode=WAL").fetchone(), ("wal",))
            writer.execute("PRAGMA wal_autocheckpoint=0")
            self.create_account_table(writer)
            writer.execute("INSERT INTO accounts (name) VALUES ('existing')")
            writer.commit()
            writer.execute("INSERT INTO accounts (name) VALUES ('uncommitted')")
            self.assertTrue(Path(f"{self.source}-wal").exists())
            copied = self.tool("backup", self.source, self.backup)
            self.assertEqual(copied.returncode, 0, copied.stderr)
            writer.rollback()
            writer.execute("INSERT INTO accounts (name) VALUES ('after_backup')")
            writer.commit()

        restored = self.path / "restored.db"
        copied = self.tool("restore", self.backup, restored)
        self.assertEqual(copied.returncode, 0, copied.stderr)
        if os.name != "nt":
            self.assertEqual(stat.S_IMODE(restored.stat().st_mode), 0o600)
        self.assertFalse(Path(f"{restored}-wal").exists())
        with closing(sqlite3.connect(restored)) as reader:
            self.assertEqual(reader.execute("PRAGMA journal_mode").fetchone(), ("delete",))
            self.assertEqual(reader.execute("SELECT name FROM accounts").fetchall(), [("existing",)])
        verified = self.tool("verify", restored)
        self.assertEqual(verified.returncode, 0, verified.stderr)

    def test_destination_and_sidecars_are_never_replaced(self):
        with closing(sqlite3.connect(self.source)) as writer:
            self.create_account_table(writer)
        for suffix in ("", "-wal", "-shm", "-journal"):
            with self.subTest(suffix=suffix):
                protected = self.path / f"snapshot.db{suffix}"
                protected.write_bytes(b"leave untouched")
                result = self.tool("restore", self.source, self.backup)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(protected.read_bytes(), b"leave untouched")
                protected.unlink()
                self.assertFalse(self.backup.exists())

    def test_missing_corrupt_and_unrelated_sources_publish_nothing(self):
        self.assertNotEqual(self.tool("backup", self.source, self.backup).returncode, 0)
        self.assertFalse(self.source.exists())
        self.source.write_bytes(b"not a database" * 100)
        self.assertNotEqual(self.tool("restore", self.source, self.backup).returncode, 0)
        self.source.unlink()
        with closing(sqlite3.connect(self.source)) as writer:
            writer.execute("CREATE TABLE unrelated (id INTEGER)")
        self.assertNotEqual(self.tool("backup", self.source, self.backup).returncode, 0)
        self.assertFalse(self.backup.exists())
        self.assertEqual(list(self.path.glob(".chat-db-*")), [])


if __name__ == "__main__":
    unittest.main()
