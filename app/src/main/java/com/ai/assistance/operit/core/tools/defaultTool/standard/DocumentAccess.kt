package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.util.ChineseScreenOcr
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Non-seekable sources use one private, per-call copy; no converted files next to the original. */
internal object DocumentAccess {
    suspend fun staged(context: Context, tool: AITool, path: String, env: String, format: String?,
                       copy: suspend (File) -> Unit): ToolResult = withContext(Dispatchers.IO) {
        if (tool.parameters.any { it.name == "text_only" && it.value.toBoolean() })
            return@withContext ToolResult(tool.name, false, StringResultData(""), "[$env] $path · 该文档不是纯文本，不能将提取的正文写回原件。")
        val temp = File.createTempFile("document-", format?.let { ".$it" } ?: ".bin", context.cacheDir)
        try {
            copy(temp)
            val detected = format ?: DocumentFileReader.detect(temp)
                ?: return@withContext DocumentFileReader.unsupported(tool, env, path)
            read(context, tool, temp, path, env, detected)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            ToolResult(tool.name, false, StringResultData(""), "[$env] $path · 读取文档失败，请核对文件、连接和本机可用空间。")
        } catch (failure: SecurityException) {
            ToolResult(tool.name, false, StringResultData(""), "[$env] $path · 当前环境无权读取原件。")
        } finally {
            temp.delete()
        }
    }

    suspend fun read(context: Context, tool: AITool, file: File, path: String, env: String, format: String): ToolResult {
        var renderer: PdfRenderer? = null
        try {
            return DocumentFileReader.read(tool, file, path, env, format) { source, pageNumber ->
                if (renderer == null) {
                    val fd = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
                    try {
                        renderer = PdfRenderer(fd) // PdfRenderer owns the descriptor after construction.
                    } catch (error: Exception) {
                        fd.close()
                        throw error
                    }
                }
                requireNotNull(renderer).openPage(pageNumber - 1).use { page ->
                    val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                    try {
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        // Use the same local recognizer as HIGH mode, preserving failure vs. no text.
                        ChineseScreenOcr.recognize(context, bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        } finally {
            renderer?.close()
        }
    }
}
