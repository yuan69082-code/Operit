package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.data.stats.ProviderUsageNormalizer
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.plugins.toolpkg.ToolPkgAiProviderRegistration
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito

class ToolPkgUsageTest {
    private val service = ToolPkgJsAiProviderService(
        ModelConfigData("synthetic", "Synthetic"),
        ToolPkgAiProviderRegistration("synthetic", "mock", "Mock", "", "models",
            sendMessageFunctionName = "send", testConnectionFunctionName = "test",
            calculateInputTokensFunctionName = "count")
    )
    private var systemLog = true
    private var fileLog = true

    @Before fun disableLogging() {
        systemLog = AppLogger.enableSystemLog
        fileLog = AppLogger.enableFileLogging
        AppLogger.enableSystemLog = false
        AppLogger.enableFileLogging = false
    }

    @After fun restoreLogging() {
        AppLogger.enableSystemLog = systemLog
        AppLogger.enableFileLogging = fileLog
    }

    private data class Result(
        val counters: Triple<Long, Long, Long>,
        val attempt: Int?,
        val selected: ProviderUsageSnapshot?
    )

    private fun send(vararg frames: String): Result = runBlocking {
        service.mainHookRunnerOverride = ToolPkgMainHookRunner { _, _, _, _, _, _, _, _, emit ->
            frames.dropLast(1).forEach { emit!!(it) }
            kotlin.Result.success(frames.last())
        }
        val reports = mutableMapOf<Int, ProviderUsageSnapshot>()
        var finalized: Int? = null
        val updates = mutableListOf<Triple<Long, Long, Long>>()
        service.sendMessage(
            Mockito.mock(Context::class.java),
            onTokensUpdated = { input, read, output -> updates.add(Triple(input, read, output)) },
            onUsageReported = { snapshot, attempt ->
                reports[attempt] = ProviderUsageNormalizer.merge(reports[attempt], snapshot)
            },
            onUsageFinalized = { finalized = it }
        ).collect {}
        val counters = Triple(service.inputTokenCount, service.cachedInputTokenCount, service.outputTokenCount)
        if (updates.isNotEmpty()) assertEquals(counters, updates.last())
        assertTrue(updates.all { (total, read, _) -> read in -1L..total })
        Result(counters, finalized, reports[finalized])
    }

    @Test fun sameAttemptOutputDoesNotEraseInputOrCache() {
        val result = send(
            """{"usage":{"attempt":1,"input":1000,"cachedInput":600},"chunk":"a"}""",
            """{"usage":{"attempt":1,"output":70}}"""
        )
        assertEquals(Triple(1000L, 600L, 70L), result.counters)
        assertEquals(400L, result.selected?.uncachedInputTokens)
        assertEquals(70L, result.selected?.outputTokens)
    }

    @Test fun legacySnapshotsReplaceAndNeverTurnMissingCacheIntoZero() {
        val result = send("""{"input":1000,"cachedInput":600}""", """{"output":70}""")
        assertEquals(Triple(0L, -1L, 70L), result.counters)
        assertNull(result.selected?.totalInputTokens)
        assertNull(result.selected?.cachedInputTokens)
        assertEquals(1, result.attempt)
        assertEquals(Triple(100L, -1L, 3L), send("""{"input":100,"output":3}""").counters)
        assertEquals(Triple(100L, 0L, 3L), send("""{"input":100,"cachedInput":0,"output":3}""").counters)
        assertEquals(Triple(0L, -1L, 0L), send("""{"text":"no usage"}""").counters)
        service.resetTokenCounts()
        assertEquals(-1L, service.cachedInputTokenCount)
    }

    @Test fun contradictoryCacheNeverProducesMoreThanOneHundredPercent() {
        val result = send("""{"input":100,"cachedInput":200,"output":20}""")
        assertEquals(Triple(100L, -1L, 20L), result.counters)
        assertEquals(100L, result.selected?.totalInputTokens)
        assertNull(result.selected?.cachedInputTokens)
        assertNull(result.selected?.uncachedInputTokens)
    }

