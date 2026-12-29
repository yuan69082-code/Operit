package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope

internal object WanderSettings {
    internal fun prefs(context: Context, role: String) =
        context.getSharedPreferences("private_wander_${java.net.URLEncoder.encode(role, "UTF-8")}", Context.MODE_PRIVATE)

    fun read(context: Context, role: String): WanderOptions = with(prefs(context, role)) {
        WanderOptions(
            enabled = getBoolean("enabled", true), selfSchedule = getBoolean("self", true),
            minutes = getInt("minutes", 30), allowExtend = getBoolean("extend", true),
            thoughts = getBoolean("thoughts", true), share = getBoolean("share", true),
            online = getBoolean("online", false), hosts = getStringSet("hosts", emptySet()).orEmpty().toSet(),
            toolLimit = getInt("tools", 12), modelLimit = getInt("models", 12),
            dailyCost = Double.fromBits(getLong("cost", 0L))
        )
    }

    fun save(context: Context, role: String, options: WanderOptions) {
        check(AssistantScope.callerId() == null && role.isNotBlank()) { "漫游权限只能由用户设置" }
        with(options) {
            check(prefs(context, role).edit().putBoolean("enabled", enabled)
                .putBoolean("self", selfSchedule).putInt("minutes", minutes)
                .putBoolean("extend", allowExtend).putBoolean("thoughts", thoughts)
                .putBoolean("share", share).putBoolean("online", online)
                .putStringSet("hosts", hosts).putInt("tools", toolLimit).putInt("models", modelLimit)
                .putLong("cost", dailyCost.toBits()).commit()) { "漫游设置未保存" }
        }
    }
}
