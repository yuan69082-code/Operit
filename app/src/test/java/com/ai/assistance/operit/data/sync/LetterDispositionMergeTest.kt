package com.ai.assistance.operit.data.sync

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.companion.SurpriseSide
import com.ai.assistance.operit.core.companion.SurpriseStore
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LetterDispositionMergeTest {
    @Test fun twoOfflinePhonesSaveArchiveReleaseAndTombstoneThroughRealReplica(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val wire = object : CompanionWire {
            override suspend fun upload(digest: String, file: File): Unit = error("unexpected upload")
            override suspend fun download(digest: String, file: File): Unit = error("unexpected download")
            override suspend fun post(path: String, data: JSONObject): JSONObject = error("unexpected network")
        }
        val a = PrivateReplica(app, "first", wire, true)
        val b = PrivateReplica(app, "second", wire, false)
        val store = SurpriseStore(app)
        val sender = SurpriseSide.USER
        val recipient = SurpriseSide.ASSISTANT
        try {
            val sent = store.execute("first", sender, "create",
                JSONObject().put("kind", "letter").put("body", "synthetic-only"))
            val id = sent.getString("id")
            val key = "mail:$id"
            fun query() = JSONObject().put("id", id)
            fun change(role: String, side: SurpriseSide, action: String) {
                val version = store.execute(role, side, "get", query()).getString("expected_version")
                store.execute(role, side, action, query().put("expected_version", version))
            }
            suspend fun receive(target: PrivateReplica, packet: JSONObject) {
                val incoming = target.unpack(key, packet)
                val local = target.read(key)
                val decision = target.merge(key, null, local, incoming)
                target.applyIncoming(key, local?.toString(), decision.value, packet)
            }
            store.execute("first", recipient, "open", query())
            val opened = a.pack(key, requireNotNull(a.read(key)))
            receive(b, opened)
            change("first", sender, "delete")
            val oldDelete = a.pack(key, requireNotNull(a.read(key)))
            assertFalse(oldDelete.toString().contains("synthetic-only"))
            change("second", recipient, "collect")
            val kept = b.pack(key, requireNotNull(b.read(key)))
            receive(a, kept)
            receive(b, oldDelete)
            assertFalse(store.execute("first", sender, "get", query()).getBoolean("can_delete"))
            change("second", recipient, "uncollect")
            receive(b, oldDelete)
            receive(a, b.pack(key, requireNotNull(b.read(key))))
            change("first", sender, "delete")
            receive(b, a.pack(key, requireNotNull(a.read(key))))
            b.rescan()
            for (packet in listOf(opened, kept, oldDelete, opened)) receive(b, packet)
            assertTrue(key in b.keys())
            assertFalse(requireNotNull(b.read(key)).has("body"))
            for (side in listOf(sender, recipient)) {
                assertTrue(runCatching { SurpriseStore(app).execute("second", side, "get", query()) }.isFailure)
            }
        } finally {
            a.close()
            b.close()
        }
    }
}