    @Test fun splitUpdatesRevalidateWhenEitherSideChanges() {
        val start = """{"attempt":3,"input":1000,"cachedInput":600}"""
        val smaller = send(start, """{"attempt":3,"input":100}""")
        assertNull(smaller.selected?.cachedInputTokens)
        assertNull(smaller.selected?.uncachedInputTokens)
        for (invalid in listOf("2000", "-2", "1.2", "18446744073709551617")) {
            val update = send(start, """{"attempt":3,"cachedInput":$invalid}""", """{"attempt":3,"output":70}""")
            assertNull(update.selected?.cachedInputTokens)
            assertNull(update.selected?.uncachedInputTokens)
            assertEquals(Triple(1000L, -1L, 70L), update.counters)
        }
        val corrected = send(start, """{"attempt":3,"input":100}""", """{"attempt":3,"cachedInput":40}""")
        assertEquals(60L, corrected.selected?.uncachedInputTokens)
        assertEquals(Triple(100L, 40L, 0L), corrected.counters)
    }

    @Test fun nestedUsageUsesOuterAttemptAndKeepsCacheOnlyFragments() {
        val result = send(
            """{"attempt":2,"usage":{"cachedInputTokens":"600"}}""",
            """{"attemptNumber":2,"usage":{"inputTokens":1000}}""",
            """{"attempt":2,"usage":{"outputTokens":70}}"""
        )
        assertEquals(2, result.attempt)
        assertEquals(Triple(1000L, 600L, 70L), result.counters)
        assertEquals(400L, result.selected?.uncachedInputTokens)
    }

    @Test fun successSelectsOnlyTheIndicatedAttemptEvenWithoutFinalCounters() {
        val first = """{"attempt":1,"input":1000,"cachedInput":600}"""
        val second = """{"attempt":2,"output":70}"""
        val success = send(first, second, """{"attempt":2}""")
        assertEquals(Triple(0L, -1L, 70L), success.counters)
        assertNull(success.selected?.cachedInputTokens)
        assertEquals(2, success.attempt)
        val late = send(second, first, """{"attemptNumber":2}""")
        assertEquals(Triple(0L, -1L, 70L), late.counters)
        assertEquals(Triple(0L, -1L, 0L), send(first, """{"attempt":2}""").counters)
        for (final in listOf("""{"success":true}""", """{"attempt":0}""",
            """{"attempt":4294967297}""", """{"attempt":1,"usage":{"attempt":2,"output":3}}""")) {
            val unknown = send(first, final)
            assertNull(unknown.attempt)
            assertNull(unknown.selected)
            assertEquals(Triple(0L, -1L, 0L), unknown.counters)
        }
    }

    @Test fun legacyAndExplicitAttemptOneHaveDifferentScopes() {
        val legacy = """{"usage":{"input":1000,"cachedInput":600}}"""
        val explicit = send(legacy, """{"attempt":1,"output":70}""")
        assertEquals(Triple(0L, -1L, 70L), explicit.counters)
        assertNull(explicit.selected?.totalInputTokens)
        assertNull(explicit.selected?.cachedInputTokens)
        assertNull(send(legacy, """{"attempt":1}""").selected)
        val complete = send(legacy, """{"text":"ok"}""")
        assertEquals(Triple(1000L, 600L, 0L), complete.counters)
        assertEquals(600L, complete.selected?.cachedInputTokens)
    }

    @Test fun countAliasesMustAgreeAndLargeIntegersRemainExact() {
        val initial = """{"attempt":2,"input":1000,"cachedInput":600}"""
        val badTotal = send(initial, """{"attempt":2,"input":-1,"cachedInput":300}""")
        assertNull(badTotal.selected?.cachedInputTokens)
        val conflict = send(initial, """{"attempt":2,"cachedInput":200,"cachedInputTokens":100}""")
        assertNull(conflict.selected?.cachedInputTokens)
        val large = send("""{"inputTokens":"4900000000","cachedInputTokens":"4300000000","outputTokens":2}""")
        assertEquals(Triple(4900000000L, 4300000000L, 2L), large.counters)
        assertEquals(600000000L, large.selected?.uncachedInputTokens)
    }
}
