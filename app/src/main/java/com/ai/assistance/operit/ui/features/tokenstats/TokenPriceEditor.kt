package com.ai.assistance.operit.ui.features.tokenstats

import com.ai.assistance.operit.data.collects.DefaultModelPricingCollect
import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.model.BillingMode
import com.ai.assistance.operit.data.model.normalizeProviderModel
import com.ai.assistance.operit.data.model.normalizeProviderTypeId
import com.ai.assistance.operit.data.stats.CacheWriteTimes
import com.ai.assistance.operit.data.stats.ModelPriceSettings
import com.ai.assistance.operit.data.stats.ResolvedTokenPricing
import com.ai.assistance.operit.data.stats.TokenPriceResolver
import com.ai.assistance.operit.data.stats.TokenPriceSettingsSnapshot
import com.ai.assistance.operit.data.stats.TokenStatsIdentityBreakdown
import com.ai.assistance.operit.data.stats.TokenStatsPriceDraft
import com.ai.assistance.operit.data.stats.TokenStatsPriceScope
import com.ai.assistance.operit.data.stats.TokenStatsPriceSetting
import com.ai.assistance.operit.data.stats.tokenPriceConfigKey
import com.ai.assistance.operit.data.stats.tokenStatsPriceScopeForConfigId
import java.math.BigDecimal

/** The dialog receives the current override separately. Carry only parent settings for hints. */
internal fun priceDraftForIdentity(
    identity: TokenStatsIdentityBreakdown,
    priceSettings: List<TokenStatsPriceSetting>,
): TokenStatsPriceDraft {
    val provider = normalizeProviderTypeId(identity.provider)
    val key = "$provider:${identity.model}"
    val scope = tokenStatsPriceScopeForConfigId(identity.configId)
    val parent = if (scope == TokenStatsPriceScope.CONFIG) {
        priceSettings.firstOrNull {
            it.scope == TokenStatsPriceScope.PROVIDER_MODEL &&
                normalizeProviderModel(it.providerModel).equals(key, ignoreCase = true)
        }
    } else null
    val defaults = DefaultModelPricingCollect.getDefaultPricing(key)
    return TokenStatsPriceDraft(
        scope = scope,
        provider = provider,
        model = identity.model,
        configId = identity.configId.takeIf { scope == TokenStatsPriceScope.CONFIG },
        billingMode = parent?.billingMode ?: defaults.billingMode,
        currency = parent?.currency ?: defaults.currency,
        inputPricePerMillion = parent?.inputPricePerMillion,
        cachedInputPricePerMillion = parent?.cachedInputPricePerMillion,
        cacheWritePricePerMillion = parent?.cacheWritePricePerMillion,
        outputPricePerMillion = parent?.outputPricePerMillion,
        pricePerRequest = parent?.pricePerRequest,
    )
}

private fun priceText(value: Double?): String = when {
    value == null -> ""
    value.isFinite() -> BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
    else -> value.toString()
}

/** An empty field inherits even if another field uses a different currency. */
internal data class TokenPriceEditor(
    val billingMode: BillingMode,
    val currency: PricingCurrency,
    val input: String,
    val read: String,
    val write: String,
    val output: String,
    val request: String,
) {
    companion object {
        fun open(base: TokenStatsPriceDraft, current: TokenStatsPriceSetting?) = TokenPriceEditor(
            current?.billingMode ?: base.billingMode,
            current?.currency ?: base.currency,
            priceText(current?.inputPricePerMillion),
            priceText(current?.cachedInputPricePerMillion),
            priceText(current?.cacheWritePricePerMillion),
            priceText(current?.outputPricePerMillion),
            priceText(current?.pricePerRequest),
        )
    }

    private fun parse(raw: String) = raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }

    val valid: Boolean get() {
        val active = if (billingMode == BillingMode.TOKEN) listOf(input, read, write, output) else listOf(request)
        return active.all { it.isBlank() || parse(it) != null }
    }

    fun draft(base: TokenStatsPriceDraft): TokenStatsPriceDraft {
        val token = billingMode == BillingMode.TOKEN
        return base.copy(
            billingMode = billingMode,
            currency = currency,
            inputPricePerMillion = if (token) parse(input) else null,
            cachedInputPricePerMillion = if (token) parse(read) else null,
            cacheWritePricePerMillion = if (token) parse(write) else null,
            outputPricePerMillion = if (token) parse(output) else null,
            pricePerRequest = if (token) null else parse(request),
        )
    }
}

private fun TokenStatsPriceDraft.settings() = ModelPriceSettings(
    billingMode = billingMode,
    currency = currency,
    inputPricePerMillion = inputPricePerMillion,
    cachedInputPricePerMillion = cachedInputPricePerMillion,
    cacheWritePricePerMillion = cacheWritePricePerMillion,
    outputPricePerMillion = outputPricePerMillion,
    pricePerRequest = pricePerRequest,
)

/** Use the same per-field inheritance and currency rules as the statistics query. */
internal fun TokenStatsPriceDraft.previewPricing(base: TokenStatsPriceDraft): ResolvedTokenPricing {
    val key = "$provider:$model"
    val config = configId
    val effective = if (config == null) settings() else {
        TokenPriceSettingsSnapshot(
            providerModels = mapOf(key to base.settings()),
            configs = mapOf(tokenPriceConfigKey(key, config) to settings()),
        ).settingFor(key, config)
    }
    return TokenPriceResolver.resolve(key, effective)
}

internal fun priceHint(value: Double, unit: PricingCurrency, missing: Boolean = false): String? =
    if (missing) null else "${priceText(value)} ${unit.code}"

internal fun ResolvedTokenPricing.requestHint(): String? =
    priceHint(pricePerRequest, requestCurrency, pricePerRequest <= 0.0 && !explicitZeroPrice)

internal fun ResolvedTokenPricing.writeHint(provider: String, model: String): String? {
    if (writeRateMissing) return null
    // This is the only built-in split tariff in TokenCostCalculator.currentCost.
    if (usesDefaultWriteRate && "$provider:$model" == CacheWriteTimes.MODEL) {
        return "5m ${priceText(cacheWritePricePerMillion)} · 1h ${priceText(2 * inputPricePerMillion)} ${writeCurrency.code}"
    }
    return priceHint(cacheWritePricePerMillion, writeCurrency)
}
