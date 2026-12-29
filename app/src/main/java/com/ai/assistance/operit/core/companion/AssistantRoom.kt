package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.chat.RuntimeContextSections
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.ThemePreferenceValues
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.util.takeCodePoints
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID

/** Explicit assistant targets throughout; the active UI or selected model is never an owner. */
class AssistantRoom(private val context: Context, val role: String) {
    init { require(role.isNotBlank()) }
    private val store = CompanionStore(context)
    private val scope = "room:$role"
    private val preferences by lazy { UserPreferencesManager.getInstance(context) }
    fun read() = store.read(scope).put("owner", role)
    fun summaryAddress(value: String): JSONObject {
        require(value.isNotBlank() && value.length <= 80 && '\n' !in value && '\r' !in value)
        check(com.ai.assistance.operit.data.preferences.AssistantScope.callerId() == null) { "摘要称呼由用户设置" }
        return store.update(scope) { it.put("summary_user_address", value.trim()).put("summary_address_at", System.currentTimeMillis()) }
    }

    suspend fun grants(decorate: Boolean, diary: Boolean, locks: Set<String>) = mutex.withLock {
        require(locks.all { it in RoomPolicy.fields })
        store.update(scope) { it.put("ai_decorate", decorate).put("ai_diary", diary).put("locks", JSONArray(locks.toList())) }
        val cards = CharacterCardManager.getInstance(context)
        if (decorate) cards.setToolSelected(role, "builtin", "companion_room", true)
        if (diary) cards.setToolSelected(role, "builtin", "companion_diary", true)
        revision.update { it + 1 }
    }

    suspend fun change(patch: JSONObject, ai: Boolean): JSONObject = mutex.withLock {
        RoomPolicy.authorize(read(), patch, ai); RoomPolicy.validate(patch)
        val undo = RoomAppearanceUndo()
        // Write ahead of each independent store. Capture its actual pre-image under its own lock.
        patch.optJSONObject("theme")?.let { theme ->
            editTheme { latest ->
                val next = RoomTheme.apply(latest, theme)
                if (undo.captureTheme(latest, next)) store.update("room-undo:$role", undo::save)
                next
            }
        }
        val data = store.update(scope) { current ->
            val changed = undo.captureRoom(current, patch)
            RoomPolicy.apply(current, patch, ai, System.currentTimeMillis())
            if (changed) store.update("room-undo:$role", undo::save)
        }
        revision.update { it + 1 }
        data.put("owner", role)
    }

    private suspend fun editTheme(transform: (ThemePreferenceValues) -> ThemePreferenceValues) =
        ActivePromptManager.getInstance(context).runThemeTransition {
            preferences.mutateThemeForPrompt(ActivePrompt.CharacterCard(role), transform)
        }

    suspend fun restore() = mutex.withLock {
        val undo = RoomAppearanceUndo.load(store.read("room-undo:$role"), read())
        if (undo.hasTheme) editTheme(undo::restoreTheme)
        if (undo.hasRoom) store.update(scope, undo::restoreRoom)
        val notice = undo.reviewNotice()
        if (notice == null) store.update("room-undo:$role") { RoomAppearanceUndo.clear(it) }
        if (undo.hasRoom || undo.hasTheme) revision.update { it + 1 }
        if (notice != null) error(notice)
    }

    private val removals by lazy { RoomRemovals(context, role) }
    fun diaries(): List<JSONObject> = removals.locked {
        store.read("diary-index:$role").optJSONArray("items").objects().sortedByDescending { it.optString("date") }
    }

    private fun currentDiary(id: String): JSONObject {
        SubjectContracts.expect(diaries().count { it.getString("id") == id } == 1, "id", "DIARY_NOT_FOUND", "日记已删除或不属于当前助手，请核对列表")
        val row = store.read("diary:$role:$id")
        check(!row.optBoolean("_room_deleted") && row.optString("id") == id && row.optString("owner") == role) {
            "日记已删除或归属不符。"
        }
        return row
    }

    fun diary(id: String): JSONObject = removals.locked { RoomRecordPolicy.publicRow(currentDiary(id)) }

    fun diaryVersion(id: String, version: Long): JSONObject = removals.locked {
        val current = currentDiary(id)
        require(version in 1..current.getLong("version")) { "没有这个版本。" }
        val row = if (version == current.getLong("version")) current else store.read("diary:$role:$id:v$version")
        check(row.optString("id") == id && row.optString("owner") == role && row.optLong("version") == version) { "旧稿不存在。" }
        RoomRecordPolicy.publicRow(row)
    }

    fun deleteDiary(id: String, expected: Long, ai: Boolean) = removals.remove("diary", id, expected.toString(), ai)

