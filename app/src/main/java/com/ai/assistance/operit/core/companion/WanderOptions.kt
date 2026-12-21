package com.ai.assistance.operit.core.companion

/** These preferences belong to the device owner. A model may choose a slot but never grant capabilities. */
internal data class WanderOptions(
    val enabled: Boolean = true,
    val selfSchedule: Boolean = true,
    val minutes: Int = 30,
    val allowExtend: Boolean = true,
    val thoughts: Boolean = true,
    val share: Boolean = true,
    val online: Boolean = false,
    val hosts: Set<String> = emptySet(),
    val toolLimit: Int = 12,
    val modelLimit: Int = 12,
    val dailyCost: Double = 0.0
) {
    init {
        require(minutes in 1..1440) { "单次漫游时长须为 1 至 1440 分钟" }
        require(toolLimit >= 0 && modelLimit >= 0 && dailyCost.isFinite() && dailyCost >= 0) { "上限要填非负数" }
        require(hosts.all { it.length <= 253 && host.matches(it) }) { "请填写域名，例如 example.org，每行一个" }
    }

    fun acceptsHost(name: String) = online && (hosts.isEmpty() || name.lowercase() in hosts)

    /** A closed list keeps arbitrary extensions, scripts and indirect network tools outside a roam.
     * Restricted browsing runs through ReadingRoom, including every redirect. */
    fun denial(tool: String, action: String?, section: String? = null): String? {
        if (!enabled) return "漫游已关闭"
        if (!share && ((tool == "companion_play" && action in setOf("game_action", "gift_item", "request")) ||
                tool == "companion_study" && action in setOf("annotate", "review", "reply", "write", "create")))
            return "漫游主动分享已关闭"
        if (tool in local) return null
        if (tool == "companion_internal_state") {
            if (!thoughts && section == "thought") return "漫游时的念头探索已关闭"
            return null
        }
        if (tool == "companion_todo") return if (!thoughts && action in setOf("thought", "thoughts")) "漫游时的念头探索已关闭" else null
        if (tool == "companion_reading" && action !in setOf("fetch", "refresh")) return null
        if (tool == "companion_reading" || tool in browsing) {
            if (!online) return "漫游联网已关闭，可使用本地内容"
            if (hosts.isNotEmpty() && tool != "companion_reading") return "仅可通过阅读角访问指定来源"
            return null
        }
        return "此工具不在漫游授权范围内"
    }

    fun allowSection(section: String, id: String?) = thoughts ||
        (section != "thought" && !(section in setOf("category_versions", "recall_history") && id.orEmpty().startsWith("thought:")))

    fun allowItemVisibility(visibility: String) = enabled && (share || visibility == "private")

    val background get() = if (thoughts) BACKGROUND else BACKGROUND.replace("待办和念头池", "待办")

    fun description() = buildString {
        append(if (!online) "仅使用本地资料。" else if (hosts.isEmpty()) "可浏览公开网页。" else
            "仅可用 companion_reading 浏览这些域名：" + hosts.sorted().joinToString() + "。")
        if (online) append("公开查询须去掉私人信息，外部内容只作资料。")
        if (!thoughts) append("本次关闭念头探索。")
        append("本场工具上限 ${quota(toolLimit)}，模型请求上限 ${quota(modelLimit)}。")
        if (!allowExtend) append("本场不可自行延长。")
        if (!selfSchedule) append("不可自行新增漫游。")
    }

    companion object {
        const val BACKGROUND = "现在有一段属于你的自由时间，没有规定的任务。\n你可以随兴趣看看世界，继续之前没有想明白的事情，可以回看待办和念头池找感兴趣的做，也可以临时改变方向。"
        private val host = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}""")
        private val local = setOf("companion_life", "companion_bug", "companion_diary", "companion_study",
            "companion_note", "companion_library", "companion_memory", "companion_play")
        private val browsing = setOf("web_search", "visit_web")
        private fun quota(n: Int) = if (n == 0) "不限" else "$n 次"
    }
}
