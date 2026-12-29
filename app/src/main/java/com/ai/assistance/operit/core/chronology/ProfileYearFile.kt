package com.ai.assistance.operit.core.chronology

import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Call under the repository's binding and write locks, after verifying the current owner.
 * All ordinary saves, resets and deletes share this path. Only user.md contains the body.
 */
internal class ProfileYearFile(
    filesDir: File,
    noBackupFilesDir: File,
    spaceId: String,
    private val checkpoint: (Phase) -> Unit = {}
) {
    enum class Phase { INTENT, DOCUMENT }

    init {
        require(filesDir.isAbsolute && noBackupFilesDir.isAbsolute)
        require(spaceId.isNotBlank() && spaceId !in setOf(".", "..") && spaceId.none { it in "/\\:\u0000" })
    }

    private val file = File(filesDir.canonicalFile, "memory-space-profiles/$spaceId/user.md")
    private val scope = digest(encode(spaceId))
    private val meta = File(noBackupFilesDir.canonicalFile, "profile-year/$scope.json")

    private fun digest(bytes: ByteArray?): String = if (bytes == null) "absent" else
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2, '0')
        }

    private fun encode(text: String): ByteArray = text.toByteArray(Charsets.UTF_8).also {
        require(it.toString(Charsets.UTF_8) == text) { "资料含无效字符" }
    }

    private fun decode(bytes: ByteArray): String = bytes.toString(Charsets.UTF_8).also {
        require(encode(it).contentEquals(bytes)) { "资料不是有效的 UTF-8，未修改" }
    }

    private fun atomic(target: File, bytes: ByteArray) {
        val folder = checkNotNull(target.parentFile)
        check(folder.mkdirs() || folder.isDirectory)
        val tmp = File.createTempFile(".year-", ".tmp", folder)
        try {
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp.toPath())
        }
    }

    private fun persist(s: JSONObject) = atomic(meta, encode(s.toString()))
    private fun version(s: JSONObject) = s.getLong("n").toString() + ":" + s.getString("digest")

    /** An intent can only be abandoned before replacement or receipted after replacement. */
    private fun recover(s: JSONObject, actual: String) {
        val pending = s.getJSONObject("pending")
        val next = pending.getString("next")
        if (actual != next && actual != s.getString("digest")) {
            // Another restore won between the intent and its receipt. Record no
            // success for the unknown write, and invalidate the interrupted preview.
            s.remove("pending")
            adopt(s, actual)
            error("资料已在其他位置修改，需重新核对")
        }
        if (actual == next) {
            s.put("n", Math.addExact(s.getLong("n"), 1L)).put("digest", actual)
            if (pending.has("id")) {
                val receipt = JSONObject().put("request", pending.getString("request")).put("version", version(s))
                s.getJSONObject("receipts").put(pending.getString("id"), receipt)
            }
        }
        s.remove("pending")
        persist(s)
    }

    // A system restore replaces filesDir without replacing noBackupFilesDir.
    // The verified UTF-8 bytes on disk are authoritative. Never restore the text
    // from our metadata or recycle an earlier preview version, even for ABA.
    private fun adopt(s: JSONObject, actual: String) {
        s.put("n", Math.addExact(s.getLong("n"), 1L)).put("digest", actual)
        persist(s)
    }

    private fun current(): Pair<JSONObject, ByteArray?> {
        check(file.canonicalFile == file && meta.canonicalFile == meta)
        check(!File(file.path + ".bak").exists()) { "请先完成旧版资料恢复" }
        val bytes = if (file.exists()) file.readBytes() else null
        if (bytes != null) decode(bytes)
        val actual = digest(bytes)
        val s = if (meta.exists()) JSONObject(decode(meta.readBytes())) else
            JSONObject().put("scope", scope).put("n", 0L).put("digest", actual).put("receipts", JSONObject())
        check(s.getString("scope") == scope && s.getLong("n") >= 0L)
        if (s.has("pending")) recover(s, actual)
        if (s.getString("digest") != actual) adopt(s, actual)
        return s to bytes
    }

    fun snapshot(): Snapshot? {
        val (s, bytes) = current()
        return bytes?.let { Snapshot(version(s), decode(it)) }
    }

    fun save(text: String): String = write(current().first, text, JSONObject())
    fun delete() { write(current().first, null, JSONObject()) }

    fun compareAndSet(expected: Snapshot, replacement: String, mutationId: String): String? {
        require(mutationId.isNotBlank() && replacement != expected.text)
        val (s, bytes) = current()
        val id = digest(encode(mutationId))
        val request = digest(encode(expected.version)) + digest(encode(expected.text)) + digest(encode(replacement))
        val receipts = s.getJSONObject("receipts")
        if (receipts.has(id)) {
            val receipt = receipts.getJSONObject(id)
            require(receipt.getString("request") == request) { "操作号已用于其他修订" }
            return receipt.getString("version")
        }
        if (bytes == null || version(s) != expected.version || decode(bytes) != expected.text) return null
        fun layout(text: String) = Regex("\\r\\n|\\r|\\n|\\uFEFF").findAll(text).map { it.value }.toList()
        require(expected.text.startsWith('\uFEFF') == replacement.startsWith('\uFEFF') &&
            layout(expected.text) == layout(replacement)) { "补年不能改变原有换行或 BOM" }
        return write(s, replacement, JSONObject().put("id", id).put("request", request))
    }

    private fun write(s: JSONObject, text: String?, pending: JSONObject): String {
        require(text == null || text.length <= 12_000) { "user.md 超过 12000 字，未修改" }
        val bytes = text?.let(::encode)
        val next = digest(bytes)
        check(s.getLong("n") < Long.MAX_VALUE)
        persist(s.put("pending", pending.put("next", next)))
        checkpoint(Phase.INTENT)
        if (bytes == null) Files.deleteIfExists(file.toPath()) else atomic(file, bytes)
        checkpoint(Phase.DOCUMENT)
        val actual = digest(if (file.exists()) file.readBytes() else null)
        check(actual == next) { "资料写入结果需核对" }
        recover(s, actual)
        return version(s)
    }
}
