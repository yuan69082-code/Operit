package com.ai.assistance.operit.data.preferences

import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.ai.assistance.operit.core.chronology.ProfileYearFile
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.State
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileYearReviewTest {
    @get:Rule val folder = TemporaryFolder()
    private val prefs = mutablePreferencesOf()
    private val key = stringPreferencesKey("character_card_role_character_setting")
    private val binding = stringPreferencesKey("character_card_role_memory_profile_id")
    private val generation = longPreferencesKey("character_card_role_memory_generation")
    private val version = longPreferencesKey("character_card_role_setting_version")
    private val privateDir get() = File(folder.root, "no_backup")
    private val file get() = ProfileYearFile(File(folder.root,"files"), privateDir, "space")
    private fun open() = ProfileYearReview("role", "space", 1) { block -> block(prefs, file) }
        .review(privateDir)

    @Test fun selectingOneDatePreservesConflictsMarkersAndUnselectedSuggestionsOnDisk() = runBlocking {
        prefs[binding] = "space"
        prefs[generation] = 1L
        val raw = "\uFEFF备忘\n2026年：6月23号（2027-06-23）来信。\r\n2026年：6月24日（年份待核对）相遇。\n三月份自由。\r\n2025年：11月2号见。"
        file.save(raw)
        val review = open()
        val item = review.scan().single()
        assertEquals("11月2号", item.plan.automatic.single().literal)
        val manual = item.plan.pending.single { it.month == 3 }
        val entry = review.apply(listOf(item), mapOf(item.key to mapOf(manual.range.first to 2027))).single()
        val target = File(folder.root, "files/memory-space-profiles/space/user.md")
        assertArrayEquals(raw.replace("三月份", "2027年3月份").toByteArray(), target.readBytes())
        assertEquals(1, entry.revision.evidence.lines().size)
        assertEquals(State.RESTORED, open().restore(entry.revision.operationId).state)
        assertArrayEquals(raw.toByteArray(), target.readBytes())
    }

    @Test fun bothFieldsPreviewWithoutGuessingChooseSeparateYearsAndUndo() = runBlocking {
        prefs[binding] = "space"
        prefs[generation] = 1L
        prefs[key] = "6月23号相识。11月2号相聚。"
        file.save("# 资料\r\n三月份自由。每年6月23号庆祝。\r\n")
        val review = open()
        val items = review.scan()
        assertEquals(2, items.size)
        assertTrue(items.all { it.plan.automatic.isEmpty() })
        assertEquals(3, items.sumOf { it.plan.pending.size })
        val choices = items.associate { item ->
            item.key to item.plan.pending.associate { it.range.first to if (it.month == 3) 2027 else 2026 }
        }
        val entries = review.apply(items, choices)
        assertEquals(2, entries.count { it.state == State.APPLIED })
        assertEquals("2026年6月23号相识。2026年11月2号相聚。", prefs[key])
        assertEquals("# 资料\r\n2027年3月份自由。每年6月23号庆祝。\r\n", file.snapshot()?.text)
        for (entry in entries) assertEquals(State.RESTORED, open().restore(entry.revision.operationId).state)
        assertEquals(items.first().before, prefs[key])
        assertEquals(items.last().before, file.snapshot()?.text)
    }

    @Test fun nameChangesSurviveAndRebindingCannotWriteIntoANewOrReusedSpace() = runBlocking {
        val name = stringPreferencesKey("character_card_role_name")
        prefs[binding] = "space"
        prefs[generation] = 1L
        prefs[name] = "原名"
        prefs[key] = "6月23号相识"
        file.save("三月份自由")
        val review = open()
        val first = review.scan()
        val card = first.single { it.field.name == "characterSetting" }
        val profile = first.single { it.field.name == "user.md" }
        prefs[name] = "刚修改的新名"
        val saved = review.apply(listOf(card), mapOf(card.key to mapOf(0 to 2026))).single()
        assertEquals(State.APPLIED, saved.state)
        assertEquals("刚修改的新名", prefs[name])
        assertEquals("space", prefs[binding])
        assertEquals(1L, prefs[generation])
        prefs[binding] = "new-space"
        prefs[generation] = 2L
        val choice = mapOf(profile.key to mapOf(0 to 2027))
        assertTrue(runCatching { review.apply(listOf(profile), choice) }.isFailure)
        assertTrue(runCatching { review.restore(saved.revision.operationId) }.isFailure)
        assertEquals("new-space", prefs[binding])
        prefs[binding] = "space"
        prefs[generation] = 3L
        assertTrue(runCatching { review.apply(listOf(profile), choice) }.isFailure)
        assertEquals("三月份自由", file.snapshot()?.text)
        assertEquals("2026年6月23号相识", prefs[key])
    }

    @Test fun changedBindingsAndSameTextReeditsCannotUseStalePreviews() = runBlocking {
        prefs[binding] = "space"
        prefs[generation] = 1L
        prefs[key] = "6月23号相识。"
        val review = open()
        val items = review.scan()
        assertEquals(1, items.size)
        val choice = mapOf(items.first().key to mapOf(0 to 2026))
        prefs[version] = 2L
        assertEquals(State.CONFLICT, review.apply(items, choice).single().state)
        prefs[generation] = 3L
        assertTrue(runCatching { review.history() }.isFailure)
        assertTrue(runCatching { review.scan() }.isFailure)
        assertEquals("6月23号相识。", prefs[key])
        assertNull(file.snapshot())
    }
}
