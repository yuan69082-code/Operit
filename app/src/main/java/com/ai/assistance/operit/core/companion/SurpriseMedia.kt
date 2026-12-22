package com.ai.assistance.operit.core.companion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.webkit.MimeTypeMap
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ImagePoolManager
import com.ai.assistance.operit.util.MediaPoolManager
import org.json.JSONArray
import java.io.File
import java.util.UUID

/** Never accept a path or an external URI from the assistant. Only an authorized envelope view
 * can supply a file identifier. Raw attachments are not put into the shared gallery or chat. */
internal class SurpriseMedia(private val context: Context, role: String) {
    private val root = File(context.filesDir, "surprise-media/" + UUID.nameUUIDFromBytes(role.toByteArray()))
    private fun slot(id: String): File {
        require(UUID.fromString(id).toString() == id) { "附件编号无效" }
        return File(root, id)
    }

    internal fun existing(id: String): File? = slot(id).listFiles()?.singleOrNull { it.isFile }
    fun file(id: String): File = existing(id) ?: error("本机没有这份附件")

    /** The authenticated replica calls this under the mailbox lock after checking the bytes.
     * Only host-created filenames are accepted. A peer can never provide a path. */
    internal fun install(id: String, name: String, verified: File) {
        require(name == "photo.jpg" || name == "drawing.png" || Regex("voice[.][a-zA-Z0-9]{1,16}").matches(name))
        val dir = slot(id)
        check(dir.mkdirs() || dir.isDirectory && dir.list()?.isEmpty() == true)
        check(verified.renameTo(File(dir, name))) { "surprise_media_commit_failed" }
    }
    fun isAudio(id: String): Boolean = file(id).name.startsWith("voice.")
    fun discard(id: String) {
        try {
            if (!slot(id).deleteRecursively()) AppLogger.w("SurpriseMedia", "Unused attachment not removed")
        } catch (failure: Exception) {
            AppLogger.w("SurpriseMedia", "Cleanup failed: " + failure.javaClass.simpleName)
        }
    }

    private fun create(write: (File) -> Unit): String {
        val id = UUID.randomUUID().toString()
        val dir = slot(id)
        check(dir.mkdirs()) { "无法创建附件目录" }
        var saved = false
        try {
            write(dir)
            saved = true
            return id
        } finally {
            if (!saved) discard(id)
        }
    }

    fun importFile(uri: Uri): String = create { dir ->
        require(uri.scheme == "content") { "请从系统文件选择器选择附件" }
        val resolver = context.contentResolver
        val mime = resolver.getType(uri).orEmpty()
        val audio = mime.startsWith("audio/")
        require(audio || mime.startsWith("image/")) { "仅支持照片或音频" }
        val name = if (audio) {
            val ext = requireNotNull(MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)) { "不支持的音频格式" }
            "voice.$ext"
        } else "original"
        val raw = File(dir, name)
        requireNotNull(resolver.openInputStream(uri)) { "无法读取这份附件" }.use { input ->
            raw.outputStream().use { output ->
                val chunk = ByteArray(32 * 1024)
                var total = 0
                while (true) {
                    val size = input.read(chunk)
                    if (size < 0) break
                    total += size
                    require(total <= 10 * 1024 * 1024) { "请选择 10 MB 以内的附件" }
                    output.write(chunk, 0, size)
                }
                require(total > 0) { "附件是空的" }
            }
        }
        if (!audio) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(raw.path, options)
            require(options.outWidth > 0 && options.outHeight > 0) { "图片无法解码" }
            options.inJustDecodeBounds = false
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 2048)
                options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
            val bitmap = requireNotNull(BitmapFactory.decodeFile(raw.path, options)) { "图片无法解码" }
            try {
                File(dir, "photo.jpg").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
            } finally { bitmap.recycle() }
            check(raw.delete())
        }
    }

    fun draw(lines: JSONArray): String = create { dir ->
        require(lines.length() in 1..200) { "手绘需要 1 至 200 条线" }
        val bitmap = Bitmap.createBitmap(800, 500, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(49, 60, 79)
                strokeWidth = 4f
                strokeCap = Paint.Cap.ROUND
            }
            var total = 0
            for (i in 0 until lines.length()) {
                val line = lines.getJSONArray(i)
                require(line.length() in 1..(20000 - total)) { "每笔至少一点，整张小画最多 20000 个点" }
                total += line.length()
                var px = 0f
                var py = 0f
                for (j in 0 until line.length()) {
                    val point = line.getJSONArray(j)
                    val x = point.getDouble(0).toFloat()
                    val y = point.getDouble(1).toFloat()
                    require(point.length() == 2 && x in 0f..800f && y in 0f..500f) { "画布范围是 800 × 500" }
                    if (j == 0) canvas.drawPoint(x, y, ink) else canvas.drawLine(px, py, x, y, ink)
                    px = x
                    py = y
                }
            }
            File(dir, "drawing.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    fun forModel(id: String): String {
        val item = file(id)
        val audio = isAudio(id)
        val type = if (audio) "audio" else "image"
        val ref = if (audio) {
            val mime = requireNotNull(MimeTypeMap.getSingleton().getMimeTypeFromExtension(item.extension))
            MediaPoolManager.addMedia(item.path, mime)
        } else ImagePoolManager.addImage(item.path)
        check(ref.isNotBlank() && ref != "error") { "附件暂时不可读" }
        return """<link type="$type" id="$ref"></link>"""
    }
}
