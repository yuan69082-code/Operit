"""Single-subject, revisioned chat sync. Run behind a TLS reverse proxy.

No model calls, timers for the subject, or app database file replication live here.
All mutations and their retry receipts commit together before HTTP acknowledgement.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import sqlite3
import time
import tempfile
import shutil
import secrets
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

PROTOCOL = 2
MEMORY_PROTOCOL = 2
MEMORY_VALID_SECONDS = 90
GAME_PROTOCOL = 1
GAME_CLAIM_SECONDS = 300
GAME_PACKET_LIMIT = 384 * 1024
GAME_PAGE_LIMIT = 4 * 1024 * 1024
MAX_BODY = 8 * 1024 * 1024
MAX_RECORD = 2 * 1024 * 1024
MAX_ASSET = 64 * 1024 * 1024
ID = re.compile(r"^[A-Za-z0-9_.:-]{1,240}$")


def encode(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)


class SyncError(Exception):
    def __init__(self, status, code):
        self.status, self.code = status, code
        super().__init__(code)


def require(condition, code="invalid_request", status=400):
    if not condition:
        raise SyncError(status, code)


class Store:
    def __init__(self, path, subject):
        require(bool(ID.fullmatch(subject)), "invalid_subject")
        self.path, self.subject = str(path), subject
        self.memory_clock = time.monotonic
        self.game_clock = time.monotonic
        with self.connect() as db:
            db.executescript("""
                PRAGMA journal_mode=WAL;
                CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS devices(id TEXT PRIMARY KEY);
                CREATE TABLE IF NOT EXISTS records(
                    kind TEXT NOT NULL, key TEXT NOT NULL, revision INTEGER NOT NULL,
                    payload TEXT, PRIMARY KEY(kind,key));
                CREATE TABLE IF NOT EXISTS events(
                    seq INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL,
                    key TEXT NOT NULL, payload TEXT);
                CREATE TABLE IF NOT EXISTS receipts(
                    device TEXT NOT NULL, op TEXT NOT NULL, digest TEXT NOT NULL,
                    result TEXT NOT NULL, PRIMARY KEY(device,op));
                CREATE TABLE IF NOT EXISTS conflicts(
                    device TEXT NOT NULL, op TEXT NOT NULL, kind TEXT NOT NULL,
                    key TEXT NOT NULL, local_payload TEXT, remote_payload TEXT,
                    created_at INTEGER NOT NULL, PRIMARY KEY(device,op));
                CREATE TABLE IF NOT EXISTS companion(
                    seq INTEGER PRIMARY KEY AUTOINCREMENT,domain TEXT NOT NULL,
                    key TEXT NOT NULL,value TEXT NOT NULL,UNIQUE(domain,key));
                CREATE INDEX IF NOT EXISTS companion_pull ON companion(domain,seq);
                CREATE TABLE IF NOT EXISTS game_packets(
                    seq INTEGER PRIMARY KEY, packet TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS game_claim(
                    singleton INTEGER PRIMARY KEY CHECK(singleton=1), revision INTEGER NOT NULL,
                    device TEXT NOT NULL, reservation TEXT NOT NULL, expires REAL NOT NULL);
                CREATE TABLE IF NOT EXISTS memory_lease(
                    singleton INTEGER PRIMARY KEY CHECK(singleton=1), device TEXT NOT NULL,
                    generation INTEGER NOT NULL, token TEXT NOT NULL, expires REAL NOT NULL);
                CREATE TABLE IF NOT EXISTS memory_events(
                    seq INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL,
                    key TEXT NOT NULL, payload TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS memory_records(
                    kind TEXT NOT NULL,key TEXT NOT NULL,revision INTEGER NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(kind,key));
                CREATE TABLE IF NOT EXISTS memory_receipts(
                    id TEXT PRIMARY KEY,digest TEXT NOT NULL,result TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS memory_source_coverage(id TEXT PRIMARY KEY,batch TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS memory_threads(id TEXT PRIMARY KEY,version INTEGER NOT NULL);
                CREATE TABLE IF NOT EXISTS memory_drafts(id TEXT PRIMARY KEY,version INTEGER NOT NULL,state TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS memory_heads(uuid TEXT PRIMARY KEY,version INTEGER NOT NULL,title TEXT NOT NULL UNIQUE);
                CREATE TABLE IF NOT EXISTS memory_quarantine(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,device TEXT NOT NULL,generation INTEGER NOT NULL,reason TEXT NOT NULL,payload TEXT NOT NULL);
            """)
            db.execute("INSERT OR IGNORE INTO meta VALUES('subject',?)", (subject,))
            require(db.execute("SELECT value FROM meta WHERE key='subject'").fetchone()[0] == subject,
                    "database_subject_mismatch", 409)
            # Reservations use this process's monotonic clock. A restart can
            # invalidate a running inference, but never drops a saved turn.
            db.execute("DELETE FROM game_claim")
            db.execute("INSERT OR IGNORE INTO memory_lease VALUES(1,'',0,'',0)")
            # The pre-v2 lease was won by polling. Never infer a manual selection
            # from it. Keep the choice, but invalidate in-flight work on restart.
            db.execute("INSERT OR IGNORE INTO meta VALUES('memory_owner','')")
            db.execute("""UPDATE memory_lease SET device=(SELECT value FROM meta WHERE key='memory_owner'),
                       generation=max(generation+1,?),token=?,expires=0 WHERE singleton=1""",
                       (time.time_ns() // 1000, secrets.token_hex(32)))

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.path, timeout=15)
        try:
            db.row_factory = sqlite3.Row
            db.execute("PRAGMA synchronous=FULL")
            with db:
                yield db
        finally:
            db.close()

    @staticmethod
    def record(row):
        return dict(kind=row["kind"], key=row["key"], revision=row["revision"],
                    payload=json.loads(row["payload"]) if row["payload"] is not None else None)

    def validate(self, op):
        require(isinstance(op, dict))
        require(set(op) == {"id", "kind", "key", "base", "mode", "payload"})
        require(isinstance(op["id"], str) and bool(ID.fullmatch(op["id"])))
        require(op["kind"] in ("chat", "message", "variant"))
        require(isinstance(op["key"], str) and bool(ID.fullmatch(op["key"])))
        require(type(op["base"]) is int and op["base"] >= 0)
        require(op["mode"] in ("seed", "edit"))
        payload = op["payload"]
        require(payload is None or isinstance(payload, dict))
        require(len(encode(payload).encode()) <= MAX_RECORD, "record_too_large", 413)
        if payload is None:
            require(op["mode"] != "seed", "seed_cannot_delete")
            return
        # Strict protocol prevents a client from dropping unknown schema fields on update.
        common = {"content", "roleName", "provider", "modelName", "inputTokens", "outputTokens",
                  "cachedInputTokens", "sentAt", "outputDurationMs", "waitDurationMs", "completedAt"}
        fields = {
            "chat": {"id", "title", "createdAt", "updatedAt", "parentChatId", "locked", "pinned"},
            "message": common | {"chatId", "timestamp", "sender", "orderIndex", "selectedVariantIndex", "displayMode", "isFavorite"},
            "variant": common | {"chatId", "messageTimestamp", "variantIndex"},
        }
        duplicates = payload.get("duplicates")
        if "duplicates" in payload:
            require(op["kind"] == "message" and isinstance(duplicates, list) and len(duplicates) > 0,
                    "invalid_message_group")
        require(set(payload) - ({"duplicates"} if "duplicates" in payload else set()) == fields[op["kind"]],
                "unsupported_record_schema")
        strings = {"id", "title", "chatId", "content", "sender", "roleName", "provider", "modelName", "displayMode"}
        for key, value in payload.items():
            if key == "duplicates":
                continue
            if key == "parentChatId":
                require(value is None or isinstance(value, str))
            elif key in strings:
                require(isinstance(value, str), "invalid_field_type")
            else:
                require(type(value) is int and -(2**63) < value < 2**63, "invalid_field_type")
        if op["kind"] == "chat":
            require(op["key"] == payload["id"])
        else:
            timestamp = payload["timestamp"] if op["kind"] == "message" else payload["messageTimestamp"]
            expected = payload["chatId"] + ":" + str(timestamp)
            if op["kind"] == "variant":
                require(payload["variantIndex"] > 0)
                expected += ":" + str(payload["variantIndex"])
            require(op["key"] == expected)
        if duplicates is not None:
            for sibling in duplicates:
                # A group is one level only and every row must keep the exact same identity.
                require(isinstance(sibling, dict) and "duplicates" not in sibling, "invalid_message_group")
                self.validate(dict(op, payload=sibling))

    def push(self, device, operations):
        require(isinstance(device, str) and bool(ID.fullmatch(device)))
        require(isinstance(operations, list) and 0 < len(operations) <= 32)
        for operation in operations:
            self.validate(operation)
        results = []
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            require(db.execute("SELECT 1 FROM devices WHERE id=?", (device,)).fetchone() is not None,
                    "device_not_enrolled", 403)
            for op in operations:
                digest = hashlib.sha256(encode(op).encode()).hexdigest()
                prior = db.execute("SELECT * FROM receipts WHERE device=? AND op=?", (device, op["id"])).fetchone()
                if prior:
                    require(prior["digest"] == digest, "operation_id_reused", 409)
                    results.append(json.loads(prior["result"]))
                    continue
                row = db.execute("SELECT * FROM records WHERE kind=? AND key=?", (op["kind"], op["key"])).fetchone()
                revision = row["revision"] if row else 0
                payload = None if op["payload"] is None else encode(op["payload"])
                status = "applied"
                # Seed may never overwrite a newer device, including a retained tombstone.
                if row and op["mode"] == "seed":
                    status = "existing" if row["payload"] == payload else "seed_conflict"
                elif revision != op["base"]:
                    status = "conflict"
                elif op["kind"] != "chat" and op["payload"] is not None:
                    parent = db.execute("SELECT payload FROM records WHERE kind='chat' AND key=?",
                                        (op["payload"]["chatId"],)).fetchone()
                    if parent is None or parent[0] is None:
                        status = "parent_missing"
                    if op["kind"] == "variant":
                        message_key = op["payload"]["chatId"] + ":" + str(op["payload"]["messageTimestamp"])
                        parent_message = db.execute("SELECT payload FROM records WHERE kind='message' AND key=?", (message_key,)).fetchone()
                        if parent_message is None or parent_message[0] is None:
                            status = "parent_missing"
                if status == "applied":
                    if op["kind"] in ("chat", "message") and payload is None:
                        prefix = op["key"] + ":"
                        child_kind = "kind!='chat'" if op["kind"] == "chat" else "kind='variant'"
                        children = db.execute(f"SELECT kind,key FROM records WHERE {child_kind} AND substr(key,1,?)=? AND payload IS NOT NULL",
                                              (len(prefix), prefix)).fetchall()
                        for child in children:
                            deleted = db.execute("INSERT INTO events(kind,key,payload) VALUES(?,?,NULL)", (child["kind"], child["key"]))
                            db.execute("UPDATE records SET revision=?,payload=NULL WHERE kind=? AND key=?", (deleted.lastrowid, child["kind"], child["key"]))
                    cursor = db.execute("INSERT INTO events(kind,key,payload) VALUES(?,?,?)", (op["kind"], op["key"], payload))
                    revision = cursor.lastrowid
                    db.execute("INSERT OR REPLACE INTO records VALUES(?,?,?,?)", (op["kind"], op["key"], revision, payload))
                    row = db.execute("SELECT * FROM records WHERE kind=? AND key=?", (op["kind"], op["key"])).fetchone()
                elif status in ("conflict", "seed_conflict", "parent_missing"):
                    db.execute("INSERT INTO conflicts VALUES(?,?,?,?,?,?,?)", (device, op["id"], op["kind"], op["key"],
                               payload, row["payload"] if row else None, int(time.time())))
                result = dict(id=op["id"], status=status, record=self.record(row) if row else
                              dict(kind=op["kind"], key=op["key"], revision=0, payload=None))
                db.execute("INSERT INTO receipts VALUES(?,?,?,?)", (device, op["id"], digest, encode(result)))
                results.append(result)
        return results

    def enroll(self, device, first):
        require(isinstance(device, str) and bool(ID.fullmatch(device)) and type(first) is bool)
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            origin = db.execute("SELECT value FROM meta WHERE key='origin'").fetchone()
            if first:
                require(origin is None or origin[0] == device, "first_phone_already_bound", 409)
                db.execute("INSERT OR IGNORE INTO meta VALUES('origin',?)", (device,))
            else:
                ready = db.execute("SELECT value FROM meta WHERE key='ready'").fetchone()
                require(ready is not None and ready[0] == '1', "first_phone_upload_pending", 409)
            db.execute("INSERT OR IGNORE INTO devices VALUES(?)", (device,))
        return dict(enrolled=True)

    def ready(self, device):
        with self.connect() as db:
            origin = db.execute("SELECT value FROM meta WHERE key='origin'").fetchone()
            require(origin is not None and origin[0] == device, "not_first_phone", 403)
            db.execute("INSERT OR REPLACE INTO meta VALUES('ready','1')")
        return dict(ready=True)

    def pull(self, after, limit=64):
        require(type(after) is int and after >= 0)
        with self.connect() as db:
            high = db.execute("SELECT COALESCE(MAX(seq),0) FROM events").fetchone()[0]
            require(after <= high, "server_history_rewound", 409)
            rows = db.execute("SELECT seq AS revision,kind,key,payload FROM events WHERE seq>? ORDER BY seq LIMIT ?", (after, limit))
            records, size = [], 0
            for row in rows:
                record = self.record(row)
                size += len(encode(record).encode())
                if records and size > 4 * 1024 * 1024:
                    break
                records.append(record)
            cursor = records[-1]["revision"] if records else after
            return dict(records=records, cursor=cursor, more=cursor < high)

    def companion(self, body):
        """Only current versions are needed for catch-up. Tombstones also get a fresh cursor."""
        require(isinstance(body, dict) and set(body) == {"device", "domain", "after", "finish", "rows"})
        device, domain, after, finish, rows = (body[k] for k in ("device", "domain", "after", "finish", "rows"))
        require(isinstance(device, str) and ID.fullmatch(device))
        require(domain in ("study", "calendar", "state", "daily", "legacy"))
        require(type(after) is int and 0 <= after < 2**63 and type(finish) is bool)
        require(isinstance(rows, list) and len(rows) <= 100 and not (rows and finish))
        seen = set()
        for row in rows:
            require(isinstance(row, dict) and set(row) == {"key", "base", "value"})
            key, base, value = row["key"], row["base"], row["value"]
            require(isinstance(key, str) and 0 < len(key) <= 1024 and "\x00" not in key and key not in seen)
            seen.add(key)
            require(type(base) is int and 0 <= base < 2**63)
            require((value is None and base > 0 and domain == "legacy") or isinstance(value, dict))
            require(len(encode(value).encode()) <= MAX_RECORD, "record_too_large", 413)

        with self.connect() as db:
            if rows or finish:
                db.execute("BEGIN IMMEDIATE")
            else:
                db.execute("BEGIN")
            require(db.execute("SELECT 1 FROM devices WHERE id=?", (device,)).fetchone(), "device_not_enrolled", 403)
            owner = db.execute("SELECT 1 FROM meta WHERE key='origin' AND value=?", (device,)).fetchone()
            marker = "companion_ready:" + domain
            ready = bool(db.execute("SELECT 1 FROM meta WHERE key=?", (marker,)).fetchone())
            require(owner or ready, "companion_seed_pending", 409)
            require(not finish or owner, "not_first_phone", 403)
            high = db.execute("SELECT coalesce(max(seq),0) FROM companion WHERE domain=?", (domain,)).fetchone()[0]
            require(after <= high, "companion_cursor_ahead", 409)
            accepted = []
            for row in rows:
                key, base, value = row["key"], row["base"], encode(row["value"])
                old = db.execute("SELECT seq,value FROM companion WHERE domain=? AND key=?", (domain, key)).fetchone()
                if old and old[1] == value:
                    revision = old[0]
                elif (old[0] if old else 0) == base:
                    revision = db.execute("INSERT OR REPLACE INTO companion(domain,key,value) VALUES(?,?,?)",
                                          (domain, key, value)).lastrowid
                else:
                    # Never overwrite the other phone. Its newer row appears in the next pull.
                    continue
                accepted.append(dict(key=key, revision=revision))
            if finish:
                db.execute("INSERT OR IGNORE INTO meta VALUES(?,'1')", (marker,))
                ready = True
            if rows or finish:
                return dict(accepted=accepted, ready=ready)
            records, size, more = [], 0, False
            for seq, key, value in db.execute("SELECT seq,key,value FROM companion WHERE domain=? AND seq>? ORDER BY seq LIMIT 101",
                                               (domain, after)):
                size += len(key.encode()) + len(value.encode()) + 100
                if len(records) == 100 or size > MAX_BODY // 2:
                    more = True
                    break
                records.append(dict(key=key, revision=seq, value=json.loads(value)))
            return dict(records=records, ready=ready, more=more)

    @staticmethod
    def game_packet(packet, seq, reserved):
        require(isinstance(packet, dict) and set(packet) == {"state", "event"})
        state, event = packet["state"], packet["event"]
        require(isinstance(state, dict) and isinstance(event, dict))
        require(type(state.get("revision")) is int and state["revision"] == seq)
        require(type(event.get("seq")) is int and event["seq"] == seq)
        require(isinstance(state.get("id"), str) and (state["id"] == "" or ID.fullmatch(state["id"])))
        require(state.get("status") in ("idle", "invited", "playing", "paused", "ended"))
        if state["status"] in ("playing", "paused") or "position" in state:
            require(isinstance(state.get("position"), dict))
        require(type(event.get("actor")) is int and event["actor"] in (0, 1))
        require(not reserved or event["actor"] == 1)
        require(isinstance(event.get("type"), str) and ID.fullmatch(event["type"]))
        require(isinstance(event.get("text"), str))
        for key in ("at", "step"):
            require(type(event.get(key)) is int and 0 <= event[key] < 2**63)
            if key in state:
                require(type(state[key]) is int and state[key] == event[key])
        encoded = encode(packet)
        require(len(encoded.encode()) <= GAME_PACKET_LIMIT, "game_packet_too_large", 413)
        return encoded

    def game(self, body):
        fields = {"device", "after", "action"}
        require(isinstance(body, dict) and fields <= set(body))
        device, after, action = body["device"], body["after"], body["action"]
        require(isinstance(device, str) and ID.fullmatch(device))
        require(type(after) is int and 0 <= after < 2**63)
        require(action in ("pull", "claim", "commit", "release"))
        if action == "commit":
            fields.add("packet")
        if action in ("claim", "release") or (action == "commit" and "claim" in body):
            fields.add("claim")
            require(isinstance(body.get("claim"), str) and re.fullmatch(
                r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", body["claim"], re.I))
        require(set(body) == fields)
        with self.connect() as db:
            # One subject owns one ordered stream, including invitations,
            # conversation, rematches and changes to the wake interval.
            db.execute("BEGIN" if action == "pull" else "BEGIN IMMEDIATE")
            require(db.execute("SELECT 1 FROM devices WHERE id=?", (device,)).fetchone() is not None,
                    "unknown_device", 403)
            high = db.execute("SELECT COALESCE(MAX(seq),0) FROM game_packets").fetchone()[0]
            require(after <= high, "game_changed", 409)
            if action == "pull":
                packets, cursor = [], after
                size = len(encode(dict(packets=[], more=False)).encode())
                for seq, packet in db.execute(
                        "SELECT seq,packet FROM game_packets WHERE seq>? ORDER BY seq LIMIT 24", (after,)):
                    size += len(packet.encode()) + int(bool(packets))
                    if size > GAME_PAGE_LIMIT:
                        break
                    packets.append(json.loads(packet))
                    cursor = seq
                return dict(packets=packets, more=cursor < high)
            now = self.game_clock()
            pending = db.execute("SELECT * FROM game_claim WHERE singleton=1").fetchone()
            active = pending is not None and pending["revision"] == high and pending["expires"] > now
            matches = active and pending["device"] == device and pending["reservation"] == body.get("claim")
            if action == "release":
                if matches and after == high:
                    db.execute("DELETE FROM game_claim")
                    return dict(released=True)
                return dict(released=False)
            if action == "claim":
                if after != high or (active and pending["device"] != device):
                    return dict(claimed=False)
                if matches:
                    return dict(claimed=True)
                # Reopening the room on the same phone supersedes its canceled
                # call. A different phone still waits for expiry or a commit.
                db.execute("INSERT OR REPLACE INTO game_claim VALUES(1,?,?,?,?)",
                           (high, device, body["claim"], now + GAME_CLAIM_SECONDS))
                return dict(claimed=True)
            # Pausing or taking another direct action supersedes a pending
            # model reply. That reply cannot be replayed on a newer position.
            require(after == high and ("claim" not in body or matches), "game_changed", 409)
            packet = self.game_packet(body["packet"], high + 1, "claim" in body)
            db.execute("INSERT INTO game_packets VALUES(?,?)", (high + 1, packet))
            db.execute("DELETE FROM game_claim")
            return dict(saved=True, revision=high + 1)

    def memory_owner(self, device, action, expected_generation):
        require(isinstance(device, str) and bool(ID.fullmatch(device)))
        require(action in ("status", "select", "release", "rotate"))
        if action == "status":
            require(expected_generation is None)
        else:
            require(type(expected_generation) is int and expected_generation >= 0)
        with self.connect() as db:
            # Serialize manual changes with publication and check the generation
            # the user saw, so delayed requests cannot undo a later choice.
            db.execute("BEGIN IMMEDIATE")
            require(db.execute("SELECT 1 FROM devices WHERE id=?", (device,)).fetchone() is not None, "unknown_device", 403)
            old = db.execute("SELECT * FROM memory_lease WHERE singleton=1").fetchone()
            owner, generation, token = old["device"], old["generation"], old["token"]
            if action != "status":
                require(expected_generation == generation, "memory_owner_changed", 409)
                if action == "rotate":
                    require(owner == device, "memory_executor_elsewhere", 409)
                elif action == "select":
                    owner = device
                elif action == "release":
                    owner = ""
                if owner != old["device"] or action == "rotate":
                    generation += 1
                    token = secrets.token_hex(32)
                    db.execute("UPDATE meta SET value=? WHERE key='memory_owner'", (owner,))
                    db.execute("UPDATE memory_lease SET device=?,generation=?,token=?,expires=0 WHERE singleton=1",
                               (owner, generation, token))
            role = "this_device" if owner == device else "other_device" if owner else "unassigned"
            result = dict(protocol=MEMORY_PROTOCOL, owner=role, generation=generation)
            if owner == device:
                # Only this phone can renew. Expiry stops writes without changing
                # the selection, even if the other phone polls for hours.
                db.execute("UPDATE memory_lease SET expires=? WHERE singleton=1",
                           (self.memory_clock() + MEMORY_VALID_SECONDS,))
                result.update(token=token, valid_for_seconds=MEMORY_VALID_SECONDS)
            return result

    @staticmethod
    def valid_memory_fence(lease, device, fence, now):
        return (isinstance(fence, dict) and set(fence) == {"generation", "token"}
                and type(fence["generation"]) is int and isinstance(fence["token"], str)
                and fence["token"].isascii() and lease["device"] == device and lease["generation"] == fence["generation"]
                and hmac.compare_digest(lease["token"], fence["token"]) and lease["expires"] > now)

    def memory_commit(self, device, fence, operation):
        require(isinstance(device, str) and bool(ID.fullmatch(device)))
        require(isinstance(fence, dict) and set(fence) == {"generation", "token"}
                and type(fence["generation"]) is int and 0 <= fence["generation"] < 2**63
                and isinstance(fence["token"], str))
        require(isinstance(operation, dict) and set(operation) == {"id", "kind", "key", "base", "payload"})
        require(all(isinstance(operation[k], str) and bool(ID.fullmatch(operation[k])) for k in ("id", "key")))
        require(operation["kind"] in ("batch", "publication", "draft", "day", "maintenance", "interaction", "import"))
        require(type(operation["base"]) is int and operation["base"] >= 0 and isinstance(operation["payload"], dict))
        encoded = encode(operation)
        require(len(encoded.encode()) <= 384 * 1024, "memory_batch_too_large", 413)
        digest = hashlib.sha256(encoded.encode()).hexdigest()
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            lease = db.execute("SELECT * FROM memory_lease WHERE singleton=1").fetchone()
            if not self.valid_memory_fence(lease, device, fence, self.memory_clock()):
                db.execute("INSERT INTO memory_quarantine(device,generation,reason,payload) VALUES(?,?,?,?)",
                           (str(device)[:240], fence.get("generation", -1) if isinstance(fence, dict) else -1, "stale_memory_executor", encoded))
                db.execute("DELETE FROM memory_quarantine WHERE id NOT IN (SELECT id FROM memory_quarantine ORDER BY id DESC LIMIT 20)")
                db.commit()
                raise SyncError(409, "stale_memory_executor")
            previous = db.execute("SELECT digest,result FROM memory_receipts WHERE id=?", (operation["id"],)).fetchone()
            if previous:
                require(previous["digest"] == digest, "memory_operation_changed", 409)
                return json.loads(previous["result"])
            current = db.execute("SELECT revision FROM memory_records WHERE kind=? AND key=?", (operation["kind"], operation["key"])).fetchone()
            require(operation["base"] == (current[0] if current else 0), "memory_version_changed", 409)
            payload = operation["payload"]
            if operation["kind"] == "import":
                require(payload.get("type") in ("thread", "legacy"), "memory_import_schema")
                if payload["type"] == "thread":
                    require(isinstance(payload.get("id"), str) and 1 <= len(payload["id"]) <= 160)
                    require(type(payload.get("version")) is int and isinstance(payload.get("details"), dict))
                    require(isinstance(payload.get("sources"), list) and len(payload["sources"]) <= 12)
                    previous_thread = db.execute("SELECT version FROM memory_threads WHERE id=?", (payload["id"],)).fetchone()
                    previous_version = previous_thread["version"] if previous_thread else 0
                    require(payload["version"] == previous_version + 1 and payload["details"].get("expected_version") == previous_version, "memory_thread_version_changed", 409)
                    db.execute("INSERT OR REPLACE INTO memory_threads VALUES(?,?)", (payload["id"], payload["version"]))
                else:
                    require(set(payload) == {"type", "item", "category", "seq", "raw", "origin", "digest", "last"}, "memory_legacy_schema")
                    require(isinstance(payload["item"], str) and len(payload["item"]) == 64)
                    require(payload["category"] in ("original", "properties", "links", "mapping"))
                    require(type(payload["seq"]) is int and payload["seq"] >= 0)
                    require(isinstance(payload["raw"], str) and len(payload["raw"]) <= 4000)
                    require(isinstance(payload["origin"], str) and len(payload["origin"]) <= 4000)
                    require(type(payload["last"]) is int and payload["last"] in (0, 1))
                    require(isinstance(payload["digest"], str) and len(payload["digest"]) == 64)
            if operation["kind"] == "batch":
                require(set(payload) == {"id", "day", "sources", "reply"}, "memory_batch_schema")
                require(isinstance(payload["sources"], list) and 1 <= len(payload["sources"]) <= 4)
                require(isinstance(payload["reply"], dict) and isinstance(payload["reply"].get("events"), list))
                require(len(payload["reply"]["events"]) <= 12)
                for source in payload["sources"]:
                    require(isinstance(source, dict) and isinstance(source.get("id"), str))
                    prior = db.execute("SELECT batch FROM memory_source_coverage WHERE id=?", (source["id"],)).fetchone()
                    require(prior is None, "memory_source_already_collected", 409)
                    db.execute("INSERT INTO memory_source_coverage VALUES(?,?)", (source["id"], payload["id"]))
                for i, _ in enumerate(payload["reply"]["events"]):
                    db.execute("INSERT INTO memory_drafts VALUES(?,1,'pending')", (str(payload["id"]) + ":" + str(i),))
            if operation["kind"] == "draft":
                require(set(payload) == {"action", "id", "details"} and payload["action"] in ("review", "edit"), "memory_draft_schema")
                details = payload["details"]
                require(isinstance(details, dict) and type(details.get("expected_version")) is int)
                previous_draft = db.execute("SELECT version,state FROM memory_drafts WHERE id=?", (payload["id"],)).fetchone()
                require(previous_draft is not None and previous_draft["version"] == details["expected_version"], "memory_draft_version_changed", 409)
                require(previous_draft["state"] in ("pending", "defer"), "memory_draft_already_handled", 409)
                state = "pending" if payload["action"] == "edit" else details.get("decision")
                require(state in ("pending", "publish", "link", "discard", "defer"))
                db.execute("UPDATE memory_drafts SET version=version+1,state=? WHERE id=?", (state, payload["id"]))
            if operation["kind"] == "publication":
                require(set(payload) == {"uuid", "version", "expected_version", "request", "sources"}, "memory_publication_schema")
                require(isinstance(payload["uuid"], str) and bool(ID.fullmatch(payload["uuid"])))
                require(type(payload["version"]) is int and type(payload["expected_version"]) is int)
                require(isinstance(payload["request"], dict) and isinstance(payload["sources"], list) and len(payload["sources"]) <= 12)
                memory = payload["request"].get("memory")
                require(isinstance(memory, dict) and isinstance(memory.get("title"), str) and 0 < len(memory["title"]) <= 160)
                head = db.execute("SELECT version FROM memory_heads WHERE uuid=?", (payload["uuid"],)).fetchone()
                version = head[0] if head else 0
                require(payload["expected_version"] == version and payload["version"] == version + 1, "memory_record_version_changed", 409)
                other = db.execute("SELECT uuid FROM memory_heads WHERE title=? AND uuid!=?", (memory["title"], payload["uuid"])).fetchone()
                require(other is None, "memory_title_already_exists", 409)
                db.execute("INSERT INTO memory_heads(uuid,version,title) VALUES(?,?,?) ON CONFLICT(uuid) DO UPDATE SET version=excluded.version,title=excluded.title",
                           (payload["uuid"], payload["version"], memory["title"]))
            body = encode(payload)
            revision = db.execute("INSERT INTO memory_events(kind,key,payload) VALUES(?,?,?)", (operation["kind"], operation["key"], body)).lastrowid
            db.execute("INSERT OR REPLACE INTO memory_records VALUES(?,?,?,?)", (operation["kind"], operation["key"], revision, body))
            result = dict(saved=True, revision=revision, kind=operation["kind"], key=operation["key"], payload=payload)
            db.execute("INSERT INTO memory_receipts VALUES(?,?,?)", (operation["id"], digest, encode(result)))
        return result

    def memory_pull(self, after):
        require(type(after) is int and after >= 0)
        with self.connect() as db:
            high = db.execute("SELECT COALESCE(MAX(seq),0) FROM memory_events").fetchone()[0]
            require(after <= high, "memory_history_rewound", 409)
            records, size = [], 0
            for row in db.execute("SELECT seq,kind,key,payload FROM memory_events WHERE seq>? ORDER BY seq LIMIT 12", (after,)):
                value = dict(revision=row["seq"], kind=row["kind"], key=row["key"], payload=json.loads(row["payload"]))
                size += len(encode(value).encode())
                if records and size > 1024 * 1024:
                    break
                records.append(value)
            cursor = records[-1]["revision"] if records else after
            return dict(records=records, cursor=cursor, more=cursor < high, protocol=1)


class Server(ThreadingHTTPServer):
    daemon_threads = True
    def __init__(self, address, store, token):
        require(len(token) >= 32, "token_too_short")
        self.store, self.token = store, token
        self.assets = Path(store.path).parent / "assets"
        self.assets.mkdir(exist_ok=True)
        super().__init__(address, Handler)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def setup(self):
        super().setup()
        self.connection.settimeout(30)

    def log_message(self, fmt, *args):
        # Never log URLs, bearer credentials, payloads, or chat identifiers.
        pass

    def reply(self, status, value):
        data = encode(value).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)
        self.close_connection = True

    def handle_request(self):
        try:
            require(hmac.compare_digest(self.headers.get("Authorization", "").encode(), ("Bearer " + self.server.token).encode()), "unauthorized", 401)
            require(self.headers.get("X-Sync-Protocol") == str(PROTOCOL), "protocol_mismatch", 426)
            require(self.headers.get("X-Sync-Subject") == self.server.store.subject, "subject_mismatch", 403)
            url = urlsplit(self.path)
            if url.path.startswith("/v1/assets/"):
                digest = url.path.removeprefix("/v1/assets/")
                require(bool(re.fullmatch("[a-f0-9]{64}", digest)))
                path = self.server.assets / digest
                if self.command == "GET":
                    require(path.is_file(), "asset_not_found", 404)
                    self.send_response(200)
                    self.send_header("Content-Type", "application/octet-stream")
                    self.send_header("Content-Length", str(path.stat().st_size))
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    with path.open("rb") as stream:
                        shutil.copyfileobj(stream, self.wfile, 65536)
                    self.close_connection = True
                    return
                if self.command == "PUT":
                    length = int(self.headers.get("Content-Length", "0"))
                    require(0 <= length <= MAX_ASSET, "asset_too_large", 413)
                    require(shutil.disk_usage(self.server.assets).free > length + 512 * 1024 * 1024, "storage_full", 507)
                    hasher = hashlib.sha256()
                    temporary = None
                    try:
                        with tempfile.NamedTemporaryFile(dir=self.server.assets, delete=False) as target:
                            temporary = Path(target.name)
                            remaining = length
                            while remaining:
                                block = self.rfile.read(min(65536, remaining))
                                require(bool(block), "incomplete_asset")
                                remaining -= len(block); hasher.update(block); target.write(block)
                            target.flush(); os.fsync(target.fileno())
                        require(hmac.compare_digest(hasher.hexdigest(), digest), "asset_hash_mismatch")
                        os.replace(temporary, path)
                    finally:
                        if temporary is not None:
                            temporary.unlink(missing_ok=True)
                    return self.reply(200, dict(stored=True))
            if self.command == "GET" and url.path == "/v1/health":
                return self.reply(200, dict(protocol=PROTOCOL, subject=self.server.store.subject,
                                            memory_protocol=MEMORY_PROTOCOL, companion_protocol=1,
                                            game_protocol=GAME_PROTOCOL))
            if self.command == "GET" and url.path == "/v1/memory/changes":
                query = parse_qs(url.query, strict_parsing=True)
                require(set(query) == {"after"} and len(query["after"]) == 1)
                return self.reply(200, self.server.store.memory_pull(int(query["after"][0])))
            if self.command == "GET" and url.path == "/v1/changes":
                query = parse_qs(url.query, strict_parsing=True)
                require(set(query) == {"after"} and len(query["after"]) == 1)
                return self.reply(200, self.server.store.pull(int(query["after"][0])))
            if self.command == "POST" and url.path in ("/v1/companion", "/v1/game", "/v1/push", "/v1/enroll", "/v1/ready", "/v1/memory/lease", "/v1/memory/owner", "/v1/memory/commit"):
                require(self.headers.get("Transfer-Encoding") is None)
                length = int(self.headers.get("Content-Length", "0"))
                require(0 < length <= MAX_BODY, "request_too_large", 413)
                require(self.headers.get("Content-Type", "").split(";")[0] == "application/json", "content_type", 415)
                data = self.rfile.read(length)
                require(len(data) == length)
                body = json.loads(data)
                if url.path == "/v1/game":
                    return self.reply(200, self.server.store.game(body))
                if url.path == "/v1/companion":
                    return self.reply(200, self.server.store.companion(body))
                if url.path == "/v1/memory/lease":
                    raise SyncError(426, "memory_manual_upgrade_required")
                if url.path == "/v1/memory/owner":
                    require(isinstance(body, dict) and set(body) == {"device", "action", "expected_generation"})
                    return self.reply(200, self.server.store.memory_owner(body["device"], body["action"], body["expected_generation"]))
                if url.path == "/v1/memory/commit":
                    require(isinstance(body, dict) and set(body) == {"device", "fence", "operation"})
                    return self.reply(200, self.server.store.memory_commit(body["device"], body["fence"], body["operation"]))
                if url.path == "/v1/enroll":
                    require(isinstance(body, dict) and set(body) == {"device", "first"})
                    return self.reply(200, self.server.store.enroll(body["device"], body["first"]))
                if url.path == "/v1/ready":
                    require(isinstance(body, dict) and set(body) == {"device"})
                    return self.reply(200, self.server.store.ready(body["device"]))
                require(isinstance(body, dict) and set(body) == {"device", "operations"})
                return self.reply(200, dict(results=self.server.store.push(body["device"], body["operations"])))
            raise SyncError(404, "not_found")
        except SyncError as error:
            self.reply(error.status, dict(error=error.code))
        except (ValueError, TypeError, KeyError, UnicodeError):
            self.reply(400, dict(error="invalid_request"))
        except (sqlite3.Error, OSError):
            self.reply(503, dict(error="storage_unavailable"))

    do_GET = handle_request
    do_POST = handle_request
    do_PUT = handle_request


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--data", required=True)
    parser.add_argument("--secrets", required=True, help="Private JSON file with subject and token")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    os.umask(0o077)
    secrets = json.loads(Path(args.secrets).read_text())
    directory = Path(args.data)
    directory.mkdir(parents=True, exist_ok=True)
    Server(("127.0.0.1", args.port), Store(directory / "sync.sqlite3", secrets["subject"]), secrets["token"]).serve_forever()


if __name__ == "__main__":
    main()
