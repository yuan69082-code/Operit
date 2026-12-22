package com.ai.assistance.operit.data.sync

import android.app.Application
import com.ai.assistance.operit.core.companion.ActivityNotes
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.EstablishedContent
import com.ai.assistance.operit.core.companion.EstablishedWindowReceipt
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
    @Test fun handshakeFailureEndsThePassBeforeOtherModulesRetryTheSameEndpoint(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val saved = JSONObject().put("role", "runner").put("device", "a").put("first", true).put("subject", "pair")
        var attempts = 0
        val client = object : CompanionWire by Wire() {
            override suspend fun post(path: String, data: JSONObject): JSONObject {
                attempts++
                throw javax.net.ssl.SSLHandshakeException("handshake failed")
            }
        }
        CompanionSync(app, saved, client).use { sync ->
            val failure = runCatching { sync.tick { _, _ -> } }.exceptionOrNull()
            assertTrue(failure is javax.net.ssl.SSLHandshakeException)
        }
        assertEquals(1, attempts)
    }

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

    @org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.NATIVE)
    @Test fun dailyPoolChoiceTravelsBothWaysWithoutChangingTheReviewRoute(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val wire = Wire()
        val store = com.ai.assistance.operit.core.memory.DailyMemoryStore(app)
        val settings = com.ai.assistance.operit.core.memory.DailyMemorySettings(app)
        val now = System.currentTimeMillis()
        suspend fun sync(role: String) {
            val saved = JSONObject().put("role", role).put("subject", "pool-pair").put("device", role).put("first", role == "a")
            CompanionSync(app, saved, wire).use { sync ->
                val source = DailySource(app, role)
                repeat(5) { if (sync.exchange(source)) return }
                error("Daily settings did not converge")
            }
        }
        try {
            for (role in listOf("a", "b")) store.activate(role, "Asia/Shanghai", now)
            sync("a"); sync("b")
            settings.setPool("b", false)
            sync("b"); sync("a")
            assertFalse(store.poolEnabled("a"))
            assertTrue(store.enabled("a"))
            assertEquals(1, requireNotNull(store.config("a")).getInt("hour"))
            settings.setPool("a", true)
            sync("a"); sync("b")
            assertTrue(store.poolEnabled("b"))
            val seq = wire.seq
            sync("a"); sync("b")
            assertEquals(seq, wire.seq)
        } finally {
            com.ai.assistance.operit.data.db.AppDatabase.closeDatabase()
        }
    }

    @Test fun capabilityHandshakeAndDurableWorkMirrorCannotStartOrInterruptOtherPhone(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = CompanionStore(app)
        val wire = Wire()
        fun saved(role: String) = JSONObject().put("role",role).put("device",role)
            .put("first", role == "a").put("subject","work-pair")
        fun pair(role: String) = ReplicaPair(app,"work-pair",role,role == "a")
        suspend fun exchange(role: String, source: CompanionSource) {
            try {
                CompanionSync(app,saved(role),wire).use { sync ->
                    repeat(8) { if (sync.exchange(source)) return }
                    error("not caught up")
                }
            } finally { source.close() }
        }
        // The fake route has no records. Each pull still has to commit the shared cursor.
        fun channel() = object : CompanionSource {
            override val domain = "daily"
            override fun generation() = 0L
            override fun keys() = emptyList<String>()
            override fun read(key: String): JSONObject? = error("unexpected route key")
            override suspend fun apply(key: String, expected: String?, row: JSONObject?) = error("unexpected route write")
        }
        exchange("a", StudySource(app, "a", pair("a")))
        assertFalse(pair("a").ready)
        exchange("b", StudySource(app, "b", pair("b")))
        exchange("a", StudySource(app, "a", pair("a")))
        assertTrue(pair("a").ready && pair("b").ready)
        exchange("a", channel())
        store.activityWrite("a","runtime_run","wake:1","private") {
            JSONObject().put("id","wake:1").put("owner","a").put("parent","private")
                .put("activity","job").put("status","running").put("source_chat","chat").put("at",11)
        }
        store.activityWrite("a","life_activity","job","ready") {
            JSONObject().put("id","job").put("owner","a").put("parent","ready").put("phase","ready")
                .put("progress","第三页").put("operation_refs",JSONArray().put("private payload"))
        }
        store.update("wander-meter:a") { it.put("2026-12-22",JSONObject().put("cny",1)) }
        wire.dropReply = true
        try { exchange("a", WorkReplica(app,"a",true)); fail("lost reply") } catch (_: IOException) {}
        exchange("a",channel())
        exchange("a", WorkReplica(app,"a",true))
        val high = wire.seq
        exchange("b",channel())
        // Simulate process death after the inbox commit, before local application.
        exchange("b", WorkReplica(app,"b",false))
        val journal = com.ai.assistance.operit.core.companion.AutonomousJournal(app)
        journal.recover("b")
        val visible = journal.page("b").getJSONArray("items").getJSONObject(0)
        assertEquals("running", visible.getString("status"))
        assertEquals("b", visible.getString("owner"))
        assertTrue(visible.getString("detail").contains("第三页"))
        assertNull(store.activityRead("b","runtime_run","wake:1"))
        assertNull(store.activityRead("b","life_activity","job"))
        assertFalse(store.activityRead("b","peer_checkpoint","job")!!.has("operation_refs"))
        assertEquals(1,store.read("wander-meter:b").getJSONObject("2026-12-22").getInt("cny"))
        exchange("b",channel())
        exchange("b", WorkReplica(app,"b",false))
        assertEquals(high,wire.seq)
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

    private suspend fun syncSubject(wire: Wire, role: String, domain: String) {
        val app = RuntimeEnvironment.getApplication()
        val saved = JSONObject().put("role",role).put("subject","$domain-pair").put("device",role).put("first",role == "a")
        val source = SubjectSource(app,role,domain)
        try {
            CompanionSync(app,saved,wire).use { sync ->
                repeat(8) { if (sync.exchange(source)) return }
                error("Not converged")
            }
        } finally { source.close() }
    }

    private suspend fun syncCalendar(wire: Wire, role: String) = syncSubject(wire, role, "calendar")

    @Test fun observingStateDoesNotReuploadButEditsAndWindowClosureStillTravel() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = CompanionStore(app)
        val wire = Wire()
        val key = "internal-state"
        val opened = System.currentTimeMillis()
        val deadline = opened + EstablishedContent.DURATION
        fun window(data: JSONObject) = data.getJSONObject("inner_structure").getJSONObject("established_window")
        suspend fun sync(role: String) = syncSubject(wire, role, "state")
        store.updateSubject("a", key, "user_open_established_window") {
            EstablishedContent.open(it, "a", opened)
            it.put("test_value", "初始")
        }
        sync("a")
        sync("b")
        assertTrue("state" in wire.ready)
        assertEquals(1L, wire.seq)

        // Advance only the local receipt, deterministically forcing the next read to
        // reconcile the on-disk document even when the test clock is frozen.
        val observed = opened + 3_600_000L
        val local = store.read("$key:a")
        val generation = CompanionStore.stateChanges.get()
        EstablishedWindowReceipt.reconcile(app, "a", local, observed)
        assertEquals(observed, window(store.read("$key:a")).getLong("last_observed_at"))
        assertEquals(generation, CompanionStore.stateChanges.get())
        repeat(2) { sync("a"); sync("b") }
        assertEquals(1L, wire.seq)

        // An older client can still send a raw watermark. Never echo it back.
        val cloud = wire.records.getValue("state" to key)
        val packet = cloud.getJSONObject("value")
        val previous = JSONObject(packet.getString("json"))
        window(previous).put("last_observed_at", observed)
        packet.put("json", previous.toString())
        cloud.put("revision", ++wire.seq)
        sync("b")
        sync("a")
        assertEquals(2L, wire.seq)

        store.updateSubject("b", key, "edit") {
            it.put("test_value", "另一台修改")
            window(it).put("submitted", 1L)
        }
        sync("b")
        sync("a")
        val edited = store.read("$key:a")
        assertEquals("另一台修改", edited.getString("test_value"))
        assertEquals(1L, window(edited).getLong("submitted"))
        assertEquals(observed, window(edited).getLong("last_observed_at"))
        assertEquals(3L, wire.seq)

        val beforeClose = CompanionStore.stateChanges.get()
        EstablishedWindowReceipt.reconcile(app, "a", edited, deadline + 1000)
        assertEquals("closed", EstablishedContent.status(store.read("$key:a"), opened).getString("status"))
        assertTrue(CompanionStore.stateChanges.get() > beforeClose)
        sync("a")
        sync("b")
        assertEquals("closed", EstablishedContent.status(store.read("$key:b"), opened).getString("status"))
        sync("a")
        sync("b")
        assertEquals(4L, wire.seq)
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
