package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DreamNightPresetTest {
    private lateinit var context: Context
    private val zone = ZoneId.of("Asia/Shanghai")
    private val date = LocalDate.of(2026, 12, 7)
    private val evening = date.atTime(22, 0).atZone(zone).toInstant().toEpochMilli()
    @Before fun setup() { context = RuntimeEnvironment.getApplication() }
    private fun save(role: String = "dream-owner", text: String = "雨夜旧书店") =
        DreamNightPreset(context).save(role, date, text, "日常", "heavy", "long", evening, zone)

    @Test fun editingCancellationExpiryAndAssistantIsolationUseThePersistedRecord() {
        val first = save()
        val updated = save(text = "窗外雨声和未读完的书")
        assertNotEquals(first.getString("id"), updated.getString("id"))
        val reopened = DreamNightPreset(context)
        assertNull(reopened.read("another-owner"))
        assertNull(reopened.claim("another-owner", "other-process", evening, evening))
        assertNull(reopened.claim("dream-owner", "too-early", evening - 86_400_000, evening))
        assertNull(reopened.claim("dream-owner", "too-late", evening, updated.getLong("expires_at")))
        assertThrows(IllegalStateException::class.java) { reopened.cancel("dream-owner", first.getString("id")) }
        reopened.cancel("dream-owner", updated.getString("id"))
        assertNull(reopened.claim("dream-owner", "cancelled", evening, evening))
    }

    @Test fun claimIsOnceOnlyAndTheSameProcessRetainsItsSelectionAfterReopen() = runBlocking {
        val saved = save()
        val claims = (0..5).map { i -> async(Dispatchers.IO) {
            val selection = DreamNightPreset(context).claim("dream-owner", "process-$i", evening, evening)
            "process-$i" to selection
        } }.awaitAll().filter { it.second != null }
        assertEquals(1, claims.size)
        val (process, selection) = claims.single()
        val reopened = DreamNightPreset(context)
        assertEquals(selection.toString(), reopened.claim("dream-owner", process, evening, evening + 86_400_000).toString())
        assertEquals("used", reopened.read("dream-owner")!!.getString("status"))
        assertThrows(IllegalStateException::class.java) { reopened.cancel("dream-owner", saved.getString("id")) }
        assertThrows(IllegalStateException::class.java) { save(text = "不要改变正在运行的梦") }
        assertNull(reopened.claim("dream-owner", "second-dream", evening, evening))
    }

    @Test fun presetSettingsCannotBeReadOrWrittenThroughAnAssistantScope(): Unit = runBlocking {
        val row = save()
        withContext(AssistantScope.executionContext("dream-owner")) {
            val settings = DreamNightPreset(context)
            assertThrows(IllegalArgumentException::class.java) { settings.read("dream-owner") }
            assertThrows(IllegalArgumentException::class.java) { save() }
            assertThrows(IllegalArgumentException::class.java) { settings.cancel("dream-owner", row.getString("id")) }
            assertThrows(IllegalArgumentException::class.java) { settings.claim("another-owner", "process", evening, evening) }
        }
    }

    @Test fun afterMidnightBelongsToThePreviousNightAndExpiredNightsCannotBeSaved() {
        assertEquals(date, DreamNightPreset.tonight(date.plusDays(1).atTime(2, 0).atZone(zone).toInstant().toEpochMilli(), zone))
        assertThrows(IllegalArgumentException::class.java) {
            DreamNightPreset(context).save("dream-owner", date.minusDays(1), "旧书店", "日常", "normal", "short", evening, zone)
        }
    }
}
