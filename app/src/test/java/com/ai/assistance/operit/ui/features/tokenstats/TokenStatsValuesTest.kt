package com.ai.assistance.operit.ui.features.tokenstats

import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.stats.TokenStatsCostSummary
import com.ai.assistance.operit.data.stats.TokenStatsDisplayUnit
import com.ai.assistance.operit.data.stats.TokenStatsTokenAggregate
import com.ai.assistance.operit.data.stats.TokenStatsTotals
import com.ai.assistance.operit.data.stats.cacheRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenStatsValuesTest {
    private val unit = TokenStatsDisplayUnit.MILLIONS
    private val currency = PricingCurrency.CNY
    private fun known(tokens: Long) = TokenStatsTokenAggregate(tokens, 1L, 0L, 1L)
    private val missing = TokenStatsTokenAggregate(0L, 0L, 1L, 1L)
    private val cost = TokenStatsCostSummary(currency, 0.32, 0L, 1L, 7.0, emptyMap())
    private val complete = TokenStatsTotals(
        requests = 1L,
        uncachedInput = known(20),
        cachedInput = known(60),
        cacheWrite = known(20),
        totalInput = known(100),
        output = known(50),
        totalTokens = known(150),
        cost = cost,
    )

    @Test
    fun readShareAndCompositionUseDifferentDenominators() {
        assertEquals(0.6, complete.cacheRate)
        assertEquals(0.4, complete.compositionShare(complete.cachedInput))
        assertEquals(20.0 / 150, complete.compositionShare(complete.cacheWrite))
        assertEquals("20", complete.cacheWrite.displayTokens(unit))
        assertTrue(complete.hasCompleteBreakdown)
        assertFalse(complete.hasMissingData)
    }

    @Test
    fun severalMissingFieldsOnOneRequestGiveOneWarningAndKeepConfirmedTotals() {
        val partial = complete.copy(uncachedInput = missing, cachedInput = missing, cacheWrite = missing)
        assertEquals(1L, partial.requests)
        assertTrue(partial.hasMissingData)
        assertFalse(partial.hasCompleteBreakdown)
        assertNull(partial.cacheRate)
        assertNull(partial.compositionShare(partial.cachedInput))
        assertEquals("–", partial.cacheWrite.displayTokens(unit))
        assertEquals("150", partial.totalTokens.displayTokens(unit))
        assertEquals(150.0, partial.totalTokens.exactValue)
    }

    @Test
    fun missingWriteDoesNotInvalidateConfirmedReadShare() {
        val partial = complete.copy(cacheWrite = missing)
        assertEquals(0.6, partial.cacheRate)
        assertFalse(partial.hasCompleteBreakdown)
        assertNull(partial.compositionShare(partial.cacheWrite))
    }

    @Test
    fun confirmedZeroAndPartialSumDoNotLookLikeMissingValues() {
        assertEquals("0", known(0).displayTokens(unit))
        assertEquals(0.0, known(0).exactValue)
        assertEquals("–", missing.displayTokens(unit))
        assertNull(missing.exactValue)
        val partial = TokenStatsTokenAggregate(75L, 1L, 1L, 2L)
        assertEquals("75*", partial.displayTokens(unit))
        assertNull(partial.exactValue)
        assertNull(complete.copy(totalInput = partial).cacheRate)
        assertEquals(0.0, complete.copy(cachedInput = known(0), uncachedInput = known(80)).cacheRate)
        assertNull(complete.copy(totalInput = known(0)).cacheRate)
    }

    @Test
    fun inconsistentOrOverflowingBreakdownDoesNotBecomeAStack() {
        assertFalse(complete.copy(uncachedInput = known(40)).hasCompleteBreakdown)
        assertFalse(complete.copy(totalTokens = known(130)).hasCompleteBreakdown)
        assertFalse(complete.copy(cacheWrite = known(Long.MAX_VALUE)).hasCompleteBreakdown)
    }

    @Test
    fun estimatedCostDistinguishesUnknownPartialAndZero() {
        assertEquals("≈¥0.32", cost.displayEstimate(currency, compact = true))
        assertEquals("≈¥0.3200*", cost.copy(unknownContributionCount = 1).displayEstimate(currency))
        val zero = cost.copy(knownAmount = 0.0)
        assertEquals("≈¥0.00", zero.displayEstimate(currency, compact = true))
        assertEquals("–", zero.copy(unknownContributionCount = 1).displayEstimate(currency))
        assertEquals("<¥0.0001", cost.copy(knownAmount = 0.00001).displayEstimate(currency))
    }
}
