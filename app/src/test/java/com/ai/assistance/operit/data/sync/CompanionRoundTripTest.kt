package com.ai.assistance.operit.data.sync

import android.app.Application
import com.ai.assistance.operit.core.companion.ActivityNotes
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.StudyStore
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.Memory
import com.ai.assistance.operit.data.db.ObjectBoxManager
import com.ai.assistance.operit.data.repository.MemoryRepository
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CompanionRoundTripTest {
    /** Simulate lost network replies while running both Android file stores, actual client
     * exchange loops, local SQLite ledgers, image transport and the role mapper. */
    private class Wire : CompanionWire {
        var dropReply = false
        val assets = mutableMapOf<String,ByteArray>()
        val records = mutableMapOf<Pair<String,String>,JSONObject>()
        val ready = mutableSetOf<String>()
        var seq = 0L
        override suspend fun upload(digest: String, file: File) { assets[digest] = file.readBytes() }
        override suspend fun download(digest: String, file: File) = file.writeBytes(assets.getValue(digest))
        override suspend fun post(path: String, data: JSONObject): JSONObject {
            check(path == "/v1/companion")
            val d = data.getString("domain")
            val rows = data.getJSONArray("rows")
            val accepted = JSONArray()
            if (data.getBoolean("finish")) ready.add(d)
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val key = row.getString("key")
                if ((records[d to key]?.getLong("revision") ?: 0L) != row.getLong("base")) continue
                val ack = JSONObject().put("key",key).put("revision",++seq)
                records[d to key] = JSONObject(ack.toString()).put("value",row.get("value"))
                accepted.put(ack)
            }
            if (dropReply && rows.length() > 0) {
                dropReply = false
                throw IOException("lost reply")
            }
            val changes = records.filterKeys { it.first == d }.values
                .filter { it.getLong("revision") > data.getLong("after") }.sortedBy { it.getLong("revision") }
            return JSONObject().put("records", JSONArray(changes.take(2))).put("more",changes.size > 2)
                .put("accepted",accepted).put("ready", d in ready)
        }
    }

    @Test fun twoInstallationsRecoverInterruptedStudyThenReverseAndKeepBothOfflineNotes() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val a = StudyStore(app,"writer")
        val b = StudyStore(app,"reader")
        val wire = Wire()
        val image = File(app.filesDir,"study-images/photo.image")
        image.parentFile!!.mkdirs()
        image.writeText("picture")
        val id = a.create("题目","writing","daily","user").getString("id")
        val part = a.write(id,null,null,"章节","书稿",JSONArray().put(image.absolutePath),"user",false)
            .getJSONArray("chapters").getJSONObject(0)
        val v = part.getString("version")
        suspend fun runPhone(role: String) {
            val saved = JSONObject().put("role",role).put("subject","pair").put("device",role).put("first",role == "writer")
            CompanionSync(app,saved,wire).use { sync ->
                val source = StudySource(app,role)
                repeat(10) { if (sync.exchange(source)) return }
                error("Not converged")
            }
        }
        wire.dropReply = true
        assertTrue(runCatching { runPhone("writer") }.exceptionOrNull() is IOException)
        runPhone("writer")
        runPhone("reader")
        assertEquals("书稿",b.chapter(id,v).getString("text"))
        val restored = File(b.chapter(id,v).getJSONArray("photos").getString(0))
        assertNotEquals(image, restored)
        assertEquals("picture",restored.readText())
        a.annotate(id,v,0,2,"书稿","第一条","hand","#123456",JSONArray(),JSONArray(),"user","one")
        b.annotate(id,v,0,2,"书稿","第二条","hand","#123456",JSONArray(),JSONArray(),"user","two")
        runPhone("reader")
        runPhone("writer")
        runPhone("reader")
        assertEquals(2, a.book(id).getJSONArray("notes").length())
        assertEquals(2, b.book(id).getJSONArray("notes").length())
        val high = wire.seq
        runPhone("writer")
        runPhone("reader")
        assertEquals(high,wire.seq)
    }

    private suspend fun syncCalendar(wire: Wire, role: String) {
        val app = RuntimeEnvironment.getApplication()
        val saved = JSONObject().put("role",role).put("subject","calendar-pair").put("device",role).put("first",role == "a")
        val source = SubjectSource(app,role,"calendar")
        try {
            CompanionSync(app,saved,wire).use { sync ->
                repeat(8) { if (sync.exchange(source)) return }
                error("Not converged")
            }
        } finally { source.close() }
    }

    @Test fun largeActivitySurvivesLostReplyRestartAndReverseUpdate() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = CompanionStore(app)
        val wire = Wire()
        val ref = ActivityNotes.Ref("a", "chat", "activity-one")
        val id = ref.id + ":long"
        val body = "开头\n" + "便签🌙".repeat(260_000) + "\n末尾"
        assertTrue(body.toByteArray().size > 2 * 1024 * 1024)
        ActivityNotes.part(app, ref, "long", "note", JSONObject().put("text", body))
        ActivityNotes.part(app, ref, "next", "note", JSONObject().put("text", "下一条"))
        fun text(row: JSONObject) = row.getJSONObject("content").getString("text")

        wire.dropReply = true
        assertTrue(runCatching { syncCalendar(wire, "a") }.exceptionOrNull() is IOException)
        syncCalendar(wire, "a")
        assertEquals(2L, wire.seq)
        val packet = wire.records.getValue("calendar" to "activity_part:$id").getJSONObject("value")
        assertTrue(wire.assets.containsKey(packet.getString("gzip")))
        syncCalendar(wire, "b")
        val page = ActivityNotes.page(app, "b", "activity_part", ref.id, 0).getJSONArray("items")
        assertEquals(2, page.length())
        assertEquals("下一条", text(page.getJSONObject(0)))
        assertEquals(body, text(page.getJSONObject(1)))
        assertEquals("b", page.getJSONObject(1).getString("owner"))
        assertNull(store.activityRead("other", "activity_part", id))

        val changed = body + "，补记"
        store.activityWrite("b", "activity_part", id, ref.id) { old ->
            requireNotNull(old).apply { getJSONObject("content").put("text", changed) }
        }
        syncCalendar(wire, "b")
        syncCalendar(wire, "a")
        assertEquals(changed, text(requireNotNull(store.activityRead("a", "activity_part", id))))
        store.syncArchive("a").use { archive ->
            val versions = archive.categoryVersions("activity_part:$id", 0)
            assertEquals(2, versions.size)
            assertEquals(changed, text(versions[0]))
            assertEquals(body, text(versions[1]))
        }
        syncCalendar(wire, "b")
        assertEquals(3L, wire.seq)
    }

    @Test fun calendarReplicaDoesNotClaimWorkOrReassignTheLocalSubject() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = CompanionStore(app)
        val wire = Wire()
        val key = "2026-12-12"
        fun save(role: String, text: String) = store.activityWrite(role,"private_time_plan",key,"calendar") {
            JSONObject().put("id",key).put("date",key).put("parent","calendar").put("owner",role)
                .put("message",text).put("items",JSONArray())
        }
        save("a","约定")
        syncCalendar(wire, "a")
        syncCalendar(wire, "b")
        val plan = requireNotNull(store.activityRead("b","private_time_plan",key))
        assertEquals("b",plan.getString("owner"))
        assertNull(store.activityRead("other","private_time_plan",key))
        assertNull(store.activityRead("b","life_run",key))
        save("b","改期")
        syncCalendar(wire, "b")
        syncCalendar(wire, "a")
        assertEquals("改期",store.activityRead("a","private_time_plan",key)?.getString("message"))
    }

    @Test fun ordinaryMemoryEditDeleteAndStalePhoneDoNotRecreateDeletedNotes(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val wire = Wire()
        val a = MemoryRepository(app,"private-a")
        val b = MemoryRepository(app,"private-b")
        suspend fun runPhone(role: String) {
            val saved = JSONObject().put("role", role).put("subject","legacy-pair").put("device",role).put("first",role == "a")
            val source = LegacySource(app,"private-$role")
            try {
                CompanionSync(app, saved, wire).use { client ->
                    repeat(10) { if (client.exchange(source)) return }
                    error("Not converged")
                }
            } finally { source.close() }
        }
        try {
            val note = Memory(title="计划", content="先存入", folderPath="日常")
            a.saveMemory(note)
            runPhone("a")
            runPhone("b")
            val local = requireNotNull(b.findMemoryByUuid(note.uuid))
            assertEquals("日常",local.folderPath)
            local.content = "另一台修订"
            b.saveMemory(local)
            runPhone("b")
            runPhone("a")
            assertEquals("另一台修订",a.findMemoryByUuid(note.uuid)?.content)
            assertTrue(b.deleteMemory(local.id))
            runPhone("b")
            runPhone("a")
            assertNull(a.findMemoryByUuid(note.uuid))
            runPhone("b")
            assertNull(b.findMemoryByUuid(note.uuid))
        } finally {
            ObjectBoxManager.close("private-a")
            ObjectBoxManager.close("private-b")
        }
    }
}
