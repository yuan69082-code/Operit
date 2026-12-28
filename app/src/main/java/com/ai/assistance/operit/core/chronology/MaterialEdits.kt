package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import org.json.JSONObject

/** A normal edit advances the document version. A date review advances only the
 * selected field so title, body and Markdown can be applied and undone separately. */
internal object MaterialEdits {
    private const val BASE = "_year_base"
    private const val TOKENS = "_year_tokens"
    private const val RECEIPTS = "_year_ops"

    fun reset(row: JSONObject) {
        row.remove(BASE)
        row.remove(TOKENS)
    }

    fun carryReceipts(old: JSONObject?, row: JSONObject) {
        old?.optJSONObject(RECEIPTS)?.let { row.put(RECEIPTS, it) }
    }

    fun snapshot(row: JSONObject, field: String, text: String, version: Long): Snapshot {
        val base = row.optLong(BASE, version)
        val token = row.optJSONObject(TOKENS)?.optString(field).orEmpty()
        return Snapshot("$base:$token", text)
    }

    fun apply(
        row: JSONObject, field: String, current: String?, version: Long, expected: Snapshot,
        body: String, mutation: String, write: (String) -> Unit
    ): String? {
        val receipts = row.optJSONObject(RECEIPTS) ?: JSONObject()
        if (receipts.has(mutation)) return receipts.getString(mutation)
        if (current == null || snapshot(row, field, current, version) != expected) return null
        check(CalendarYears.addition(current, body) || CalendarYears.addition(body, current))
        write(body)
        val tokens = row.optJSONObject(TOKENS) ?: JSONObject()
        row.put(BASE, row.optLong(BASE, version)).put(TOKENS, tokens.put(field, mutation))
        val saved = snapshot(row, field, body, version).version
        row.put(RECEIPTS, receipts.put(mutation, saved))
        return saved
    }

    /** Only private copies created by saveEntry. External content URIs and paths,
     * large files, symlinks, legacy encodings and tools are never write targets. */
    fun asset(root: File, row: JSONObject): Pair<File, String>? {
        val file = File(row.optString("file"))
        if (row.optString("kind") == "skill" || !file.isAbsolute || file.parentFile != root ||
            file.extension.lowercase() !in setOf("md", "markdown", "txt") || !file.isFile ||
            file.canonicalFile != file || file.length() > 2_000_000L) return null
        if (runCatching { UUID.fromString(file.name.substringBefore(".asset-")).toString() }.getOrNull()
            != file.name.substringBefore(".asset-") || !file.name.contains(".asset-")) return null
        val bytes = file.readBytes()
        val text = bytes.toString(Charsets.UTF_8)
        if (text.contains('\u0000') || !bytes.contentEquals(text.toByteArray())) return null
        return file to text
    }

    // Write a new attachment before installing the reference with the document's
    // atomic commit. The original can still be referenced by a backup or another row.
    fun copy(file: File, original: String, replacement: String): String {
        require(file.readBytes().contentEquals(original.toByteArray()))
        val target = File(file.parentFile, UUID.randomUUID().toString() + ".asset-" + file.name.substringAfter(".asset-"))
        val bytes = replacement.toByteArray()
        require(bytes.size <= 2_000_000 && bytes.toString(Charsets.UTF_8) == replacement)
        check(target.createNewFile())
        FileOutputStream(target).use { it.write(bytes); it.fd.sync() }
        check(target.readBytes().contentEquals(bytes))
        return target.absolutePath
    }
}
