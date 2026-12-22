package com.ai.assistance.operit.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Base64
import com.ai.assistance.operit.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File

/** Android exit history covers causes that an in-process exception handler cannot observe. */
internal object ProcessExitDiagnostics {
    private const val PREFS = "previous_process_exit"

    internal data class Exit(val at: Long, val pid: Int, val reason: Int, val label: String)

    // A service can start before the asynchronous diagnostic writer. Return the system
    // record itself so that a restart never reuses a cached exit from another process.
    @Synchronized
    fun recordLastMainExit(context: Context): Exit? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val manager = context.getSystemService(ActivityManager::class.java)
        val exit = manager.getHistoricalProcessExitReasons(context.packageName, 0, 10)
            .firstOrNull { it.processName == context.packageName } ?: return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val label = when {
            exit.reason == ApplicationExitInfo.REASON_PACKAGE_UPDATED &&
                exit.description.orEmpty().contains("webview", ignoreCase = true) -> "Android 更新 WebView 时结束了应用"
            exit.reason == ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "系统安装更新时结束了应用"
            exit.reason == ApplicationExitInfo.REASON_LOW_MEMORY -> "系统因内存压力结束了应用"
            exit.reason == ApplicationExitInfo.REASON_ANR -> "系统因应用无响应结束了应用"
            exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE -> "应用发生原生崩溃"
            exit.reason == ApplicationExitInfo.REASON_CRASH -> "应用发生崩溃"
            exit.reason == ApplicationExitInfo.REASON_USER_REQUESTED && Build.VERSION.SDK_INT >= 34 ->
                "安卓记录为用户手动结束应用，具体操作未知"
            else -> "上次进程退出（Android 原因 ${exit.reason}）"
        }
        val record = Exit(exit.timestamp, exit.pid, exit.reason, label)
        if (exit.timestamp <= prefs.getLong("at", 0)) return record
        check(prefs.edit().putLong("at", exit.timestamp).putString("label", label).commit())
        AppLogger.i("ProcessExit", "Previous process exit at=${exit.timestamp} reason=${exit.reason}: $label")
        return record
    }

    fun lastMainExit(context: Context): org.json.JSONObject {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return org.json.JSONObject().put("at", prefs.getLong("at", 0)).put("label", prefs.getString("label", ""))
    }

    fun capture(context: Context): File {
        val file = File(context.cacheDir, "process-exits.txt")
        file.bufferedWriter().use { writer ->
            writer.appendLine("Export version=${BuildConfig.VERSION_NAME} sdk=${Build.VERSION.SDK_INT}")
            writer.appendLine("Historical exits; timestamps identify the affected launch, not the export version.")
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                writer.appendLine("Process exit history requires Android 11 or newer.")
                return@use
            }
            try {
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val exits = manager.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                writer.appendLine("records=${exits.size}")
                var traceCount = 0
                for (exit in exits) {
                    writer.appendLine("timeMillis=${exit.timestamp} process=${exit.processName} pid=${exit.pid}")
                    writer.appendLine("reason=${exit.reason} statusOrSignal=${exit.status} importance=${exit.importance}")
                    writer.appendLine("pssKb=${exit.pss} rssKb=${exit.rss} description=${exit.description}")
                    val native = exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                    val anr = exit.reason == ApplicationExitInfo.REASON_ANR
                    if (traceCount >= 3 || (!native && !anr)) continue
                    if (native && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) continue
                    try {
                        val stream = exit.traceInputStream
                        if (stream == null) {
                            writer.appendLine("trace=unavailable")
                            continue
                        }
                        traceCount++
                        // Native traces are protobuf, not text. Preserve their original bytes
                        // in base64 so they can be decoded without asking for another export.
                        val limit = 512 * 1024
                        val output = ByteArrayOutputStream()
                        stream.use { input ->
                            val buffer = ByteArray(8192)
                            while (output.size() <= limit) {
                                val count = input.read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
                                if (count < 0) break
                                if (count == 0) break
                                output.write(buffer, 0, count)
                            }
                        }
                        val bytes = output.toByteArray()
                        val truncated = bytes.size > limit
                        val visible = if (truncated) bytes.copyOf(limit) else bytes
                        writer.appendLine("traceFormat=${if (native) "tombstone-protobuf-base64" else "anr-text"} truncated=$truncated")
                        writer.appendLine(if (native) Base64.encodeToString(visible, Base64.NO_WRAP) else visible.toString(Charsets.UTF_8))
                        writer.appendLine("endTrace")
                    } catch (error: Exception) {
                        writer.appendLine("traceReadError=${error.javaClass.simpleName}: ${error.message}")
                    }
                }
            } catch (error: Exception) {
                writer.appendLine("exitHistoryReadError=${error.javaClass.simpleName}: ${error.message}")
            }
        }
        return file
    }
}
