package com.ai.assistance.operit.api.chat.enhance

import android.content.Context
import com.ai.assistance.operit.api.chat.llmprovider.GeminiProvider
import com.ai.assistance.operit.api.chat.llmprovider.HttpStatusCodeException
import com.ai.assistance.operit.data.preferences.AssistantScope
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal enum class RouteUse(val label: String) {
    COMMON("通用顺序"), CHAT("聊天"), SUBJECT("梦境主体"), SCENE("梦境辅助模型"),
    MEMORY("记忆整理"), REPAIR("内部状态纠错"), VOICE("原声直传")
}

internal enum class RouteMode(val label: String) {
    INHERIT("跟随通用"), CUSTOM("指定顺序"), OFF("使用原配置")
}

internal data class RouteTarget(val configId: String, val model: String)
internal data class RouteSetting(val mode: RouteMode, val targets: List<RouteTarget>)

/** Priorities are user settings. Temporary health is a separate receipt, shared only
 * by functions using the exact same configuration and model in this assistant. */
internal class ModelRoutes(context: Context, private val owner: String) {
    private val prefs = context.applicationContext.getSharedPreferences("ordered_model_routes", Context.MODE_PRIVATE)
    private fun key(use: RouteUse) = "order:${use.name}:$owner"
    private fun health(target: RouteTarget) =
        JSONArray().put(owner).put(target.configId).put(target.model).toString()

    fun read(use: RouteUse): RouteSetting {
        val raw = prefs.getString(key(use), null)
            ?: return RouteSetting(if (use == RouteUse.COMMON) RouteMode.OFF else RouteMode.INHERIT, emptyList())
        val saved = JSONObject(raw)
        val list = saved.getJSONArray("targets")
        return RouteSetting(RouteMode.valueOf(saved.getString("mode")), List(list.length()) { index ->
            val item = list.getJSONObject(index)
            RouteTarget(item.getString("config"), item.getString("model"))
        })
    }

    fun order(use: RouteUse): List<RouteTarget> {
        val local = read(use)
        // Existing assistants keep their own chat order, including an explicit opt-out.
        if (use == RouteUse.VOICE && local.mode == RouteMode.INHERIT) return order(RouteUse.CHAT)
        val setting = if (local.mode == RouteMode.INHERIT) read(RouteUse.COMMON) else local
        return if (setting.mode == RouteMode.CUSTOM) setting.targets else emptyList()
    }

    fun save(use: RouteUse, setting: RouteSetting) {
        check(AssistantScope.callerId() == null && owner.isNotBlank()) { "只有用户可以修改模型顺序" }
        require(use != RouteUse.COMMON || setting.mode != RouteMode.INHERIT)
        require(setting.mode != RouteMode.CUSTOM || setting.targets.isNotEmpty())
        require(setting.targets.distinct().size == setting.targets.size)
        val list = JSONArray()
        for (target in setting.targets) {
            require(target.configId.isNotBlank() && target.model.isNotBlank())
            list.put(JSONObject().put("config", target.configId).put("model", target.model))
        }
        check(prefs.edit().putString(key(use), JSONObject().put("mode", setting.mode.name)
            .put("targets", list).toString()).commit()) { "未能保存优先顺序" }
    }

    fun until(target: RouteTarget): Long = prefs.getLong(health(target), 0L)
    fun earliest(order: List<RouteTarget>, now: Long = System.currentTimeMillis()): Long =
        order.map(::until).filter { it > now }.minOrNull() ?: 0L

    fun cool(target: RouteTarget, now: Long, retryAfterMs: Long = 0L) {
        val wait = maxOf(COOLDOWN_MS, retryAfterMs).coerceAtMost(Long.MAX_VALUE - now.coerceAtLeast(0L))
        prefs.edit().putLong(health(target), now + wait).apply()
    }

    companion object { const val COOLDOWN_MS = 600_000L }
}

internal class RoutesExhausted(val retryAt: Long, cause: Throwable?) : IllegalStateException(
    if (cause != null) "可用的模型路线均失败，已保留原进度"
    else "所选模型均在暂停中或配置已失效，请稍后再试或检查功能模型设置", cause
)

internal object RoutePolicy {
    enum class Decision { STOP, NEXT, RETRY }

    fun decide(error: Exception, emitted: Boolean): Decision {
        if (emitted) return Decision.STOP
        val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
        if (causes.any { it is CancellationException && it !is TimeoutCancellationException }) return Decision.STOP
        if (causes.any { it is GeminiProvider.PromptBlockedException }) return Decision.STOP
        val status = causes.filterIsInstance<HttpStatusCodeException>().firstOrNull()?.statusCode
        return when {
            status in setOf(401, 402, 403) -> Decision.NEXT
            status != null -> if (status in 500..599 || status in setOf(408, 409, 425, 429)) Decision.RETRY else Decision.STOP
            causes.any { it.message.orEmpty().contains("context_length_exceeded", true) ||
                it.message.orEmpty().contains("maximum context length", true) } -> Decision.STOP
            causes.any { it is IOException || it is TimeoutCancellationException } -> Decision.RETRY
            else -> Decision.STOP
        }
    }

    // The transport owns this budget. A schema rejection is handled after collection,
    // never by replaying the chat, its tools, or an already emitted stream.
    suspend fun run(
        targets: List<RouteTarget>, ready: suspend (RouteTarget) -> Boolean, cool: (RouteTarget, Long) -> Unit,
        emitted: () -> Boolean, notice: suspend (String) -> Unit, pause: suspend (Long) -> Unit,
        earliest: () -> Long = { 0L }, send: suspend (RouteTarget) -> Unit
    ) {
        var failure: Exception? = null
        for ((index, target) in targets.withIndex()) {
            if (!ready(target)) continue
            for (attempt in 1..3) {
                currentCoroutineContext().ensureActive()
                try {
                    send(target)
                    return
                } catch (error: Exception) {
                    // A parent deadline or cancellation can never authorize another call.
                    currentCoroutineContext().ensureActive()
                    val decision = decide(error, emitted())
                    if (decision == Decision.STOP) throw error
                    failure = error
                    val again = decision == Decision.RETRY && attempt < 3
                    // The delegate disables its own retry loop. Honor its 429 header here,
                    // including the last attempt's cooldown, without changing route priority.
                    val retryAfter = generateSequence<Throwable>(error) { it.cause }.take(8)
                        .filterIsInstance<HttpStatusCodeException>()
                        .firstOrNull { it.statusCode == 429 }?.retryAfterMs ?: 0L
                    val delayMs = maxOf(attempt * 1000L, retryAfter)
                    if (!again) cool(target, retryAfter)
                    val next = when {
                        again -> "${(delayMs - 1) / 1000 + 1} 秒后重试"
                        retryAfter > ModelRoutes.COOLDOWN_MS -> "按服务端要求暂停 ${(retryAfter - 1) / 1000 + 1} 秒"
                        else -> "暂停 10 分钟"
                    }
                    notice("路线 ${index + 1} · ${target.model} 第 $attempt/3 次请求失败，$next")
                    if (!again) break
                    pause(delayMs)
                }
            }
        }
        throw RoutesExhausted(earliest(), failure)
    }
}
