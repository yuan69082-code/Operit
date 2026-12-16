package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** Own state is not a random story ingredient. Read adopted heads only; never appraise
 * a dream or change a relationship while constructing a model request. */
internal class DreamSubjectContext(
    private val data: JSONObject,
    private val initialConfiguration: String,
    private val people: Map<String, String>,
    private val chat: String,
) {
    private val records = InnerRows(data, false)
    private val encountered = mutableSetOf<String>()

    fun observeScene(actualScene: String) {
        // Names often turn into pronouns after the first scene. Remember recognized people
        // within this dream; a resumed run reconstructs this only from completed text.
        encountered += people.filter { (id, name) -> actualScene.contains(id) ||
            name.isNotBlank() && actualScene.contains(name) || id == "user" && actualScene.contains("用户") }.keys
    }
    private fun activeFamily(family: String, limit: Int): List<JSONObject> {
        val selected = mutableListOf<JSONObject>()
        var offset = 0
        while (selected.size < limit) {
            val page = records.familyPage(family, offset, 8)
            selected += page.filter { it.getJSONObject("content").getString("status") == "active" }.take(limit - selected.size)
            if (page.size < 8) break
            offset += page.size
        }
        return selected
    }
    // Keep one stable head from EACH identity family, independent of dream basis/theme.
    private val identity = InnerStructure.identityFamilies.sorted().flatMap { activeFamily(it, 1) }
    private val established = data.optJSONObject("inner_structure")?.optBoolean("identity_established") == true ||
        InnerStructure.identityFamilies.any { records.familyCount(it) > 0 }

    private fun relation(id: String): JSONObject? {
        val index = CategoryEvents.row(data, "inner_index", InnerStructure.hash("relation:$id"))
        if (index == null || index.optBoolean("closed")) return null
        return records.optJSONObject(index.getJSONObject("value").getString("target"))
            ?.takeIf {
                val c = it.getJSONObject("content")
                c.optString("family") == "relation" && c.optString("object_ref") == id && c.optString("status") == "active"
            }
    }

    fun material(actualScene: String, budget: Int, now: Long, stimulus: JSONObject?): JSONObject {
        // Match only things already experienced. The preset and the environment's future
        // ledger must never be used as a subject retrieval query.
        observeScene(actualScene)
        val mentioned = encountered.toSet()
        // The user's adopted relationship remains true offstage. Do not register the user
        // as encountered: doing so would also retrieve unrelated feelings for a stranger.
        val user = if ("user" in people) relation("user") else null
        val relationships = (mentioned - "user").asSequence().mapNotNull(::relation)
            .distinctBy { it.getString("id") }.take(if (user == null) 4 else 3)
        val preferences = activeFamily("preference", 3)
        val query = actualScene + " " + mentioned.joinToString(" ")
        val feelings = (mentioned.flatMap { records.relevant(it, "other") } + records.relevant(query, "other") + activeFamily("emotion", 2)).filter {
            val c = it.getJSONObject("content")
            c.getString("status") == "active" && c.getString("family") in setOf("emotion", "sentiment", "feeling")
        }.distinctBy { it.getString("id") }.take(4)
        val result = JSONObject().put("identity_established", established)
            .put("identity_record_count", records.count("identity"))
            .put("partial_context", true)
            .put("notice", "这是自己的已保存状态节选，不是梦境脚本或出场名单。未选入不等于不存在；未保存的关系感受不可冒充已有记录。")
        // Reserve the current label before optional excerpts compete for space. Keep the
        // two free-text fields separately bounded so neither can crowd out the other.
        if (user != null) {
            val c = user.getJSONObject("content")
            val background = reference(user).put("label", c.getString("label"))
            result.put("relationships", JSONArray().put(background))
            val name = people.getValue("user")
            val understanding = c.getString("understanding")
            val feeling = c.getString("feeling")
            var limit = 96
            do {
                background.put("person_name", name.prefix(limit))
                    .put("understanding", understanding.prefix(limit))
                    .put("feeling", feeling.prefix(limit))
                    .put("excerpt", name.length > limit || understanding.length > limit || feeling.length > limit)
                limit /= 2
            } while (limit > 0 && SubjectMaterialBudget.estimate(result.toString()) + 32 > budget)
        }
        val rows = mutableListOf<Pair<String, JSONObject>>()
        identity.forEach { rows += "identity" to inner(it) }
        if (!established && initialConfiguration.isNotBlank()) rows += "initial_configuration" to JSONObject()
            .put("source", "initial_configuration_not_adopted_development").put("text", initialConfiguration)
        preferences.forEach { rows += "preferences" to inner(it) }
        relationships.forEach { rows += "relationships" to inner(it).put("person_name", people[it.getJSONObject("content").getString("object_ref")].orEmpty()) }
        feelings.forEach { rows += "feelings" to inner(it) }
        // Each domain gets a share; random material cannot squeeze identity or relationship
        // out. Excerpts are explicitly marked and never count as full adoption reads.
        val included = mutableListOf<Pair<JSONObject, String>>()
        var omitted = 0
        rows.forEach { (lane, source) ->
            val row = JSONObject(source.toString())
            val original = row.getString("text")
            row.put("text", original.take(64)).put("excerpt", original.length > 64)
            val values = result.optJSONArray(lane) ?: JSONArray().also { result.put(lane, it) }
            values.put(row)
            if (SubjectMaterialBudget.estimate(result.toString()) + 32 <= budget) included += row to original
            else { values.remove(values.length() - 1); omitted++ }
        }
        result.put("omitted_records", omitted)
        var grew: Boolean
        do {
            grew = false
            included.forEach { (row, original) ->
                val length = row.getString("text").length
                if (length < original.length) {
                    val next = minOf(length + 64, original.length)
                    row.put("text", original.take(next)).put("excerpt", next < original.length)
                    if (SubjectMaterialBudget.estimate(result.toString()) <= budget) grew = true
                    else row.put("text", original.take(length)).put("excerpt", length < original.length)
                }
            }
        } while (grew)
        check(SubjectMaterialBudget.estimate(result.toString()) <= budget) { "主体梦境状态预算不足，未发送不完整身份请求" }
        return result
    }

    private fun text(c: JSONObject, fields: List<String>) = fields.filter { c.has(it) }
        .joinToString("\n") { "$it: ${c.get(it)}" }

    private fun String.prefix(limit: Int) = take(limit).dropLastWhile { Character.isHighSurrogate(it) }

    private fun reference(row: JSONObject): JSONObject {
        val c = row.getJSONObject("content")
        return JSONObject().put("id", row.getString("id")).put("version", row.getInt("version"))
            .put("family", c.getString("family")).put("kind", c.getString("kind"))
            .put("object_ref", c.opt("object_ref"))
    }

    private fun inner(row: JSONObject): JSONObject {
        val c = row.getJSONObject("content")
        val allowed = when (c.getString("family")) {
            "emotion", "sentiment", "feeling" -> listOf("current_state", "feeling")
            "relation" -> listOf("label", "feeling", "understanding")
            "preference" -> listOf("orientation", "aspect", "description")
            else -> listOf("description", "understanding")
        }
        return reference(row).put("text", text(c, allowed))
    }
}
