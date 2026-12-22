import hashlib
import http.client
import json
from pathlib import Path
import tempfile
import threading
import unittest
import uuid

from server import Server, Store, SyncError, encode, PROTOCOL


def chat(title="New phone", key="chat-1"):
    return dict(id=key, title=title, createdAt=1, updatedAt=2, parentChatId=None, locked=0, pinned=0)


def message(text="hello", at=10, key="chat-1"):
    return dict(chatId=key, timestamp=at, sender="user", content=text, orderIndex=0, roleName="",
                selectedVariantIndex=0, provider="", modelName="", inputTokens=0, outputTokens=0,
                cachedInputTokens=0, sentAt=0, outputDurationMs=0, waitDurationMs=0, completedAt=0,
                displayMode="NORMAL", isFavorite=0)


def op(kind, key, payload, base=0, mode="edit"):
    return dict(id=str(uuid.uuid4()), kind=kind, key=key, base=base, mode=mode, payload=payload)


class SyncTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.store = Store(Path(self.directory.name) / "test.sqlite", "subject")
        self.store.enroll("new-phone", True)
        self.server = Server(("127.0.0.1", 0), self.store, "t" * 40)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown(); self.server.server_close(); self.thread.join()
        self.directory.cleanup()

    def request(self, method, path, data=None, token="t" * 40, subject="subject", protocol=str(PROTOCOL)):
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        body = encode(data).encode() if data is not None else None
        connection.request(method, path, body, {"Authorization": "Bearer " + token, "X-Sync-Subject": subject,
                            "X-Sync-Protocol": protocol, "Content-Type": "application/json"})
        response = connection.getresponse(); status = response.status; result = json.loads(response.read())
        connection.close(); return status, result

    def push(self, operations, device="new-phone"):
        if device != "new-phone":
            self.store.ready("new-phone")
            self.store.enroll(device, False)
        status, result = self.request("POST", "/v1/push", dict(device=device, operations=operations))
        self.assertEqual(status, 200, result)
        return result["results"]

    def seed(self):
        return self.push([op("chat", "chat-1", chat(), mode="seed"), op("message", "chat-1:10", message(), mode="seed")])

    def test_manual_memory_owner_protocol_requires_an_explicit_current_selection(self):
        self.assertEqual(self.request("GET", "/v1/health")[1]["memory_protocol"], 2)
        path = "/v1/memory/owner"
        query = dict(device="new-phone", action="status", expected_generation=None)
        status, state = self.request("POST", path, query)
        self.assertEqual(status, 200)
        self.assertEqual(state, dict(protocol=2, owner="unassigned", generation=state["generation"]))
        self.assertEqual(self.request("POST", path, dict(query, device="unknown"))[0], 403)
        for malformed in (dict(query, expected_generation=0), dict(query, action="select"),
                          dict(query, action="release", expected_generation=False),
                          dict(query, action="rotate", expected_generation=-1),
                          dict(query, action="lease"), dict(query, takeover=True),
                          dict(device="new-phone", action="status")):
            self.assertEqual(self.request("POST", path, malformed)[0], 400)
        select = dict(query, action="select", expected_generation=state["generation"])
        status, owner = self.request("POST", path, select)
        self.assertEqual(status, 200)
        self.assertEqual(owner["owner"], "this_device")
        self.assertEqual(owner["valid_for_seconds"], 90)
        self.assertEqual(self.request("POST", path, select), (409, {"error": "memory_owner_changed"}))
        self.store.ready("new-phone")
        self.store.enroll("old-phone", False)
        legacy = dict(device="old-phone", takeover=True, fence=None)
        self.assertEqual(self.request("POST", "/v1/memory/lease", legacy),
                         (426, {"error": "memory_manual_upgrade_required"}))
        self.assertEqual(self.request("POST", path, dict(query, device="old-phone")),
                         (200, dict(protocol=2, owner="other_device", generation=owner["generation"])))
        self.assertEqual(self.request("POST", path, query), (200, owner))
        self.assertEqual(self.request("GET", "/v1/memory/changes?after=0")[0], 200)
        self.assertEqual(self.seed()[0]["status"], "applied")

    def test_paired_extension_rows_keep_route_and_runner_separate(self):
        self.store.ready("new-phone")
        self.store.enroll("old-phone", False)

        def send(device, rows=(), after=0, finish=False):
            code, reply = self.request("POST", "/v1/companion", dict(device=device, domain="daily",
                                       after=after, finish=finish, rows=list(rows)))
            self.assertEqual(code, 200, reply)
            return reply

        def record(key, value, base=0):
            return dict(key=key, base=base, value=dict(owner="role", json=encode(value)))

        send("new-phone", [record("route", dict(hour=1))])
        send("new-phone", finish=True)
        keys = ["records-v1:" + name + ":key:" + str(i) for i in range(18)
                for name in ("work", "mind", "calls", "private", "wallet", "settings", "diagnostics")]
        rows = [record(key, dict(part=i)) for i, key in enumerate(keys)]
        send("new-phone", rows[:90])
        last = send("old-phone", rows[90:])
        self.assertEqual(last["accepted"], send("old-phone", rows[90:])["accepted"])
        page = send("old-phone")
        self.assertTrue(page["more"])
        tail = send("old-phone", after=page["records"][-1]["revision"])
        self.assertFalse(tail["more"])
        merged = page["records"] + tail["records"]
        self.assertEqual([row["key"] for row in merged], ["route"] + keys)
        self.assertEqual(send("old-phone", [record(keys[0], dict(part=-1))])["accepted"], [])
        self.assertEqual(send("new-phone", after=merged[-1]["revision"])["records"], [])

    def test_companion_offline_rejoin_and_stale_retry(self):
        self.store.ready("new-phone")
        self.store.enroll("old-phone", False)

        def exchange(device="new-phone", rows=None, finish=False, after=0, status=200, domain="calendar"):
            code, reply = self.request("POST", "/v1/companion", dict(device=device, domain=domain,
                                      after=after, finish=finish, rows=rows or []))
            self.assertEqual(code, status, reply)
            return reply

        exchange("old-phone", status=409)
        exchange("other", status=403)
        original = dict(key="plan", value={"title": "安排"}, base=0)
        first = exchange(rows=[original])["accepted"]
        self.assertEqual(first, exchange(rows=[original])["accepted"])
        exchange(finish=True)
        exchange("old-phone", finish=True, status=403)
        base = exchange("old-phone")["records"][0]["revision"]
        self.assertEqual(base, first[0]["revision"])
        exchange("old-phone", [dict(original, base=base, value={"progress": 1})])
        self.assertEqual([], exchange(rows=[dict(original, base=base, value={"progress": 2})])["accepted"])
        self.assertEqual(exchange(after=base)["records"][0]["value"], {"progress": 1})
        self.assertFalse(exchange(domain="daily")["ready"])
        self.assertEqual(self.store.pull(0)["records"], [])
        self.assertEqual(self.store.memory_pull(0)["records"], [])
        exchange(rows=[dict(original, base=base, value=None)], status=400)
        exchange(rows=[original, original], status=400)
        exchange(after=999999, status=409)
        exchange(domain="foreign", status=400)

    def test_companion_paging_delete_and_restart(self):
        def request(rows, after=0):
            return self.store.companion(dict(device="new-phone", domain="legacy", after=after, finish=False, rows=rows))
        request([dict(key=str(i), base=0, value={"text": str(i)}) for i in range(100)])
        request([dict(key="100", base=0, value={"text": "100"})])
        page = request([])
        self.assertTrue(page["more"])
        last = page["records"][-1]["revision"]
        request([dict(key="0", base=page["records"][0]["revision"], value=None)])
        self.store = Store(Path(self.directory.name) / "test.sqlite", "subject")
        tail = request([], last)
        self.assertFalse(tail["more"])
        self.assertEqual([r["key"] for r in tail["records"]], ["100", "0"])
        self.assertIsNone(tail["records"][1]["value"])
        self.assertEqual(request([dict(key="0", base=0, value={"text": "stale"})])["accepted"], [])

    def test_new_phone_history_old_phone_power_cycle_and_reverse(self):
        self.seed()
        first = self.store.pull(0)
        self.assertEqual([r["payload"]["content"] for r in first["records"] if r["kind"] == "message"], ["hello"])
        self.store.ready("new-phone"); self.store.enroll("old-phone", False)
        # New phone is off; old phone can append without the new phone's participation.
        self.push([op("message", "chat-1:20", message("old phone continued", 20))], "old-phone")
        # Reopen the same durable server DB and resume from the new phone's stored cursor.
        reopened = Store(self.store.path, "subject")
        catchup = reopened.pull(first["cursor"])
        self.assertEqual(catchup["records"][0]["payload"]["content"], "old phone continued")
        self.push([op("message", "chat-1:30", message("new phone returned", 30))])
        reverse = reopened.pull(catchup["cursor"])
        self.assertEqual(reverse["records"][0]["payload"]["content"], "new phone returned")
        self.assertEqual(reopened.pull(reverse["cursor"])["records"], [])

    def test_old_phone_may_not_enroll_before_initial_upload(self):
        status, data = self.request("POST", "/v1/enroll", dict(device="old-phone", first=False))
        self.assertEqual((status, data["error"]), (409, "first_phone_upload_pending"))
        self.seed(); self.store.ready("new-phone")
        self.assertEqual(self.request("POST", "/v1/enroll", dict(device="old-phone", first=False))[0], 200)

    def test_old_snapshot_never_overwrites_new_content(self):
        self.seed()
        stale = self.push([op("message", "chat-1:10", message("outdated"), mode="seed")], "old-phone")[0]
        self.assertEqual(stale["status"], "seed_conflict")
        self.assertEqual(stale["record"]["payload"]["content"], "hello")
        with self.store.connect() as db:
            self.assertEqual(json.loads(db.execute("SELECT local_payload FROM conflicts").fetchone()[0])["content"], "outdated")

    def test_same_initial_history_is_idempotent(self):
        self.seed()
        result = self.push([op("message", "chat-1:10", message(), mode="seed")], "old-phone")[0]
        self.assertEqual(result["status"], "existing")
        self.assertEqual(self.store.pull(0)["cursor"], 2)

    def test_acknowledgement_lost_retry_after_restart_does_not_duplicate(self):
        self.seed()
        change = op("message", "chat-1:20", message("offline outbox", 20))
        ack = self.push([change])[0]
        reopened = Store(self.store.path, "subject")
        self.assertEqual(reopened.push("new-phone", [change])[0], ack)
        self.assertEqual(reopened.pull(0)["cursor"], 3)

    def test_reused_operation_id_with_different_payload_is_rejected(self):
        operation = op("chat", "chat-1", chat())
        self.push([operation]); operation["payload"]["title"] = "different"
        self.assertEqual(self.request("POST", "/v1/push", dict(device="new-phone", operations=[operation]))[0], 409)

    def test_concurrent_edits_preserve_both_and_require_current_revision(self):
        self.seed()
        accepted = self.push([op("message", "chat-1:10", message("new edit"), 2)])[0]
        conflict = self.push([op("message", "chat-1:10", message("old edit"), 2)], "old-phone")[0]
        self.assertEqual(conflict["status"], "conflict")
        self.assertEqual(conflict["record"], accepted["record"])
        resolved = self.push([op("message", "chat-1:10", message("chosen edit"), accepted["record"]["revision"])])[0]
        self.assertEqual(resolved["status"], "applied")

    def test_delete_does_not_resurrect_on_old_seed(self):
        self.seed()
        self.push([op("message", "chat-1:10", None, 2)])
        result = self.push([op("message", "chat-1:10", message(), mode="seed")], "old-phone")[0]
        self.assertEqual(result["status"], "seed_conflict")
        self.assertIsNone(result["record"]["payload"])

    def test_chat_delete_tombstones_children_and_prevents_late_message(self):
        self.seed(); self.push([op("chat", "chat-1", None, 1)])
        changes = self.store.pull(2)["records"]
        self.assertEqual([r["kind"] for r in changes], ["message", "chat"])
        self.assertTrue(all(r["payload"] is None for r in changes))
        result = self.push([op("message", "chat-1:20", message("late", 20))], "old-phone")[0]
        self.assertEqual(result["status"], "parent_missing")

    def test_unenrolled_phone_cannot_bypass_initial_upload_order(self):
        status, data = self.request("POST", "/v1/push", dict(device="old-phone", operations=[op("chat", "chat-1", chat())]))
        self.assertEqual((status, data["error"]), (403, "device_not_enrolled"))
        self.assertEqual(self.store.pull(0)["records"], [])

    def test_message_delete_tombstones_retry_variants(self):
        self.seed()
        payload = message()
        for field in ("timestamp", "sender", "orderIndex", "selectedVariantIndex", "displayMode", "isFavorite"):
            payload.pop(field)
        payload.update(messageTimestamp=10, variantIndex=1)
        self.push([op("variant", "chat-1:10:1", payload)])
        self.push([op("message", "chat-1:10", None, 2)])
        changes = self.store.pull(3)["records"]
        self.assertEqual([r["kind"] for r in changes], ["variant", "message"])
        self.assertTrue(all(r["payload"] is None for r in changes))
        payload["variantIndex"] = 2
        late = self.push([op("variant", "chat-1:10:2", payload)], "old-phone")[0]
        self.assertEqual(late["status"], "parent_missing")

    def test_invalid_batch_is_atomic(self):
        good = op("chat", "chat-1", chat()); bad = op("message", "wrong-key", message())
        self.assertEqual(self.request("POST", "/v1/push", dict(device="new-phone", operations=[good, bad]))[0], 400)
        self.assertEqual(self.store.pull(0)["records"], [])

    def test_wrong_token_subject_and_version(self):
        self.assertEqual(self.request("GET", "/v1/health", token="no")[0], 401)
        self.assertEqual(self.request("GET", "/v1/health", subject="other")[0], 403)
        self.assertEqual(self.request("GET", "/v1/health", protocol="1")[0], 426)

    def test_unknown_schema_fields_are_not_silently_discarded(self):
        payload = chat(); payload["future_field"] = "keep me"
        status, result = self.request("POST", "/v1/push", dict(device="new-phone", operations=[op("chat", "chat-1", payload)]))
        self.assertEqual((status, result["error"]), (400, "unsupported_record_schema"))

    def test_pagination_and_invalid_restore_cursor(self):
        self.push([op("chat", "chat-1", chat())])
        for offset in (0, 32, 64):
            self.push([op("message", f"chat-1:{i+10}", message(str(i), i+10)) for i in range(offset, offset+32)])
        first = self.store.pull(0); second = self.store.pull(first["cursor"])
        self.assertEqual(len(first["records"])+len(second["records"]), 97)
        self.assertTrue(first["more"]); self.assertFalse(second["more"])
        with self.assertRaises(SyncError): self.store.pull(1000)

    def test_two_threads_same_operation_have_one_commit(self):
        self.seed(); operation = op("message", "chat-1:20", message("retry", 20))
        results = []
        threads = [threading.Thread(target=lambda: results.append(self.store.push("new-phone", [operation]))) for _ in range(4)]
        for worker in threads: worker.start()
        for worker in threads: worker.join()
        self.assertEqual(len(results), 4)
        self.assertTrue(all(item == results[0] for item in results))
        self.assertEqual(self.store.pull(0)["cursor"], 3)

    def test_empty_attachment_is_valid_and_does_not_block_history(self):
        digest = hashlib.sha256(b"").hexdigest()
        headers = {"Authorization": "Bearer " + "t"*40, "X-Sync-Subject": "subject", "X-Sync-Protocol": str(PROTOCOL)}
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        connection.request("PUT", "/v1/assets/" + digest, b"", headers)
        response = connection.getresponse(); self.assertEqual(response.status, 200); response.read(); connection.close()
        self.assertEqual((self.server.assets / digest).read_bytes(), b"")

    def test_attachment_bytes_roundtrip_and_hash_rejection(self):
        data = b"test image bytes"; digest = hashlib.sha256(data).hexdigest()
        headers = {"Authorization": "Bearer " + "t"*40, "X-Sync-Subject": "subject", "X-Sync-Protocol": str(PROTOCOL)}
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        connection.request("PUT", "/v1/assets/" + digest, data, headers)
        response = connection.getresponse(); self.assertEqual(response.status, 200); response.read(); connection.close()
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        connection.request("GET", "/v1/assets/" + digest, headers=headers)
        response = connection.getresponse(); self.assertEqual(response.read(), data); connection.close()
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        connection.request("PUT", "/v1/assets/" + "0"*64, data, headers)
        response = connection.getresponse(); self.assertEqual(response.status, 400); response.read(); connection.close()
        self.assertFalse((self.server.assets / ("0"*64)).exists())

    def test_message_group_preserves_distinct_and_identical_legacy_rows(self):
        grouped = message("first")
        grouped["duplicates"] = [message("second"), message("second")]
        self.push([op("chat", "chat-1", chat()), op("message", "chat-1:10", grouped)])
        reopened = Store(self.store.path, "subject")
        self.assertEqual(reopened.pull(0)["records"][1]["payload"], grouped)

    def test_old_group_seed_keeps_cloud_group_and_archives_every_old_row(self):
        newest = message("new primary"); newest["duplicates"] = [message("new sibling")]
        self.push([op("chat", "chat-1", chat()), op("message", "chat-1:10", newest)])
        old = message("old primary"); old["duplicates"] = [message("old sibling")]
        result = self.push([op("message", "chat-1:10", old, mode="seed")], "old-phone")[0]
        self.assertEqual((result["status"], result["record"]["payload"]), ("seed_conflict", newest))
        with self.store.connect() as db:
            self.assertEqual(json.loads(db.execute("SELECT local_payload FROM conflicts").fetchone()[0]), old)

    def test_group_rejects_cross_identity_nested_and_empty_siblings_atomically(self):
        invalid = [[], [message("wrong time", at=11)], [message("wrong chat", key="other")],
                   [dict(message(), duplicates=[message()])], "not an array"]
        for siblings in invalid:
            grouped = dict(message(), duplicates=siblings)
            status, _ = self.request("POST", "/v1/push", dict(device="new-phone", operations=[
                op("chat", "chat-1", chat()), op("message", "chat-1:10", grouped)]))
            self.assertEqual(status, 400)
            self.assertEqual(self.store.pull(0)["records"], [])

    def test_group_receipt_covers_sibling_edits_and_survives_restart(self):
        self.seed()
        grouped = dict(message(), duplicates=[message("sibling")])
        change = op("message", "chat-1:10", grouped, base=2)
        ack = self.push([change])[0]
        self.assertEqual(Store(self.store.path, "subject").push("new-phone", [change])[0], ack)
        grouped["duplicates"][0]["content"] = "different sibling"
        self.assertEqual(self.request("POST", "/v1/push", dict(device="new-phone", operations=[change]))[0], 409)

    def test_protocol_upgrade_keeps_existing_single_rows_and_rejects_older_clients(self):
        self.seed()
        before = self.store.pull(0)
        self.assertEqual(self.request("POST", "/v1/push", dict(device="new-phone", operations=[
            op("message", "chat-1:20", message("old client", at=20))]), protocol="1")[0], 426)
        self.assertEqual(Store(self.store.path, "subject").pull(0), before)


if __name__ == "__main__":
    unittest.main()
