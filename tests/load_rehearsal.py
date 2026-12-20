"""Run a bounded load rehearsal against a disposable local chat-server."""

import argparse
import base64
import contextlib
import json
import math
import subprocess
import sys
import tempfile
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from local_service import Client, LocalService

PASSWORD = "temporary-rehearsal-password"
CAPABILITIES = ["account_sync", "idempotent_send", "attachments"]
CHUNK_BYTES = 3072


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def checked(response, operation, status="ok"):
    require(response.get("status") == status,
            f"{operation}: expected {status}, got {response.get('status')}")
    return response


class Peer:
    def __init__(self, name, client, register=False):
        self.name = name
        self.client = client
        if register:
            checked(client.call(op="register", user=name, password=PASSWORD), "register")
        login = checked(client.call(op="login", user=name, password=PASSWORD,
                                    capabilities=CAPABILITIES), "login")
        require(set(CAPABILITIES) <= set(login["capabilities"]), "server lacks rehearsal capabilities")
        self.token = login["token"]

    def call(self, op, status="ok", **fields):
        return checked(self.client.call(op=op, token=self.token, **fields), op, status)

    def send_message(self, op, text, **target):
        return self.call(op, "queued", text=text, client_msg_id=str(uuid.uuid4()), **target)["message_id"]


def timed(operation, *args, **kwargs):
    start = time.perf_counter()
    result = operation(*args, **kwargs)
    return result, time.perf_counter() - start


def record(report, stage, metric, operation):
    report["active_stage"] = stage
    (samples, details), elapsed = timed(operation)
    ordered = sorted(samples)
    report["scenarios"][stage] = {
        **details,
        "duration_seconds": round(elapsed, 6),
        "operations_per_second": round(len(ordered) / elapsed, 2),
        "latency": {
            "operation": metric,
            "samples": len(ordered),
            **{f"p{percent}_ms": round(1000 * ordered[math.ceil(len(ordered) * percent / 100) - 1], 3)
               for percent in (50, 95, 99)},
        },
    }
    del report["active_stage"]


def ping_after_idle(pool, peers):
    def ping(peer):
        return timed(peer.call, "ping")[1]

    return list(pool.map(ping, peers)), {"connected_clients": len(peers)}


def direct_messages(pool, peers, count):
    def exchange(index):
        peer, target = peers[index], peers[(index + 1) % len(peers)]
        source = peers[index - 1]
        sent, received, samples = [], [], []
        for sequence in range(count):
            message_id, latency = timed(peer.send_message, "send", f"direct {sequence}", to=target.name)
            sent.append(message_id)
            samples.append(latency)
            event = peer.client.recv()
            require((event["event"], event["from"], event["to"], event["text"]) ==
                    ("message", source.name, peer.name, f"direct {sequence}"),
                    f"private message mismatch for {peer.name}")
            received.append(event["id"])
        return sent, received, samples

    results = list(pool.map(exchange, range(len(peers))))
    ids = [message_id for sent, _, _ in results for message_id in sent]
    require(len(set(ids)) == len(ids), "different private sends returned the same ID")
    for index, (_, received, _) in enumerate(results):
        require(received == results[index - 1][0], f"private message IDs differ for {peers[index].name}")
    samples = [sample for _, _, times in results for sample in times]
    return samples, {"messages_sent": len(samples), "deliveries_verified": len(samples)}


def group_messages(pool, owner, members, room, count):
    def receive(member):
        ids = []
        for sequence in range(count):
            event = member.client.recv()
            require((event["event"], event["from"], event["group_id"], event["text"]) ==
                    ("group_message", owner.name, room, f"group {sequence}"),
                    f"group fan-out mismatch for {member.name}")
            ids.append(event["id"])
        return ids

    recipients = [pool.submit(receive, member) for member in members]
    sent, samples = [], []
    for sequence in range(count):
        message_id, latency = timed(owner.send_message, "group_send", f"group {sequence}", group_id=room)
        sent.append(message_id)
        samples.append(latency)
    require(sent == sorted(set(sent)), "group sends did not return distinct increasing IDs")
    for recipient in recipients:
        require(recipient.result() == sent, "group fan-out returned unexpected message IDs")
    return samples, {"messages_sent": count, "deliveries_verified": count * len(members)}


def transfer_attachment(owner, recipient, kibibytes):
    data = bytes(range(256)) * (4 * kibibytes)
    asset = str(uuid.uuid4())
    name = "rehearsal.bin"
    offsets = range(0, len(data), CHUNK_BYTES)
    samples = []
    for offset in offsets:
        encoded = base64.b64encode(data[offset:offset + CHUNK_BYTES]).decode("ascii")
        _, latency = timed(owner.call, "asset_put", asset_id=asset, name=name, size=len(data),
                           offset=offset, data=encoded)
        samples.append(latency)
    message_id = owner.send_message("send", name, to=recipient.name, asset_id=asset)
    event = recipient.client.recv()
    require(event["id"] == message_id and event["attachment"] == {"name": name, "size": len(data)},
            "attachment event does not match the upload")
    received = bytearray()
    for offset in offsets:
        part, latency = timed(recipient.call, "asset_get", message_id=message_id, offset=offset)
        received.extend(base64.b64decode(part["data"], validate=True))
        samples.append(latency)
    require(received == data, "downloaded attachment bytes differ")
    return samples, {"uploaded_bytes": len(data), "downloaded_bytes_verified": len(received)}


