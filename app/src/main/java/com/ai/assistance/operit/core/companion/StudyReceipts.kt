package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Minimal irreversible receipts survive a same-device restore of an older raw snapshot.
 * Called only under the book lock. No prose, attachment paths or journal text. */
internal class StudyReceipts(private val directory: File?, private val role: String) {
    private fun file(id: String): File {
        val name = StudyRemoval.revision(JSONObject().put("owner", role).put("id", id))
        return File(checkNotNull(directory), "study-removed/$name.json")
    }

    fun remember(row: JSONObject) {
        val removed = row.optJSONObject("removed") ?: return
        require(removed.getString("owner") == role)
        val target = file(row.getString("id"))
        val parent = requireNotNull(target.parentFile)
        check(parent.mkdirs() || parent.isDirectory)
        val tmp = File.createTempFile("receipt", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { it.write(removed.toString().toByteArray()); it.fd.sync() }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp.toPath()) }
    }

    fun hasReceipt(id: String) = directory != null && file(id).exists()

    fun project(row: JSONObject): JSONObject {
        if (directory == null || !row.has("id")) return row
        val target = file(row.getString("id"))
        if (!target.exists()) return row
        val receipt = JSONObject(target.readText())
        if (receipt.toString() == row.optJSONObject("removed")?.toString()) return row
        val prior = JSONObject().put("id", row.getString("id")).put("removed", receipt)
            .put("chapters", JSONArray()).put("notes", JSONArray()).put("events", JSONArray())
        return StudyRemoval.mergeBook(role, row, prior)
    }
}
