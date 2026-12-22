package com.ai.assistance.operit.data.sync

import android.app.Application
import com.ai.assistance.operit.core.companion.CalendarSurprises
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.companion.StudyStore
import com.ai.assistance.operit.core.companion.SurpriseMedia
import com.ai.assistance.operit.core.companion.SurpriseSide
import com.ai.assistance.operit.core.companion.SurpriseStore
import com.ai.assistance.operit.data.preferences.AssistantScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PrivateReplicaTest {
    private class Wire : CompanionWire {
        val contents = mutableMapOf<String, ByteArray>()
        var corrupt = false
        var downloads = 0
        var onDownload: () -> Unit = {}
        override suspend fun upload(digest: String, file: File) { contents[digest] = file.readBytes() }
        override suspend fun download(digest: String, file: File) {
            downloads++
            onDownload()
            file.writeBytes(if (corrupt) byteArrayOf(1) else contents.getValue(digest))
        }
        override suspend fun post(path: String, data: JSONObject): JSONObject = error("unexpected network request")
    }

    private fun phones(block: suspend (PrivateReplica, PrivateReplica, Wire) -> Unit): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val wire = Wire()
        val a = PrivateReplica(app, "first", wire, true)
        val b = PrivateReplica(app, "second", wire, false)
        try {
            block(a, b, wire)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test fun letterKeepsItsEnvelopeAndVerifiedAttachmentAndPropagatesOpening() = phones { a, b, wire ->
        val app = RuntimeEnvironment.getApplication()
        val box = SurpriseStore(app)
        val attachment = UUID.randomUUID().toString()
        val bytes = "audio data".toByteArray()
        val tmp = File.createTempFile("audio", ".tmp", app.cacheDir).apply { writeBytes(bytes) }
        SurpriseMedia(app, "first").install(attachment, "voice.wav", tmp)
        val item = box.execute("first", SurpriseSide.USER, "create",
            JSONObject().put("kind", "letter").put("body", "private").put("media", attachment))
        val id = item.getString("id")
        val key = "mail:$id"
        assertTrue(key in a.keys())
        val letter = requireNotNull(a.read(key))
        val packed = a.pack(key, letter)
        assertFalse(packed.toString().contains(app.filesDir.path))
        wire.corrupt = true
        assertTrue(runCatching { b.applyIncoming(key, null, b.unpack(key, packed), packed) }.isFailure)
        assertNull(b.read(key))
        assertNull(SurpriseMedia(app, "second").existing(attachment))
        wire.corrupt = false
        b.applyIncoming(key, null, b.unpack(key, packed), packed)
        val args = JSONObject().put("id", id)
        val before = box.execute("second", SurpriseSide.ASSISTANT, "get", args)
        assertFalse(before.has("body") || before.has("media"))
        val opened = box.execute("second", SurpriseSide.ASSISTANT, "open", args)
        assertEquals("private", opened.getString("body"))
        assertArrayEquals(bytes, SurpriseMedia(app, "second").file(opened.getString("media")).readBytes())
        val receipt = b.pack(key, requireNotNull(b.read(key)))
        a.applyIncoming(key, letter.toString(), a.unpack(key, receipt), receipt)
        assertEquals("opened", box.execute("first", SurpriseSide.USER, "get", args).getString("state"))
        assertTrue(runCatching { a.apply(key, letter.toString(), letter) }.isFailure)
        assertTrue(runCatching { box.execute("first", SurpriseSide.USER, "cancel", args) }.isFailure)
    }

    @Test fun wakeReceiptsAndOpeningsSurviveOfflineEditsAndStaleCopies() = phones { a, _, _ ->
        val box = SurpriseStore(RuntimeEnvironment.getApplication())
        val created = box.execute("first", SurpriseSide.USER, "create",
            JSONObject().put("kind", "letter").put("body", "confidential"))
        val key = "mail:" + created.getString("id")
        val base = requireNotNull(a.read(key))
        val here = JSONObject(base.toString()).put("notify_receipts", JSONArray().put("a").put("b"))
        val there = JSONObject(base.toString()).put("notify_receipts", JSONArray().put("c").put("b"))
            .put("opened_ASSISTANT", true)
        val merged = a.merge(key, base, here, there)
        assertFalse(merged.preserve)
        val result = requireNotNull(merged.value)
        assertTrue(result.getBoolean("opened_ASSISTANT"))
        assertEquals("""["a","b","c"]""", result.getJSONArray("notify_receipts").toString())
        val replay = requireNotNull(a.merge(key, result, result, base).value)
        assertTrue(replay.getBoolean("opened_ASSISTANT"))
        assertEquals("""["a","b","c"]""", replay.getJSONArray("notify_receipts").toString())
        val withdrawn = JSONObject().put("id", created.getString("id")).put("withdrawn", true)
        assertEquals(withdrawn.toString(), a.merge(key, base, here, withdrawn).value.toString())
        assertEquals(result.toString(), a.merge(key, base, withdrawn, result).value.toString())
    }

    @Test fun failedOrCancelledTransferLeavesNoPrivateMediaBehind() = phones { a, b, wire ->
        val app = RuntimeEnvironment.getApplication()
        val box = SurpriseStore(app)
        val local = SurpriseMedia(app, "second")
        fun attach(bytes: String): String {
            val id = UUID.randomUUID().toString()
            val tmp = File.createTempFile("voice", ".tmp", app.cacheDir).apply { writeText(bytes) }
            SurpriseMedia(app, "first").install(id, "voice.wav", tmp)
            return id
        }
        val first = attach("one")
        val second = attach("two")
        val item = box.execute("first", SurpriseSide.USER, "create", JSONObject().put("kind", "capsule")
            .put("at", System.currentTimeMillis() + 3600000L).put("body", "sealed").put("media", first))
        val id = item.getString("id")
        val args = JSONObject().put("id", id)
        val key = "mail:$id"
        box.execute("first", SurpriseSide.USER, "contribute",
            JSONObject().put("id", id).put("body", "addition").put("media", second))
        val packed = a.pack(key, requireNotNull(a.read(key)))
        val letter = b.unpack(key, packed)
        assertEquals(0, wire.downloads)
        wire.onDownload = { wire.corrupt = wire.downloads == 2 }
        assertTrue(runCatching { b.applyIncoming(key, null, letter, packed) }.isFailure)
        assertEquals(2, wire.downloads)
        assertNull(b.read(key))
        assertNull(local.existing(first))
        assertNull(local.existing(second))

        // Both byte streams are valid, but the second filename is not host-produced.
        // A failure at install time must roll back the first file, too.
        wire.corrupt = false
        wire.onDownload = {}
        val invalid = JSONObject(packed.toString())
        invalid.getJSONObject("media").getJSONObject(second).put("name", "unrecognized")
        assertTrue(runCatching { b.applyIncoming(key, null, letter, invalid) }.isFailure)
        assertEquals(4, wire.downloads)
        assertNull(b.read(key))
        assertNull(local.existing(first))
        assertNull(local.existing(second))

        // A withdrawal committed while the network is in flight must win the final lock check.
        val initial = JSONObject(letter.toString()).apply { remove("media"); put("parts", JSONArray()) }
        b.apply(key, null, initial)
        wire.onDownload = { if (wire.downloads == 5) box.execute("second", SurpriseSide.USER, "cancel", args) }
        assertTrue(runCatching { b.applyIncoming(key, initial.toString(), letter, packed) }.isFailure)
        val cancelled = requireNotNull(b.read(key))
        assertTrue(cancelled.getBoolean("withdrawn"))
        assertNull(local.existing(first))
        assertNull(local.existing(second))
        val stale = b.merge(key, cancelled, cancelled, letter)
        assertEquals(cancelled.toString(), stale.value.toString())
        b.applyIncoming(key, cancelled.toString(), stale.value, packed)
        assertEquals(6, wire.downloads)
        assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("surprise-") })
    }

    @Test fun offlineDraftAndCapsuleEditsSurviveAndCancelledDraftStaysGone() = phones { a, b, _ ->
        val box = SurpriseStore(RuntimeEnvironment.getApplication())
        val draft = box.execute("first", SurpriseSide.USER, "create", JSONObject().put("kind", "draft").put("body", "before"))
        val request = JSONObject().put("id", draft.getString("id"))
        val key = "mail:" + draft.getString("id")
        val base = requireNotNull(a.read(key))
        b.apply(key, null, base)
        for (role in listOf("first", "second")) {
            box.execute(role, SurpriseSide.USER, "edit", JSONObject(request.toString()).put("body", role))
        }
        val updated = a.merge(key, base, a.read(key), b.read(key))
        a.apply(key, a.read(key).toString(), updated.value)
        assertEquals(setOf("first", "second"), a.keys().filter { it.startsWith("mail:") }
            .map { requireNotNull(a.read(it)).getString("body") }.toSet())
        box.execute("second", SurpriseSide.USER, "cancel", request)
        val cancelled = a.merge(key, base, a.read(key), b.read(key))
        a.apply(key, a.read(key).toString(), cancelled.value)
        assertTrue(requireNotNull(a.read(key)).getBoolean("withdrawn"))
        assertTrue(runCatching { box.execute("first", SurpriseSide.USER, "get", request) }.isFailure)

        val capsule = box.execute("first", SurpriseSide.USER, "create", JSONObject().put("kind", "capsule")
            .put("body", "sealed").put("at", System.currentTimeMillis() + 3_600_000))
        val id = capsule.getString("id")
        val cap = "mail:$id"
        val initial = requireNotNull(a.read(cap))
        b.apply(cap, null, initial)
        for (role in listOf("first", "second")) {
            box.execute(role, SurpriseSide.USER, "contribute", JSONObject().put("id", id).put("body", "same text"))
        }
        val merged = a.merge(cap, initial, a.read(cap), b.read(cap)).value
        assertEquals(2, requireNotNull(merged).getJSONArray("parts").length())
        assertEquals(2, requireNotNull(a.merge(cap, initial, merged, b.read(cap)).value).getJSONArray("parts").length())
    }

    @Test fun notesMergeByOperationWithoutPuttingWritingIntoTheManifest() = phones { a, b, _ ->
        val app = RuntimeEnvironment.getApplication()
        val desk = StudyStore(app, "first")
        val book = desk.create("写作", "writing", "daily", "first").getString("id")
        val key = "writing:$book"
        desk.authorNotes(book, "author_note", JSONObject().put("operation_id", "one").put("intent", "secret"), 0)
        assertTrue(key in a.keys())
        assertFalse(desk.book(book).toString().contains("secret"))
        val local = requireNotNull(a.read(key))
        val remote = JSONObject().put("entries", JSONArray().put(JSONObject()
            .put("operation_id", "two").put("at", 1L).put("intent", "other")))
        b.apply(key, null, remote)
        val merged = a.merge(key, null, local, b.read(key)).value
        a.apply(key, local.toString(), merged)
        assertEquals(2, desk.authorNotes(book, "author_notes", JSONObject(), 0).getInt("total"))
        assertEquals(2, requireNotNull(a.merge(key, null, merged, remote).value).getJSONArray("entries").length())
    }

    @Test fun editedSecretCanArriveBeforeOrAfterItsPlanButOnlyOpensAtTheBoundTime() = phones { a, b, _ ->
        val store = CompanionStore(RuntimeEnvironment.getApplication())
        val start = System.currentTimeMillis() + 3_600_000L
        val slot = JSONObject().put("id", "s-" + UUID.randomUUID()).put("start", start).put("end", start + 900_000)
            .put("author", "user").put("status", "planned").put("surprise", true).put("locked", true)
            .put("goal", CalendarSurprises.PLACEHOLDER)
        store.activityTransaction("first") { it.saveCalendarSecret(slot, "old") }
        val key = a.keys().single { it.startsWith("sealed:") }
        val old = requireNotNull(a.read(key))
        b.apply(key, null, old)
        store.activityTransaction("first") {
            it.removeCalendarSecret(slot)
            it.saveCalendarSecret(slot, "new")
        }
        val retired = a.read(key)
        assertEquals("", requireNotNull(b.merge(key, null, retired, old).value).getString("body"))
        b.apply(key, old.toString(), retired)
        assertTrue(runCatching { b.apply(key, retired.toString(), old) }.isFailure)
        val date = "2030-01-02"
        val plan = store.activityWrite("second", "private_time_plan", date, "calendar") {
            JSONObject().put("id", date).put("date", date).put("parent", "calendar").put("items", JSONArray().put(slot))
        }
        fun visible() = CalendarSurprises.visiblePlan(store, "second", plan, null, start)
            .getJSONArray("items").getJSONObject(0)
        assertTrue(CalendarSurprises.locked(visible()))
        val current = a.keys().single { it.startsWith("sealed:") && it != key }
        b.apply(current, null, a.read(current))
        withContext(AssistantScope.executionContext("second")) {
            assertTrue(runCatching { b.read(current) }.isFailure)
            assertTrue(runCatching { store.activityTransaction("second") { it.calendarSecret(slot) } }.isFailure)
            assertFalse(CalendarSurprises.visiblePlan(store, "second", plan, "assistant", start - 1).toString().contains("new"))
        }
        assertEquals("new", visible().getString("goal"))
        assertEquals("", requireNotNull(b.read(current)).getString("body"))
    }
}