def build_offline_backlog(owner, members, room, count):
    # Snapshot each member's cursor before disconnecting; IDs are global, not per room.
    cursors = {}
    for member in members:
        cursor = 0
        while True:
            page = member.call("sync", after_cursor=cursor)
            require(not page["has_more"] or page["next_cursor"] > cursor, "initial sync did not advance")
            cursor = page["next_cursor"]
            if not page["has_more"]:
                break
        cursors[member.name] = cursor
        member.client.close()
    end = time.monotonic() + 5
    while True:
        presence = {friend["user"]: friend["online"] for friend in owner.call("friend_status")["friends"]}
        require(presence.keys() == cursors.keys(), "cannot verify every reconnecting member's presence")
        if not any(presence.values()):
            break
        require(time.monotonic() < end, "members did not go offline")
        time.sleep(.02)

    sent = [owner.send_message("group_send", f"offline {i}", group_id=room) for i in range(count)]
    return cursors, sent


def reconnect_and_sync(pool, service, owner, room, cursors, sent):
    def recover(name):
        with contextlib.closing(Client(service.address, service.tls)) as client:
            peer = Peer(name, client)
            cursor, pages, recovered = cursors[name], 0, []
            while True:
                page = peer.call("sync", after_cursor=cursor, limit=8)
                pages += 1
                for event in page["events"]:
                    sequence = len(recovered)
                    require((event["event"], event["from"], event["group_id"], event["text"]) ==
                            ("group_message", owner.name, room, f"offline {sequence}"),
                            f"unexpected sync event for {name}")
                    recovered.append(event["id"])
                if not page["has_more"]:
                    break
                require(page["next_cursor"] > cursor and len(recovered) < len(sent),
                        "sync cursor did not advance through the expected backlog")
                cursor = page["next_cursor"]
            require(recovered == sent, f"missing, duplicated or reordered recovery IDs for {name}")
            return pages

    results = list(pool.map(lambda name: timed(recover, name), cursors))
    return [elapsed for _, elapsed in results], {
        "reconnected_clients": len(cursors),
        "sync_pages": sum(pages for pages, _ in results),
        "messages_verified": len(sent) * len(cursors),
    }


def exercise(service, args, report):
    report["active_stage"] = "setup"
    with contextlib.ExitStack() as clients, ThreadPoolExecutor(max_workers=args.clients) as pool:
        peers = []
        for index in range(args.clients):
            client = clients.enter_context(contextlib.closing(Client(service.address, service.tls)))
            peers.append(Peer(f"load_{index}", client, register=True))
        owner, members = peers[0], peers[1:]
        room = owner.call("group_create", name="Release rehearsal")["group_id"]
        for member in members:
            owner.call("friend_add", user=member.name)
            owner.call("group_add", group_id=room, user=member.name)
            event = member.client.recv()
            require((event["event"], event["group_id"], event["member"]) == ("groups_changed", room, True),
                    "room membership did not propagate")

        time.sleep(args.idle_seconds)
        record(report, "idle", "ping round-trip", lambda: ping_after_idle(pool, peers))
        record(report, "private", "send acknowledgement", lambda: direct_messages(pool, peers, args.messages))
        record(report, "group", "send acknowledgement",
               lambda: group_messages(pool, owner, members, room, args.messages))
        record(report, "attachment", "upload/download chunk round-trip",
               lambda: transfer_attachment(owner, members[0], args.attachment_kib))
        report["active_stage"] = "prepare_offline_backlog"
        cursors, sent = build_offline_backlog(owner, members, room, args.messages)
        record(report, "reconnect", "TLS connect, login and complete sync",
               lambda: reconnect_and_sync(pool, service, owner, room, cursors, sent))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path, help="local chat-server executable")
    parser.add_argument("--clients", type=int, default=6, help="authenticated clients (2–8)")
    parser.add_argument("--messages", type=int, default=40, help="per-sender messages and offline backlog")
    parser.add_argument("--idle-seconds", type=int, default=1, help="wait before the concurrent ping probe")
    parser.add_argument("--attachment-kib", type=int, default=64, help="size of the round-trip attachment")
    args = parser.parse_args()
    # Two auth requests per initial peer and one per reconnect stay within the server's
    # single-address auth budget without changing or bypassing the production limits.
    for name, value, lower, upper in (
        ("clients", args.clients, 2, 8),
        ("messages", args.messages, 1, 500),
        ("idle-seconds", args.idle_seconds, 0, 30),
        ("attachment-kib", args.attachment_kib, 1, 512),
    ):
        if not lower <= value <= upper:
            parser.error(f"--{name} must be between {lower} and {upper}")

    report = {
        "parameters": {key: value for key, value in vars(args).items() if key != "binary"},
        "scenarios": {},
    }
    try:
        binary = args.binary.resolve(strict=True)
        with tempfile.TemporaryDirectory(prefix="chat-load-") as directory:
            service = LocalService(Path(directory), max_connections=2 * args.clients, log_level="info")
            with service.running(binary):
                exercise(service, args, report)
    except (OSError, RuntimeError, ValueError, KeyError, subprocess.SubprocessError) as error:
        report.update(status="failed", failed_stage=report.pop("active_stage", "fixture"), error=str(error))
    else:
        report["status"] = "passed"
    print(json.dumps(report, indent=2, ensure_ascii=True))
    return int(report["status"] != "passed")


if __name__ == "__main__":
    sys.exit(main())
