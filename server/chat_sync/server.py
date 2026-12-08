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
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

PROTOCOL = 2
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
            """)
            db.execute("INSERT OR IGNORE INTO meta VALUES('subject',?)", (subject,))
            require(db.execute("SELECT value FROM meta WHERE key='subject'").fetchone()[0] == subject,
                    "database_subject_mismatch", 409)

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
            require(hmac.compare_digest(self.headers.get("Authorization", ""), "Bearer " + self.server.token), "unauthorized", 401)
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
                return self.reply(200, dict(protocol=PROTOCOL, subject=self.server.store.subject))
            if self.command == "GET" and url.path == "/v1/changes":
                query = parse_qs(url.query, strict_parsing=True)
                require(set(query) == {"after"} and len(query["after"]) == 1)
                return self.reply(200, self.server.store.pull(int(query["after"][0])))
            if self.command == "POST" and url.path in ("/v1/push", "/v1/enroll", "/v1/ready"):
                require(self.headers.get("Transfer-Encoding") is None)
                length = int(self.headers.get("Content-Length", "0"))
                require(0 < length <= MAX_BODY, "request_too_large", 413)
                require(self.headers.get("Content-Type", "").split(";")[0] == "application/json", "content_type", 415)
                data = self.rfile.read(length)
                require(len(data) == length)
                body = json.loads(data)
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
