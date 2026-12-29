package com.ai.assistance.operit.data.repository

/** One extraction is committed as one graph transaction; models never own the version lease. */
internal data class MemoryChangePlan(
    val nodes: List<Node>, val links: List<Link>, val observed: Map<String, Int>, val receipt: String,
    val boundedDailyIndex: Boolean = false,
    val replica: Boolean = false,
    val yearRevision: Boolean = false
) {
    data class Node(val title: String, val content: String, val tags: List<String>? = null,
                    val folder: String? = null, val replaceTitles: List<String> = emptyList(),
                    val alias: String? = null, val reason: String, val change: String = "development",
                    val evidence: List<String> = emptyList(), val credibility: Float? = null,
                    val importance: Float? = null,
                    val dailyProperties: Map<String, String> = emptyMap(),
                    val dailyUuid: String? = null, val dailyVersion: Int? = null, val recordedAt: Long? = null)
    data class Link(val from: String, val to: String, val type: String, val description: String, val weight: Float)
}
