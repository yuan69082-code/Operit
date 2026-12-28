package com.ai.assistance.operit.data.sync

import com.ai.assistance.operit.core.chronology.MemoryYearText
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LegacyYearMergeTest {
    private val key = "record"
    private val plain = "🌱6月23号相识。\r\n三月份自由。"
    private val dated = "🌱2026年6月23号相识。\r\n2027年3月份自由。"
    private fun first() = JSONObject().put("uuid", key).put("created", 12L).put("updated", 13L)
        .put("title", "约定").put("content", plain).put("properties", JSONArray())

    private fun change(old: JSONObject, text: String, reason: String = MemoryYearText.REASON): JSONObject {
        val out = JSONObject(old.toString())
        val history = out.getJSONArray("properties")
        val n = history.length() + 1
        val before = JSONObject().put("uuid", key).put("version", n).put("reason", reason)
            .put("replaced_by_kind", "repair").put("title", old.getString("title"))
            .put("content", old.getString("content")).put("created_at", old.getLong("created"))
        history.put(JSONObject().put("key", "continuity:revision:$key:$n").put("value", before.toString()))
        return out.put("content", text).put("updated", 14L + n)
    }

    @Test fun staleCopyOnEitherPhoneCannotRemoveAnObservedYear() {
        val old = first()
        val live = change(old, dated)
        assertSame(live, LegacyYearMerge.decide(key, live, old, signature(live.toString()))?.value)
        assertSame(live, LegacyYearMerge.decide(key, old, live, "-")?.value)
        val edited = change(live, dated + "手动补充。", "manual")
        assertSame(edited, LegacyYearMerge.decide(key, edited, old, "-")?.value)
        assertSame(edited, LegacyYearMerge.decide(key, edited, live, "-")?.value)
    }

    @Test fun anExplicitUndoHasAnotherRevisionEvenWhenTheTextMatchesTheFirst() {
        val old = first()
        val live = change(old, dated)
        val undo = change(live, plain)
        assertSame(undo, LegacyYearMerge.decide(key, live, undo, "-")?.value)
        assertSame(undo, LegacyYearMerge.decide(key, undo, live, "-")?.value)
    }

    @Test fun genuineLocalEditOrDeletionIsNotReplacedByAParallelDateChange() {
        val old = first()
        val live = change(old, dated)
        val edited = change(old, "不同事件", "manual")
        val prior = signature(old.toString())
        assertSame(edited, LegacyYearMerge.decide(key, edited, live, prior)?.value)
        assertNull(requireNotNull(LegacyYearMerge.decide(key, null, live, prior)).value)
        assertNull(LegacyYearMerge.decide(key, null, live, "-", 0))
        assertNull(requireNotNull(LegacyYearMerge.decide(key, null, live, "-", 10)).value)
        assertNull(LegacyYearMerge.decide(key, live, null, prior))
    }

    @Test fun metadataAloneDoesNotProveAYearRevision() {
        val old = first()
        val live = change(old, dated)
        assertNull(LegacyYearMerge.decide("other", old, live, "-"))
        assertNull(LegacyYearMerge.decide(key, old, change(old, dated + "新内容"), "-"))
        assertNull(LegacyYearMerge.decide(key, old, change(old, dated, "manual"), "-"))
        assertNull(LegacyYearMerge.decide(key, old, change(old, dated).put("created", 7L), "-"))
        val another = first().put("content", "另一段原文")
        assertNull(LegacyYearMerge.decide(key, change(another, "另一处编辑", "manual"), live, "-"))
        val property = live.getJSONArray("properties").getJSONObject(0)
        val wrongIdentity = JSONObject(property.getString("value")).put("created_at", 77L)
        property.put("value", wrongIdentity.toString())
        assertNull(LegacyYearMerge.decide(key, old, live, "-"))
        property.put("value", "{}")
        assertNull(LegacyYearMerge.decide(key, old, live, "-"))
    }
}
