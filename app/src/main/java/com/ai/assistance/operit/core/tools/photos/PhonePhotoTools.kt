package com.ai.assistance.operit.core.tools.photos

import com.ai.assistance.operit.core.tools.ToolInputs
import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.*
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ImagePoolManager
import com.ai.assistance.operit.util.CallVisualArchive
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

object PhonePhotoTools {
    val names = setOf("phone_photos")
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()
    fun prompts() = listOf(ToolPrompt(name = "phone_photos",
        description = "手机图片：action=capture|list|view|send|authorize|archive_list|archive_view|archive_send|archive_remember。capture 打开可见相机拍一张并返回可发送Markdown；capture_screenshot 返回的截图路径也可交给 send。send 把图片持久保存，必须将返回的Markdown原样放进回复才算发给用户，可与文字混排。list 分页列出已授权相册元信息，可用 album 筛相册；须 view 才算真正看过。view 传 source 与 direct_image=true 给支持看图的模型，或 intent 使用已配置识图模型。archive_list 用 query/offset 检索当前助手当前窗口的通话画面（含12小时后归档的原图）；archive_view 用 id 看原图（仅用于这次查阅，不重新加入日常历史），archive_send 用 id 发归档图片，archive_remember 用 id/note/keywords 写真实观察的记忆点。所有归档都是历史画面，不是实时摄像头；失败/未看清不能编造。authorize 重新选择相册权限。不向其他应用或联系人发送。",
        parametersStructured = listOf(
            param("action", "capture/list/view/send/authorize/archive_list/archive_view/archive_send/archive_remember", true), param("camera", "front 或 back，默认 back"),
            param("source", "list/capture 返回的 content URI 或可读取本地图片绝对路径"),
            param("offset", "分页起点，默认0"), param("limit", "每页1至20，默认12"), param("album", "相册名，可选"),
            param("direct_image", "true 表示当前模型支持看图，返回真实图片输入"), param("intent", "交给独立识图模型的问题"),
            param("id", "通话画面归档编号"), param("query", "归档搜索关键词，省略列出最近画面"),
            param("note", "实际观察的记忆点，1至2000字，标明不确定处"), param("keywords", "检索关键词，最多500字"))))
    private fun param(name: String, description: String, required: Boolean = false) =
        ToolParameterSchema(name = name, type = "string", description = description, required = required)

