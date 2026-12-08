package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DreamSubjectContextTest {
    private fun record(id: String, family: String, status: String = "active", text: String = "自己的明确认识") =
        JSONObject().put("id", id).put("version", 1).put("content", JSONObject().put("id", id)
            .put("family", family).put("status", status).put("kind", id).put("description", text))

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
