package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Entry
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Revision
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.State
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One review belongs to one host-selected role and one binding generation.
 * The repository must recheck both before exposing a snapshot or applying a change. */
internal class YearReview(
    private val role: String,
    private val space: String,
    private val journal: YearRevisionJournal,
    private val repository: Repository
) {
    interface Repository : YearRevisionJournal.Target {
        suspend fun chatEvidence(index: LegacyYears) {}
        val unavailable: List<String> get() = emptyList()
        suspend fun authorize(role: String, space: String)
        suspend fun fields(role: String, space: String): List<Field>
    }

    class Field(
        val recordId: String, val name: String, val label: String,
        val original: Snapshot, val context: CalendarYears.Context
    ) {
        init { require(recordId.isNotBlank() && name.isNotBlank() && label.isNotBlank()) }
    }

    class Item internal constructor(internal val field: Field, val plan: CalendarYears.Preview, val key: String) {
        val label get() = field.label
        val before get() = field.original.text
    }

    val unavailable: List<String> get() = repository.unavailable
    private var preview = emptyMap<String, Item>()

    private var assistance = YearAssistance()
    val modelBatches get() = assistance.batches
    fun clear() {
        assistance = YearAssistance()
        preview = emptyMap()
    }

    suspend fun scan(progress: (String) -> Unit = {}): List<Item> {
        repository.authorize(role, space)
        clear()
        progress("读取这位助手的旧记录…")
        val sources = repository.fields(role, space)
        check(sources.distinctBy { it.recordId to it.name }.size == sources.size) { "记录编号重复，请核对来源。" }
        val index = LegacyYears()
        val batch = UUID.randomUUID().toString()
        val items = mutableListOf<Item>()
        for ((i, field) in sources.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (i % 100 == 0) progress("核对原记录时间 " + (i + 1) + " / " + sources.size)
            val text = field.original.text
            val plan = LegacyYears.local(text, field.context)
            index.index(CalendarYears.visible(text), field.context, plan)
            if (plan.mentions.isNotEmpty()) items += Item(field, plan, "$batch:" + UUID.randomUUID())
        }
        if (items.isNotEmpty()) {
            progress("对照原聊天和重复出现的事件…")
            repository.authorize(role, space)
            repository.chatEvidence(index)
        }
        val questions = YearAssistance()
        for ((i, item) in items.withIndex()) {
            currentCoroutineContext().ensureActive()
            val result = Item(item.field, index.linked(item.before, item.plan), item.key)
            items[i] = result
            questions.add(result)
        }
        repository.authorize(role, space)
        assistance = questions
        preview = items.associateBy { it.key }
        return items
    }

    suspend fun assist(ask: suspend (String) -> String, progress: (Int, Int) -> Unit): List<Item> {
        val original = preview
        val answers = assistance.resolve({ input ->
            repository.authorize(role, space)
            ask(input)
        }, progress)
        repository.authorize(role, space)
        check(original === preview)
        val updated = original.values.map { item ->
            val edits = answers[item.key] ?: return@map item
            Item(item.field, CalendarYears.Preview(item.before, item.plan.mentions.map {
                edits[it.range.first] ?: it
            }), item.key)
        }
        preview = updated.associateBy { it.key }
        assistance = YearAssistance()
        return updated
    }

    suspend fun history(): List<Entry> {
        repository.authorize(role, space)
        return journal.mapEntries { it }.onEach {
            check(it.revision.roleId == role && it.revision.spaceId == space)
        }.sortedByDescending { it.preparedAt }
    }

    // The batch prefix is part of the existing opaque operation ID. Old UUIDs
    // have no prefix, so a pre-upgrade manual edit never joins a new batch.
    data class Log(val id: String, val state: State, val time: Long, val count: Int) {
        val batch get() = id.substringBefore(':')
    }

    suspend fun logs(): List<Log> {
        repository.authorize(role, space)
        return journal.mapEntries { entry ->
            Log(entry.revision.operationId, entry.state, entry.preparedAt, entry.revision.evidence.count { it == '\n' } + 1)
        }.sortedByDescending { it.time }
    }

    suspend fun page(rows: List<Log>): List<Entry> {
        repository.authorize(role, space)
        return rows.map { checkNotNull(journal.read(it.id)) }
    }

    suspend fun apply(items: List<Item>, confirmed: Map<String, Map<Int, Int>>): List<Entry> =
        perform(prepare(items, confirmed) {}, false, {}) { it }

    suspend fun prepare(items: List<Item>, confirmed: Map<String, Map<Int, Int>>,
                        progress: (String) -> Unit): List<String> {
        repository.authorize(role, space)
        require(items.all { preview[it.key] === it } && items.distinctBy { it.key }.size == items.size)
        val keys = items.mapTo(hashSetOf()) { it.key }
        require(keys.containsAll(confirmed.keys))
        // Validate every choice before saving anything. The operation id belongs to this
        // preview, so retrying an interrupted confirmation cannot create another change.
        // Only explicitly checked suggestions and manually filled offsets enter this batch.
        val revisions = items.mapNotNull { item ->
            val choices = confirmed[item.key]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val replacement = item.plan.render(choices)
            if (replacement == item.before) return@mapNotNull null
            Revision(item.key, role, space, item.field.recordId, item.field.name, item.field.original,
                replacement, item.plan.audit(choices))
        }
        for ((i, revision) in revisions.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (i % 10 == 0) progress("保存修订前的原文 " + (i + 1) + " / " + revisions.size)
            journal.prepare(revision)
        }
        return revisions.map { it.operationId }
    }

    // For large jobs the UI collects counts only. Do not retain every pair of
    // original and edited texts again while the preview is still on screen.
    suspend fun <T> perform(ids: List<String>, undo: Boolean, progress: (String) -> Unit,
                            project: (Entry) -> T): List<T> {
        val action = if (undo) "撤销" else "写入"
        return ids.mapIndexed { i, id ->
            currentCoroutineContext().ensureActive()
            if (i % 5 == 0 || i == ids.lastIndex) progress("$action " + (i + 1) + " / " + ids.size)
            project(if (undo) restore(id) else resume(id))
        }
    }

    suspend fun resume(id: String): Entry {
        repository.authorize(role, space)
        val current = checkNotNull(journal.read(id))
        return when (current.state) {
            State.RESTORING -> journal.restore(id, repository)
            State.PREPARED, State.APPLYING -> journal.apply(id, repository)
            else -> current
        }
    }

    suspend fun cancel(id: String): Entry {
        repository.authorize(role, space)
        return journal.cancel(id)
    }

    suspend fun restore(id: String): Entry {
        repository.authorize(role, space)
        return journal.restore(id, repository)
    }
}