    fun hasAlbumAccess(context: Context): Boolean =
        context.checkSelfPermission(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED ||
            (Build.VERSION.SDK_INT >= 34 && context.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)

    fun finishRequest(id: String, path: String? = null, error: String? = null) {
        val request = pending[id] ?: return
        if (error != null) request.completeExceptionally(IllegalStateException(error)) else request.complete(path.orEmpty())
    }
    fun isPending(id: String) = pending[id]?.isActive == true

    private suspend fun openCameraOrPermission(context: Context, camera: String?, authorize: Boolean = false): String {
        val id = UUID.randomUUID().toString()
        val result = CompletableDeferred<String>()
        pending[id] = result
        try {
            withContext(Dispatchers.Main) {
                context.startActivity(Intent(context, PhonePhotoActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("request", id)
                    .putExtra("camera", camera).putExtra("authorize", authorize))
            }
            return withTimeout(90_000) { result.await() }
        } finally { pending.remove(id) }
    }

    fun register(handler: AIToolHandler, context: Context) {
        handler.registerTool(name = "phone_photos", descriptionGenerator = { "手机相机与相册" }, executor = { tool ->
            runBlocking(Dispatchers.IO + com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.inheritedRuntimeContext()) {
                try {
                    fun arg(name: String) = tool.parameters.firstOrNull { it.name == name }?.value
                    val action = ToolInputs.required("action", arg("action"))
                    val content = when (action) {
                        "authorize" -> { openCameraOrPermission(context, null, true); "相册授权已更新，可调用 list 查看系统允许访问的照片。" }
                        "capture" -> {
                            val camera = arg("camera") ?: "back"
                            ToolInputs.expect(camera in setOf("front", "back"), "camera 须为 front 或 back")
                            val path = openCameraOrPermission(context, camera)
                            val file = materialize(context, path)
                            JSONObject().put("source", file.absolutePath).put("captured", true)
                                .put("reply_markdown", "![刚拍的照片](${Uri.fromFile(file)})")
                                .put("next", "将reply_markdown原样放进回复才算发出。需要看图细节先用view，不猜测画面。").toString()
                        }
                        "list" -> {
                            val offset = integer(arg("offset"), 0, 0..100_000)
                            val limit = integer(arg("limit"), 12, 1..20)
                            if (!hasAlbumAccess(context)) openCameraOrPermission(context, null, true)
                            list(context, offset, limit, arg("album")).toString()
                        }
                        "archive_list", "archive_view", "archive_send", "archive_remember" -> {
                            val runtime = com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.currentToolRuntimeContext()
                                ?: error("缺少调用身份")
                            val role = runtime.callerCardId?.takeIf { it.isNotBlank() } ?: error("缺少调用助手")
                            val chat = runtime.callerChatId?.takeIf { it.isNotBlank() } ?: error("缺少调用窗口")
                            val archive = CallVisualArchive(context)
                            if (action == "archive_list") {
                                archive.search(role, chat, arg("query").orEmpty(), integer(arg("offset"), 0, 0..100_000)).toString()
                            } else {
                                val id = arg("id") ?: throw ToolInputs.Invalid("缺少归档编号")
                                val row = archive.get(id, role, chat)
                                val file = CallVisualArchive.file(id)
                                when (action) {
                                    "archive_remember" -> {
                                        archive.remember(id, role, chat, arg("note") ?: throw ToolInputs.Invalid("缺少记忆点"), arg("keywords").orEmpty())
                                        "记忆点已保存；原图仍可查回。"
                                    }
                                    "archive_send" -> {
                                        require(row.getString("mime").startsWith("image/")) { "这是一段视频，请用archive_view查看，不能冒充照片发送" }
                                        val shared = materialize(context, file.absolutePath)
                                        "请将下面Markdown原样放进回复：\n![通话照片](${Uri.fromFile(shared)})"
                                    }
                                    else -> {
                                        // This tool round sees the original. The next routine request applies expiry again.
                                        check(file.isFile) { "归档原图不存在" }
                                        val type = if (row.getString("mime").startsWith("video/")) "video" else "image"
                                        "历史通话画面，拍摄时间${row.getLong("at")}。\n<link type=\"$type\" id=\"$id\"></link>"
                                    }
                                }
                            }
                        }
                        "view", "send" -> {
                            val source = arg("source")?.takeIf { it.isNotBlank() } ?: throw ToolInputs.Invalid("缺少 source")
                            val file = materialize(context, source)
                            if (action == "send") {
                                "图片已准备，请把下面这一行原样放进回复，用户才会收到图片：\n\n![图片](${Uri.fromFile(file)})"
                            } else if (arg("direct_image") == "true") {
                                val imageId = ImagePoolManager.addImage(file.absolutePath)
                                check(imageId != "error") { "图片读取失败" }
                                "<link type=\"image\" id=\"$imageId\"></link>"
                            } else {
                                val intent = arg("intent")?.takeIf { it.isNotBlank() } ?: error("查看图片需 direct_image=true 或提供 intent 调用识图模型")
                                EnhancedAIService.getInstance(context).analyzeImageWithIntent(file.absolutePath, intent)
                            }
                        }
                        else -> throw ToolInputs.Invalid("未知图片操作")
                    }
                    ToolResult(toolName = tool.name, success = true, result = StringResultData(content))
                } catch (cancelled: CancellationException) { throw cancelled
                } catch (error: ToolInputs.Invalid) {
                    ToolInputs.rejected(tool, error.message.orEmpty())
                } catch (error: Exception) {
                    AppLogger.e("PhonePhotoTools", "Photo operation failed", error)
                    ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = error.message.orEmpty())
                }
            }
        })
    }

    internal fun integer(text: String?, default: Int, range: IntRange): Int {
        val value = if (text == null) default else ToolInputs.integer("分页参数", text, range)
        return value
    }

    private fun list(context: Context, offset: Int, limit: Int, album: String?): JSONObject {
        check(hasAlbumAccess(context)) { "未授予相册访问权限" }
        val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME, MediaStore.Images.Media.DATE_ADDED)
        val rows = JSONArray()
        val selection = album?.let { "${MediaStore.Images.Media.BUCKET_DISPLAY_NAME} = ?" }
        val args = album?.let { arrayOf(it) }
        val cursor = context.contentResolver.query(uri, columns, selection, args,
            "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC") ?: error("相册查询失败")
        cursor.use {
            if (it.moveToPosition(offset)) do {
                rows.put(JSONObject().put("source", ContentUris.withAppendedId(uri, it.getLong(0)).toString())
                    .put("name", it.getString(1)).put("album", it.getString(2)).put("date_seconds", it.getLong(3)))
            } while (rows.length() < limit && it.moveToNext())
            return JSONObject().put("photos", rows).put("visible_total", it.count)
                .put("next_offset", if (offset + rows.length() < it.count) offset + rows.length() else JSONObject.NULL)
                .put("scope", "只列出当前系统授权可见图片；这是元信息，尚未查看图片内容")
        }
    }

    internal fun materialize(context: Context, source: String): File {
        val uri = Uri.parse(source)
        require(uri.scheme == "content" || uri.scheme == "file" || uri.scheme == null) { "source 须为本地图片路径或 content URI" }
        val dir = File(context.filesDir, "shared_photos").apply { mkdirs() }
        val file = File(dir, "${UUID.randomUUID()}.jpg")
        try {
            val input = if (uri.scheme == "content") context.contentResolver.openInputStream(uri)
                else File(if (uri.scheme == "file") requireNotNull(uri.path) else source).inputStream()
            requireNotNull(input) { "图片不可读取，权限可能已经撤销" }.use { stream ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= 30 * 1024 * 1024) { "图片超过30MB" }
                        output.write(buffer, 0, count)
                    }
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "文件不是可读取图片" }
            val extension = when (bounds.outMimeType) {
                "image/jpeg" -> "jpg"
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                "image/bmp" -> "bmp"
                "image/heif", "image/heic" -> "heic"
                else -> error("不支持的图片类型：${bounds.outMimeType}")
            }
            val named = File(dir, "${file.nameWithoutExtension}.$extension")
            if (named != file) check(file.renameTo(named)) { "保存图片失败" }
            return named
        } catch (error: Exception) { file.delete(); throw error }
    }
}
