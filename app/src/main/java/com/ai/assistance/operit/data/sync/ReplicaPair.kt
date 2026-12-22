package com.ai.assistance.operit.data.sync

import android.content.Context

/**
 * Older readers understand the existing study settings but ignore extra flags.
 * Wait for the opposite enrolled side before adding namespaced records to daily.
 * The memory service and the first-phone runner are completely independent.
 */
internal class ReplicaPair(context: Context, subject: String, role: String, first: Boolean) {
    private val prefs = context.getSharedPreferences("companion_replica_pair", Context.MODE_PRIVATE)
    private val key = signature(subject + "\u0000" + role)
    private val mine = if (first) 1 else 2
    val flags get() = mine or (prefs.getInt(key, 0) and 3)
    val ready get() = flags == 3
    fun observe(other: Int) {
        if (other in 1..3 && (flags or other) != flags)
            check(prefs.edit().putInt(key, flags or other).commit())
    }
}

internal object ReplicaKeys {
    private const val PREFIX = "records-v1:"
    val domains = listOf("work","private","mind","calls","wallet","diagnostics","settings")
    fun key(domain: String, key: String): String {
        require(domain in domains && key.isNotBlank())
        return "$PREFIX$domain:$key".also { require(it.length <= 1024 && '\u0000' !in it) }
    }
    fun split(key: String): Pair<String,String>? {
        if (!key.startsWith(PREFIX)) return null
        val name = key.removePrefix(PREFIX)
        val domain = name.substringBefore(':')
        val local = name.substringAfter(':', "")
        require(domain in domains && local.isNotBlank())
        return domain to local
    }
}
