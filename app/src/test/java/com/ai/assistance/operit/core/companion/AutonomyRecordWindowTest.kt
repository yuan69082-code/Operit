package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AutonomyRecordWindowTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val owner = UUID.randomUUID().toString()
    private val store by lazy { CompanionStore(context) }
    private fun insert(id: String, kind: String = "activity", parent: String = "private", role: String = owner) {
        store.activityWrite(role, kind, id, parent) {
            JSONObject().put("owner", role).put("id", id).put("parent", parent).put("storage_kind", kind)
                .put("at", if (id == "R0") 10L else 100L)
        }
    }
    private fun rows(window: AutonomyRecordWindow, offset: Int): List<JSONObject> {
        val items = window.page(offset).getJSONArray("items")
        return (0 until items.length()).map { items.getJSONObject(it) }
    }

    @Test fun unseenRecordCanMoveToTheHeadAndStillBeFoundOnItsOriginalPage() {
        for (i in 0..32) insert("R$i")
        insert("R0", role = "other-$owner")
        val window = AutonomyRecordWindow(context, owner, "activity")
        val before = (0..3).flatMap { rows(window, 8 * it) }
        assertEquals((32 downTo 1).map { "R$it" }, before.map { it.getString("id") })
        store.activityWrite(owner, "activity", "R0", "private") { requireNotNull(it).put("status", "quiet") }
        insert("new")
        // The normal latest-material query still starts with the new fact and the revised head.
        assertEquals(listOf("new", "R0"), store.activityPage(owner, "activity", "private", 0)
            .take(2).map { it.getString("id") })
        val tail = rows(window, 32).single()
        assertEquals("R0", tail.getString("id"))
        assertEquals(owner, tail.getString("owner"))
        assertEquals(2, tail.getInt("version"))
        assertEquals("quiet", tail.getString("status"))
        assertTrue(window.page(32).isNull("next_offset"))
        assertEquals(listOf("R0"), (before + tail).filter { it.getLong("at") in 0L until 20L }.map { it.getString("id") })
        assertEquals("R32", rows(window, 0).first().getString("id"))
        window.reset()
        assertEquals("new", rows(window, 0).first().getString("id"))
    }

    @Test fun aWithdrawalIsNotReplacedByABodyRetainedAtFirstRead() {
        for (kind in listOf("waking_note", "activity_part")) {
            val parent = if (kind == "activity_part") "one" else "private"
            for (i in 0..8) insert("R$i", kind, parent)
            if (kind == "activity_part") insert("elsewhere", kind, "another")
            val window = AutonomyRecordWindow(context, owner, kind, parent)
            assertEquals("R8", rows(window, 0).first().getString("id"))
            store.activityWrite(owner, kind, "R0", parent) { requireNotNull(it).put("withdrawn", true) }
            assertTrue(rows(window, 8).single().getBoolean("withdrawn"))
        }
    }

    @Test fun otherPhoneRemainsADisplayCopy() {
        insert("here", "runtime_run")
        fun peer(text: String) = JSONObject().put("id", "there").put("other_phone", true)
            .put("owner", owner).put("parent", "private").put("activity", "a").put("detail", text)
        store.syncArchive(owner).use { it.receiveCurrent("peer_run", "there", null, peer("旧文")) }
        val window = AutonomyRecordWindow(context, owner, "visible_runs")
        assertEquals("there", rows(window, 0).first().getString("id"))
        store.syncArchive(owner).use {
            val old = it.categoryRow("peer_run", "there")!!
            it.receiveCurrent("peer_run", "there", old.toString(), peer("新文"))
        }
        assertEquals("另一台手机 · 新文", rows(window, 0).first().getString("detail"))
        assertNull(store.activityRead(owner, "runtime_run", "there"))
        insert("there", "runtime_run")
        window.reset()
        val keys = rows(window, 0).filter { it.getString("id") == "there" }.map { it.getString("record_key") }.toSet()
        assertEquals(setOf("runtime_run:there", "peer_run:there"), keys)
    }
}
