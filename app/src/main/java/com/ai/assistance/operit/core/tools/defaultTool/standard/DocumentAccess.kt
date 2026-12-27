package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.util.OCRUtils
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Non-seekable sources use one private, per-call copy; no converted files next to the original. */
internal object DocumentAccess {
    suspend fun staged(context: Context, tool: AITool, path: String, env: String, format: String,
                       copy: suspend (File) -> Unit): ToolResult = withContext(Dispatchers.IO) {
        val temp = File.createTempFile("document-", ".$format", context.cacheDir)
        try {
            copy(temp)
            read(context, tool, temp, path, env, format)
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
                        OCRUtils.recognizeText(context, bitmap, OCRUtils.Quality.HIGH)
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
