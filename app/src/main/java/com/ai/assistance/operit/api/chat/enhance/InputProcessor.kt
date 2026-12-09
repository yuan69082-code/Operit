package com.ai.assistance.operit.api.chat.enhance

import android.content.Context
import com.ai.assistance.operit.core.chat.hooks.buildActivePromptHookMetadata
import com.ai.assistance.operit.core.chat.hooks.PromptHookContext
import com.ai.assistance.operit.core.chat.hooks.PromptHookRegistry
import com.ai.assistance.operit.data.preferences.AssistantScope
import kotlinx.coroutines.withContext

/**
 * Utility class for processing user input
 */
object InputProcessor {
    
    /**
     * Process user input with a small delay to show processing feedback
     * 
     * @param input The input text to process
     * @return The processed input text
     */
    suspend fun processUserInput(
        context: Context,
        input: String,
        chatId: String? = null,
        roleCardId: String? = null,
        onHookTimeout: ((String) -> Unit)? = null
    ): String {
        val activePromptMetadata = buildActivePromptHookMetadata(context, chatId, roleCardId)
        // Input hooks run before EnhancedAIService installs the turn identity.
        // Bind the host-resolved window now; plugin parameters cannot select an owner.
        val prompt = activePromptMetadata["activePrompt"] as Map<*, *>
        val actor = if (prompt["type"] == "character_card") prompt["id"] as String else null
        return withContext(AssistantScope.executionContext(actor)) {
            val beforeContext =
                PromptHookRegistry.dispatchPromptInputHooks(
                    PromptHookContext(
                        stage = "before_process",
                        chatId = chatId,
                        rawInput = input,
                        processedInput = input,
                        metadata = activePromptMetadata,
                        onHookTimeout = onHookTimeout
                    )
                )
            val processedInput = beforeContext.processedInput ?: beforeContext.rawInput ?: input
            val afterContext =
                PromptHookRegistry.dispatchPromptInputHooks(
                    beforeContext.copy(
                        stage = "after_process",
                        processedInput = processedInput
                    )
                )
            afterContext.processedInput ?: processedInput
        }
    }
}
