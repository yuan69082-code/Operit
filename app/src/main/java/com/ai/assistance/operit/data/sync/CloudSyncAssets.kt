package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.OperitPaths
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** Copy referenced attachment bytes before sending; never scan arbitrary app-private files. */
internal class CloudSyncAssets(private val context: Context) {
    private val root = File(context.filesDir, "cloud_sync_assets").apply { mkdirs() }
    private val wire = Regex("operit-sync-asset://([a-f0-9]{64})")
    private val missing = Regex("operit-sync-missing://([a-f0-9]{64})")
    private val maxBytes = 64L * 1024L * 1024L
    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(65536)
            while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun references(content: String): List<String> =
        (ChatMarkupRegex.attachmentDataTag.findAll(content) + ChatMarkupRegex.attachmentDataSelfClosingTag.findAll(content))
            .map { it.groupValues[1] }.distinct().toList()

    private fun contentRows(record: JSONObject): List<JSONObject> {
        val payload = record.optJSONObject("payload") ?: return emptyList()
        val rows = mutableListOf(payload)
        if (payload.has("duplicates")) {
            require(record.getString("kind") == "message")
            val duplicates = payload.getJSONArray("duplicates")
            for (i in 0 until duplicates.length()) rows.add(duplicates.getJSONObject(i))
        }
        return rows.filter { it.has("content") }
    }

    fun encode(operation: JSONObject): JSONObject {
        val result = JSONObject(operation.toString())
        val allowed = listOf(OperitPaths.cleanOnExitDir(), File(context.cacheDir, "external_http_uploads"),
            File(context.filesDir, "sent_stickers"), root).map { it.canonicalFile }
        for (payload in contentRows(result)) {
            var content = payload.getString("content")
            for (ref in references(content)) {
                if (wire.matches(ref) || missing.matches(ref) || ref.startsWith("https://")) continue
                if (!ref.startsWith("/") && !ref.startsWith("file://")) continue
                val file = File(ref.removePrefix("file://")).canonicalFile
                if (allowed.none { file.path.startsWith(it.path + File.separator) }) continue
                val replacement = if (!file.isFile) {
                    // Historic cleanOnExit files may already be gone. Preserve the chat and explicitly
                    // identify unavailable attachment bytes, rather than pretending the old path works.
                    "operit-sync-missing://" + MessageDigest.getInstance("SHA-256").digest(ref.toByteArray()).joinToString("") { "%02x".format(it) }
                } else {
                    require(file.length() in 0..maxBytes) { "Attachment exceeds 64 MiB sync limit" }
                    val digest = hash(file)
                    val copy = File(root, digest)
                    if (!copy.exists()) {
                        val temp = File.createTempFile("asset-", ".tmp", root)
                        try {
                            file.copyTo(temp, overwrite = true)
                            require(hash(temp) == digest) { "Attachment changed while copying" }
                            if (!temp.renameTo(copy)) throw SyncDataError("attachment_copy_commit_failed")
                        } finally { temp.delete() }
                    }
                    "operit-sync-asset://$digest"
                }
                content = content.replace("id=\"$ref\"", "id=\"$replacement\"")
            }
            payload.put("content", content)
        }
        return result
    }

    suspend fun upload(operation: JSONObject, client: SyncTransport) {
        contentRows(operation).flatMap { references(it.getString("content")) }
            .mapNotNull { wire.matchEntire(it)?.groupValues?.get(1) }.distinct().forEach { digest ->
            val file = File(root, digest)
            require(file.isFile && hash(file) == digest) { "Prepared attachment unavailable" }
            client.upload(digest, file)
        }
    }

    suspend fun decode(record: JSONObject, client: SyncTransport): JSONObject {
        val result = JSONObject(record.toString())
        for (payload in contentRows(result)) {
            val original = payload.getString("content")
            for (digest in references(original).mapNotNull { wire.matchEntire(it)?.groupValues?.get(1) }.distinct()) {
                val file = File(root, digest)
                if (!file.isFile || hash(file) != digest) {
                    val temp = File.createTempFile("download-", ".tmp", root)
                    try {
                        client.download(digest, temp)
                        require(temp.length() <= maxBytes && hash(temp) == digest) { "Downloaded attachment hash mismatch" }
                        if (!temp.renameTo(file)) throw SyncDataError("attachment_download_commit_failed")
                    } finally { temp.delete() }
                }
            }
            var content = original
            for (ref in references(original)) {
                val match = wire.matchEntire(ref) ?: continue
                content = content.replace("id=\"$ref\"", "id=\"${File(root, match.groupValues[1]).absolutePath}\"")
            }
            payload.put("content", content)
        }
        return result
    }
}
