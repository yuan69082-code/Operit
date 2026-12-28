package com.ai.assistance.operit.data.repository

import android.content.Context
import com.ai.assistance.operit.core.memory.MemorySpaceClaims
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.CharacterGroupCardManager
import org.json.JSONException
import org.json.JSONObject

/** Local provenance for queued extractions. Kept out of prompts, search and sync.
 * The owner is the initiating speaker, including for a group conversation. */
@ConsistentCopyVisibility
data class MemoryTaskBinding internal constructor(
    val actor: String, val profile: String, val generation: Long, val chat: String, val group: String?
) {
    init {
        require(actor.isNotBlank() && profile.isNotBlank() && chat.isNotBlank() && generation >= 0)
        require(group == null || group.isNotBlank())
    }

    internal fun encode(): String = JSONObject().put("actor", actor).put("profile", profile)
        .put("generation", generation).put("chat", chat).put("group", group ?: JSONObject.NULL).toString()

    internal suspend fun current(context: Context, target: String, source: String): Boolean {
        if (profile != target || chat != source) return false
        val cards = CharacterCardManager.getInstance(context)
        val bindings = cards.memoryBindings()
        if (bindings[actor] != profile || cards.memoryGeneration(actor) != generation) return false
        val row = AppDatabase.getDatabase(context).chatDao().getChatById(chat) ?: return false
        if (row.characterGroupId?.takeIf { it.isNotBlank() } != group) return false
        if (group == null) {
            if (row.characterCardId != actor) return false
        } else if (CharacterGroupCardManager.getInstance(context).getCharacterGroupCard(group)
                ?.members?.none { it.characterCardId == actor } != false) return false
        return MemorySpaceClaims.read(context, bindings, remember = false).allows(actor, profile) &&
            cards.memoryGeneration(actor) == generation
    }

    internal suspend fun requireCurrent(context: Context, target: String, source: String) {
        require(current(context, target, source)) { CHANGED }
    }

    companion object {
        internal const val CHANGED = "聊天或记忆库归属已变化，原候选保留。请在所属聊天重新选择需要记下的消息。"
        internal const val UNKNOWN = "旧候选缺少入队时的归属，原记录保留。请在所属聊天重新选择需要记下的消息。"

        internal suspend fun capture(context: Context, actor: String, chat: String, target: String?): MemoryTaskBinding? {
            if (actor.isBlank() || chat.isBlank()) return null
            val cards = CharacterCardManager.getInstance(context)
            val generation = cards.memoryGeneration(actor)
            val profile = cards.memoryBindings()[actor] ?: return null
            if (!target.isNullOrBlank() && target != profile) return null
            val row = AppDatabase.getDatabase(context).chatDao().getChatById(chat) ?: return null
            val group = row.characterGroupId?.takeIf { it.isNotBlank() }
            return MemoryTaskBinding(actor, profile, generation, chat, group).takeIf { it.current(context, profile, chat) }
        }

        internal fun decode(value: String?): MemoryTaskBinding? {
            if (value.isNullOrBlank()) return null
            return try {
                val json = JSONObject(value)
                val group = json.get("group")
                val generation = json.get("generation")
                if (generation !is Long && generation !is Int) return null
                MemoryTaskBinding(json.get("actor") as? String ?: return null,
                    json.get("profile") as? String ?: return null, (generation as Number).toLong(),
                    json.get("chat") as? String ?: return null,
                    if (group == JSONObject.NULL) null else group as? String ?: return null)
            } catch (_: JSONException) { null }
              catch (_: IllegalArgumentException) { null }
        }
    }
}
