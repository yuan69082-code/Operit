from pathlib import Path
import tempfile
import unittest

from server import Store, SyncError


class MemoryAuthorityTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.path = Path(self.directory.name) / 'sync.sqlite'
        self.store = Store(self.path, 'subject')
        self.store.enroll('old', True)
        self.store.ready('old')
        self.store.enroll('new', False)
        self.now = 10.0
        self.store.memory_clock = lambda: self.now

    def tearDown(self):
        self.directory.cleanup()

    def status(self, device):
        return self.store.memory_owner(device, 'status', None)

    def select(self, device):
        result = self.store.memory_owner(device, 'select', self.status(device)['generation'])
        return dict(generation=result['generation'], token=result['token'])

    def operation(self, id='one', kind='batch', key='batch', payload=None, base=0):
        return dict(id=id, kind=kind, key=key, payload=payload or dict(id='batch', day='2026-12-08', sources=[dict(id='source')], reply=dict(events=[dict(text='old evidence')], empty_sources=[])), base=base)

    def test_polling_never_selects_a_phone_and_expiry_only_stops_commits(self):
        initial = self.status('new')
        self.assertEqual(initial, dict(protocol=2, owner='unassigned', generation=initial['generation']))
        self.assertEqual(self.status('old'), initial)
        old = self.select('old')
        self.now += 80
        self.assertEqual(self.status('new'), dict(protocol=2, owner='other_device', generation=old['generation']))
        self.now += 10
        with self.assertRaisesRegex(SyncError, 'stale_memory_executor'):
            self.store.memory_commit('old', old, self.operation())
        self.now += 86400
        self.assertEqual(self.status('new')['owner'], 'other_device')
        renewed = self.status('old')
        self.assertEqual(renewed, dict(old, protocol=2, owner='this_device', valid_for_seconds=90))
        self.assertEqual(self.select('old'), old)
        self.store.memory_commit('old', old, self.operation())

    def test_switch_fences_the_offline_writer_and_its_late_pool_ack(self):
        old = self.select('old')
        self.store.memory_commit('old', old, self.operation())
        self.now += 100
        new = self.select('new')
        self.assertGreater(new['generation'], old['generation'])
        for kind in ('publication', 'draft', 'day', 'maintenance'):
            with self.assertRaisesRegex(SyncError, 'stale_memory_executor'):
                self.store.memory_commit('old', old, self.operation('late:' + kind, kind))
        records = self.store.memory_pull(0)['records']
        self.assertEqual(len(records), 1)
        self.store.memory_commit('new', new, self.operation('ack', 'draft', 'draft:1', dict(action='review', id='batch:0', details=dict(expected_version=1, decision='link'))))
        self.assertEqual(len(self.store.memory_pull(0)['records']), 2)
        with self.store.connect() as db:
            self.assertEqual(db.execute('SELECT count(*) FROM memory_quarantine').fetchone()[0], 4)

    def test_lost_ack_retries_the_same_commit_and_rejects_changed_content(self):
        lease = self.select('old')
        operation = self.operation()
        receipt = self.store.memory_commit('old', lease, operation)
        self.assertEqual(receipt, self.store.memory_commit('old', lease, operation))
        operation['payload']['reply']['events'][0]['text'] = 'different'
        with self.assertRaisesRegex(SyncError, 'memory_operation_changed'):
            self.store.memory_commit('old', lease, operation)
        self.assertEqual(len(self.store.memory_pull(0)['records']), 1)

    def test_source_coverage_cannot_be_collected_twice_after_takeover(self):
        old = self.select('old')
        self.store.memory_commit('old', old, self.operation())
        new = self.select('new')
        duplicate = self.operation('duplicate', key='second')
        duplicate['payload']['id'] = 'second'
        with self.assertRaisesRegex(SyncError, 'memory_source_already_collected'):
            self.store.memory_commit('new', new, duplicate)
        self.assertEqual(len(self.store.memory_pull(0)['records']), 1)

    def test_reacquiring_does_not_reauthorize_an_old_inflight_response(self):
        old = self.select('old')
        self.select('new')
        fresh = self.select('old')
        self.assertNotEqual(old, fresh)
        with self.assertRaisesRegex(SyncError, 'stale_memory_executor'):
            self.store.memory_commit('old', old, self.operation())
        self.store.memory_commit('old', fresh, self.operation())
        ack = self.operation('ack', 'draft', 'ack', dict(action='review', id='batch:0', details=dict(expected_version=1, decision='discard')))
        self.store.memory_commit('old', fresh, ack)
        stale = self.operation('other-ack', 'draft', 'other-ack', ack['payload'])
        with self.assertRaisesRegex(SyncError, 'memory_draft_version_changed'):
            self.store.memory_commit('old', fresh, stale)

    def test_restart_preserves_only_the_manual_choice_and_rejects_old_work(self):
        old = self.select('old')
        restored = Store(self.path, 'subject')
        restored.memory_clock = lambda: self.now
        self.assertEqual(restored.memory_owner('new', 'status', None)['owner'], 'other_device')
        fresh = restored.memory_owner('old', 'status', None)
        self.assertEqual(fresh['owner'], 'this_device')
        self.assertGreater(fresh['generation'], old['generation'])
        self.assertNotEqual(fresh['token'], old['token'])
        with self.assertRaisesRegex(SyncError, 'stale_memory_executor'):
            restored.memory_commit('old', old, self.operation())
        with self.assertRaisesRegex(SyncError, 'memory_owner_changed'):
            restored.memory_owner('new', 'release', old['generation'])
        lease = dict(generation=fresh['generation'], token=fresh['token'])
        with self.assertRaisesRegex(SyncError, 'invalid_request'):
            restored.memory_commit('old', lease, self.operation(kind='permissions'))
        restored.memory_commit('old', lease, self.operation())

    def test_upgrade_does_not_promote_the_old_automatic_lease_to_owner(self):
        # A protocol-1 database has a memory_lease but no explicit choice.
        with self.store.connect() as db:
            db.execute("DELETE FROM meta WHERE key='memory_owner'")
            db.execute("UPDATE memory_lease SET device='old',token='legacy',generation=7,expires=99999")
        self.store = Store(self.path, 'subject')
        self.assertEqual(self.status('old')['owner'], 'unassigned')
        self.assertEqual(self.status('new')['owner'], 'unassigned')
        self.select('new')
        self.store = Store(self.path, 'subject')
        self.assertEqual(self.status('new')['owner'], 'this_device')

    def test_release_from_either_phone_blocks_late_commits_and_delayed_owner_changes(self):
        old = self.select('old')
        op = self.operation()
        receipt = self.store.memory_commit('old', old, op)
        released = self.store.memory_owner('new', 'release', old['generation'])
        self.assertEqual(released, self.status('old'))
        self.assertEqual(released['owner'], 'unassigned')
        self.assertNotIn('token', released)
        self.assertEqual(self.store.memory_pull(0)['records'][0]['revision'], receipt['revision'])
        with self.assertRaisesRegex(SyncError, 'stale_memory_executor'):
            self.store.memory_commit('old', old, op)
        new = self.select('new')
        for action in ('select', 'release', 'rotate'):
            with self.assertRaisesRegex(SyncError, 'memory_owner_changed'):
                self.store.memory_owner('old', action, released['generation'])
        self.assertEqual(self.store.memory_commit('new', new, op), receipt)
        self.store.memory_owner('new', 'release', new['generation'])
        self.store = Store(self.path, 'subject')
        self.assertEqual(self.status('new')['owner'], 'unassigned')

    def test_only_current_owner_can_rotate_and_even_same_device_needs_the_new_token(self):
        old = self.select('old')
        with self.assertRaisesRegex(SyncError, 'memory_executor_elsewhere'):
            self.store.memory_owner('new', 'rotate', old['generation'])
        rotated = self.store.memory_owner('old', 'rotate', old['generation'])
        self.assertEqual(rotated['owner'], 'this_device')
        self.assertGreater(rotated['generation'], old['generation'])
        self.assertNotEqual(rotated['token'], old['token'])
        for token in (old['token'], '无效凭据', ''):
            with self.assertRaisesRegex(SyncError, 'stale_memory_executor'):
                self.store.memory_commit('old', dict(generation=rotated['generation'], token=token), self.operation())
        with self.assertRaisesRegex(SyncError, 'memory_owner_changed'):
            self.store.memory_owner('old', 'rotate', old['generation'])
        self.assertEqual(self.status('old'), rotated)
        self.store.memory_commit('old', dict(generation=rotated['generation'], token=rotated['token']), self.operation())

    def test_publication_version_and_title_are_checked_before_an_ack_is_saved(self):
        lease = self.select('old')
        payload = dict(uuid='memory:1', version=1, expected_version=0, request=dict(memory=dict(title='牛奶的经历')), sources=[])
        first = self.store.memory_commit('old', lease, self.operation(kind='publication', payload=payload))
        with self.assertRaisesRegex(SyncError, 'memory_record_version_changed'):
            self.store.memory_commit('old', lease, self.operation('stale', 'publication', 'stale', payload))
        payload = dict(payload, version=2, expected_version=1)
        second = self.store.memory_commit('old', lease, self.operation('next', 'publication', 'next', payload))
        self.assertGreater(second['revision'], first['revision'])
        self.assertEqual(len(self.store.memory_pull(0)['records']), 2)

    def test_cross_day_thread_update_is_fenced_versioned_and_replay_safe(self):
        lease = self.select('old')
        payload = dict(type='thread', id='budget', version=1, details=dict(expected_version=0), sources=[], carry_date='2026-12-09')
        operation = self.operation('thread:0', 'import', 'thread:0', payload)
        receipt = self.store.memory_commit('old', lease, operation)
        self.assertEqual(receipt, self.store.memory_commit('old', lease, operation))
        new = self.select('new')
        with self.assertRaisesRegex(SyncError, 'stale_memory_executor'):
            self.store.memory_commit('old', lease, self.operation('thread:1', 'import', 'thread:1', dict(payload, version=2, details=dict(expected_version=1))))
        self.store.memory_commit('new', new, self.operation('thread:1', 'import', 'thread:1', dict(payload, version=2, details=dict(expected_version=1))))
        with self.assertRaisesRegex(SyncError, 'memory_thread_version_changed'):
            self.store.memory_commit('new', new, self.operation('stale-thread', 'import', 'stale-thread', payload))
        self.assertEqual(2, len(self.store.memory_pull(0)['records']))

    def test_legacy_fragment_preserves_unknown_fields_without_execution_authority(self):
        lease = self.select('old')
        payload = dict(type='legacy', item='a'*64, category='original', seq=0, raw='{"old_payment":"completed","unknown":"preserved"}', origin='bucket:1', digest='b'*64, last=1)
        receipt = self.store.memory_commit('old', lease, self.operation('legacy:0', 'import', 'legacy:0', payload))
        self.assertEqual(payload, receipt['payload'])
        with self.assertRaisesRegex(SyncError, 'memory_legacy_schema'):
            self.store.memory_commit('old', lease, self.operation('bad', 'import', 'bad', dict(payload, permissions=['execute'])))


if __name__ == '__main__':
    unittest.main()
