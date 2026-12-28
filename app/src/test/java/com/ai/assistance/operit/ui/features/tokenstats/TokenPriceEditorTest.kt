package com.ai.assistance.operit.ui.features.tokenstats

import com.ai.assistance.operit.data.collects.PricingCurrency.CNY
import com.ai.assistance.operit.data.collects.PricingCurrency.USD
import com.ai.assistance.operit.data.dao.TokenUsageModelAggregateRow
import com.ai.assistance.operit.data.model.BillingMode
import com.ai.assistance.operit.data.stats.CacheWriteSplit
import com.ai.assistance.operit.data.stats.TokenCostCalculator
import com.ai.assistance.operit.data.stats.TokenStatsCostSummary
import com.ai.assistance.operit.data.stats.TokenStatsIdentityBreakdown
import com.ai.assistance.operit.data.stats.TokenStatsPriceScope
import com.ai.assistance.operit.data.stats.TokenStatsPriceSetting
import com.ai.assistance.operit.data.stats.TokenStatsTokenAggregate
import com.ai.assistance.operit.data.stats.TokenStatsTotals
import org.junit.Assert.*
import org.junit.Test

class TokenPriceEditorTest {
    private val row = TokenUsageModelAggregateRow("ANTHROPIC", "claude-sonnet-4-6", "target",
        1, 0, 1, 0, 1, 1_000_000, 1, 1_000_000, 1, 0, 1)
    private val stats = TokenStatsTokenAggregate(0, 1, 0, 1)
    private val identity = TokenStatsIdentityBreakdown(row.configId, row.provider, row.model,
        TokenStatsTotals(1, stats, stats, stats, stats, stats, stats, TokenStatsCostSummary(USD, 0.0, 0, 1, 7.0, emptyMap())))
    private val parent = TokenStatsPriceSetting(
        TokenStatsPriceScope.PROVIDER_MODEL, row.providerModel, row.provider, row.model,
        null, BillingMode.TOKEN, USD, null, null, 9.0, null, null)
    private val hour = CacheWriteSplit(1_000_000, true)

    @Test fun openingWithoutOverridesDoesNotPromoteBuiltInPrices() {
        for (id in listOf("", row.configId)) {
            val base = priceDraftForIdentity(identity.copy(configId = id), emptyList())
            val editor = TokenPriceEditor.open(base, null)
            assertTrue(listOf(editor.input, editor.read, editor.write, editor.output, editor.request).all { it.isEmpty() })
            val draft = editor.draft(base)
            assertEquals(id.ifBlank { null }, draft.configId)
            assertNull(draft.cacheWritePricePerMillion)
            assertNull(draft.inputPricePerMillion)
            val pricing = draft.previewPricing(base)
            assertTrue(pricing.usesDefaultWriteRate)
            assertEquals("5m 3.75 · 1h 6 USD", pricing.writeHint(row.provider, row.model))
            assertEquals(6.0, TokenCostCalculator.currentCost(row, pricing, USD, 7.0, hour).knownAmount, 0.0)
        }
    }

    @Test fun onlyAnEditedOutputIsInYuan() {
        val base = priceDraftForIdentity(identity, emptyList())
        val draft = TokenPriceEditor.open(base, null).copy(currency = CNY, output = "98").draft(base)
        assertEquals(98.0, draft.outputPricePerMillion)
        assertNull(draft.inputPricePerMillion)
        assertNull(draft.cachedInputPricePerMillion)
        assertNull(draft.cacheWritePricePerMillion)
        val pricing = draft.previewPricing(base)
        assertEquals(USD, pricing.writeCurrency)
        assertEquals(CNY, pricing.outputCurrency)
        assertEquals(42.0, TokenCostCalculator.currentCost(row, pricing, CNY, 7.0, hour).knownAmount, 0.0)
        assertEquals(140.0, TokenCostCalculator.currentCost(row.copy(outputTokens = 1_000_000),
            pricing, CNY, 7.0, hour).knownAmount, 0.0)
    }

