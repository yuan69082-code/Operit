"""Game snapshots and events share one revision and one device arbitration point."""
import http.client
import json
from pathlib import Path
import tempfile
import threading
import unittest
import uuid

from server import GAME_PAGE_LIMIT, GAME_PACKET_LIMIT, PROTOCOL, Server, Store, SyncError, encode


def packet(seq, actor=0, text="轮到你了", action="say"):
    return dict(state=dict(id="match", revision=seq, status="playing", position={"turn": 1},
                           step=3, at=seq),
                event=dict(seq=seq, actor=actor, type=action, text=text, at=seq, step=3, command=""))


class GameSyncTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "games.sqlite"
        self.now = 10.0
        self.store = Store(self.path, "subject")
        self.store.game_clock = lambda: self.now
        self.store.enroll("a", True)
        self.store.ready("a")
        self.store.enroll("b", False)

    def game(self, action, after=0, device="a", **args):
        return self.store.game(dict(device=device, action=action, after=after, **args))

    def test_reopening_on_same_phone_supersedes_prior_claim_and_other_phone_waits(self):
        a, reopened, b = [str(uuid.uuid4()) for _ in range(3)]
        self.assertTrue(self.game("claim", claim=a)["claimed"])
        self.assertFalse(self.game("claim", device="b", claim=b)["claimed"])
        self.assertTrue(self.game("claim", claim=reopened)["claimed"])
        for device, token in [("a", a), ("b", reopened), ("b", b)]:
            with self.assertRaisesRegex(SyncError, "game_changed"):
                self.game("commit", device=device, claim=token, packet=packet(1, actor=1))
        saved = self.game("commit", claim=reopened, packet=packet(1, actor=1))
        self.assertEqual(saved, dict(saved=True, revision=1))
        self.assertFalse(self.game("claim", after=0, claim=a)["claimed"])
        self.assertTrue(self.game("claim", after=1, device="b", claim=b)["claimed"])
        self.assertEqual(self.game("pull", device="b"), dict(packets=[packet(1, actor=1)], more=False))

    def test_closing_room_releases_only_its_current_game_call(self):
        old, fresh, peer = (str(uuid.uuid4()) for _ in range(3))
        self.game("claim", claim=old)
        self.game("claim", claim=fresh)
        self.assertFalse(self.game("release", claim=old)["released"])
        self.assertFalse(self.game("release", claim=fresh, device="b")["released"])
        self.assertTrue(self.game("release", claim=fresh)["released"])
        self.assertTrue(self.game("claim", claim=peer, device="b")["claimed"])

    def test_timeout_and_restart_expire_only_reservations(self):
        token = str(uuid.uuid4())
        self.game("commit", packet=packet(1))
        self.game("claim", 1, claim=token)
        self.now += 300
        with self.assertRaisesRegex(SyncError, "game_changed"):
            self.game("commit", 1, claim=token, packet=packet(2, actor=1))
        other = str(uuid.uuid4())
        self.assertTrue(self.game("claim", 1, device="b", claim=other)["claimed"])
        self.store = Store(self.path, "subject")
        with self.assertRaisesRegex(SyncError, "game_changed"):
            self.game("commit", 1, device="b", claim=other, packet=packet(2, actor=1))
        self.assertEqual(self.game("pull")["packets"], [packet(1)])
        self.assertTrue(self.game("claim", 1, claim=str(uuid.uuid4()))["claimed"])

    def test_pause_and_direct_actions_invalidate_inflight_inference(self):
        token = str(uuid.uuid4())
        self.game("claim", claim=token)
        pause = packet(1, action="pause")
        pause["state"]["status"] = "paused"
        self.game("commit", device="b", packet=pause)
        with self.assertRaisesRegex(SyncError, "game_changed"):
            self.game("commit", claim=token, packet=packet(1, actor=1))
        with self.assertRaisesRegex(SyncError, "game_changed"):
            self.game("commit", packet=pause)
        self.assertEqual(self.game("pull")["packets"], [pause])
        self.game("claim", 1, claim=token)
        self.game("commit", 1, device="b", packet=packet(2, actor=1, action="resume"))
        with self.assertRaisesRegex(SyncError, "game_changed"):
            self.game("commit", 2, claim=token, packet=packet(3, actor=1))

    def test_pull_is_ordered_and_bounded_by_count_and_bytes(self):
        for seq in range(1, 26):
            self.game("commit", seq - 1, packet=packet(seq))
        first = self.game("pull")
        self.assertEqual(first, dict(packets=[packet(i) for i in range(1, 25)], more=True))
        self.assertEqual(self.game("pull", 24), dict(packets=[packet(25)], more=False))
        for seq in range(26, 39):
            self.game("commit", seq - 1, packet=packet(seq, text="文" * 120000))
        page = self.game("pull", 25)
        self.assertLessEqual(len(encode(page).encode()), GAME_PAGE_LIMIT)
        self.assertTrue(page["more"])
        cursor = page["packets"][-1]["event"]["seq"]
        tail = self.game("pull", cursor)
        self.assertFalse(tail["more"])
        self.assertEqual([p["state"]["revision"] for p in page["packets"] + tail["packets"]],
                         list(range(26, 39)))

    def test_bad_cursors_shapes_and_unknown_devices_do_not_change_the_game(self):
        invalid = [
            dict(action="commit", packet=packet(2)),
            dict(action="claim", claim="invalid"),
            dict(action="pull", claim=str(uuid.uuid4())),
            dict(action="claim", claim=str(uuid.uuid4()), packet=packet(1)),
            dict(action="commit", packet=packet(1, actor=True)),
            dict(action="pull", after=-1), dict(action="pull", after=True)
        ]
        for request in invalid:
            with self.assertRaises(SyncError):
                self.game(**request)
        with self.assertRaisesRegex(SyncError, "unknown_device"):
            self.game("pull", device="stranger")
        with self.assertRaisesRegex(SyncError, "game_packet_too_large"):
            self.game("commit", packet=packet(1, text="a" * GAME_PACKET_LIMIT))
        for action in ("pull", "claim", "commit"):
            args = dict(claim=str(uuid.uuid4())) if action == "claim" else {}
            if action == "commit":
                args["packet"] = packet(2)
            with self.assertRaisesRegex(SyncError, "game_changed"):
                self.game(action, after=1, **args)
        self.assertEqual(self.game("pull"), dict(packets=[], more=False))

    def test_http_route_uses_enrolled_subject_and_advertises_version(self):
        token = "t" * 40
        server = Server(("127.0.0.1", 0), self.store, token)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()

        def request(body=None, subject="subject", bearer=token):
            conn = http.client.HTTPConnection(*server.server_address, timeout=5)
            try:
                headers = {"Authorization": "Bearer " + bearer, "X-Sync-Subject": subject,
                           "X-Sync-Protocol": str(PROTOCOL), "Content-Type": "application/json"}
                if body is None:
                    conn.request("GET", "/v1/health", headers=headers)
                else:
                    conn.request("POST", "/v1/game", encode(body).encode(), headers)
                response = conn.getresponse()
                return response.status, json.loads(response.read())
            finally:
                conn.close()

        try:
            self.assertEqual(request()[1]["game_protocol"], 1)
            invite = packet(1, action="minutes")
            invite["state"] = dict(id="", status="idle", revision=1, minutes=3)
            update = dict(action="commit", after=0, device="a", packet=invite)
            self.assertEqual(request(update, bearer="invalid")[0], 401)
            self.assertEqual(request(update, subject="other")[0], 403)
            self.assertEqual(request(update), (200, dict(saved=True, revision=1)))
            self.assertEqual(request(update), (409, dict(error="game_changed")))
            self.assertEqual(request(dict(action="pull", after=0, device="b")),
                             (200, dict(packets=[invite], more=False)))
        finally:
            server.shutdown()
            server.server_close()
            thread.join()
