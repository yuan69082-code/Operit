package com.ai.assistance.operit.core.chronology

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.ObjectBoxManager
import com.ai.assistance.operit.data.model.DocumentChunk
import com.ai.assistance.operit.data.model.Memory
import com.ai.assistance.operit.data.model.MemoryProperty
import com.ai.assistance.operit.data.model.ImportStrategy
import com.ai.assistance.operit.data.repository.MemoryRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MemoryYearStorageTest {
    private val context get() = RuntimeEnvironment.getApplication() as Application
    private val profile = UUID.randomUUID().toString()
    private val store get() = ObjectBoxManager.get(context, profile)
    private val notes get() = store.boxFor(Memory::class.java)
    private val chunks get() = store.boxFor(DocumentChunk::class.java)
    private fun repo() = MemoryRepository(context, profile)
    @After fun close() { ObjectBoxManager.close(profile) }

    @Test fun importedOldDatesKeepTheirOriginalTextAndRemainReviewable(): Unit = runBlocking {
        val id = UUID.randomUUID().toString()
        val old = "6月23号相识。\r\n11月2号再见。"
        fun backup(text: String) = JSONObject().put("exportDate", 1L).put("links", JSONArray())
            .put("memories", JSONArray().put(JSONObject().put("uuid", id).put("title", "三月份自由")
                .put("content", text).put("contentType", "text/plain").put("source", "archive")
                .put("credibility", 0.5).put("importance", 0.5).put("folderPath", JSONObject.NULL)
                .put("createdAt", 1L).put("updatedAt", 2L).put("tagNames", JSONArray()))).toString()
        assertEquals(1, repo().importMemoriesFromJson(backup(old)).newMemories)
        assertEquals(1, repo().importMemoriesFromJson(backup(old)).skippedMemories)
        assertEquals(old, requireNotNull(repo().findMemoryByUuid(id)).content)
        val revised = "旧稿\r\n" + old + "\r\n附注"
        assertEquals(1, repo().importMemoriesFromJson(backup(revised), ImportStrategy.UPDATE).updatedMemories)
        ObjectBoxManager.close(profile)
        val item = requireNotNull(repo().findMemoryByUuid(id))
        val snapshot = requireNotNull(repo().yearNote(item))
        assertEquals("三月份自由\n" + revised, snapshot.text)
        assertEquals(3, CalendarYears.preview(snapshot.text, MemoryYearText.context(snapshot.text, emptyList())).pending.size)
        assertTrue(runCatching { repo().createMemory("新增", old) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(revised, requireNotNull(repo().findMemoryByUuid(id)).content)
    }

    @Test fun ordinaryReceiptSurvivesReopenAndCannotOverwriteAnEdit() {
        val note = Memory(title = "6月23号", content = "旧稿\r\n11月2号🌱")
        notes.put(note)
        val before = requireNotNull(repo().yearNote(notes.get(note.id)))
        val replacement = "2026年6月23号\n旧稿\r\n2026年11月2号🌱"
        val stamp = requireNotNull(repo().reviseYear(note.uuid, null, before, replacement, "first"))
        ObjectBoxManager.close(profile)
        assertEquals(stamp, repo().reviseYear(note.uuid, null, before, replacement, "first"))
        assertNull(repo().reviseYear(note.uuid, null, before, replacement, "stale"))
        val changed = requireNotNull(repo().yearNote(notes.get(note.id)))
        assertEquals(stamp, changed.version)
        assertEquals(replacement, changed.text)
        assertTrue(MemoryYearText.isLatestCorrection(repo().replicaRead(note.uuid)))
        notes.put(notes.get(note.id).apply { content = "随后手改" })
        assertNull(repo().reviseYear(note.uuid, null, changed, before.text, "undo"))
        assertEquals("随后手改", notes.get(note.id).content)
        val formal = Memory(title = "正式")
        formal.properties.add(MemoryProperty(key = "daily:actor", value = "owner"))
        notes.put(formal)
        assertNull(repo().yearNote(notes.get(formal.id)))
    }

    @Test fun chunkOwnerUndoAndAbaAreCheckedWithoutTouchingTheExternalPath() {
        val path = "content://test/11月2号.md"
        val owner = Memory(title = "11月2号.md", documentPath = path, isDocumentNode = true)
        val other = Memory(title = "另一份", isDocumentNode = true)
        notes.put(owner)
        notes.put(other)
        val chunk = DocumentChunk(content = "6月23号\r\n")
        chunk.memory.target = owner
        chunks.put(chunk)
        val before = repo().yearChunk(owner, chunk)
        val revised = "2026年6月23号\r\n"
        assertNull(repo().reviseYear(other.uuid, chunk.id, before, revised, "wrong"))
        val v = repo().reviseYear(owner.uuid, chunk.id, before, revised, "first")
        val applied = repo().yearChunk(owner, chunks.get(chunk.id))
        assertEquals(v, applied.version)
        assertEquals(revised, applied.text)
        assertNotNull(repo().reviseYear(owner.uuid, chunk.id, applied, before.text, "undo"))
        assertEquals(before.text, chunks.get(chunk.id).content)
        assertNull(repo().reviseYear(owner.uuid, chunk.id, before, revised, "stale"))
        assertEquals(path, notes.get(owner.id).documentPath)
        assertEquals(owner.title, notes.get(owner.id).title)
    }
}