    private fun indexDiary(entry: JSONObject) {
        val id = entry.getString("id")
        store.update("diary-index:$role") { data ->
            val items = data.optJSONArray("items").objects().filter { it.getString("id") != id }.toMutableList()
            items.add(JSONObject().put("id", id).put("date", entry.getString("date")).put("title", entry.getString("title"))
                .put("author", entry.getString("author")).put("version", entry.getLong("version"))
                .put("preview", entry.getString("text").takeCodePoints(200)))
            data.put("items", JSONArray(items))
        }
        revision.update { it + 1 }
    }

    private fun writeDiary(old: JSONObject?, entry: JSONObject) {
        val id = entry.getString("id")
        RoomRecordPolicy.advance(entry, "diary", old)
        if (old != null) store.update("diary:$role:$id:v${old.getLong("version")}") { prior ->
            val archived = RoomRecordPolicy.archiveCopy(old)
            if (prior.length() == 0) archived.keys().forEach { prior.put(it, archived.get(it)) }
            else check(prior.toString() == archived.toString()) { "旧稿已变化，原文已保留。" }
        }
        store.update("diary:$role:$id") { target -> entry.keys().forEach { target.put(it, entry.get(it)) } }
        indexDiary(entry)
    }

    internal fun yearDiary(id: String): JSONObject = removals.locked { currentDiary(id) }

    internal fun reviseDiary(id: String, field: String, binding: String, expected: com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot,
                             replacement: String, mutation: String): String? = removals.locked {
        if (diaries().none { it.optString("id") == id }) return@locked null
        val row = currentDiary(id)
        val old = JSONObject(row.toString())
        var committed = false
        val result = RoomRecordPolicy.revise(row, "diary", field, binding, expected, replacement, mutation) { next ->
            next.put("version", Math.addExact(old.getLong("version"), 1L)).put("edited_by", "user")
                .put("updated", System.currentTimeMillis())
            writeDiary(old, next)
            committed = true
        }
        // A crash may leave a committed current file and an older index.
        if (result != null && !committed) indexDiary(row)
        result
    }

    internal class DiaryWriteDenied(reason: String) : IllegalStateException(reason)

    internal class StaleDiaryVersion : IllegalStateException("日记已更新，请重新打开后再编辑")

    suspend fun saveDiary(id: String?, date: String, title: String, text: String, chat: String, ai: Boolean, expected: Long?): JSONObject = mutex.withLock {
        removals.locked {
            if (ai && !read().optBoolean("ai_diary", false)) throw DiaryWriteDenied("用户尚未开启助手自主写日记")
            val authored = try {
                LocalDate.parse(date)
            } catch (_: java.time.format.DateTimeParseException) {
                throw InternalStateReportIssue("input", "date", "DATE_FORMAT", "日记日期格式为 YYYY-MM-DD")
            }
            SubjectContracts.expect(title.length in 1..160, "title", "TEXT_LENGTH", "日记标题须为1–160字")
            SubjectContracts.expect(text.length in 1..12000, "text", "TEXT_LENGTH", "日记正文须为1–12000字")
            val entryId = id ?: UUID.randomUUID().toString()
            val old = if (id == null) null else currentDiary(id)
            if (old != null && expected != old.optLong("version")) throw StaleDiaryVersion()
            if (ai && old != null && old.optString("author") != role) throw DiaryWriteDenied("不能将用户写下的记录改作自己的日记")
            val savedTitle = RoomRecordPolicy.normalize(title, old?.optString("title"), authored)
            val savedText = RoomRecordPolicy.normalize(text, old?.optString("text"), authored)
            require(savedTitle.length <= 160 && savedText.length <= 12000) { "补年后标题或正文过长，请缩短后保存。" }
            val now = System.currentTimeMillis()
            val entry = JSONObject().put("id", entryId).put("owner", role).put("author", old?.getString("author") ?: if (ai) role else "user")
                .put("date", date).put("title", savedTitle).put("text", savedText).put("created", old?.getLong("created") ?: now)
                .put("updated", now).put("edited_by", if (ai) role else "user").put("source_chat", old?.getString("source_chat") ?: chat)
                .put("version", (old?.optLong("version") ?: 0L) + 1L)
            RoomRecordPolicy.edited(entry, "title", "text")
            writeDiary(old, entry)
            RoomRecordPolicy.publicRow(entry)
        }
    }

    suspend fun aliases(): JSONObject {
        val card = CharacterCardManager.getInstance(context).getCharacterCard(role)
        val profile = com.ai.assistance.operit.core.memory.MemorySpaceClaims.requireBinding(context, role,
            requireNotNull(card.memoryProfileId) { "助手尚未分配记忆库" })
        return store.read("memory-alias:$profile")
    }
    suspend fun saveAlias(alias: String, name: String?) = mutex.withLock {
        require(alias.length in 2..48 && (name == null || name.length in 2..48)) { "别名与全名须为2–48字" }
        val card = CharacterCardManager.getInstance(context).getCharacterCard(role)
        val profile = com.ai.assistance.operit.core.memory.MemorySpaceClaims.requireBinding(context, role,
            requireNotNull(card.memoryProfileId) { "助手尚未分配记忆库" })
        store.update("memory-alias:$profile") {
            if (name == null) it.remove(alias) else it.put(alias, name)
            require(it.length() <= 200) { "称呼表最多200项" }
        }
        revision.update { it + 1 }
    }

