package com.ai.assistance.operit.core.memory

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** The human browser may be pinned to a different card from the current chat.
 * Keep the original grant through graph loading and asynchronous embedding. */
internal data class MemoryPageBinding(val owner: String, val profile: String, val generation: Long) {
    // Same routing convention as the daily panel. Only null may open the legacy graph.
    private suspend fun inspect(context: Context, cards: CharacterCardManager): String? {
        val browser = cards.memoryBrowserOwner.first().ifEmpty { AssistantScope.currentId(context) }
        if (browser != owner || cards.memoryGeneration(owner) != generation) return ""
        val bindings = cards.memoryBindings()
        val current = if (AssistantScope.isGroup(owner)) "assistant_$owner" else bindings[owner]
        if (current != profile || !MemorySpaceClaims.read(context, bindings).allows(owner, profile)) return ""
        val managed = DailyMemoryStore(context).actorForProfile(profile)
        return if (managed == null && profile.startsWith("daily_")) "" else managed
    }

    suspend fun managedBy(context: Context): String? = withContext(Dispatchers.IO) {
        val cards = CharacterCardManager.getInstance(context)
        cards.withStableMemoryBinding { inspect(context, cards) }
    }

    suspend fun requireLegacy(context: Context) {
        require(managedBy(context) == null) { "记忆库归属已变化，请重新打开记忆库。" }
    }

    // Never hold the binding mutex over embedding. Revalidate inside the same
    // critical section as the local ObjectBox write, including after Q -> R -> Q.
    suspend fun <T> commit(context: Context, write: () -> T): T = withContext(Dispatchers.IO) {
        val cards = CharacterCardManager.getInstance(context)
        cards.withStableMemoryBinding {
            require(inspect(context, cards) == null) { "记忆库归属已变化，未保存。请重新打开记忆库。" }
            currentCoroutineContext().ensureActive()
            write()
        }
    }
}
