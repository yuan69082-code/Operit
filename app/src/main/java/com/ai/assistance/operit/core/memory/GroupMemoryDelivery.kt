package com.ai.assistance.operit.core.memory

import android.content.Context
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.CharacterGroupCardManager
import com.ai.assistance.operit.data.repository.MemoryAutoSaveCandidateRepository
import com.ai.assistance.operit.data.repository.MemoryTaskBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The user chooses the destination. Neither foreground navigation nor the
 * first speaker of a group is an instruction to send it to that person's pool. */
internal class GroupMemoryDelivery(private val context: Context) {
    internal data class Target(val name: String, val binding: MemoryTaskBinding, val daily: Boolean)

    private val cards = CharacterCardManager.getInstance(context)

    suspend fun targets(chat: String, group: String): List<Target> = withContext(Dispatchers.IO) {
        require(group.isNotBlank())
        val members = CharacterGroupCardManager.getInstance(context).getCharacterGroupCard(group)
            ?.members.orEmpty().sortedBy { it.orderIndex }.distinctBy { it.characterCardId }
        val byId = cards.getAllCharacterCards().associateBy { it.id }
        val store = DailyMemoryStore(context)
        members.mapNotNull { member ->
            val actor = member.characterCardId
            val card = byId[actor] ?: return@mapNotNull null
            val binding = MemoryTaskBinding.capture(context, actor, chat, card.memoryProfileId)
                ?.takeIf { it.group == group } ?: return@mapNotNull null
            val daily = store.config(actor)?.getString("profile") == binding.profile
            if (!daily && store.legacyRetired(binding.profile)) return@mapNotNull null
            Target(card.name, binding, daily)
        }
    }

    suspend fun deliver(target: Target, messages: List<ChatMessage>): Int = withContext(Dispatchers.IO) {
        val binding = target.binding
        val group = requireNotNull(binding.group)
        require(messages.isNotEmpty() && messages.all { it.sender == "user" && it.content.isNotBlank() && it.timestamp > 0 }) {
            "请重新选择已保存的用户发言。"
        }
        val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
        DailyMemoryCollector.withPoolLock(binding.actor) {
            cards.withStableMemoryBinding {
                binding.requireCurrent(context, binding.profile, binding.chat)
                val selection = GroupMemorySelection(db)
                val store = DailyMemoryStore(db)
                if (target.daily) {
                    require(store.config(binding.actor)?.getString("profile") == binding.profile) { MemoryTaskBinding.CHANGED }
                    require(DailyMemoryCloud.mayWork(db, binding.actor)) { "请在已指定且可整理的手机上选择，未转交这些发言。" }
                    selection.collect(binding.actor, group, binding.chat, messages)
                } else {
                    require(!store.legacyRetired(binding.profile)) { MemoryTaskBinding.CHANGED }
                    selection.verify(group, binding.chat, messages)
                    val repository = MemoryAutoSaveCandidateRepository(context, binding.profile)
                    val waiting = repository.selectedTimes(binding)
                    val times = messages.map { it.timestamp }.distinct().filterNot { it in waiting }
                    if (times.isNotEmpty()) {
                        repository.enqueueSelectedUserMessages(binding, binding.chat, times)
                    }
                    times.size
                }
            }
        }
    }
}
