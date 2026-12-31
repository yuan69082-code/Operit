package com.ai.assistance.operit.core.chronology

import android.content.Context
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Revision
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import com.ai.assistance.operit.core.memory.DailyMemoryCloud
import com.ai.assistance.operit.core.memory.DailyMemoryPublisher
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.core.memory.MemorySpaceClaims
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.MemoryHistory
import com.ai.assistance.operit.data.repository.MemoryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/** Access is always resolved by the host, never by an ID stored in a journal. */
internal class MemoryYearSource(
    private val context: Context, private val role: String, private val profile: String,
    private val generation: Long
) : YearSource {
    override val prefix = "memory:"
    private val cards get() = CharacterCardManager.getInstance(context)
    private val store by lazy { DailyMemoryStore(context) }
    private val scope = profile.length.toString() + ":" + profile + ":" + generation

    private suspend fun <T> bound(work: suspend (Map<String, String>, Boolean) -> T): T =
        cards.withStableMemoryBinding {
            check(AssistantScope.callerId() == null && !AssistantScope.isGroup(role))
            val bindings = cards.memoryBindings()
            require(bindings[role] == profile && cards.memoryGeneration(role) == generation) {
                "记忆库已切换，请重新核对。"
            }
            val claims = MemorySpaceClaims.read(context, bindings, remember = false)
            claims.requireOwner(role, profile)
            val active = store.config(role)?.takeIf { it.getString("profile") == profile }
            val spaces = mutableMapOf("active" to profile)
            val retired = active?.optString("legacy_profile")
            if (!retired.isNullOrBlank() && retired != profile && claims.allows(role, retired))
                spaces["previous-" + MemoryHistory.digest(retired)] = retired
            work(spaces, active != null)
        }

    override suspend fun fields(): List<YearReview.Field> = withContext(Dispatchers.IO) {
        bound { spaces, daily ->
            val out = mutableListOf<YearReview.Field>()
            for ((key, space) in spaces) {
                val repo = MemoryRepository(context, space)
                var offset = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val page = repo.yearPage(offset)
                    for (row in page) {
                        val id = "$prefix$key:" + row.uuid
                        if (row.isDocumentNode) {
                            for (chunk in repo.getChunksForMemory(row.id)) {
                                out.add(YearReview.Field(id, "chunk:" + chunk.id,
                                    "文档副本 · 第" + (chunk.chunkIndex + 1) + "段（仅本机）", repo.yearChunk(row, chunk),
                                    CalendarYears.Context(CalendarYears.Source.MARKDOWN)))
                            }
                        } else repo.yearNote(row)?.let {
                            val label = if (key == "active") "普通记忆" else "原记忆库"
                            // Import/sync time and updatedAt do not date an older text.
                            val written = row.createdAt.takeIf { timestamp ->
                                timestamp.time > 0 && row.source in setOf("user_input", "memory_analysis", "chat_summary")
                            }?.toInstant()?.atZone(ZoneId.systemDefault())?.toLocalDate()
                            out.add(YearReview.Field(id, "note", "$label · 标题与正文", it,
                                CalendarYears.Context(CalendarYears.Source.MARKDOWN, written)))
                        }
                    }
                    if (page.size < 48) break
                    offset += page.size
                }
            }
            if (daily) {
                collectDaily(true, out)
                collectDaily(false, out)
            }
            out
        }
    }

    private suspend fun collectDaily(pool: Boolean, out: MutableList<YearReview.Field>) {
        var after = ""
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = store.yearPage(role, pool, after)
            for (row in page) {
                val payload = row.getJSONObject("payload")
                val body = if (pool) payload else payload.getJSONObject("memory")
                // Explicit verbatim captures remain the original, including title snippets.
                if (body.getString("text").startsWith("用户原话：")) continue
                val text = MemoryYearText.join(body.getString("title"), body.getString("text"))
                val kind = if (pool) "draft" else "formal"
                val label = if (pool) "今日池" else "正式记忆"
                val proof = evidence(payload) ?: continue
                out.add(YearReview.Field("$prefix$kind:" + row.getString("id"), "narrative", "$label · 标题与正文",
                    Snapshot(row.getInt("version").toString(), text), MemoryYearText.context(text, proof, legacy = true)))
            }
            if (page.size < 48) break
            after = page.last().getString("id")
        }
    }

    private suspend fun evidence(payload: JSONObject): List<MemoryYearText.Quote>? {
        val points = payload.getJSONArray("evidence")
        val quotes = mutableListOf<MemoryYearText.Quote>()
        for (i in 0 until points.length()) {
            val point = points.getJSONObject(i)
            val source = store.yearSource(role, point.getString("source")) ?: return null
            when (source.getString("author")) {
                "legacy_record" -> try {
                    MemorySpaceClaims.requireOrigins(context, role, listOf(source.getString("chat")))
                } catch (_: IllegalArgumentException) { return null }
                "user", "ai", "assistant" -> {
                    val quote = point.getString("quote")
                    val raw = source.getString("text")
                    val first = raw.indexOf(quote)
                    // A continuation may have lost its opening quote or Markdown fence.
                    val start = when {
                        source.getInt("start") != 0 -> -1
                        first == raw.lastIndexOf(quote) -> first
                        else -> point.optInt("start", -1)
                    }
                    quotes.add(MemoryYearText.Quote(LocalDate.parse(source.getString("day")), quote, raw, start))
                }
            }
        }
        return quotes
    }

    override suspend fun compareAndSet(
        revision: Revision, expected: Snapshot, replacement: String, mutationId: String
    ): String? = withContext(Dispatchers.IO) {
        require(revision.roleId == role && revision.spaceId == scope && revision.recordId.startsWith(prefix))
        require(MemoryYearText.operation.matches(mutationId))
        require(CalendarYears.addition(expected.text, replacement) || CalendarYears.addition(replacement, expected.text))
        val address = revision.recordId.removePrefix(prefix)
        val kind = address.substringBefore(':')
        val id = address.substringAfter(':', "")
        require(id.isNotBlank())
        bound { spaces, daily ->
            if (kind in spaces) {
                val part = when {
                    revision.field == "note" -> null
                    revision.field.startsWith("chunk:") -> revision.field.substringAfter(':').toLong().also { require(it > 0) }
                    else -> error("无法识别记忆字段")
                }
                MemoryRepository(context, spaces.getValue(kind)).reviseYear(id, part, expected, replacement, mutationId)
            } else {
                require(kind in setOf("draft", "formal") && revision.field == "narrative")
                if (!daily) return@bound null
                val version = expected.version.toInt()
                val cloud = DailyMemoryCloud(context)
                cloud.ensureWriter(role)
                withContext(DailyMemoryCloud.executionContext(role)) {
                    if (kind == "draft") draft(cloud, id, version, expected.text, replacement, mutationId)
                    else publish(id, version, expected.text, replacement, mutationId)
                }
            }
        }
    }

    private suspend fun draft(cloud: DailyMemoryCloud, id: String, version: Int, before: String, after: String, op: String): String? {
        val reason = MemoryYearText.REASON + " " + op
        if (store.yearDraftCommitted(role, id, version, reason)) return Math.addExact(version, 1).toString()
        val row = store.yearDraft(role, id) ?: return null
        val body = row.getJSONObject("payload")
        if (row.getInt("version") != version || MemoryYearText.join(body.getString("title"), body.getString("text")) != before ||
            evidence(body) == null) return null
        val input = MemoryYearText.draftInput(body, after)
        if (input.getString("title").length > 160 || input.getString("text").length > 1600) return null
        store.amendDraft(role, id, version, input, reason, validateOnly = true)
        cloud.draft(role, "edit", id, JSONObject().put("expected_version", version).put("payload", input).put("reason", reason))
        return store.amendDraft(role, id, version, input, reason).getInt("version").toString()
    }

    private suspend fun publish(id: String, version: Int, before: String, after: String, op: String): String? {
        val receipt = store.receipt(role, op)
        val publisher = DailyMemoryPublisher(context)
        if (receipt.optString("state") in setOf("prepared", "needs_review", "saved")) {
            val request = store.operationRequest(role, op)
            val body = request.getJSONObject("memory")
            require(MemoryYearText.yearPublication(request) && request.getString("target_uuid") == id &&
                request.getInt("expected_version") == version &&
                MemoryYearText.join(body.getString("title"), body.getString("text")) == after)
            if (receipt.getString("state") == "saved") return receipt.getJSONObject("result").getInt("version").toString()
            if (evidence(request) == null) return null
            return publisher.saveRecordedRequest(role, request).getInt("version").toString()
        }
        val current = store.record(role, id) ?: return null
        if (current.getInt("version") != version) return null
        val original = store.operationRequest(role, current.getString("receipt"))
        val body = original.getJSONObject("memory")
        val title = body.getString("title")
        val text = body.getString("text")
        if (MemoryYearText.join(title, text) != before || text.startsWith("用户原话：") || evidence(original) == null) return null
        val repo = MemoryRepository(context, profile)
        val live = repo.findMemoryByUuid(id) ?: return null
        if (MemoryHistory.version(live) != version || live.title != title || live.content != text) return null
        val (newTitle, newBody) = MemoryYearText.split(title, text, after)
        if (newTitle.length > 160 || newBody.length > 2400) return null
        if (newTitle != title && repo.findMemoriesByTitle(newTitle).isNotEmpty()) return null
        // Omitted links and state_refs retain the current authoritative bindings.
        val request = JSONObject().put("operation_id", op).put("target_uuid", id).put("expected_version", version)
            .put("memory", body.put("title", newTitle).put("text", newBody))
            .put("evidence", original.getJSONArray("evidence")).put("reason", MemoryYearText.REASON).put("change", "repair")
        return publisher.save(role, request).getInt("version").toString()
    }
}
