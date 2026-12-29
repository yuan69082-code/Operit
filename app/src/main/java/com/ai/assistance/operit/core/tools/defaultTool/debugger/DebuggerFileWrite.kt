package com.ai.assistance.operit.core.tools.defaultTool.debugger

import com.ai.assistance.operit.core.tools.FileOperationData
import com.ai.assistance.operit.core.tools.system.AndroidShellExecutor.CommandResult
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.util.AppLogger
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class DebuggerFileWrite(
    private val execute: suspend (String) -> CommandResult,
    private val scratchRoot: File = File("/data/local/tmp")
) {
    suspend fun write(toolName: String, path: String, content: String, append: Boolean, createOnly: Boolean): ToolResult {
        val operation = if (append) "append" else "write"
        fun failure(message: String, unknown: Boolean = false) = ToolResult(
            toolName = toolName,
            success = false,
            result = FileOperationData(operation = operation, path = path, successful = false, details = message),
            error = message,
            executionStatus = if (unknown) "unknown" else null
        )
        val dir = File(scratchRoot, "operit-write-${UUID.randomUUID()}")
        // A separate private name also identifies our file when the allocation acknowledgement is lost.
        val stage = word(File(dir, "payload-${UUID.randomUUID()}").path)
        val scratch = word(dir.path)
        var allocationStarted = false
        var dispatched = false
        try {
            currentCoroutineContext().ensureActive()
            allocationStarted = true
            val allocate = withContext(NonCancellable) {
                execute("umask 077 && mkdir $scratch && : > $stage && printf ready")
            }
            currentCoroutineContext().ensureActive()
            if (!allocate.acknowledges("ready")) {
                return failure("Could not prepare temporary file: ${allocate.stderr}")
            }
            val bytes = content.toByteArray(Charsets.UTF_8)
            var offset = 0
            while (offset < bytes.size) {
                currentCoroutineContext().ensureActive()
                val end = offset + minOf(12 * 1024, bytes.size - offset)
                val encoded = Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, end))
                val chunk = execute("printf '%s' '$encoded' | base64 -d >> $stage && printf staged")
                if (!chunk.acknowledges("staged")) {
                    return failure("Could not stage file content: ${chunk.stderr}")
                }
                offset = end
            }
            val parent = word(File(path).parent ?: "/")
            val ready = execute("size=\$(wc -c < $stage) && [ \"\$size\" -eq ${bytes.size} ] && mkdir -p $parent && printf ready")
            if (!ready.acknowledges("ready")) {
                return failure("Could not verify staged bytes or prepare the destination directory: ${ready.stderr}")
            }

            val command = commit(stage, word(path), append, createOnly)
            currentCoroutineContext().ensureActive()
            dispatched = true
            val receipt = execute(command)
            return when {
                receipt.acknowledges("written") -> {
                    val details = if (append) "Content appended to $path" else "Content written to $path"
                    ToolResult(
                        toolName, true, FileOperationData(operation = operation, path = path, successful = true, details = details),
                        error = ""
                    )
                }
                receipt.acknowledges("exists") -> failure("File already exists: $path")
                receipt.acknowledges("not_regular") -> failure("Destination is not a regular file: $path")
                receipt.acknowledges("open_failed") -> failure("Could not open the file for writing: ${receipt.stderr}")
                else -> failure("Write outcome unknown; check the destination before retrying. ${receipt.stderr}", true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            return if (dispatched) {
                failure("Write outcome unknown; check the destination before retrying. ${e.message}", true)
            } else {
                failure("Could not prepare file content: ${e.message}")
            }
        } finally {
            if (allocationStarted) withContext(NonCancellable) {
                try {
                    // Never remove an unclaimed directory or another entry someone placed alongside our file.
                    val cleanup = execute("if [ -f $stage ] && [ ! -L $stage ]; then rm -f $stage && rmdir $scratch; fi")
                    if (!cleanup.success) AppLogger.w("DebuggerFileWrite", "Temporary file cleanup failed: ${cleanup.stderr}")
                } catch (e: Exception) {
                    AppLogger.w("DebuggerFileWrite", "Temporary file cleanup failed: ${e.message}")
                }
            }
        }
    }

    private fun CommandResult.acknowledges(marker: String) = success && stdout.trim() == marker

    private fun commit(stage: String, target: String, append: Boolean, createOnly: Boolean): String {
        val redirect = if (append && !createOnly) ">>" else ">"
        val occupied = "[ -e $target ] || [ -L $target ]"
        val openFailure = if (createOnly) {
            "if $occupied; then printf exists; else printf open_failed; fi"
        } else {
            "printf open_failed"
        }
        // Open the verified source first, then the destination exactly once. Keep existing ownership,
        // mode and link semantics. A failed copy can have written a prefix and must never be replayed.
        val copy = """
            if { if [ ! -f /proc/self/fd/3 ]; then printf not_regular;
                 elif cat <&4 >&3; then printf written; else printf uncertain; fi; } 4< $stage 3$redirect $target;
            then :; else $openFailure; fi
        """.trimIndent()
        return if (createOnly) {
            // mksh uses O_CREAT|O_EXCL for a missing destination under noclobber. It otherwise permits
            // special files, so reject all existing entries (including dangling links) before opening.
            """
                if $occupied; then printf exists; else
                    set -C
                    $copy
                fi
            """.trimIndent()
        } else {
            """
                if [ -e $target ] && [ ! -f $target ]; then printf not_regular; else
                    $copy
                fi
            """.trimIndent()
        }
    }

    // Keep spaces outside quoted fragments so DebuggerShellExecutor's " grep " rewrite cannot
    // replace characters inside a legal filename in a command that also contains a pipe.
    private fun word(value: String): String = value.split(' ').joinToString("\\ ") {
        "'" + it.replace("'", "'\"'\"'") + "'"
    }
}
