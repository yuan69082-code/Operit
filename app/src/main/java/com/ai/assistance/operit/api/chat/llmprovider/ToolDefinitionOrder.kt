package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.model.ToolPrompt

/** Only the declaration array is order-independent. Calls and results must stay in sequence. */
internal object ToolDefinitionOrder {
    // Keep order intent on this request's list, outside the provider schema and tool metadata.
    private class Explicit(
        private val tools: List<ToolPrompt>,
        val preference: List<String>
    ) : AbstractList<ToolPrompt>() {
        override val size get() = tools.size
        override fun get(index: Int) = tools[index]
    }

    fun preserve(tools: List<ToolPrompt>, preference: List<String> = emptyList()): List<ToolPrompt> =
        Explicit(tools, preference)

    fun declarations(tools: List<ToolPrompt>): List<ToolPrompt> {
        if (tools.size < 2 || tools is Explicit && tools.preference.isEmpty()) return tools
        // Ambiguous names may depend on first/last resolution. Never deduplicate or reorder them.
        val names = HashSet<String>()
        if (tools.any { !names.add(it.name) }) return tools
        if (tools is Explicit && tools.preference.any { it in names }) {
            val ranks = tools.preference.withIndex().associate { (index, name) -> name to index }
            return tools.sortedWith(compareBy<ToolPrompt> { ranks[it.name] ?: Int.MAX_VALUE }.thenBy { it.name })
        }
        return tools.sortedBy { it.name }
    }
}
