package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.memory.DailyMemoryIndex
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.data.model.CharacterCardMemoryProfileBindingMode
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.data.repository.MemoryHistory
import com.ai.assistance.operit.data.repository.MemoryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** User inspection only. No simulated tool invocation, receipt, acknowledgement, or material delivery. */
internal class LifeRecordReader(private val context: Context) {
    suspend fun original(role: String, chat: String, ref: LifeOrigin): JSONObject? {
        check(AssistantScope.callerId() == null)
        if (ref.owner != role || ref.chat != chat) return null
        return withContext(Dispatchers.IO) {
            val states = InternalStateStore(context)
            suspend fun current() = AssistantWindowRouter.chat(context, role) == chat && !states.requireRecipient(role, chat)
            if (!current()) return@withContext null
            val item = when (ref.kind) {
                "event" -> {
                    val messages = ChatHistoryManager.getInstance(context)
                        .loadChatMessagesWindow(chat, ref.sourceAt, ref.sourceAt)
                    ref.input(messages.asSequence().filter {
                        it.timestamp == ref.sourceAt && it.sender == "user" && !it.isVariantPreview &&
                            it.displayMode == ChatMessageDisplayMode.NORMAL
                    }.map { states.spokenMessage(it.content) })
                }
                "message" -> {
                    val history = ChatHistoryManager.getInstance(context)
                    val m = history.assistantActivityDetail(role, ref.id.toLong(), ref.start).message
                    val sender = ContactLedger.savedAuthor(context, role, m.chatId, m.messageId, m.timestamp, m.sender, m.variantIndex)
                    ref.message(m.chatId, m.messageId, m.timestamp, m.variantIndex, m.sourceStart, sender, m.content)
                        ?.also { row ->
                            val content = row.getJSONObject("content")
                            content.put("text", MemoryHistory.visibleText(content.getString("text")))
                        }
                }
                "study_note", "study_reply" -> ref.study(StudyStore(context, role).book(ref.container))
                "memory" -> memory(ref)
                "activity_part" -> {
                    suspend fun ownsSource() = ref.sourceChat == chat ||
                        AssistantWindowRouter.ownsPrivate(context, role, ref.sourceChat)
                    if (!ownsSource()) return@withContext null
                    val store = CompanionStore(context)
                    val activity = store.activityRead(role, "activity", ref.container) ?: return@withContext null
                    val part = store.activityRead(role, "activity_part", ref.id) ?: return@withContext null
                    ref.activity(part, activity)?.takeIf { ownsSource() }
                }
                else -> null
            }
            if (item != null && current()) item else null
        }
    }

    private suspend fun profile(ref: LifeOrigin): String? {
        if (ref.container == "daily") return DailyMemoryStore(context).config(ref.owner)?.getString("profile")
        val card = CharacterCardManager.getInstance(context).getCharacterCard(ref.owner)
        if (CharacterCardMemoryProfileBindingMode.normalize(card.memoryProfileBindingMode) !=
            CharacterCardMemoryProfileBindingMode.FIXED_PROFILE) return null
        return card.memoryProfileId?.takeIf { it.isNotBlank() && InnerStructure.hash(it) == ref.container }
    }

    private suspend fun memory(ref: LifeOrigin): JSONObject? {
        val profileId = profile(ref) ?: return null
        val daily = ref.container == "daily"
        val repo = MemoryRepository(context, profileId)
        val current = repo.findMemoryByUuid(ref.id) ?: return null
        if (current.uuid != ref.id || daily && current.properties.none { it.key == "daily:actor" && it.value == ref.owner }) return null
        val latest = MemoryHistory.version(current)
        if (daily) {
            val registered = DailyMemoryIndex(context).row(ref.owner, ref.id) ?: return null
            if (registered.getInt("version") != latest) return null
        }
        val result = when {
            latest.toLong() == ref.version -> ref.memory(current.uuid, latest, current.updatedAt.time, current.content, false)
            latest.toLong() > ref.version -> {
                val old = if (daily) {
                    val page = repo.dailyHistory(ref.id, 0, ref.version.toInt())
                    if (page.getString("uuid") != ref.id || page.getLong("total") != 1L) return null
                    page.getJSONArray("items").getJSONObject(0)
                } else MemoryHistory.revisions(current).singleOrNull {
                    it.optString("uuid") == ref.id && it.optLong("version") == ref.version
                } ?: return null
                ref.memory(old.getString("uuid"), old.getInt("version"), old.getLong("updated_at"), old.getString("content"), true)
            }
            else -> null
        }
        return result?.takeIf { profile(ref) == profileId }
    }
}
