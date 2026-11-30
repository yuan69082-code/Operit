package com.ai.assistance.operit.util

import org.junit.Assert.*
import org.junit.Test

class ServerCacheProvenanceTest {
    @Test fun localPrefixEstimateNeverBecomesAnObservedCacheHit() {
        val manager = TokenCacheManager()
        val systemLog = AppLogger.enableSystemLog
        val fileLog = AppLogger.enableFileLogging
        AppLogger.enableSystemLog = false
        AppLogger.enableFileLogging = false
        try {
            val history = listOf("system" to "A fixed persona", "user" to "Hello")
            manager.calculateInputTokens(history)
            manager.calculateInputTokens(history + ("assistant" to "Hello again"))
            assertTrue(manager.totalInputTokenCount > 0)
            assertEquals(-1L, manager.cachedInputTokenCount)
            manager.updateActualTokens(20, 80)
            assertEquals(100L, manager.totalInputTokenCount)
            assertEquals(80L, manager.cachedInputTokenCount)
            manager.calculateInputTokens(history)
            assertEquals(-1L, manager.cachedInputTokenCount)
            manager.updateActualTokens(100, -1)
            assertEquals(100L, manager.totalInputTokenCount)
        } finally { AppLogger.enableSystemLog = systemLog; AppLogger.enableFileLogging = fileLog }
    }
}
