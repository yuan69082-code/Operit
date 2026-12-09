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

    @Test fun undatedReservationsSurviveManyNightsAndAreConsumedOnlyOnce() {
        val settings = DreamNightPreset(context)
        settings.save("dream-owner", null, "贯穿全梦的原文", "冒险", "normal", "long", evening, zone)
        val later = evening + 40 * 86_400_000L
        val reopened = DreamNightPreset(context)
        assertEquals("pending", reopened.read("dream-owner")!!.getString("status"))
        assertFalse(reopened.requiresDream("dream-owner", later, later))
        val chosen = reopened.claim("dream-owner", "next-actual-dream", later, later)!!
        assertEquals("贯穿全梦的原文", chosen.getString("material"))
        assertNull(reopened.claim("dream-owner", "another-dream", later, later))
        assertEquals(chosen.toString(), reopened.claim("dream-owner", "next-actual-dream", later, later + 1).toString())
    }

    @Test fun forcedDreamWaitsForANewSleepAndCancellationOrClaimDisablesAdmission() {
        val settings = DreamNightPreset(context)
        val preset = settings.save("dream-owner", null, "", "日常", "normal", "short", evening, zone,
            forceDream = true, sourceKinds = setOf("todo"))
        assertFalse(settings.requiresDream("dream-owner", evening - 1, evening + 1))
        assertTrue(settings.requiresDream("dream-owner", evening + 1, evening + 2))
        settings.cancel("dream-owner", preset.getString("id"))
        assertFalse(settings.requiresDream("dream-owner", evening + 1, evening + 2))
        settings.save("dream-owner", null, "", "日常", "normal", "short", evening, zone, forceDream = true)
        assertNotNull(settings.claim("dream-owner", "forced-dream", evening + 1, evening + 2))
        assertFalse(settings.requiresDream("dream-owner", evening + 1, evening + 2))
    }

    @Test fun staleEditorCannotOverwriteAConsumedPresetAndSnapshotsKeepOriginalText() {
        val settings = DreamNightPreset(context)
        val first = settings.save("dream-owner", null, "主线", "日常", "normal", "short", evening, zone)
        settings.claim("dream-owner", "running", evening, evening)
        assertThrows(IllegalStateException::class.java) {
            settings.save("dream-owner", null, "旧编辑页面", "日常", "normal", "short", evening, zone,
                expectedId = first.getString("id"))
        }
        assertEquals("主线", settings.claim("dream-owner", "running", evening, evening)!!.getString("material"))
    }

    @Test fun switchDisablesPresetAndForcedAdmissionButKeepsDraftAndRunningReceipt() {
        val settings = DreamNightPreset(context)
        assertFalse(settings.isEnabled("dream-owner"))
        settings.save("dream-owner", null, "保留的预设", "日常", "normal", "custom", evening, zone,
            forceDream = true, interactions = 3, roundDirections = mapOf(1 to "第一轮"), enabled = false)
        assertFalse(settings.isEnabled("dream-owner"))
        assertFalse(settings.requiresDream("dream-owner", evening, evening))
        assertNull(settings.claim("dream-owner", "ordinary-dream", evening, evening))
        val reopened = DreamNightPreset(context)
        assertFalse(reopened.isEnabled("dream-owner"))
        assertEquals("pending", reopened.read("dream-owner")!!.getString("status"))
        reopened.setEnabled("dream-owner", true)
        assertTrue(reopened.requiresDream("dream-owner", evening, evening))
        val frozen = reopened.claim("dream-owner", "running-dream", evening, evening)!!
        reopened.setEnabled("dream-owner", false)
        assertFalse(reopened.requiresDream("dream-owner", evening, evening))
        assertEquals(frozen.toString(), reopened.claim("dream-owner", "running-dream", evening, evening + 1).toString())
        assertNull(reopened.claim("dream-owner", "new-dream", evening, evening + 1))
    }

    @Test fun legacyPendingReservationRemainsEnabledUntilTheUserTurnsItOff() {
        save()
        CompanionStore(context).update("dream-night:dream-owner") { it.remove("enabled") }
        val settings = DreamNightPreset(context)
        assertTrue(settings.isEnabled("dream-owner"))
        settings.setEnabled("dream-owner", false)
        assertFalse(settings.isEnabled("dream-owner"))
        assertNull(settings.claim("dream-owner", "ordinary-dream", evening, evening))
    }

    @Test fun shorterCountKeepsHiddenDirectionsAndClaimFreezesTheWholePreset() {
        val settings = DreamNightPreset(context)
        val directions = mapOf(1 to "第一轮的节点", 10 to "第十轮的草稿")
        val saved = settings.save("dream-owner", null, "", "日常", "normal", "custom", evening, zone,
            sourceKinds = emptySet(), interactions = 6, roundDirections = directions)
        val reopened = DreamNightPreset(context)
        assertEquals(directions, DreamRoundDirections.read(reopened.read("dream-owner")!!.getJSONObject("selection")))
        val longer = reopened.save("dream-owner", null, "", "日常", "normal", "custom", evening, zone,
            sourceKinds = emptySet(), expectedId = saved.getString("id"), interactions = 10,
            roundDirections = DreamRoundDirections.read(saved.getJSONObject("selection")))
        assertEquals("第十轮的草稿", DreamRoundDirections.read(longer.getJSONObject("selection"))[10])
        val frozen = reopened.claim("dream-owner", "running", evening, evening)!!
        reopened.save("dream-owner", null, "下一场", "日常", "normal", "custom", evening, zone,
            interactions = 1, roundDirections = mapOf(1 to "新的安排"))
        assertEquals(frozen.toString(), reopened.claim("dream-owner", "running", evening, evening + 1).toString())
        assertEquals(directions, DreamRoundDirections.read(frozen))
    }

    @Test fun afterMidnightBelongsToThePreviousNightAndExpiredNightsCannotBeSaved() {
        assertEquals(date, DreamNightPreset.tonight(date.plusDays(1).atTime(2, 0).atZone(zone).toInstant().toEpochMilli(), zone))
        assertThrows(IllegalArgumentException::class.java) {
            DreamNightPreset(context).save("dream-owner", date.minusDays(1), "旧书店", "日常", "normal", "short", evening, zone)
        }
    }
}
