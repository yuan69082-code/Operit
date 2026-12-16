package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DreamSubjectContextTest {
    private fun record(id: String, family: String, status: String = "active", text: String = "自己的明确认识") =
        JSONObject().put("id", id).put("version", 1).put("content", JSONObject().put("id", id)
            .put("family", family).put("status", status).put("kind", id).put("description", text))

    private fun relation(person: String, label: String, status: String = "active") =
        record("rel-$person", "relation", status).apply {
            getJSONObject("content").put("object_ref", person).put("label", label)
                .put("understanding", "共同约定".repeat(100)).put("feeling", "牵挂".repeat(200))
        }

    private fun dream(heads: Map<String, JSONObject>): DreamSubjectContext {
        val history = object : InternalStateHistoryAccess {
            override fun definition(id: String, version: Int): JSONObject? = null
            override fun latestContact(chat: String?, at: Long): Long? = null
            override fun contacts(chat: String?, after: Long, until: Long) = emptySequence<Long>()
            override fun categoryRow(kind: String, id: String): JSONObject? = when (kind) {
                "inner_index" -> heads.entries.firstOrNull { InnerStructure.hash("relation:" + it.key) == id }
                    ?.let { JSONObject().put("value", JSONObject().put("target", it.value.getString("id"))) }
                "inner_record" -> heads.values.firstOrNull { it.getString("id") == id }?.let { JSONObject().put("value", it) }
                else -> null
            }
        }
        return DreamSubjectContext(InternalStateDocument(JSONObject(), history), "",
            heads.keys.associateWith { it } + ("user" to "小满"), "chat")
    }

    @Test fun currentUserRelationshipSurvivesUnrelatedScenesAndARebuiltContext() {
        val heads = mutableMapOf("user" to relation("user", "伴侣"), "friend" to relation("friend", "朋友"))
        val first = dream(heads)
        for (context in listOf(first, first, dream(heads))) {
            val data = context.material("海边只有陌生人。", 1024, 1L, null)
            val user = data.getJSONArray("relationships").objects().single()
            assertEquals("小满", user.getString("person_name"))
            assertEquals("伴侣", user.getString("label"))
            assertTrue(user.getString("understanding").startsWith("共同约定"))
            assertTrue(user.getString("feeling").startsWith("牵挂"))
            assertTrue(user.getBoolean("excerpt"))
            assertTrue(SubjectMaterialBudget.estimate(data.toString()) <= 1024)
        }
        val present = first.material("小满和friend走来了。", 2048, 2L, null).getJSONArray("relationships").objects()
        assertEquals(listOf("user", "friend"), present.map { it.getString("object_ref") })
        heads["user"] = relation("user", "朋友")
        assertEquals("朋友", first.material("换了房间。", 2048, 3L, null)
            .getJSONArray("relationships").getJSONObject(0).getString("label"))
    }

    @Test fun inactiveMissingOrMismatchedRecordsCannotDeclareAPartner() {
        val absent = listOf(emptyMap<String, JSONObject>(), mapOf("user" to relation("user", "伴侣", "retired")),
            mapOf("user" to relation("someone-else", "伴侣")))
        for (heads in absent) {
            val data = dream(heads).material("小满站在门口。", 1536, 1L, null)
            assertFalse(data.has("relationships"))
        }
    }

    @Test fun everyIdentityFamilySurvivesUnrelatedScenesAndRetiredPages() {
        val data = JSONObject()
        val saved = InnerStructure.root(data).getJSONObject("records")
        repeat(24) { saved.put("retired-$it", record("retired-$it", "personality", "retired")) }
        InnerStructure.identityFamilies.forEach { saved.put(it, record(it, it)) }
        val before = data.toString()
        val context = DreamSubjectContext(data, "旧人设不能覆盖", emptyMap(), "chat")
        for (scene in listOf("陌生房间", "陌生人在海边弹琴")) {
            val material = context.material(scene, 2048, 1L, null)
            assertTrue(material.getBoolean("identity_established"))
            assertEquals(InnerStructure.identityFamilies,
                material.getJSONArray("identity").objects().map { it.getString("family") }.toSet())
            assertFalse(material.has("initial_configuration"))
            assertFalse(material.toString().contains("retired-"))
        }
        assertEquals(before, data.toString())
    }

    @Test fun retiredIdentityDoesNotReviveInitialConfiguration() {
        val data = JSONObject()
        InnerStructure.root(data).getJSONObject("records").put("old", record("old", "personality", "retired"))
        val material = DreamSubjectContext(data, "已放下的旧人设", emptyMap(), "chat").material("场景", 2048, 1L, null)
        assertTrue(material.getBoolean("identity_established"))
        assertFalse(material.has("initial_configuration"))
        assertFalse(material.toString().contains("已放下的旧人设"))
    }

    @Test fun longIdentityIsBoundedAndExplicitlyAnExcerptWithoutReplacingTheSavedRecord() {
        val data = JSONObject()
        InnerStructure.root(data).getJSONObject("records").put("self", record("self", "self_knowledge",
            text = "我知道自己是谁，也记得自己的经历。".repeat(400)))
        val before = data.toString()
        val material = DreamSubjectContext(data, "", emptyMap(), "chat").material("陌生场景", 1024, 1L, null)
        assertTrue(SubjectMaterialBudget.estimate(material.toString()) <= 1024)
        assertTrue(material.getJSONArray("identity").getJSONObject(0).getBoolean("excerpt"))
        assertTrue(material.getJSONArray("identity").getJSONObject(0).getString("text").contains("我知道自己是谁"))
        assertEquals(before, data.toString())
    }
}
