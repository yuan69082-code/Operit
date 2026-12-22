package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.OperitPaths
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** Copy referenced attachment bytes before sending; never scan arbitrary app-private files. */
internal class CloudSyncAssets(private val context: Context) {
    private val root = File(context.filesDir, "cloud_sync_assets").apply { mkdirs() }
    private val callRefs by lazy { CallReferences(context) }
    private val wire = Regex("operit-sync-asset://([a-f0-9]{64})")
    private val missing = Regex("operit-sync-missing://([a-f0-9]{64})")
    private val maxBytes = 64L * 1024L * 1024L

    /** Only explicit composer attachments can leave the ephemeral directory. No directory scans. */
    fun retain(attachment: AttachmentInfo): AttachmentInfo {
        val source = File(attachment.filePath).canonicalFile
        if (!source.path.startsWith(OperitPaths.cleanOnExitDir().canonicalPath + File.separator) ||
            !source.isFile || source.length() > maxBytes) return attachment
        return attachment.copy(filePath = stage(source).absolutePath, fileSize = source.length())
    }

    /** Never open an arbitrary path from imported or edited message text. */
    fun voiceFile(path: String): File {
        val source = File(path).canonicalFile
        val local = context.getExternalFilesDir(null)?.let { File(it, "voice_recordings").canonicalFile }
        check((source.parentFile == root.canonicalFile && source.name.matches(Regex("[a-f0-9]{64}"))) ||
            (local != null && source.parentFile == local && source.extension == "wav")) { "无法访问这条原始录音" }
        check(source.isFile && source.length() > 44) { "原始录音不在本机，请检查同步状态" }
        requireWave(source)
        return source
    }

    internal fun requireWave(source: File) {
        require(source.length() > 44)
        java.io.DataInputStream(source.inputStream().buffered()).use { input ->
            check(input.readInt() == 0x52494646 && input.skipBytes(4) == 4 &&
                input.readInt() == 0x57415645) { "语音文件格式不正确" }
        }
    }

    /** Keep the WAV with its exact message even after the outbox receipt is removed. */
    fun voiceAttachment(file: File, at: Long): AttachmentInfo {
        val source = file.canonicalFile
        val recordings = File(checkNotNull(context.getExternalFilesDir(null)), "voice_recordings").canonicalFile
        require(source.parentFile == recordings && source.extension == "wav" && source.isFile && source.length() > 0) {
            "找不到本条原始录音"
        }
        val original = if (source.length() <= maxBytes) stage(source) else source
        return AttachmentInfo(original.absolutePath, "voice-$at.wav", "audio/wav", original.length())
    }

    fun voiceTag(file: File, at: Long): String {
        val item = voiceAttachment(file, at)
        return """<attachment id="${item.filePath}" filename="${item.fileName}" type="${item.mimeType}" size="${item.fileSize}"></attachment>"""
    }

    private fun stage(source: File): File {
        val digest = hash(source)
        val copy = File(root, digest)
        if (copy.isFile && (source == copy || hash(copy) == digest)) return copy
        val temp = File.createTempFile("asset-", ".tmp", root)
        try {
            source.copyTo(temp, overwrite = true)
            require(temp.length() <= maxBytes && hash(temp) == digest) { "Attachment changed while copying" }
            if (!temp.renameTo(copy)) throw SyncDataError("attachment_copy_commit_failed")
        } finally { temp.delete() }
        return copy
    }

    internal fun hash(file: File): String {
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
                // Never extend the upload allowlist to the private recording directory.
                if (allowed.none { file.path.startsWith(it.path + File.separator) }) {
                    if (file.length() > maxBytes && file.parentFile == context.getExternalFilesDir(null)?.resolve("voice_recordings")?.canonicalFile) {
                        content = content.replace("id=\"$ref\"", "id=\"operit-sync-too-large://voice\"")
                    }
                    continue
                }
                val replacement = when {
                    !file.isFile || file.length() > maxBytes -> {
                        // One unavailable original must not strand every later message in the outbox.
                        val reason = if (file.isFile) "too-large" else "missing"
                        val id = MessageDigest.getInstance("SHA-256").digest(ref.toByteArray()).joinToString("") { "%02x".format(it) }
                        "operit-sync-$reason://$id"
                    }
                    else -> "operit-sync-asset://${stage(file).name}"
                }
                content = content.replace("id=\"$ref\"", "id=\"$replacement\"")
            }
            // Local media-pool IDs only exist on the sending device. The paired original is portable.
            payload.put("content", callRefs.encode(SentMedia.withoutLocalLinks(content)))
        }
        return result
    }

    suspend fun upload(operation: JSONObject, client: CompanionWire) {
        contentRows(operation).flatMap { references(it.getString("content")) }
            .mapNotNull { wire.matchEntire(it)?.groupValues?.get(1) }.distinct().forEach { digest ->
            val file = File(root, digest)
            require(file.isFile && hash(file) == digest) { "Prepared attachment unavailable" }
            client.upload(digest, file)
        }
    }

    suspend fun decode(record: JSONObject, client: CompanionWire): JSONObject {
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
            payload.put("content", callRefs.decode(content))
        }
        return result
    }
}
