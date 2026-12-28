package com.ai.assistance.operit.data.preferences

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.ai.assistance.operit.core.chronology.CalendarYears
import com.ai.assistance.operit.core.chronology.ProfileYearFile
import com.ai.assistance.operit.core.chronology.YearReview
import com.ai.assistance.operit.core.chronology.YearRevisionJournal
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Revision
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import java.io.File

/** Bind to the card's serialized edit and the profile repository's write lock, in that order.
 * The host must check the current card list, claims, generation and foreground user inside
 * the same transaction. Never use a whole-card update or a prompt projection as the source. */
internal class ProfileYearReview(
    private val role: String,
    private val profile: String,
    private val generation: Long,
    private val transact: suspend (work: (MutablePreferences, ProfileYearFile) -> Unit) -> Unit
) : YearReview.Repository {
    private val cardFields = mapOf(
        "characterSetting" to ("character_setting" to "角色设定"),
        "profile.description" to ("description" to "角色介绍"),
        "profile.opening" to ("opening_statement" to "角色开场白")
    )
    private fun cardText(suffix: String) = stringPreferencesKey("character_card_${role}_$suffix")
    private fun cardVersion(suffix: String) = longPreferencesKey("character_card_${role}_" +
        (if (suffix == "character_setting") "setting" else suffix) + "_version")
    private val binding = stringPreferencesKey("character_card_${role}_memory_profile_id")
    private val updated = longPreferencesKey("character_card_${role}_updated_at")
    private val scope = "${profile.length}:$profile:$generation"

    init { require(role.isNotBlank() && profile.isNotBlank() && generation >= 0L) }

    fun review(directory: File, repository: YearReview.Repository = this) =
        YearReview(role, scope, YearRevisionJournal(directory, role, scope), repository)

    private fun checkScope(role: String, space: String) {
        require(role == this.role && space == scope) { "请重新选择助手和记忆库。" }
    }

    private suspend fun locked(work: (MutablePreferences, ProfileYearFile) -> Unit) {
        var called = false
        transact { prefs, file ->
            check(!called && prefs[binding] == profile &&
                (prefs[longPreferencesKey("character_card_${role}_memory_generation")] ?: 0L) == generation) {
                "记忆库已经切换，请重新打开。"
            }
            called = true
            work(prefs, file)
        }
        check(called)
    }

    override suspend fun authorize(role: String, space: String) {
        checkScope(role, space)
        locked { _, _ -> }
    }

    override suspend fun fields(role: String, space: String): List<YearReview.Field> {
        checkScope(role, space)
        val result = mutableListOf<YearReview.Field>()
        locked { prefs, file ->
            for ((field, info) in cardFields) {
                val (suffix, label) = info
                val text = prefs[cardText(suffix)] ?: continue
                val version = prefs[cardVersion(suffix)] ?: 0L
                result.add(YearReview.Field(role, field, label, Snapshot(version.toString(), text),
                    CalendarYears.Context(CalendarYears.Source.PROSE)))
            }
            file.snapshot()?.let { original ->
                result.add(YearReview.Field(profile, "user.md", "用户资料 · user.md",
                    original, CalendarYears.Context(CalendarYears.Source.MARKDOWN)))
            }
        }
        return result
    }

    override suspend fun compareAndSet(revision: Revision, expected: Snapshot, replacement: String,
                                       mutationId: String): String? {
        checkScope(revision.roleId, revision.spaceId)
        require(mutationId.matches(Regex("year:[a-f0-9]{64}")))
        var receipt: String? = null
        locked { prefs, file ->
            when (revision.field) {
                in cardFields.keys -> {
                    require(revision.recordId == role)
                    val suffix = cardFields.getValue(revision.field).first
                    val setting = cardText(suffix)
                    val version = cardVersion(suffix)
                    val key = stringPreferencesKey("year_receipt_${role}_$mutationId")
                    val current = prefs[version] ?: 0L
                    receipt = prefs[key]
                    if (receipt == null && prefs[setting] == expected.text && current.toString() == expected.version) {
                        val next = Math.addExact(current, 1L)
                        prefs[setting] = replacement
                        prefs[version] = next
                        prefs[updated] = System.currentTimeMillis()
                        prefs[key] = next.toString()
                        receipt = next.toString()
                    }
                }
                "user.md" -> {
                    require(revision.recordId == profile)
                    receipt = file.compareAndSet(expected, replacement, mutationId)
                }
                else -> error("不能修订未知字段。")
            }
        }
        return receipt
    }
}
