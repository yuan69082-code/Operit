package com.ai.assistance.operit.core.chronology

import android.content.Context
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Revision
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.experience.CollectionStore
import com.ai.assistance.operit.core.experience.RoleRules
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal class MaterialYearSource(context: Context, private val role: String) : YearSource {
    override val prefix = "material:"
    private val store = CompanionStore(context)
    private val root = File(context.filesDir, "companion")
    private val collection = CollectionStore(context)
    private val rules = RoleRules(context)
    private val scope = "role:$role"

    private fun project(row: JSONObject) = !row.optBoolean("toolEnabled") && !row.has("workspace") &&
        !row.getJSONObject("files").has("tool.js") && row.getString("role") == role

    private fun texts(kind: String, row: JSONObject): Map<String, String> = buildMap {
        when (kind) {
            "library" -> if (row.optString("kind") in setOf("knowledge", "file")) {
                put("title", row.optString("title"))
                put("content", row.optString("content"))
                MaterialEdits.asset(root, row)?.let { put("asset", it.second) }
            }
            "collection" -> if (project(row)) {
                put("title", row.getString("title"))
                put("content", row.getString("content"))
                val files = row.getJSONObject("files")
                for (path in files.keys()) if (path.substringAfterLast('.').lowercase() in setOf("md", "markdown")) {
                    CollectionStore.validatePath(path)
                    put("file:$path", files.getString(path))
                }
            }
            "rules" -> {
                row.optJSONArray("tone")?.let { array ->
                    for (i in 0 until array.length()) put("tone:$i", array.getString(i))
                }
                row.optJSONArray("worldbook")?.let { array ->
                    for (i in 0 until array.length()) put("worldbook:$i", array.getJSONObject(i).getString("text"))
                }
            }
        }
    }

    override suspend fun fields(): List<YearReview.Field> = buildList {
        fun collect(row: JSONObject, kind: String, label: String) {
            val record = prefix + kind + ":" + (if (kind == "rules") role else row.getString("id"))
            val version = row.optLong(if (kind == "library") "updated" else "version")
            for ((key, text) in texts(kind, row)) {
                if (text.isBlank()) continue
                val description = when (key.substringBefore(':')) {
                    "title" -> "标题"
                    "content" -> "正文"
                    "asset" -> "资料文件副本"
                    "worldbook" -> "世界书"
                    "tone" -> "语气设定"
                    else -> key.removePrefix("file:")
                }
                add(YearReview.Field(record, key, "$label · $description",
                    MaterialEdits.snapshot(row, key, text, version), CalendarYears.Context(CalendarYears.Source.MARKDOWN)))
            }
        }
        for (row in store.entries(scope)) {
            currentCoroutineContext().ensureActive()
            collect(row, "library", "资料 · " + row.optString("title").take(40))
        }
        for (row in collection.list()) {
            currentCoroutineContext().ensureActive()
            if (row.optString("role") == role) collect(row, "collection", "收藏 · " + row.optString("title").take(40))
        }
        collect(rules.read(role), "rules", "角色规则")
    }

    override suspend fun compareAndSet(
        revision: Revision, expected: Snapshot, replacement: String, mutationId: String
    ): String? {
        require(revision.roleId == role && revision.recordId.startsWith(prefix))
        val target = revision.recordId.removePrefix(prefix)
        val kind = target.substringBefore(':')
        val id = target.substringAfter(':')
        val key = revision.field
        if (key == "title" && replacement.length > (if (kind == "library") 160 else 200)) return null
        if (key == "content" && kind == "library" && replacement.length > 12000) return null
        if (key == "asset" && replacement.toByteArray().size > 2_000_000) return null
        fun revise(row: JSONObject): String? {
            val version = row.optLong(if (kind == "library") "updated" else "version")
            return MaterialEdits.apply(row, key, texts(kind, row)[key], version, expected, replacement, mutationId) { body ->
                when (key.substringBefore(':')) {
                    "asset" -> {
                        val (file, content) = checkNotNull(MaterialEdits.asset(root, row))
                        check(content == expected.text)
                        row.put("file", MaterialEdits.copy(file, content, body))
                    }
                    "file" -> row.getJSONObject("files").put(key.substringAfter(':'), body)
                    "worldbook" -> row.getJSONArray("worldbook").getJSONObject(key.substringAfter(':').toInt()).put("text", body)
                    "tone" -> row.getJSONArray("tone").put(key.substringAfter(':').toInt(), body)
                    "title" -> {
                        require(body.length <= if (kind == "library") 160 else 200)
                        row.put(key, body)
                    }
                    "content" -> {
                        require(kind != "library" || body.length <= 12000)
                        row.put(key, body)
                    }
                    else -> error("未知资料字段")
                }
                if (kind == "library") row.put("updated", maxOf(Math.addExact(version, 1L), System.currentTimeMillis()))
            }
        }
        return when (kind) {
            "collection" -> collection.yearEdit(id, role, ::revise)
            "rules" -> {
                require(id == role)
                rules.yearEdit(role, ::revise)
            }
            "library" -> store.syncLocked(scope) {
                val row = store.entries(scope).singleOrNull { it.getString("id") == id } ?: return@syncLocked null
                val original = row.toString()
                val result = revise(row) ?: return@syncLocked null
                if (original != row.toString()) store.update(scope) { document ->
                    val items = document.getJSONArray("library")
                    val i = (0 until items.length()).single { items.getJSONObject(it).getString("id") == id }
                    check(items.getJSONObject(i).toString() == original)
                    items.put(i, row)
                }
                result
            }
            else -> error("未知资料来源")
        }
    }
}
