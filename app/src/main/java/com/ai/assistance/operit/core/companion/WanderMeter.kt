package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.model.TokenUsageRecordEntity
import com.ai.assistance.operit.data.model.normalizeProviderModel
import com.ai.assistance.operit.data.stats.TokenPriceResolver
import com.ai.assistance.operit.data.stats.TokenPriceSettingsSnapshot
import com.ai.assistance.operit.data.stats.TokenStatsPreferences
import com.ai.assistance.operit.data.stats.TokenUsageRepository
import com.ai.assistance.operit.data.stats.toModelPriceSettings
import com.ai.assistance.operit.data.stats.tokenPriceConfigKey
import java.time.LocalDate
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Bound to the wake's coroutine, never to a shared service or the visible chat. */
internal class WanderMeter private constructor(
    private val context: Context, private val chatId: String, private val role: String,
    private val slot: JSONObject
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WanderMeter> {
        fun bind(context: Context, chatId: String?): CoroutineContext {
            if (chatId == null) return EmptyCoroutineContext
            val (role, slot) = CompanionRuntime.wanderSlot(context, chatId) ?: return EmptyCoroutineContext
            return WanderMeter(context, chatId, role, slot)
        }
    }

    private val store = CompanionStore(context)
    private val ledger = "wander-meter:$role"

    private suspend fun pricing(model: String, configId: String): WanderMeterPricing {
        val provider = model.substringBefore(':')
        val name = model.substringAfter(':')
        val settings = TokenUsageRepository.getInstance(context).withDao { dao ->
            val common = dao.getStatsModel("", provider, name)?.toModelPriceSettings()
            val config = dao.getStatsModel(configId, provider, name)?.toModelPriceSettings()
            TokenPriceSettingsSnapshot(
                mapOf(model to common),
                if (config == null) emptyMap() else mapOf(tokenPriceConfigKey(model, configId) to config)
            ).settingFor(model, configId)
        }
        return WanderMeterPricing(TokenPriceResolver.resolve(model, settings),
            TokenStatsPreferences(context).loadRateWithEstimate().first)
    }

    suspend fun reserve(providerModel: String, configId: String): Charge {
        val model = normalizeProviderModel(providerModel)
        val price = pricing(model, configId)
        currentCoroutineContext().ensureActive()
        // A rate limiter or database read may have outlived this wake.
        val active = CompanionRuntime.wanderSlot(context, chatId)
        if (active == null || active.first != role ||
            active.second.getString("id") != slot.getString("id") ||
            active.second.getString("wander_date") != slot.getString("wander_date") ||
            active.second.optString("status") !in setOf("planned", "working") ||
            System.currentTimeMillis() !in active.second.getLong("start") until active.second.getLong("end") ||
            !PrivateTime(context).unified(role) || !AutonomousRuntimeControl(context).allowed())
            throw CancellationException("漫游已结束或切换")
        val options = WanderSettings.read(context, role)
        if (!options.enabled) stop("已关闭漫游。")
        val day = LocalDate.now()
        var denial: String? = null
        store.update(ledger) { book ->
            denial = WanderMeterPolicy.reserveModel(book, slot, day, options.modelLimit,
                options.dailyCost, price.priced, price.fixedCny)
        }
        denial?.let { stop("$it（$model）") }
        return Charge(day, model, price)
    }

    private fun stop(reason: String): Nothing {
        CompanionRuntime.stopWander(context, chatId, reason)
        throw CancellationException(reason)
    }

    inner class Charge(
        private val day: LocalDate, private val model: String, private val price: WanderMeterPricing
    ) {
        fun record(usage: TokenUsageRecordEntity?) {
            val amount = price.amount(usage)
            store.update(ledger) { WanderMeterPolicy.record(it, day, amount) }
            val fee = when {
                !price.priced -> "未设置完整价格，费用未知"
                amount == null -> "模型未返回完整用量，费用未知"
                else -> "估算 $amount 元"
            }
            store.log(chatId, "漫游模型用量", buildString {
                append("$model · $fee")
                if (price.priced) append(" · ").append(price.description())
                usage?.totalInputTokens?.let { append(" · 输入 $it") }
                usage?.cachedInputTokens?.let { append(" · 缓存命中 $it") }
                usage?.cacheWriteTokens?.takeIf { it > 0 }?.let { append(" · 缓存写入 $it") }
                usage?.outputTokens?.let { append(" · 输出 $it") }
            })
        }
    }
}
