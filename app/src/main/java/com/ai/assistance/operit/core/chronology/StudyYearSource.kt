package com.ai.assistance.operit.core.chronology

import android.content.Context
import com.ai.assistance.operit.core.companion.StudyStore

/** The outer review repository holds the generation-checked memory binding lock. */
internal class StudyYearSource(
    context: Context, private val role: String, profile: String, generation: Long
) : YearSource {
    private val space = "${profile.length}:$profile:$generation"
    private val store = StudyStore(context, role)
    override val prefix = "study:"
    override suspend fun fields(): List<YearReview.Field> = store.reviewFields()

    override suspend fun compareAndSet(revision: YearRevisionJournal.Revision,
                                      expected: YearRevisionJournal.Snapshot,
                                      replacement: String, mutationId: String): String? {
        if (revision.roleId != role || revision.spaceId != space || !revision.recordId.startsWith(prefix)) return null
        val id = revision.recordId.removePrefix(prefix)
        if (id.isBlank() || ':' in id) return null
        val limit = when {
            revision.field.startsWith("note:") -> 10000
            revision.field.endsWith(":text") -> 50000
            else -> 200
        }
        if (replacement.length > limit) return null
        return store.reviseYear(id, revision.field, expected, replacement, mutationId)
    }
}
