package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.DreamDesign
import com.ai.assistance.operit.core.companion.DreamMaterialCatalog
import com.ai.assistance.operit.core.companion.DreamTrigger
import com.ai.assistance.operit.core.companion.SubjectStateBoundary
import com.ai.assistance.operit.core.memory.MemoryReplica
import org.json.JSONObject

/** Mirror the lived dream, never a model request, claim, wake or executable retry. */
internal class MindReplica(context: Context, private val role: String, private val first: Boolean) : CompanionSource {
    override val domain = "mind"
    private val store = CompanionStore(context)
    private val archive = store.syncArchive(role)
    private val memory = MemoryReplica(context, role)
    private val scope = SubjectStateBoundary.scope(role, "internal-state")
    private val settings = mapOf("dream_trigger" to "room:$role", "enabled" to "dream-night:$role", "preset" to "dream-night:$role")
    private val kinds = setOf("dream_process", "dream_step", "life_run", "recall_history")
    private var since = -1L
    private var reviewSince = -1L
    private var attentionSince = -1L
    private var settingsSince = -1L

    override fun generation() = archive.syncRevision() + CompanionStore.mindChanges.get() +
        MemoryReplica.changes.get() + MemoryReplica.reviewChanges.get()

    override fun keys(): List<String> = buildList {
        val now = archive.syncRevision()
        val reviews = MemoryReplica.reviewChanges.get()
        val seen = MemoryReplica.changes.get()
        val documents = CompanionStore.mindChanges.get()
        if (documents != settingsSince) addAll(settings.keys)
        addAll(archive.syncKeys(kinds, since).filter(::supported).sortedBy {
            when (it.substringBefore(':')) {
                "dream_step" -> 0
                "dream_process" -> 1
                else -> 2
            }
        })
        if (reviewSince != reviews) addAll(memory.reviewedKeys())
        if (seen != attentionSince) add("attention")
        attentionSince = seen
        settingsSince = documents
        since = now
        reviewSince = reviews
    }

    override fun rescan() {
        since = -1L
        reviewSince = -1L
        attentionSince = -1L
        settingsSince = -1L
    }

    private fun supported(key: String) = key.startsWith("life_run:dream-series:") ||
        key.startsWith("dream_process:dream:") || key.startsWith("dream_step:dream:") || key.startsWith("recall_history:")

    override fun read(key: String): JSONObject? {
        if (key == "attention") return memory.attention()
        if (key.startsWith("review:")) return memory.review(key.substringAfter(':'))
        settings[key]?.let { target ->
            return store.read(target).opt(key)?.let { JSONObject().put(key, it) }
        }
        require(supported(key))
        val kind = key.substringBefore(':')
        val id = key.substringAfter(':')
        if (kind == "recall_history") return archive.recallReceipt(id)?.also { verifyRecall(it) }
        return archive.categoryRow(kind, id)?.let { dream(kind, it) }
    }

    private fun verifyRecall(row: JSONObject) {
        val event = row.getJSONObject("event")
        require(row.getString("chat").isNotBlank() && event.getJSONObject("origin").getString("owner") == role)
        event.optJSONObject("target")?.let { require(it.getString("owner") == role) }
    }

    private fun fields(row: JSONObject, names: List<String>) = JSONObject().apply {
        for (name in names) if (row.has(name)) put(name, row.get(name))
    }

    private fun dream(kind: String, row: JSONObject): JSONObject? {
        require(row.getString("owner") == role)
        val out = fields(row, listOf("id","parent","owner","at","storage_kind","version"))
        when (kind) {
            "dream_step" -> {
                if (row.getString("status") != "completed") return null
                require(row.getString("id") == row.getString("parent") + ":" + row.getInt("step"))
                for (name in listOf("status","step","actor","text","reality","source_regions","outcome")) out.put(name,row.opt(name))
            }
            "dream_process" -> {
                for (name in listOf("source_chat","local_chat","rest_version","rest_session","design_version","reality",
                    "status","next_step","end_reason","stopped_at","retry_count","manual_resume_count","decided_at",
                    "continuation_decision","cross_night","index_text")) out.put(name,row.opt(name))
                row.optJSONObject("plan")?.let { out.put("plan", fields(it, listOf("steps","theme_mode","theme_count","episode","continue_from"))) }
                row.optJSONObject("design")?.let { out.put("design", fields(it, listOf("version","theme_mode","themes",
                    "basis","rhythm","intensity","interactions","continuation"))) }
            }
            "life_run" -> {
                require(row.getString("parent") == "dream_series")
                for (name in listOf("number","choice","declined","asked_at","ask_after")) out.put(name,row.opt(name))
            }
            else -> error("unknown dream record")
        }
        return out
    }

