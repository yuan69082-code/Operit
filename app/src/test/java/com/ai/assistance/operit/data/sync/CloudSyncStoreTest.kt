package com.ai.assistance.operit.data.sync

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CloudSyncStoreTest {
    private lateinit var database: AppDatabase
    private lateinit var store: CloudSyncStore
    private val name = "sync-${UUID.randomUUID()}.db"
    private var sequence = 0L
    private val db get() = database.openHelper.writableDatabase

    @Before fun open() {
        database = Room.databaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java, name).allowMainThreadQueries().build()
        store = CloudSyncStore(db); store.install()
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private fun chat(id: String = "chat", role: String = "role") = runBlocking {
        database.chatDao().insertChat(ChatEntity(id = id, title = "conversation", characterCardId = role))
    }
    private fun message(text: String = "new phone history", at: Long = 10L, chat: String = "chat") = runBlocking {
        database.messageDao().insertMessage(MessageEntity(chatId = chat, sender = "user", content = text, timestamp = at, orderIndex = 0))
    }
    private fun acknowledge(p: CloudSyncStore.Pending, status: String = "applied", payload: Any = p.operation.get("payload")): JSONObject {
        val record = JSONObject().put("kind", p.operation.getString("kind")).put("key", p.operation.getString("key"))
            .put("revision", ++sequence).put("payload", payload)
        store.acknowledge(p, JSONObject().put("id", p.operation.getString("id")).put("status", status).put("record", record))
        return record
    }
    private fun drain() { while (true) { val pending = store.prepare() ?: return; acknowledge(pending) } }
    private fun text(at: Long = 10L): String? = db.query("SELECT content FROM messages WHERE timestamp=?", arrayOf(at)).use { if (it.moveToFirst()) it.getString(0) else null }

    @Test fun existingNewPhoneHistoryIsSeededWithoutDeletingAnything() {
        chat(); message(); chat("other", "another"); message("private", 12, "other")
        store.bind("role", "subject", "new-phone")
        assertEquals(2, store.pendingCount())
        val first = requireNotNull(store.prepare())
        assertEquals("chat", first.operation.getString("kind")); assertEquals("seed", first.operation.getString("mode"))
        acknowledge(first)
        val second = requireNotNull(store.prepare())
        assertEquals("new phone history", second.operation.getJSONObject("payload").getString("content"))
        acknowledge(second)
        assertEquals("private", text(12)); assertEquals(0, store.pendingCount())
    }

    @Test fun disabledFeatureDoesNotCaptureOrAlterNormalChat() {
        chat(); message()
        assertEquals(0, store.pendingCount()); assertEquals("new phone history", text())
    }

    @Test fun writesAndJournalRollbackTogether() {
        chat(); message("committed"); store.bind("role", "subject", "device"); drain()
        db.beginTransaction()
        try { db.execSQL("UPDATE messages SET content='uncommitted' WHERE timestamp=10") } finally { db.endTransaction() }
        assertEquals("committed", text()); assertEquals(0, store.pendingCount())
    }

    @Test fun preparedOperationSurvivesProcessRestartWithSameIdAndPayload() {
        chat(); message(); store.bind("role", "subject", "device")
        acknowledge(requireNotNull(store.prepare()))
        val pending = requireNotNull(store.prepare())
        database.close(); open()
        val resumed = requireNotNull(store.prepare())
        assertEquals(pending.operation.toString(), resumed.operation.toString())
        acknowledge(resumed); assertEquals(0, store.pendingCount()); assertEquals("new phone history", text())
    }

    @Test fun editsDuringNetworkRequestRemainQueuedAfterAcknowledgement() {
        chat(); message(); store.bind("role", "subject", "device")
        acknowledge(requireNotNull(store.prepare()))
        val inflight = requireNotNull(store.prepare())
        db.execSQL("UPDATE messages SET content='edited while request pending' WHERE timestamp=10")
        val ack = acknowledge(inflight)
        val next = requireNotNull(store.prepare())
        assertNotEquals(inflight.operation.getString("id"), next.operation.getString("id"))
        assertEquals(ack.getLong("revision"), next.operation.getLong("base"))
        assertEquals("edit", next.operation.getString("mode"))
        assertEquals("edited while request pending", next.operation.getJSONObject("payload").getString("content"))
    }

    @Test fun oldPhoneSeedKeepsNewCloudVersionAndArchivesOldCopy() {
        chat(); message("old copy"); store.bind("role", "subject", "old-phone")
        acknowledge(requireNotNull(store.prepare()))
        val pending = requireNotNull(store.prepare())
        val newest = JSONObject(pending.operation.getJSONObject("payload").toString()).put("content", "new phone latest")
        acknowledge(pending, "seed_conflict", newest)
        assertEquals("new phone latest", text()); assertEquals(0, store.pendingCount())
        db.query("SELECT payload FROM cloud_sync_archive").use { assertTrue(it.moveToFirst()); assertTrue(it.getString(0).contains("old copy")) }
    }

    @Test fun seedConflictDoesNotOverwriteEditMadeWhileSeedWasInFlight() {
        chat(); message("old copy"); store.bind("role", "subject", "device")
        acknowledge(requireNotNull(store.prepare()))
        val pending = requireNotNull(store.prepare())
        db.execSQL("UPDATE messages SET content='just edited' WHERE timestamp=10")
        acknowledge(pending, "seed_conflict", JSONObject(pending.operation.getJSONObject("payload").toString()).put("content", "cloud"))
        assertEquals("just edited", text()); assertEquals(1, store.conflicts().size)
        assertNull(store.prepare())
    }

    @Test fun remoteReceiveAndCursorCommitTogetherWithoutEcho() {
        chat(); store.bind("role", "subject", "device"); drain()
        message("wire fixture"); val pending = requireNotNull(store.prepare())
        val payload = pending.operation.getJSONObject("payload")
        acknowledge(pending)
        val remote = JSONObject().put("kind", "message").put("key", "chat:20").put("revision", 3)
            .put("payload", JSONObject(payload.toString()).put("timestamp", 20).put("content", "from other phone"))
        val page = JSONObject().put("records", JSONArray().put(remote)).put("cursor", 3)
        val changed = store.receive(page)
        assertEquals(setOf("chat"), changed); assertEquals("from other phone", text(20)); assertEquals(3L, store.cursor())
        assertEquals(0, store.pendingCount())
    }

    @Test fun invalidRemotePageCannotAdvanceCursorOrPartiallyApply() {
        chat(); message(); store.bind("role", "subject", "device")
        acknowledge(requireNotNull(store.prepare())); val pending = requireNotNull(store.prepare()); acknowledge(pending)
        val valid = JSONObject().put("kind", "message").put("key", "chat:20").put("revision", 3)
            .put("payload", JSONObject(pending.operation.getJSONObject("payload").toString()).put("timestamp", 20))
        val bad = JSONObject(valid.toString()).put("revision", 4).put("kind", "future_kind")
        assertThrows(IllegalArgumentException::class.java) {
            store.receive(JSONObject().put("records", JSONArray().put(valid).put(bad)).put("cursor", 4))
        }
        assertNull(text(20)); assertEquals(0L, store.cursor())
    }

    @Test fun remoteConflictRetainsLocalUntilExplicitChoice() {
        chat(); message(); store.bind("role", "subject", "device")
        acknowledge(requireNotNull(store.prepare())); val pending = requireNotNull(store.prepare()); acknowledge(pending)
        db.execSQL("UPDATE messages SET content='local edit' WHERE timestamp=10")
        val remote = JSONObject().put("kind", "message").put("key", "chat:10").put("revision", 3)
            .put("payload", JSONObject(pending.operation.getJSONObject("payload").toString()).put("content", "cloud edit"))
        store.receive(JSONObject().put("records", JSONArray().put(remote)).put("cursor", 3))
        assertEquals("local edit", text()); assertEquals(1, store.conflicts().size)
        store.resolve("message", "chat:10", false)
        assertEquals("cloud edit", text()); assertEquals(0, store.pendingCount()); assertTrue(store.conflicts().isEmpty())
    }

    @Test fun receivingChatDeleteDoesNotCascadeOverUnsentLocalMessage() {
        chat(); store.bind("role", "subject", "device"); drain(); message("unsent")
        val deletion = JSONObject().put("kind", "chat").put("key", "chat").put("revision", 2).put("payload", JSONObject.NULL)
        store.receive(JSONObject().put("records", JSONArray().put(deletion)).put("cursor", 2))
        assertEquals("unsent", text()); assertEquals(1, store.conflicts().size)
    }

    @Test fun copiedDatabaseMayBindANewInstallationWithoutReusingDeviceIdentity() {
        chat(); message(); store.bind("role", "subject", "original-device")
        val pending = requireNotNull(store.prepare())
        store.bind("role", "subject", "different-installation", replaceDevice = true)
        assertEquals("different-installation", store.binding()!!.getString("device"))
        assertEquals(pending.operation.toString(), store.prepare()!!.operation.toString())
        assertEquals("new phone history", text())
    }

    @Test fun resolvingConflictDiscardsObsoletePreparedRequestAndExportsPreservedCopy() {
        chat(); message(); store.bind("role", "subject", "device"); drain()
        db.execSQL("UPDATE messages SET content='local pending' WHERE timestamp=10")
        val pending = requireNotNull(store.prepare())
        val remote = JSONObject().put("kind", "message").put("key", "chat:10").put("revision", 3)
            .put("payload", JSONObject(pending.operation.getJSONObject("payload").toString()).put("content", "cloud edit"))
        store.receive(JSONObject().put("records", JSONArray().put(remote)).put("cursor", 3))
        store.resolve("message", "chat:10", false)
        assertNull(store.prepare()); assertEquals("cloud edit", text())
        val export = java.io.StringWriter(); store.exportArchive(export)
        assertTrue(export.toString().contains("local pending"))
        assertFalse(export.toString().contains("token"))
    }

    @Test fun mismatchedRemoteIdentityCannotWriteToADifferentChat() {
        chat(); message(); store.bind("role", "subject", "device")
        acknowledge(requireNotNull(store.prepare())); val pending = requireNotNull(store.prepare()); acknowledge(pending)
        val remote = JSONObject().put("kind", "message").put("key", "chat:20").put("revision", 3)
            .put("payload", JSONObject(pending.operation.getJSONObject("payload").toString()).put("chatId", "other").put("timestamp", 20))
        assertThrows(IllegalArgumentException::class.java) {
            store.receive(JSONObject().put("records", JSONArray().put(remote)).put("cursor", 3))
        }
        assertEquals(0L, store.cursor()); assertNull(text(20))
    }

    @Test fun sameSubjectCannotBindToAnotherAssistantByAccident() {
        chat(); store.bind("role", "subject", "device")
        assertThrows(IllegalArgumentException::class.java) { store.bind("other-role", "subject", "device") }
        assertEquals("role", store.binding()!!.getString("role"))
    }

    @Test fun aLiteralAssetUriInChatTextDoesNotBecomeANetworkAttachment() = runBlocking {
        val literal = "I mentioned operit-sync-asset://" + "0".repeat(64)
        val record = JSONObject().put("payload", JSONObject().put("content", literal))
        val context = RuntimeEnvironment.getApplication()
        // Unreachable endpoint proves plain text cannot accidentally cause a download request.
        val client = SyncTransport(JSONObject().put("endpoint", "http://127.0.0.1:1")
            .put("subject", "test").put("token", "t".repeat(40)))
        assertEquals(literal, CloudSyncAssets(context).decode(record, client).getJSONObject("payload").getString("content"))
    }

    @Test fun retryVariantsAreCapturedAndPreserved() = runBlocking {
        chat(); message(); store.bind("role", "subject", "device"); drain()
        database.messageVariantDao().insertVariants(listOf(MessageVariantEntity(chatId = "chat", messageTimestamp = 10, variantIndex = 1, content = "retry reply")))
        val pending = requireNotNull(store.prepare())
        assertEquals("variant", pending.operation.getString("kind"))
        assertEquals("chat:10:1", pending.operation.getString("key"))
        assertEquals("retry reply", pending.operation.getJSONObject("payload").getString("content"))
    }

    private fun rows(): List<Pair<Long, String>> = db.query("SELECT messageId,content FROM messages WHERE chatId='chat' AND timestamp=10 ORDER BY messageId").use { c ->
        buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) }
    }

    @Test fun legacySameTimestampRowsAreSeededTogetherWithoutDeduplicationOrRewritingIds() {
        chat(); message("first"); message("second"); message("second")
        val before = rows()
        store.bind("role", "subject", "device"); acknowledge(requireNotNull(store.prepare()))
        val pending = requireNotNull(store.prepare())
        val payload = pending.operation.getJSONObject("payload")
        assertEquals("first", payload.getString("content"))
        assertEquals(listOf("second", "second"), (0 until payload.getJSONArray("duplicates").length()).map {
            payload.getJSONArray("duplicates").getJSONObject(it).getString("content")
        })
        acknowledge(pending)
        assertEquals(before, rows()); assertEquals(0, store.pendingCount())
    }

    @Test fun receivingGroupPreservesExistingMessageIdAndRetryVariants() {
        chat(); message("existing"); store.bind("role", "subject", "device")
        acknowledge(requireNotNull(store.prepare())); val original = requireNotNull(store.prepare()); acknowledge(original)
        val firstId = rows().single().first
        runBlocking { database.messageVariantDao().insertVariants(listOf(MessageVariantEntity(chatId = "chat", messageTimestamp = 10, variantIndex = 1, content = "retry"))) }
        drain()
        val sibling = JSONObject(original.operation.getJSONObject("payload").toString()).put("content", "second")
        val group = JSONObject(original.operation.getJSONObject("payload").toString()).put("content", "first")
            .put("duplicates", JSONArray().put(sibling))
        val remote = JSONObject().put("kind", "message").put("key", "chat:10").put("revision", 4).put("payload", group)
        store.receive(JSONObject().put("records", JSONArray().put(remote)).put("cursor", 4))
        assertEquals(listOf("first", "second"), rows().map { it.second }); assertEquals(firstId, rows().first().first)
        remote.put("revision", 5).put("payload", sibling)
        store.receive(JSONObject().put("records", JSONArray().put(remote)).put("cursor", 5))
        assertEquals(listOf(firstId to "second"), rows())
        db.query("SELECT COUNT(*) FROM message_variants").use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
        assertEquals(0, store.pendingCount())
    }

    @Test fun siblingEditDuringUploadSurvivesRestartAndAcknowledgement() {
        chat(); message("first"); message("second"); store.bind("role", "subject", "device")
        acknowledge(requireNotNull(store.prepare()))
        val original = requireNotNull(store.prepare()); val frozen = store.prepareWire(original, original.operation)
        val siblingId = rows().last().first
        db.execSQL("UPDATE messages SET content='edited sibling' WHERE messageId=?", arrayOf(siblingId))
        database.close(); open()
        val restored = requireNotNull(store.prepare())
        assertEquals(frozen.operation.toString(), restored.operation.toString()); assertTrue(restored.wireReady)
        acknowledge(restored)
        val next = requireNotNull(store.prepare())
        assertNotEquals(restored.operation.getString("id"), next.operation.getString("id"))
        assertEquals("edited sibling", next.operation.getJSONObject("payload").getJSONArray("duplicates").getJSONObject(0).getString("content"))
        assertEquals(siblingId, rows().last().first)
    }

    @Test fun oldSeedGroupConflictArchivesAllRowsBeforeApplyingNewCloudGroup() {
        chat(); message("old first"); message("old second"); store.bind("role", "subject", "device")
        acknowledge(requireNotNull(store.prepare())); val pending = requireNotNull(store.prepare())
        val newest = JSONObject(pending.operation.getJSONObject("payload").toString()).put("content", "new first")
        newest.getJSONArray("duplicates").getJSONObject(0).put("content", "new second")
        acknowledge(pending, "seed_conflict", newest)
        assertEquals(listOf("new first", "new second"), rows().map { it.second })
        val saved = java.io.StringWriter(); store.exportArchive(saved)
        assertTrue(saved.toString().contains("old first")); assertTrue(saved.toString().contains("old second"))
        assertEquals(0, store.pendingCount())
    }

    @Test fun invalidSiblingIdentityRollsBackWholeReceivedPage() {
        chat(); message("unchanged"); store.bind("role", "subject", "device")
        acknowledge(requireNotNull(store.prepare())); val pending = requireNotNull(store.prepare()); acknowledge(pending)
        val body = pending.operation.getJSONObject("payload")
        val valid = JSONObject().put("kind", "message").put("key", "chat:20").put("revision", 3)
            .put("payload", JSONObject(body.toString()).put("timestamp", 20))
        val invalid = JSONObject().put("kind", "message").put("key", "chat:10").put("revision", 4)
            .put("payload", JSONObject(body.toString()).put("duplicates", JSONArray().put(JSONObject(body.toString()).put("timestamp", 30))))
        assertThrows(IllegalArgumentException::class.java) {
            store.receive(JSONObject().put("records", JSONArray().put(valid).put(invalid)).put("cursor", 4))
        }
        assertEquals("unchanged", text()); assertNull(text(20)); assertEquals(0L, store.cursor())
    }

    @Test fun sentVoiceAndDirectFilesOpenWithoutTheSendingDevice() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val archive = CloudSyncAssets(context)
        val folder = java.io.File(context.getExternalFilesDir(null), "voice_recordings").apply { mkdirs() }
        val wav = java.io.File(folder, "voice-$name.wav").apply { writeText("RIFF-original-$name") }
        val original = wav.readBytes()
        val tag = archive.voiceTag(wav, 12)
        val tmp = java.io.File(com.ai.assistance.operit.util.OperitPaths.cleanOnExitDir(), "$name.pdf")
            .apply { writeText("PDF-original-$name") }
        val pdf = tmp.readBytes()
        val attachment = archive.retain(com.ai.assistance.operit.data.model.AttachmentInfo(
            tmp.absolutePath, tmp.name, "application/pdf", tmp.length()))
        val direct = SentMedia.attach("""<link type="file" id="local" filename="test.pdf">PDF</link>""", attachment)
        val voice = "[语音条转写]【原话】试音\n【声音】已处理\n【语音文件】$tag"
        val op = JSONObject().put("kind", "message").put("payload", JSONObject().put("content", voice)
            .put("duplicates", JSONArray().put(JSONObject().put("content", direct))))
        wav.delete()
        tmp.delete()
        val wire = archive.encode(op)
        val cloud = mutableMapOf<String, ByteArray>()
        val transport = object : CompanionWire {
            override suspend fun post(path: String, data: JSONObject): JSONObject = error("unexpected")
            override suspend fun upload(digest: String, file: java.io.File) { cloud[digest] = file.readBytes() }
            override suspend fun download(digest: String, file: java.io.File) { file.writeBytes(cloud.getValue(digest)) }
        }
        archive.upload(wire, transport)
        assertEquals(2, cloud.size)
        assertFalse(wire.toString().contains("<link"))
        // Drop every source copy, so a successful read requires a real download and local commit.
        cloud.keys.forEach { java.io.File(context.filesDir, "cloud_sync_assets/$it").delete() }
        val received = archive.decode(wire, transport).getJSONObject("payload")
        cloud.clear()
        val display = com.ai.assistance.operit.util.VoiceCallMessageText.forDisplay(received.getString("content"))
        assertTrue(display.startsWith("[语音条]\n试音\n<attachment"))
        assertFalse(display.contains("已处理"))
        fun read(content: String) = java.io.File(requireNotNull(
            com.ai.assistance.operit.util.ChatMarkupRegex.attachmentDataTag.find(content)).groupValues[1]).readBytes()
        assertArrayEquals(original, read(display))
        assertArrayEquals(pdf, read(received.getJSONArray("duplicates").getJSONObject(0).getString("content")))
    }

    @Test fun groupAttachmentsIncludeSiblingFilesAndRestoreBothReferences() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val folder = java.io.File(context.filesDir, "sent_stickers").apply { mkdirs() }
        val first = java.io.File(folder, "first-$name.txt").apply { writeText("first bytes") }
        val second = java.io.File(folder, "second-$name.txt").apply { writeText("second bytes") }
        fun tag(file: java.io.File) = "<attachment id=\"${file.absolutePath}\" filename=\"sample.txt\" type=\"text/plain\" />"
        val operation = JSONObject().put("kind", "message").put("payload", JSONObject().put("content", tag(first))
            .put("duplicates", JSONArray().put(JSONObject().put("content", tag(second)))))
        try {
            val assets = CloudSyncAssets(context)
            val encoded = assets.encode(operation)
            assertTrue(encoded.getJSONObject("payload").getString("content").contains("operit-sync-asset://"))
            assertTrue(encoded.getJSONObject("payload").getJSONArray("duplicates").getJSONObject(0).getString("content").contains("operit-sync-asset://"))
            val client = SyncTransport(JSONObject().put("endpoint", "http://127.0.0.1:1").put("subject", "test").put("token", "t".repeat(40)))
            val decoded = assets.decode(encoded, client).getJSONObject("payload")
            assertTrue(decoded.getString("content").contains("cloud_sync_assets/"))
            assertTrue(decoded.getJSONArray("duplicates").getJSONObject(0).getString("content").contains("cloud_sync_assets/"))
            assertFalse(decoded.toString().contains("operit-sync-asset://"))
        } finally { first.delete(); second.delete() }
    }
}
