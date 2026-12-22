package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.core.companion.ReadingPage
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal fun signature(text: String?): String {
    if (text == null) return "-"
    return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).hex()
}

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

/** Images use the authenticated chat asset transport. Paths never come from the peer. */
internal class CompanionFiles(private val context: Context, private val client: CompanionWire, private val role: String) {
    private val images = File(context.filesDir, "study-images").apply { mkdirs() }.canonicalFile

    private fun digest(file: File): String {
        val h = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val bytes = ByteArray(65536)
            while (true) {
                val n = stream.read(bytes)
                if (n < 0) break
                h.update(bytes, 0, n)
            }
        }
        return h.digest().hex()
    }

    private suspend fun image(value: String, sending: Boolean, drawing: Boolean): String {
        if (!drawing && ReadingPage.imageAddress(value) != null) return value
        if (sending) {
            val file = File(value).canonicalFile
            require(file.parentFile == images && file.isFile && file.length() in 1..(20L shl 20))
            val hash = digest(file)
            client.upload(hash, file)
            return "image:$hash"
        }
        require(value.matches(Regex("image:[0-9a-f]{64}")))
        val hash = value.substringAfter(':')
        val file = File(images, hash + if (drawing) ".png" else ".image")
        if (!file.isFile || digest(file) != hash) {
            val tmp = File.createTempFile("incoming", ".tmp", images)
            try {
                client.download(hash, tmp)
                check(tmp.length() in 1..(20L shl 20) && digest(tmp) == hash && tmp.renameTo(file))
            } finally { tmp.delete() }
        }
        return file.absolutePath
    }

    private suspend fun photos(row: JSONObject, sending: Boolean) {
        row.optJSONArray("photos")?.let { a ->
            require(a.length() <= 12)
            for (i in 0 until a.length()) a.put(i, image(a.getString(i), sending, false))
        }
        if (row.has("drawing_image")) row.put("drawing_image", image(row.getString("drawing_image"), sending, true))
        row.optJSONArray("notes")?.let { a ->
            for (i in 0 until a.length()) photos(a.getJSONObject(i), sending)
        }
    }

    suspend fun encode(domain: String, text: String): JSONObject {
        val data = if (domain == "study") JSONObject(text).also { photos(it, true) }.toString() else text
        val packet = JSONObject().put("owner", role)
        val bytes = data.toByteArray()
        if (bytes.size <= 192 * 1024) return packet.put("json", data)
        require(bytes.size <= LIMIT)
        val tmp = File.createTempFile("sync", ".gz", context.cacheDir)
        try {
            GZIPOutputStream(tmp.outputStream()).use { it.write(bytes) }
            val hash = digest(tmp)
            client.upload(hash, tmp)
            return packet.put("gzip", hash)
        } finally { tmp.delete() }
    }

    suspend fun decode(domain: String, packet: JSONObject): JSONObject {
        val owner = packet.getString("owner")
        require(owner.isNotBlank() && owner.length <= 240)
        val text = if (packet.has("json")) packet.getString("json") else {
            val hash = packet.getString("gzip")
            val tmp = File.createTempFile("sync", ".gz", context.cacheDir)
            try {
                client.download(hash, tmp)
                check(digest(tmp) == hash)
                GZIPInputStream(tmp.inputStream()).bufferedReader().use { input ->
                    val buffer = CharArray(8192)
                    buildString {
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            require(length + count <= LIMIT)
                            append(buffer, 0, count)
                        }
                    }
                }
            } finally { tmp.delete() }
        }
        val row = JSONObject(text)
        if (domain == "study") photos(row, false)
        if (owner != role && domain in setOf("calendar", "state", "study", "private", "mind", "work", "calls", "diagnostics")) localize(row, owner)
        return row
    }

    private fun localize(row: Any, owner: String) {
        when (row) {
            is JSONObject -> row.keys().asSequence().toList().forEach { field ->
                val value = row.get(field)
                if (value == owner && field in setOf("owner", "author", "recipient", "role", "role_id", "actor", "assistant_id"))
                    row.put(field, role)
                else localize(value, owner)
            }
            is org.json.JSONArray -> for (i in 0 until row.length()) localize(row.get(i), owner)
        }
    }

    private companion object { const val LIMIT = 32 * 1024 * 1024 }
}
