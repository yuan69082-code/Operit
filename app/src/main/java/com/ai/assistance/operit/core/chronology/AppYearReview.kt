package com.ai.assistance.operit.core.chronology

import android.content.Context
import com.ai.assistance.operit.core.memory.MemorySpaceClaims
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.ProfileYearReview

internal fun appYearReview(
    context: Context, role: String, profile: String, generation: Long, profiles: ProfileYearReview
): YearReview {
    val app = context.applicationContext
    val cards = CharacterCardManager.getInstance(app)
    suspend fun verify() {
        check(AssistantScope.callerId() == null)
        require(cards.memoryGeneration(role) == generation) { "记忆库已经切换，请重新打开。" }
        MemorySpaceClaims.requireBinding(app, role, profile)
    }
    val memory = MemoryYearSource(app, role, profile, generation)
    val sources = listOf(
        memory, SummaryYearSource(app, role), MaterialYearSource(app, role),
        LetterYearSource(app, role), RoomYearSource(app, role, profile, generation),
        StudyYearSource(app, role, profile, generation)
    )
    val joined = JoinedYearRepository(profiles, sources) { source, action ->
        // The memory repository takes this non-reentrant lock inside its own transaction.
        if (source === memory) {
            verify()
            action()
        } else cards.withStableMemoryBinding {
            verify()
            action()
        }
    }
    return profiles.review(app.noBackupFilesDir, joined)
}
