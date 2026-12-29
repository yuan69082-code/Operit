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

    class Item internal constructor(internal val field: Field, val plan: CalendarYears.Preview) {
        val key = UUID.randomUUID().toString()
        val label get() = field.label
        val before get() = field.original.text
    }

    val unavailable: List<String> get() = repository.unavailable
    private var preview = emptyMap<String, Item>()

    suspend fun scan(): List<Item> {
        repository.authorize(role, space)
        preview = emptyMap()
        val sources = repository.fields(role, space)
        check(sources.distinctBy { it.recordId to it.name }.size == sources.size) { "记录编号重复，请核对来源。" }
        val items = sources.mapNotNull { field ->
            currentCoroutineContext().ensureActive()
            val plan = CalendarYears.preview(field.original.text, field.context)
            if (plan.mentions.isEmpty()) null else Item(field, plan)
        }
        repository.authorize(role, space)
        preview = items.associateBy { it.key }
        return items
    }

    suspend fun history(): List<Entry> {
        repository.authorize(role, space)
        return journal.operationIds().map { id -> checkNotNull(journal.read(id)) }.onEach {
            check(it.revision.roleId == role && it.revision.spaceId == space)
        }.sortedByDescending { it.preparedAt }
    }

    suspend fun apply(items: List<Item>, confirmed: Map<String, Map<Int, Int>>): List<Entry> {
        repository.authorize(role, space)
        require(items.all { preview[it.key] === it } && items.distinctBy { it.key }.size == items.size)
        require(confirmed.keys.all { key -> items.any { it.key == key } })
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
        for (revision in revisions) {
            currentCoroutineContext().ensureActive()
            journal.prepare(revision)
        }
        return revisions.map { revision ->
            currentCoroutineContext().ensureActive()
            resume(revision.operationId)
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
