package com.ai.assistance.operit.ui.features.settings.screens

import android.content.Context
import com.ai.assistance.operit.core.companion.AssistantWindowRouter
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.InternalStateStore
import com.ai.assistance.operit.core.memory.*
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.repository.MemoryRepository
import org.json.JSONObject
import java.time.ZoneId

internal data class JournalProof(val point: JSONObject, val source: JSONObject?)
internal data class JournalLink(val description: String, val title: String?, val key: JournalKey?)
internal data class JournalArticle(
    val head: JournalKey, val memory: JSONObject?, val zone: ZoneId, val reason: String?,
    val sources: List<JournalProof>, val links: List<JournalLink>, val moreLinks: Boolean, val moreSources: Boolean,
)

/** A memory belongs to an assistant. A recall or note additionally belongs to a
 * particular private chat. Recheck the latter on both sides of asynchronous reads. */
internal class JournalArchive(private val context: Context, val actor: String, private val chat: String?) {
    private val index get() = DailyMemoryIndex(context)
    private val store get() = DailyMemoryStore(context)
    private val journal get() = MemoryJournal(AppDatabase.getDatabase(context).openHelper.writableDatabase)
    private suspend fun checkChat(expected: String) {
        check(AssistantWindowRouter.chat(context, actor) == expected)
        check(!InternalStateStore(context).requireRecipient(actor, expected))
    }
    private suspend fun <T> read(block: suspend () -> T): T {
        require(actor.isNotBlank() && !actor.startsWith("group:"))
        if (chat != null) checkChat(chat)
        val data = block()
        if (chat != null) checkChat(chat)
        return data
    }

    suspend fun article(key: JournalKey, quotes: Int, relations: Int): JournalArticle = read {
        val zone = ZoneId.of(requireNotNull(store.config(actor)).getString("zone"))
        val head = requireNotNull(index.row(actor, key.uuid)).getInt("version")
        val current = JournalKey(key.uuid, head)
        val snapshot = if (key.version in 1 until head) {
            MemoryRepository(context, store.profile(actor)).dailyHistory(key.uuid, 0, key.version)
                .takeIf { it.getString("uuid") == key.uuid && it.getLong("total") == 1L }
                ?.getJSONArray("items")?.optJSONObject(0)?.takeIf { it.optInt("version") == key.version }
        } else null
        val memory = if (key == current)
            index.detail(actor, key.uuid, quotes, currentEvidenceOnly = true).also { check(it.getInt("version") == head) }
            else snapshot?.let { journalHistoryMemory(actor, key, it) }
        val evidence = if (memory == null) emptyList() else (snapshot ?: memory).optJSONArray("evidence")?.memoryRows().orEmpty()
        val sources = evidence.map { JournalProof(it, journal.proof(actor, it)) }
        MemorySpaceClaims.requireOrigins(context, actor, sources.mapNotNull { proof ->
            proof.source?.takeIf { it.optString("author") == "legacy_record" }?.optString("chat")
        })
        val page = if (key != current) null else if (relations == 0) memory?.getJSONObject("links")
            else index.edges(actor, key.uuid, relations)
        val links = page?.getJSONArray("items")?.memoryRows().orEmpty().map { item ->
            val id = if (item.getString("source") == key.uuid) item.getString("target") else item.getString("source")
            val other = index.row(actor, id)
            JournalLink(item.getString("description"), other?.getString("title")?.let(::journalTitle),
                other?.let { JournalKey(id, it.getInt("version")) })
        }
        check(index.row(actor, key.uuid)?.optInt("version") == head)
        JournalArticle(current, memory, zone, snapshot?.takeIf { memory != null }?.optString("reason"), sources, links,
            page?.isNull("next_offset") == false, memory?.isNull("next_offset") == false)
    }

    suspend fun history(key: JournalKey, offset: Int): JSONObject = read {
        val row = requireNotNull(index.row(actor, key.uuid))
        val head = row.getInt("version")
        val data = MemoryRepository(context, store.profile(actor)).dailyHistory(key.uuid, offset)
        // The object store may be ahead of the published index after an interrupted save.
        val entries = data.getJSONArray("items").memoryRows().filter { it.optInt("version") in 1 until head }
        data.put("items", org.json.JSONArray(entries))
    }

    suspend fun original(id: String, offset: Int) = read {
        MemorySpaceClaims.refresh(context)
        DailyMemoryTransfer(context).original(actor, id, offset)
    }

    suspend fun effects(key: JournalKey, offset: Int): Pair<String, List<JSONObject>> {
        val window = chat ?: requireNotNull(AssistantWindowRouter.chat(context, actor))
        checkChat(window)
        val rows = CompanionStore(context).recallPage(actor, window, "memory:${key.uuid}", offset)
        checkChat(window)
        return window to rows
    }
}