    @Test fun typingTheDisplayedDefaultStillSetsAnExplicitWriteRate() {
        val base = priceDraftForIdentity(identity, emptyList())
        val initial = TokenPriceEditor.open(base, null)
        for (unit in listOf(USD, CNY)) for (price in listOf("3.75", "9", "0")) {
            val draft = initial.copy(currency = unit, write = price).draft(base)
            val pricing = draft.previewPricing(base)
            assertFalse(pricing.usesDefaultWriteRate)
            assertEquals(unit, pricing.writeCurrency)
            assertEquals(price.toDouble(), TokenCostCalculator.currentCost(row, pricing, unit, 7.0, hour).knownAmount, 0.0)
        }
    }

    @Test fun inheritedModelRatesKeepTheirUnitAndNeverEnterTheConfigFields() {
        val other = parent.copy(scope = TokenStatsPriceScope.CONFIG, configId = "other", cacheWritePricePerMillion = 83.0)
        val base = priceDraftForIdentity(identity, listOf(other, parent))
        val editor = TokenPriceEditor.open(base, null)
        assertEquals("", editor.write)
        val draft = editor.copy(currency = CNY, output = "98").draft(base)
        assertNull(draft.cacheWritePricePerMillion)
        val pricing = draft.previewPricing(base)
        assertEquals("9 USD", pricing.writeHint(row.provider, row.model))
        assertEquals(63.0, TokenCostCalculator.currentCost(row, pricing, CNY, 7.0, hour).knownAmount, 0.0)
        val changed = base.copy(cacheWritePricePerMillion = 11.0)
        assertEquals(11.0, draft.previewPricing(changed).cacheWritePricePerMillion, 0.0)
    }

    @Test fun editingAnotherFieldPreservesSmallExplicitRatesAndClearingRestoresInheritance() {
        val current = parent.copy(scope = TokenStatsPriceScope.CONFIG, configId = row.configId,
            currency = CNY, cacheWritePricePerMillion = 0.00000001234567)
        val base = priceDraftForIdentity(identity, listOf(parent, current))
        val editor = TokenPriceEditor.open(base, current).copy(output = "98")
        assertEquals(current.cacheWritePricePerMillion, editor.draft(base).cacheWritePricePerMillion)
        val cleared = editor.copy(write = "").draft(base)
        assertNull(cleared.cacheWritePricePerMillion)
        assertEquals(USD, cleared.previewPricing(base).writeCurrency)
        assertEquals(9.0, cleared.previewPricing(base).cacheWritePricePerMillion, 0.0)
    }

    @Test fun requestBillingOnlySavesActiveFieldsAndValidatesFinitePrices() {
        val base = priceDraftForIdentity(identity, emptyList())
        val editor = TokenPriceEditor.open(base, null).copy(input = "2.5", output = "98")
        for (invalid in listOf("-1", "NaN", "Infinity", "1e9999", "text")) {
            assertFalse(editor.copy(output = invalid).valid)
        }
        val perCall = editor.copy(billingMode = BillingMode.COUNT, request = "0.25")
        assertTrue(perCall.valid)
        val draft = perCall.draft(base)
        assertEquals(0.25, draft.pricePerRequest)
        assertNull(draft.inputPricePerMillion)
        assertNull(draft.outputPricePerMillion)
        assertNull(perCall.copy(billingMode = BillingMode.TOKEN).draft(base).pricePerRequest)
    }

    @Test fun emptyRequestHintDistinguishesAnUnknownRateFromAnExplicitFreeRate() {
        val base = priceDraftForIdentity(identity, emptyList())
        val perCall = TokenPriceEditor.open(base, null).copy(billingMode = BillingMode.COUNT)
        val rates = perCall.draft(base).previewPricing(base)
        assertEquals("0.001 USD", rates.requestHint())
        assertNull(rates.copy(pricePerRequest = 0.0).requestHint())
        val free = parent.copy(billingMode = BillingMode.COUNT, pricePerRequest = 0.0, cacheWritePricePerMillion = null)
        val inherited = priceDraftForIdentity(identity, listOf(free))
        val editor = TokenPriceEditor.open(inherited, null)
        assertEquals(BillingMode.COUNT, editor.billingMode)
        assertEquals("", editor.request)
        assertEquals("0 USD", editor.draft(inherited).previewPricing(inherited).requestHint())
    }
}