    private fun validatePreset(preset: JSONObject) {
        require(preset.getString("status") in setOf("pending","used","cancelled") && preset.getString("id").isNotBlank())
        val selection = preset.getJSONObject("selection")
        DreamDesign.presetTurns(selection)
        require(selection.getString("theme") in DreamDesign.themes && selection.getString("intensity") in DreamDesign.intensities)
        selection.optJSONArray("selected")?.let { selected ->
            require(selected.length() <= 4)
            for (i in 0 until selected.length()) {
                val item = selected.getJSONObject(i)
                require(item.getString("owner") == role && item.getString("kind") in DreamMaterialCatalog.kinds)
                item.optJSONObject("locator")?.let { require(it.optString("owner",role) == role) }
            }
        }
    }

    private fun preferLocal(key: String, local: JSONObject, remote: JSONObject): Boolean {
        if (key == "preset") {
            val here = local.getJSONObject(key)
            val there = remote.getJSONObject(key)
            val progress = listOf("pending","cancelled","used")
            if (here.getString("id") == there.getString("id"))
                return progress.indexOf(here.getString("status")) > progress.indexOf(there.getString("status"))
            // Same rule as the editor: another draft for an already consumed date cannot reopen it.
            if (here.optString("status") == "used" && there.optString("status") == "pending" &&
                !here.isNull("night_date") && here.optString("night_date") == there.optString("night_date")) return true
        }
        if (supported(key) && !key.startsWith("recall_history:")) return local.getLong("version") > remote.getLong("version")
        return false
    }

    override fun merge(key: String, base: JSONObject?, local: JSONObject?, remote: JSONObject?): CompanionMerge.Result {
        if (local != null && remote != null) {
            if (key == "attention") return CompanionMerge.Result(MemoryReplica.combine(local, remote), false)
            if (preferLocal(key,local,remote)) return CompanionMerge.Result(local, false)
        }
        return CompanionMerge.merge(key,base,local,remote)
    }

    override suspend fun apply(key: String, expected: String?, row: JSONObject?) {
        requireNotNull(row)
        if (key == "attention") return memory.receiveAttention(expected, row)
        if (key.startsWith("review:")) return memory.receiveReview(key.substringAfter(':'), expected, row)
        require(key in settings || supported(key))
        store.syncLocked(settings[key] ?: scope) {
            val local = read(key)
            check(local?.toString() == expected) { "companion_changed_locally" }
            if (local != null && preferLocal(key,local,row)) {
                rescan()
                return@syncLocked
            }
            if (key in settings) {
                when (key) {
                    "dream_trigger" -> DreamTrigger.valueOf(row.getString(key))
                    "enabled" -> require(row.get(key) is Boolean)
                    "preset" -> validatePreset(row.getJSONObject(key))
                }
                // Preserve the local frozen claim and the locally configured provider binding.
                store.update(settings.getValue(key)) { it.put(key,row.get(key)) }
                return@syncLocked
            }
            val kind = key.substringBefore(':')
            val id = key.substringAfter(':')
            if (kind == "recall_history") {
                verifyRecall(row)
                archive.receiveRecall(id,expected,row)
                return@syncLocked
            }
            val old = archive.categoryRow(kind,id)
            // An unprojected local step can be in flight. Never replace the original runner's checkpoint.
            if (old != null && !old.optBoolean("replica_only") && (first || local == null ||
                old.optString("status") in setOf("running","resume_authorized","resume_claimed"))) return@syncLocked
            val copy = requireNotNull(dream(kind,row)).put("replica_only",true)
            archive.receiveCurrent(kind,id,old?.toString(),copy)
        }
    }

    override fun close() = archive.close()
}
