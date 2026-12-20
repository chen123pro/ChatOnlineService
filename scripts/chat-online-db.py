#!/usr/bin/env python3
"""Create or check standalone SQLite snapshots of a ChatOnlineService database."""

import argparse
import os
import sqlite3
import sys
import tempfile
import time
from contextlib import closing
from pathlib import Path


def open_readonly(path):
    path = path.resolve(strict=True)
    if not path.is_file():
        raise ValueError("the source database must be a regular file")
    return sqlite3.connect(f"{path.as_uri()}?mode=ro", uri=True, timeout=2)


def verify(connection):
    # The account table is also present in databases from before history was introduced.
    connection.execute("SELECT name, salt, hash, rounds FROM accounts LIMIT 0")
    if connection.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
        raise ValueError("SQLite integrity check failed")


def require_unused(destination):
    for suffix in ("", "-wal", "-shm", "-journal"):
        if os.path.lexists(f"{destination}{suffix}"):
            raise FileExistsError(f"destination or SQLite sidecar already exists: {destination}{suffix}")


def copy_snapshot(source, output):
    destination = output.parent.resolve(strict=True) / output.name
    require_unused(destination)
    fewest_pages_left = None
    last_progress = time.monotonic()

    def progress(status, remaining, _total):
        nonlocal fewest_pages_left, last_progress
        if status in (sqlite3.SQLITE_OK, sqlite3.SQLITE_DONE) and (
            fewest_pages_left is None or remaining < fewest_pages_left
        ):
            fewest_pages_left = remaining
            last_progress = time.monotonic()
        elif time.monotonic() - last_progress > 30:
            raise TimeoutError("SQLite backup did not make progress for 30 seconds")

    # Stage on the target filesystem so the completed file can be published without replacement.
    with tempfile.TemporaryDirectory(prefix=".chat-db-", dir=destination.parent) as staging:
        snapshot = Path(staging) / "snapshot.db"
        snapshot.touch(mode=0o600, exist_ok=False)
        with closing(open_readonly(source)) as live, closing(sqlite3.connect(snapshot)) as copy:
            live.backup(copy, pages=128, progress=progress, sleep=0.1)
            if copy.execute("PRAGMA journal_mode=DELETE").fetchone() != ("delete",):
                raise ValueError("could not make the snapshot independent of SQLite sidecars")
            verify(copy)
        require_unused(destination)
        os.link(snapshot, destination)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("verify", help="check an existing database without migrating it").add_argument(
        "source", type=Path
    )
    for name, help_text in (
        ("backup", "snapshot a running or stopped database"),
        ("restore", "prepare a verified restore at a new path"),
    ):
        command = commands.add_parser(name, help=help_text)
        command.add_argument("source", type=Path)
        command.add_argument("destination", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "verify":
            with closing(open_readonly(args.source)) as database:
                verify(database)
            print(f"Verified: {args.source}")
        else:
            copy_snapshot(args.source, args.destination)
            print(f"Verified snapshot saved: {args.destination}")
    except (OSError, sqlite3.Error, ValueError) as error:
        print(f"chat-online-db: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
