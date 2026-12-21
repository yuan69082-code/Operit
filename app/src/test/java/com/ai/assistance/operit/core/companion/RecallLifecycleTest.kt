package com.ai.assistance.operit.core.companion

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RecallLifecycleTest {
    @Test fun atMostOncePerDeliveryThenAChoiceIsVisibleFromBothEndsAndOnlyInScope() {
        val context = RuntimeEnvironment.getApplication()
        val store = CompanionStore(context)
        val ref = "material:dream_process:night:1"
        val source = JSONObject().put("type", "dream_not_reality").put("owner", "self").put("id", ref)
            .put("status", "retrieved").put("text", "原文留在梦中")
            .put("locator", JSONObject().put("kind", "dream_process").put("id", "night").put("version", 1))
        val frame = InternalStateFrame("request", "self", "private", 1, 1000L, emptySet(), emptyMap(), 1,
            materialSources = mapOf(ref to source.toString()))
        val key = "dream_process:night"
        for (t in listOf(1000L, 1100L)) {
            store.activityTransaction("self") { it.recordRecall("private", SubjectOrigins.delivered(frame, t)) }
        }
        val first = store.recallPage("self", "private", key, 0).single()
        assertEquals("surfaced", first.getString("kind"))
        assertEquals(1000L, first.getLong("at"))
        val thought = ThoughtPool.save(context, "self", null, "留下一个问题", "sink", 30,
            now = 1200L, frame = frame, evidence = JSONArray().put(ref))
        val after = CompanionStore(context)
        val saved = after.recallPage("self", "private", key, 0)
        assertEquals(2, saved.size)
        assertEquals("associated", saved.first().getString("kind"))
        assertEquals(saved.first().getString("id"), after.recallPage("self", "private",
            "thought:" + thought.getString("id"), 0).single().getString("id"))
        assertFalse(saved.toString().contains("原文留在梦中"))
        val recent = after.recentRecall("self", "private", 0)
        assertEquals(saved.map { it.getString("id") }, recent.map { it.getString("id") })
        assertEquals(listOf("surfaced"), after.recentRecall("self", "private", 1).map { it.getString("kind") })
        assertTrue(after.recentRecall("self", "priv", 0).isEmpty())
        assertTrue(after.recentRecall("other", "private", 0).isEmpty())
        assertFalse(recent.toString().contains("原文留在梦中"))
        assertTrue(after.recallPage("self", "elsewhere", key, 0).isEmpty())
        assertTrue(after.recallPage("other", "private", key, 0).isEmpty())
    }

    @Test fun aBranchRemainsIndependentAndCannotUseAStaleParent() {
        val context = RuntimeEnvironment.getApplication()
        val frame = InternalStateFrame("frame", "scope-branch", "c", 1, 1000L, emptySet(), emptyMap(), 1)
        val parent = ThoughtPool.save(context, frame.roleId, null, "还想再去吗", "sink", 5, 1000L, frame)
        val id = parent.getString("id")
        val supplied = SubjectToolMaterials.detail(parent)
        val seen = frame.copy(materialSources = mapOf(supplied.getString("id") to supplied.toString()))
        val child = ThoughtPool.save(context, frame.roleId, null, "想念的到底是什么", "sink", 1, 1100L, seen, parentId = id)
        ThoughtPool.save(context, frame.roleId, id, null, "pause", null, 1200L, seen)
        val all = ThoughtPool.all(context, frame.roleId)
        assertEquals(listOf(child.getString("id")), ThoughtPool.surfaced(all, 800000L).map { it.getString("id") })
        assertTrue(runCatching {
            ThoughtPool.save(context, frame.roleId, null, "旧版本不能作为新分支依据", "sink", 1, 1500L, seen, parentId = id)
        }.isFailure)
        assertEquals(2, ThoughtPool.all(context, frame.roleId).size)
    }
}
