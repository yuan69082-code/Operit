package com.ai.assistance.operit.core.chronology

import android.content.Context
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.core.chat.hooks.toPromptTurns
import com.ai.assistance.operit.data.model.FunctionType
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

internal suspend fun askYearModel(context: Context, role: String, input: String): String =
    withContext(AssistantScope.executionContext(role)) {
        val service = EnhancedAIService.getAIServiceForFunction(context.applicationContext, FunctionType.MEMORY)
        val turns = listOf("system" to YearAssistance.INSTRUCTION, "user" to input)
        val output = StringBuilder()
        withTimeoutOrNull(120_000L) {
            service.sendMessage(context = context.applicationContext, chatHistory = turns.toPromptTurns(), enableRetry = false).collect { token ->
                require(output.length + token.length <= 12000)
                output.append(token)
            }
            output.toString()
        } ?: error("辅助核对超时")
    }
