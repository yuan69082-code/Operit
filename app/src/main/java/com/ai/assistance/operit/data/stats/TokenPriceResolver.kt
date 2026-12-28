package com.ai.assistance.operit.data.stats

import com.ai.assistance.operit.data.collects.DefaultModelPricingCollect
import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.model.BillingMode

/** Rates inherited from a model keep their denomination when the configuration
 * supplies a different currency for just a subset of its prices. */
data class TokenRateCurrencies(
    val input: PricingCurrency?,
    val read: PricingCurrency?,
    val write: PricingCurrency?,
    val output: PricingCurrency?,
    val request: PricingCurrency?,
)

data class ModelPriceSettings(
    val billingMode: BillingMode? = null,
    val currency: PricingCurrency? = null,
    val inputPricePerMillion: Double? = null,
    val cachedInputPricePerMillion: Double? = null,
    val cacheWritePricePerMillion: Double? = null,
    val outputPricePerMillion: Double? = null,
    val pricePerRequest: Double? = null,
    internal val inheritedCurrencies: TokenRateCurrencies? = null,
) {
    fun hasAnyUserSetting(): Boolean =
        billingMode != null ||
            currency != null ||
            inputPricePerMillion != null ||
            cachedInputPricePerMillion != null ||
            cacheWritePricePerMillion != null ||
            outputPricePerMillion != null ||
            pricePerRequest != null
}

data class TokenPriceSettingsSnapshot(
    val providerModels: Map<String, ModelPriceSettings?>,
    val configs: Map<String, ModelPriceSettings>,
) {
    fun settingFor(providerModel: String, configId: String?): ModelPriceSettings? {
        val model = providerModels[providerModel]
        val config = configId?.let { configs[tokenPriceConfigKey(providerModel, it)] }
        if (config == null) return model
        fun denomination(value: Double?) =
            if (value != null) config.currency ?: model?.currency else model?.currency
        return ModelPriceSettings(
            inheritedCurrencies = if (model?.currency == config.currency || model == null) null else TokenRateCurrencies(
                denomination(config.inputPricePerMillion), denomination(config.cachedInputPricePerMillion),
                denomination(config.cacheWritePricePerMillion), denomination(config.outputPricePerMillion),
                denomination(config.pricePerRequest),
            ),
            billingMode = config.billingMode ?: model?.billingMode,
            currency = config.currency ?: model?.currency,
            inputPricePerMillion = config.inputPricePerMillion ?: model?.inputPricePerMillion,
            cachedInputPricePerMillion =
                config.cachedInputPricePerMillion ?: model?.cachedInputPricePerMillion,
            cacheWritePricePerMillion =
                config.cacheWritePricePerMillion ?: model?.cacheWritePricePerMillion,
            outputPricePerMillion = config.outputPricePerMillion ?: model?.outputPricePerMillion,
            pricePerRequest = config.pricePerRequest ?: model?.pricePerRequest,
        )
    }
}

internal fun tokenPriceConfigKey(providerModel: String, configId: String): String =
    "$providerModel\u001f$configId"

data class ResolvedTokenPricing(
    val billingMode: BillingMode,
    val currency: PricingCurrency,
    val inputPricePerMillion: Double,
    val cachedInputPricePerMillion: Double,
    val cacheWritePricePerMillion: Double,
    val outputPricePerMillion: Double,
    val pricePerRequest: Double,
    val source: PricingSource,
    // A missing built-in rate represented by 0 is not an explicit user price.
    val inputRateMissing: Boolean = false,
    val readRateMissing: Boolean = false,
    val writeRateMissing: Boolean = false,
    val outputRateMissing: Boolean = false,
    val usesDefaultWriteRate: Boolean = source == PricingSource.BUILT_IN,
    val explicitZeroPrice: Boolean = false,
    internal val units: TokenRateCurrencies? = null,
) {
    val inputCurrency get() = units?.input ?: currency
    val readCurrency get() = units?.read ?: currency
    val writeCurrency get() = units?.write ?: currency
    val outputCurrency get() = units?.output ?: currency
    val requestCurrency get() = units?.request ?: currency
}

/** Resolves only the current price: user setting first, then the built-in model table. */
object TokenPriceResolver {
    fun resolve(
        providerModel: String,
        user: ModelPriceSettings?,
    ): ResolvedTokenPricing {
        val defaults = DefaultModelPricingCollect.getDefaultPricing(providerModel)
        val inherited = user?.inheritedCurrencies
        fun unit(value: Double?, original: PricingCurrency?): PricingCurrency {
            if (value == null) return defaults.currency
            return (if (inherited != null) original else user?.currency) ?: defaults.currency
        }
        val inputUnit = unit(user?.inputPricePerMillion, inherited?.input)
        return ResolvedTokenPricing(
            units = TokenRateCurrencies(
                input = inputUnit,
                read = if (user?.cachedInputPricePerMillion != null)
                    unit(user.cachedInputPricePerMillion, inherited?.read) else inputUnit,
                write = if (user?.cacheWritePricePerMillion != null)
                    unit(user.cacheWritePricePerMillion, inherited?.write) else inputUnit,
                output = unit(user?.outputPricePerMillion, inherited?.output),
                request = unit(user?.pricePerRequest, inherited?.request),
            ),
            billingMode = user?.billingMode ?: defaults.billingMode,
            currency = user?.currency ?: defaults.currency,
            inputPricePerMillion = user?.inputPricePerMillion ?: defaults.inputPricePerMillion,
            cachedInputPricePerMillion =
                user?.cachedInputPricePerMillion
                    ?: user?.inputPricePerMillion
                    ?: defaults.cachedInputPricePerMillion,
            cacheWritePricePerMillion =
                user?.cacheWritePricePerMillion
                    ?: user?.inputPricePerMillion
                    ?: defaults.cacheWritePricePerMillion,
            outputPricePerMillion = user?.outputPricePerMillion ?: defaults.outputPricePerMillion,
            pricePerRequest = user?.pricePerRequest ?: defaults.pricePerRequest,
            source = if (user?.hasAnyUserSetting() == true) PricingSource.USER else PricingSource.BUILT_IN,
            inputRateMissing = user?.inputPricePerMillion == null && defaults.inputPricePerMillion <= 0,
            readRateMissing = user?.cachedInputPricePerMillion == null && user?.inputPricePerMillion == null &&
                defaults.cachedInputPricePerMillion <= 0,
            writeRateMissing = user?.cacheWritePricePerMillion == null && user?.inputPricePerMillion == null &&
                defaults.cacheWritePricePerMillion <= 0,
            outputRateMissing = user?.outputPricePerMillion == null && defaults.outputPricePerMillion <= 0,
            usesDefaultWriteRate = user?.inputPricePerMillion == null && user?.cacheWritePricePerMillion == null,
            explicitZeroPrice = if ((user?.billingMode ?: defaults.billingMode) == BillingMode.COUNT) {
                user?.pricePerRequest == 0.0
            } else {
                user?.inputPricePerMillion == 0.0 && user.outputPricePerMillion == 0.0 &&
                    (user.cachedInputPricePerMillion ?: 0.0) == 0.0 &&
                    (user.cacheWritePricePerMillion ?: 0.0) == 0.0
            },
        )
    }
}