    fun prompt(): String {
        val data = read()
        return buildString {
            if (data.optBoolean("ai_decorate")) append(DECORATE_INSTRUCTIONS)
            if (data.optBoolean("ai_diary")) append(DIARY_INSTRUCTIONS)
        }
    }

    fun promptSections(): RuntimeContextSections {
        val data = read()
        return RuntimeContextSections(
            instructions = "本轮房间授权 ai_decorate=true 时：" + DECORATE_INSTRUCTIONS +
                "本轮房间授权 ai_diary=true 时：" + DIARY_INSTRUCTIONS,
            state = "\n[房间授权]\n" + JSONObject()
                .put("ai_decorate", data.optBoolean("ai_decorate"))
                .put("ai_diary", data.optBoolean("ai_diary")).toString() + "\n"
        )
    }

    companion object {
        private const val DECORATE_INSTRUCTIONS = "你可以用 companion_room 查看并布置自己的房间和聊天外观；用户锁定的项目保持不变。\n"
        private const val DIARY_INSTRUCTIONS = com.ai.assistance.operit.core.chronology.CalendarYears.INSTRUCTION + "你可以用 companion_diary 写自己的日记或回看某日，不要求每天写，也不必写任务汇报。先看已有条目，避免重复。记录实际经历、当时想法与未证实的猜测时分清来源；查看他人记录不等于亲历。\n"
        private val mutex = Mutex()
        val revision = MutableStateFlow(0L)
    }
}

internal fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

object RoomTheme {
    private val colors = setOf("bubble_user_bubble_color", "bubble_ai_bubble_color", "bubble_user_text_color", "bubble_ai_text_color", "custom_primary_color")
    private val bools = setOf("bubble_rounded_corners_enabled", "bubble_ai_rounded_corners_enabled", "use_custom_colors", "use_system_theme", "use_background_image", "use_background_blur", "bubble_user_use_custom_font", "bubble_ai_use_custom_font", "bubble_user_bubble_liquid_glass", "bubble_ai_bubble_liquid_glass", "bubble_user_bubble_water_glass", "bubble_ai_bubble_water_glass")
    private val fonts = setOf("default", "serif", "sans-serif", "monospace", "cursive")
    fun apply(base: ThemePreferenceValues, patch: JSONObject): ThemePreferenceValues {
        var values = base
        patch.keys().forEach { key ->
            values = when {
                key in colors -> values.withInt(key, android.graphics.Color.parseColor(patch.getString(key)))
                key in bools -> values.withBoolean(key, patch.getBoolean(key))
                key == "font_scale" -> values.withFloat(key, patch.getDouble(key).also { require(it in 0.8..1.5) }.toFloat())
                key == "background_image_opacity" -> values.withFloat(key, patch.getDouble(key).also { require(it in 0.0..1.0) }.toFloat())
                key == "background_blur_radius" -> values.withFloat(key, patch.getDouble(key).also { require(it in 0.0..30.0) }.toFloat())
                key in setOf("bubble_ai_system_font_name", "bubble_user_system_font_name") -> {
                    val name = patch.getString(key); require(name in fonts) { "请选择受支持的系统字体" }
                    val prefix = key.removeSuffix("system_font_name")
                    values.withString(key, name).withString(prefix + "font_type", "system").withBoolean(prefix + "use_custom_font", true)
                }
                key == "background_image_uri" -> values.withString(key, patch.getString(key)).withString("background_media_type", "image")
                key == "chat_style" -> values.withString(key, patch.getString(key).also { require(it in setOf("bubble", "cursor")) })
                else -> error("不支持的外观项目：$key")
            }
        }
        return values
    }
    fun encode(values: ThemePreferenceValues) = JSONObject().put("strings", JSONObject(values.strings)).put("booleans", JSONObject(values.booleans)).put("ints", JSONObject(values.ints)).put("floats", JSONObject(values.floats))
    fun decode(data: JSONObject): ThemePreferenceValues {
        val s = data.getJSONObject("strings"); val b = data.getJSONObject("booleans"); val i = data.getJSONObject("ints"); val f = data.getJSONObject("floats")
        return ThemePreferenceValues(s.keys().asSequence().associateWith { s.getString(it) }, b.keys().asSequence().associateWith { b.getBoolean(it) },
            i.keys().asSequence().associateWith { i.getInt(it) }, f.keys().asSequence().associateWith { f.getDouble(it).toFloat() })
    }
}
