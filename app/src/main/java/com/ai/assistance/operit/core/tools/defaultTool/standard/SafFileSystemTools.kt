package com.ai.assistance.operit.core.tools.defaultTool.standard

import com.ai.assistance.operit.core.tools.ToolInputs
import java.io.File
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Base64
import com.ai.assistance.operit.core.tools.BinaryFileContentData
import com.ai.assistance.operit.core.tools.DirectoryListingData
import com.ai.assistance.operit.core.tools.FileContentData
import com.ai.assistance.operit.core.tools.FileExistsData
import com.ai.assistance.operit.core.tools.FileInfoData
import com.ai.assistance.operit.core.tools.FileOperationData
import com.ai.assistance.operit.core.tools.FilePartContentData
import com.ai.assistance.operit.core.tools.FindFilesResultData
import com.ai.assistance.operit.core.tools.GrepResultData
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.core.tools.ToolExecutionLimits
import com.ai.assistance.operit.core.tools.ToolProgressBus
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.FileUtils
import java.io.BufferedReader
import java.io.BufferedInputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class SafFileSystemTools(
    private val context: Context,
    private val apiPreferences: ApiPreferences
) {
    private val contentResolver = context.contentResolver

    private fun resolveEnvLabel(environment: String?): String {
        val env = environment?.trim().orEmpty()
        return if (env.isBlank()) "repo" else env
    }

    // Include both the tree grant and the document ID. A bookmark name and a
    // relative path may resolve to a different file by the time Save is pressed.
    // The marker may only reject a mismatch, never select an URI or grant access.
    private fun workspaceSafSource(uri: Uri): String =
        java.util.UUID.nameUUIDFromBytes(uri.toString().toByteArray(Charsets.UTF_8)).toString()

    private class WorkspaceSourceChanged : IllegalStateException(
        "书签或文件已更换，操作未执行。请刷新目录，保留草稿并重新打开目标文件核对。"
    )

    private fun requireWorkspaceSource(tool: AITool, uri: Uri?) {
        val expected = tool.parameters.firstOrNull { it.name == ToolInputs.WORKSPACE_SAF_SOURCE }?.value ?: return
        if (uri == null || expected != workspaceSafSource(uri)) throw WorkspaceSourceChanged()
    }

    private fun extractSafBookmarkNameOrNull(environment: String?): String? {
        val env = environment ?: return null
        val trimmed = env.trim()
        if (!trimmed.startsWith("repo:", ignoreCase = true)) return null
        return trimmed.substringAfter(':').trim().takeIf { it.isNotEmpty() }
    }

    private fun normalizeAbsolutePath(path: String): String {
        var p = path.trim()
        if (p.isEmpty()) return "/"
        if (!p.startsWith("/")) p = "/$p"
        // Remove trailing slash (except root)
        if (p.length > 1 && p.endsWith('/')) p = p.dropLast(1)
        // Collapse multiple slashes
        while (p.contains("//")) p = p.replace("//", "/")
        return p
    }

    private suspend fun resolveTreeUriFromEnvironment(environment: String?): Uri? {
        val name = extractSafBookmarkNameOrNull(environment) ?: return null
        val bookmarks = apiPreferences.safBookmarksFlow.first()
        val matched = bookmarks.firstOrNull { it.name == name }
            ?: bookmarks.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: return null
        return runCatching { Uri.parse(matched.uri) }.getOrNull()
    }

    private suspend fun resolveSafPathToDocumentUriOrNull(path: String, environment: String?): Uri? {
        // Already a content uri
        if (isContentUri(path)) return runCatching { Uri.parse(path) }.getOrNull()

        val treeUri = resolveTreeUriFromEnvironment(environment) ?: return null
        val authority = treeUri.authority ?: return null
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        val baseTreeUri = DocumentsContract.buildTreeDocumentUri(authority, treeId)

        val abs = normalizeAbsolutePath(path)
        if (abs == "/") {
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(baseTreeUri, treeId)
            return rootDocUri
        }

        var currentDocId = treeId
        val segments = abs.trim('/').split('/').filter { it.isNotEmpty() }
        for (seg in segments) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(baseTreeUri, currentDocId)
            val cursor = runCatching {
                contentResolver.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME
                    ),
                    null,
                    null,
                    null
                )
            }.getOrNull() ?: return null

            var nextDocId: String? = null
            cursor.use {
                val idIdx = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (it.moveToNext()) {
                    val n = if (nameIdx >= 0 && !it.isNull(nameIdx)) it.getString(nameIdx) else null
                    if (n == seg) {
                        nextDocId = if (idIdx >= 0 && !it.isNull(idIdx)) it.getString(idIdx) else null
                        break
                    }
                }
            }

            val found = nextDocId ?: return null
            currentDocId = found
        }

        return DocumentsContract.buildDocumentUriUsingTree(baseTreeUri, currentDocId)
    }

    private fun splitParentAndNameForAbsolutePath(path: String): Pair<String, String>? {
        val abs = normalizeAbsolutePath(path)
        if (abs == "/") return null
        val parent = abs.substringBeforeLast('/', missingDelimiterValue = "")
        val name = abs.substringAfterLast('/')
        if (name.isBlank()) return null
        val parentPath = if (parent.isBlank()) "/" else parent
        return parentPath to name
    }

    private fun splitSyntheticChildPath(path: String): Pair<String, String>? {
        if (!isContentUri(path)) return null
        val uri = Uri.parse(path)
        val segments = uri.pathSegments
        // Canonical tree and document URIs always refer to the document itself.
        val childOfTree = segments.size == 3 && segments[0] == "tree"
        val childOfDocument = (segments.size == 3 && segments[0] == "document") ||
            (segments.size == 5 && segments[0] == "tree" && segments[2] == "document")
        if (!childOfTree && !childOfDocument) return null
        return path.substringBeforeLast('/') to segments.last()
    }

    private fun requireSafCreateMimeType(fileName: String): String {
        val normalizedName = fileName.lowercase(Locale.ROOT)
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)

        return when {
            normalizedName in setOf("license", "notice", "readme", "changelog", "dockerfile", "makefile") -> "text/plain"
            normalizedName in setOf(".gitignore", ".gitattributes", ".editorconfig", ".env", ".npmrc", ".yarnrc") -> "text/plain"
            extension == "md" || extension == "markdown" -> "text/markdown"
            extension == "txt" || extension == "log" -> "text/plain"
            extension == "json" -> "application/json"
            extension == "xml" -> "application/xml"
            extension == "html" || extension == "htm" -> "text/html"
            extension == "css" -> "text/css"
            extension == "csv" -> "text/csv"
            extension == "js" || extension == "mjs" || extension == "cjs" -> "text/javascript"
            extension == "ts" || extension == "tsx" -> "text/typescript"
            extension == "kt" || extension == "kts" -> "text/x-kotlin"
            extension == "java" -> "text/x-java-source"
            extension == "py" -> "text/x-python"
            extension == "sh" || extension == "bash" -> "application/x-sh"
            extension == "yaml" || extension == "yml" -> "application/x-yaml"
            extension == "toml" -> "application/toml"
            extension == "ini" || extension == "conf" || extension == "properties" -> "text/plain"
            extension == "svg" -> "image/svg+xml"
            extension == "png" -> "image/png"
            extension == "jpg" || extension == "jpeg" -> "image/jpeg"
            extension == "webp" -> "image/webp"
            extension == "gif" -> "image/gif"
            extension == "pdf" -> "application/pdf"
            extension == "zip" -> "application/zip"
            extension == "gz" -> "application/gzip"
            extension == "apk" -> "application/vnd.android.package-archive"
            else -> throw IllegalArgumentException("Unsupported file extension for SAF create: $fileName")
        }
    }

    suspend fun writeFileBinary(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val base64Content = tool.parameters.singleOrNull { it.name == "base64Content" }?.value
            ?: return ToolInputs.missingWriteContent(tool, "base64Content")
        val environment = tool.parameters.find { it.name == "environment" }?.value
        val envLabel = resolveEnvLabel(environment)
        if (path.isBlank()) {
            return ToolResult(
                toolName = tool.name,
                success = false,
                result = FileOperationData(operation = "write_binary", env = envLabel, path = "", successful = false, details = "Path parameter is required"),
                correctableInput = true,
                error = "Path parameter is required"
            )
        }
        return withContext(Dispatchers.IO) {
            try {
                val decoded = ToolInputs.decodeBinary(base64Content) ?: return@withContext ToolInputs.invalidBinary(tool)

                val synthetic = splitSyntheticChildPath(path)
                val targetUri: Uri = if (synthetic != null) {
                    val (parentStr, name) = synthetic
                    val parentUri = resolveMutationPath(parentStr, environment)
                        ?: return@withContext ToolResult(
                            toolName = tool.name,
                            success = false,
                            result = FileOperationData(operation = "write_binary", env = envLabel, path = path, successful = false, details = "Invalid repository path"),
                            error = "Invalid repository path: $parentStr"
                        )
                    val created = createChildDocumentOrNull(parentUri, name, requireSafCreateMimeType(name))
                        ?: return@withContext ToolResult(
                            toolName = tool.name,
                            success = false,
                            result = FileOperationData(operation = "write_binary", env = envLabel, path = path, successful = false, details = "Failed to create file"),
                            error = "Failed to create file"
                        )
                    created
                } else {
                    resolveMutationPath(path, environment)
                        ?: run {
                            val parts = splitParentAndNameForAbsolutePath(path)
                            if (parts != null && extractSafBookmarkNameOrNull(environment) != null) {
                                val (parentPath, name) = parts
                                val parentUri = resolveMutationPath(parentPath, environment)
                                    ?: return@withContext ToolResult(
                                        toolName = tool.name,
                                        success = false,
                                        result = FileOperationData(operation = "write_binary", env = envLabel, path = path, successful = false, details = "Invalid repository path"),
                                        error = "Invalid repository path: $parentPath"
                                    )
                                createChildDocumentOrNull(parentUri, name, requireSafCreateMimeType(name))
                                    ?: return@withContext ToolResult(
                                        toolName = tool.name,
                                        success = false,
                                        result = FileOperationData(operation = "write_binary", env = envLabel, path = path, successful = false, details = "Failed to create file"),
                                        error = "Failed to create file"
                                    )
                            } else {
                                null
                            }
                        }
                        ?: return@withContext ToolResult(
                            toolName = tool.name,
                            success = false,
                            result = FileOperationData(operation = "write_binary", env = envLabel, path = path, successful = false, details = "Invalid repository path"),
                            error = "Invalid repository path: $path"
                        )
                }

                val output = openOutputStreamOrNull(targetUri, "w")
                    ?: return@withContext ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = FileOperationData(operation = "write_binary", env = envLabel, path = path, successful = false, details = "Failed to open uri"),
                        error = "Failed to open uri: $path"
                    )

                output.use { it.write(decoded) }

                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result = FileOperationData(operation = "write_binary", env = envLabel, path = path, successful = true, details = "Successfully wrote binary to $path"),
                    error = ""
                )
            } catch (e: Exception) {
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = FileOperationData(operation = "write_binary", env = envLabel, path = path, successful = false, details = "Error writing binary file: ${e.message}"),
                    error = "Error writing binary file: ${e.message}"
                )
            }
        }
    }

    suspend fun copyFile(tool: AITool): ToolResult = transfer(tool, move = false)

    suspend fun moveFile(tool: AITool): ToolResult = transfer(tool, move = true)

    private data class Endpoint(
        val document: Uri? = null,
        val local: File? = null,
        val parent: Uri? = null,
        val childName: String? = null,
        val listedSize: Long? = null
    )

    private data class Entry(val uri: Uri, val name: String, val mime: String, val size: Long? = null) {
        val directory get() = mime == DocumentsContract.Document.MIME_TYPE_DIR
    }

    private fun documentKey(uri: Uri): Pair<String?, String> =
        uri.authority to (runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: uri.toString())

    private fun requireComplete(cursor: Cursor, uri: Uri) {
        val extras = cursor.extras ?: return
        val error = extras.getCharSequence(DocumentsContract.EXTRA_ERROR)
        check(error == null) { "Provider could not list $uri: $error" }
        check(!extras.getBoolean(DocumentsContract.EXTRA_LOADING)) { "Provider is still loading $uri" }
    }

    private fun optionalSize(cursor: Cursor): Long? {
        val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
        if (column < 0 || cursor.isNull(column)) return null
        return cursor.getLong(column).takeIf { it >= 0 }
    }

    private fun documentEntry(uri: Uri): Entry {
        val fields = arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE)
        val cursor = requireNotNull(contentResolver.query(uri, fields, null, null, null)) { "Could not query $uri" }
        return cursor.use {
            requireComplete(it, uri)
            check(it.moveToFirst()) { "Document does not exist: $uri" }
            val mime = it.getColumnIndexOrThrow(fields[0])
            check(!it.isNull(mime)) { "Cannot identify document: $uri" }
            val name = it.getColumnIndex(fields[1])
            Entry(uri, if (name < 0 || it.isNull(name)) "" else it.getString(name), it.getString(mime), optionalSize(it))
        }
    }

    private fun children(directory: Uri): List<Entry> {
        val query = requireNotNull(resolveChildrenQueryUri(directory)) { "Directory requires a tree-backed document URI: $directory" }
        val fields = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
        val cursor = requireNotNull(contentResolver.query(query.first, fields, null, null, null)) { "Could not list $directory" }
        return cursor.use {
            requireComplete(it, directory)
            val id = it.getColumnIndexOrThrow(fields[0])
            val name = it.getColumnIndexOrThrow(fields[1])
            val mime = it.getColumnIndexOrThrow(fields[2])
            buildList {
                while (it.moveToNext()) {
                    check(!it.isNull(id) && !it.isNull(name) && !it.isNull(mime)) { "Incomplete child entry in $directory" }
                    add(Entry(DocumentsContract.buildDocumentUriUsingTree(directory, it.getString(id)),
                        it.getString(name), it.getString(mime), optionalSize(it)))
                }
            }
        }
    }

    private fun findChild(directory: Uri, name: String): Entry? {
        val matches = children(directory).filter { it.name == name }
        require(matches.size <= 1) { "Ambiguous document name: $name" }
        return matches.singleOrNull()
    }

    private suspend fun resolveMutationPath(path: String, environment: String?): Uri? {
        if (isContentUri(path)) return Uri.parse(path)
        var directory = resolveSafPathToDocumentUriOrNull("/", environment) ?: return null
        for (name in normalizeAbsolutePath(path).split('/').filter { it.isNotEmpty() }) {
            directory = findChild(directory, name)?.uri ?: return null
        }
        return directory
    }

    private suspend fun endpoint(path: String, env: String?, destination: Boolean): Endpoint {
        require(path.isNotBlank()) { "Source and destination are required" }
        val synthetic = if (isContentUri(path)) splitSyntheticChildPath(path) else null
        if (isContentUri(path) && synthetic == null) {
            val uri = Uri.parse(path)
            val doc = toTreeDocumentUri(uri)
            require(!DocumentsContract.isTreeUri(uri) || doc != null) { "Invalid document URI: $path" }
            return Endpoint(document = doc ?: uri)
        }
        if (synthetic == null && env?.startsWith("repo:", true) != true) {
            require(env.isNullOrBlank() || env.equals("android", true)) { "Unsupported SAF transfer environment: $env" }
            return Endpoint(local = File(path).also { require(it.isAbsolute) { "Local path must be absolute" } })
        }
        val location = synthetic ?: splitParentAndNameForAbsolutePath(path)
        if (location == null) {
            return Endpoint(document = requireNotNull(resolveMutationPath(path, env)) { "Unknown repository path: $path" })
        }
        val (parent, name) = location
        val parentUri = requireNotNull(resolveMutationPath(parent, env)) { "Unknown parent: $parent" }
        val directory = toTreeDocumentUri(parentUri) ?: parentUri
        findChild(directory, name)?.let { return Endpoint(document = it.uri, listedSize = it.size) }
        require(destination) { "Source does not exist: $path" }
        return Endpoint(parent = directory, childName = name)
    }

    private fun sourceTree(root: Entry): Map<Pair<String?, String>, List<Entry>> {
        val directories = mutableMapOf<Pair<String?, String>, List<Entry>>()
        val pending = ArrayDeque<Entry>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val directory = pending.removeLast()
            val key = documentKey(directory.uri)
            check(key !in directories) { "Directory contains a cycle or repeated directory: ${directory.uri}" }
            val entries = children(directory.uri).sortedBy { documentKey(it.uri).second }
            directories[key] = entries
            entries.filterTo(pending) { it.directory }
        }
        return directories
    }

    private fun newDocument(parent: Uri, name: String, mime: String) =
        requireNotNull(DocumentsContract.createDocument(contentResolver, parent, mime, name)) { "Could not create $name in $parent" }

    private fun copyBytes(stage: Boolean, expectedSize: Long?, read: () -> java.io.InputStream?, write: () -> java.io.OutputStream?) {
        fun copySource(input: java.io.InputStream, output: java.io.OutputStream) {
            val count = input.copyTo(output)
            check(expectedSize == null || count == expectedSize) { "Source provided $count bytes, expected $expectedSize" }
        }
        if (!stage) {
            requireNotNull(read()) { "Could not open source" }.use { input ->
                requireNotNull(write()) { "Could not open destination" }.use { output -> copySource(input, output) }
            }
            return
        }
        // Two grants, or an Android path and a grant, may refer to the same physical file.
        val snapshot = File.createTempFile("saf-copy-", ".tmp", context.cacheDir)
        try {
            requireNotNull(read()) { "Could not open source" }.use { input ->
                snapshot.outputStream().use { output -> copySource(input, output) }
            }
            requireNotNull(write()) { "Could not open destination" }.use { output ->
                snapshot.inputStream().use { input -> input.copyTo(output) }
            }
        } finally {
            snapshot.delete()
        }
    }

    // A stream can reach EOF without an exception after returning only a prefix.
    // An independent length is required before copy-and-delete. Plain copy still
    // supports streaming providers with no size, and never removes the source.
    private fun moveSourceSize(entry: Entry, listedSize: Long? = null): Long {
        val size = entry.size ?: listedSize
        if (size != null) {
            check(listedSize == null || listedSize == size) { "源文件大小已变化，未移动：${entry.name}" }
            return size
        }
        val descriptorSize = try {
            contentResolver.openFileDescriptor(entry.uri, "r")?.use { it.statSize.takeIf { bytes -> bytes >= 0 } }
        } catch (_: java.io.IOException) {
            null
        }
        return checkNotNull(descriptorSize) {
            "无法核实源文件长度，未移动：${entry.name}。原件已保留。可用 copy_file 另存副本并核对内容。"
        }
    }

    private fun verifyMoveDestination(uri: Uri, expected: Long) {
        val actual = documentEntry(uri).size ?: contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        check(actual == expected) { "无法确认目标文件已完整写入，已保留源文件。请核对目标：$uri" }
    }

    private fun physicalFile(endpoint: Endpoint): Pair<Long, Long>? = try {
        val stat = endpoint.local?.let { android.system.Os.stat(it.path) }
            ?: endpoint.document?.let { uri -> contentResolver.openFileDescriptor(uri, "r")?.use { android.system.Os.fstat(it.fileDescriptor) } }
        stat?.takeIf { android.system.OsConstants.S_ISREG(it.st_mode) }?.let { it.st_dev to it.st_ino }
    } catch (_: Exception) {
        null
    }

    private suspend fun transfer(tool: AITool, move: Boolean): ToolResult = withContext(Dispatchers.IO) {
        fun param(name: String) = tool.parameters.firstOrNull { it.name == name }?.value
        val operation = if (move) "move" else "copy"
        val source = param("source").orEmpty()
        val dest = param("destination").orEmpty()
        val (sourceEnv, destEnv) = ToolInputs.copyEnvironments(tool)
        val env = resolveEnvLabel(sourceEnv)
        var changed = false
        var writing = false
        var copied = false
        var actualDestination = dest
        fun receipt(success: Boolean, message: String) = ToolResult(
            tool.name, success, FileOperationData(operation = operation, env = env, path = source,
                successful = success, details = message, destination = actualDestination,
                changed = if (writing && !changed) null else changed), error = if (success) "" else message,
            executionStatus = if (!success && (changed || (move && copied))) "partial" else if (!success && writing) "unknown" else null
        )
        try {
            require(source.isNotBlank() && dest.isNotBlank()) { "Source and destination are required" }
            val src = endpoint(source, sourceEnv, destination = false)
            val dst = endpoint(dest, destEnv, destination = true)
            require(src.local == null || dst.local == null) { "Repository transfer requires a repository endpoint" }
            val srcUri = src.document
            val srcFile = src.local
            val sourceEntry = srcUri?.let(::documentEntry)
            val mime = sourceEntry?.mime ?: "application/octet-stream"
            val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
            if (srcFile != null) require(srcFile.isFile) { "Source must be a readable file: $source" }
            val name = srcFile?.name ?: sourceEntry?.name?.takeIf { it.isNotBlank() }
            val destDoc = dst.document
            val destMime = destDoc?.let { documentEntry(it).mime }
            if (srcUri != null && destDoc != null && documentKey(srcUri) == documentKey(destDoc)) {
                return@withContext receipt(true, "Source and destination are the same document; unchanged.")
            }
            if (isDir) {
                require(param("recursive")?.toBoolean() != false) { "Cannot copy directory without recursive flag" }
                require(dst.local == null) { "Directory transfer between repository and Android is unsupported" }
                val root = requireNotNull(sourceEntry)
                val tree = sourceTree(root)
                val target = requireNotNull(dst.parent ?: destDoc)
                require(documentKey(target) !in tree) { "Destination is inside the source directory" }
                require(dst.parent != null || destMime == DocumentsContract.Document.MIME_TYPE_DIR) { "Destination must be a directory" }
                // Preflight the entire tree before creating anything. One unverified child
                // prevents the move, including removal of its already verified siblings.
                val moveSizes = if (move) tree.values.asSequence().flatten().filterNot { it.directory }
                    .associate { it.uri to (it.size ?: moveSourceSize(documentEntry(it.uri))) } else emptyMap()
                val targetDir = if (dst.parent != null) {
                    writing = true
                    newDocument(dst.parent, requireNotNull(dst.childName), mime).also { changed = true; actualDestination = it.toString() }
                } else target
                fun copyChildren(directory: Uri, output: Uri) {
                    for (child in tree.getValue(documentKey(directory))) {
                        fun create(): Uri {
                            writing = true
                            return newDocument(output, child.name, child.mime).also { changed = true }
                        }
                        if (child.directory) copyChildren(child.uri, create())
                        else {
                            val size = if (move) moveSizes.getValue(child.uri) else child.size ?: documentEntry(child.uri).size
                            lateinit var targetFile: Uri
                            copyBytes(false, size, { contentResolver.openInputStream(child.uri) }) {
                                targetFile = create()
                                contentResolver.openOutputStream(targetFile, "wt")
                            }
                            if (move) verifyMoveDestination(targetFile, checkNotNull(size))
                        }
                    }
                }
                copyChildren(root.uri, targetDir)
                copied = true
                if (move) {
                    check(sourceTree(root) == tree) { "Source directory changed during copy; retained the source" }
                    writing = true
                    deleteTree(root, tree)
                    changed = true
                }
            } else {
                val targetIsDir = destMime == DocumentsContract.Document.MIME_TYPE_DIR || dst.local?.isDirectory == true
                if (srcUri != null && destDoc != null && targetIsDir &&
                    children(destDoc).any { documentKey(it.uri) == documentKey(srcUri) }) {
                    return@withContext receipt(true, "File is already in the destination directory; unchanged.")
                }
                val local = dst.local?.let {
                    if (!targetIsDir) it else {
                        val displayName = requireNotNull(name)
                        require(displayName.isNotBlank() && displayName !in setOf(".", "..") && '/' !in displayName) {
                            "Source does not have a usable destination file name"
                        }
                        File(it, displayName)
                    }
                }
                val existing = local?.exists() == true || (destDoc != null && !targetIsDir)
                if (existing) {
                    val left = physicalFile(src)
                    val right = physicalFile(if (local == null) dst else Endpoint(local = local))
                    if (left != null && left == right) return@withContext receipt(true, "Same physical file; unchanged.")
                    if (move && (srcFile != null || local != null || srcUri?.authority != destDoc?.authority))
                        require(left != null && right != null) { "Cannot verify that move endpoints are distinct; source retained." }
                }
                val input = { if (srcFile != null) srcFile.inputStream() else contentResolver.openInputStream(requireNotNull(srcUri)) }
                val size = srcFile?.length() ?: if (move) moveSourceSize(requireNotNull(sourceEntry), src.listedSize)
                    else sourceEntry?.size ?: src.listedSize
                copyBytes(existing, size, input) {
                    writing = true
                    if (local != null) {
                        actualDestination = local.path
                        local.parentFile?.mkdirs()
                        local.outputStream()
                    } else {
                        val target = when {
                            dst.parent != null -> newDocument(dst.parent, requireNotNull(dst.childName), mime)
                            targetIsDir -> newDocument(requireNotNull(destDoc), requireNotNull(name) { "Source name is unavailable" }, mime)
                            else -> requireNotNull(destDoc)
                        }
                        actualDestination = target.toString()
                        if (dst.parent != null || targetIsDir) changed = true
                        contentResolver.openOutputStream(target, "wt")
                    }
                }
                changed = true
                if (move) {
                    if (local != null) {
                        check(local.isFile && local.length() == size) { "目标文件写入不完整，已保留源文件：$local" }
                    } else {
                        verifyMoveDestination(Uri.parse(actualDestination), checkNotNull(size))
                    }
                    copied = true
                    if (srcUri != null) deleteDocumentConfirmed(srcUri)
                    else check(requireNotNull(srcFile).delete()) { "Provider refused to delete source: $source" }
                }
            }
            receipt(true, "Successfully completed $operation from $source to $actualDestination")
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val phase = if (copied && move) "Copy completed; source removal was not confirmed" else "Could not $operation"
            receipt(false, "$phase: ${error.message}")
        }
    }

    private fun deleteDocumentConfirmed(uri: Uri) {
        val deleted = if (DocumentsContract.isTreeUri(uri) || DocumentsContract.isDocumentUri(context, uri)) {
            DocumentsContract.deleteDocument(contentResolver, uri)
        } else {
            contentResolver.delete(uri, null, null) > 0
        }
        check(deleted) { "Provider refused to delete $uri" }
    }

    private fun deleteTree(entry: Entry, tree: Map<Pair<String?, String>, List<Entry>>, remove: (Uri) -> Unit = ::deleteDocumentConfirmed) {
        if (entry.directory) {
            val expected = tree.getValue(documentKey(entry.uri))
            val current = children(entry.uri).sortedBy { documentKey(it.uri).second }
            check(current == expected) { "Directory changed; retained ${entry.uri}" }
            for (child in expected) deleteTree(child, tree, remove)
            if (expected.isNotEmpty()) {
                check(children(entry.uri).isEmpty()) { "Directory changed; retained ${entry.uri}" }
            }
        }
        remove(entry.uri)
    }

    private fun toTreeDocumentUri(uri: Uri): Uri? {
        if (!DocumentsContract.isTreeUri(uri)) return null
        val parts = uri.pathSegments
        val id = when {
            parts.size == 2 -> DocumentsContract.getTreeDocumentId(uri)
            parts.size == 4 && parts[2] == "document" -> DocumentsContract.getDocumentId(uri)
            else -> return null
        }
        return DocumentsContract.buildDocumentUriUsingTree(uri, id)
    }

    private fun queryMimeType(uri: Uri): String? {
        return try {
            contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                if (idx < 0 || cursor.isNull(idx)) return@use null
                cursor.getString(idx)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun openInputStreamOrNull(uri: Uri) = runCatching { contentResolver.openInputStream(uri) }.getOrNull()

    private fun openOutputStreamOrNull(uri: Uri, mode: String) = runCatching { contentResolver.openOutputStream(uri, mode) }.getOrNull()

    private fun ensureDirectoryDocumentUriOrNull(uri: Uri): Uri? {
        val doc = toTreeDocumentUri(uri) ?: uri
        return doc.takeIf { queryMimeType(it) == DocumentsContract.Document.MIME_TYPE_DIR }
    }

    private fun createChildDocumentOrNull(parentDirUri: Uri, name: String, mimeType: String): Uri? {
        val parentDocUri = ensureDirectoryDocumentUriOrNull(parentDirUri) ?: return null
        return DocumentsContract.createDocument(contentResolver, parentDocUri, mimeType, name)
    }

    private fun isContentUri(path: String): Boolean {
        return path.startsWith("content://", ignoreCase = true)
    }

    suspend fun makeDirectory(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val environment = tool.parameters.find { it.name == "environment" }?.value
        val envLabel = resolveEnvLabel(environment)
        if (path.isBlank()) {
            return ToolResult(
                toolName = tool.name,
                success = false,
                result = FileOperationData(operation = "mkdir", env = envLabel, path = "", successful = false, details = "Path parameter is required"),
                correctableInput = true,
                error = "Path parameter is required"
            )
        }

        return withContext(Dispatchers.IO) {
            try {
                val synthetic = splitSyntheticChildPath(path)
                if (synthetic != null) {
                    val (parentStr, name) = synthetic
                    val parentUri = resolveMutationPath(parentStr, environment)
                        ?: return@withContext ToolResult(
                            toolName = tool.name,
                            success = false,
                            result = FileOperationData(operation = "mkdir", env = envLabel, path = path, successful = false, details = "Invalid repository path"),
                            error = "Invalid repository path: $parentStr"
                        )

                    requireWorkspaceSource(tool, parentUri)
                    val created = createChildDocumentOrNull(parentUri, name, DocumentsContract.Document.MIME_TYPE_DIR)
                    return@withContext if (created != null) {
                        ToolResult(
                            toolName = tool.name,
                            success = true,
                            result = FileOperationData(operation = "mkdir", env = envLabel, path = path, successful = true, details = "Successfully created directory $path"),
                            error = ""
                        )
                    } else {
                        ToolResult(
                            toolName = tool.name,
                            success = false,
                            result = FileOperationData(operation = "mkdir", env = envLabel, path = path, successful = false, details = "Failed to create directory"),
                            error = "Failed to create directory"
                        )
                    }
                }

                val docUri = resolveMutationPath(path, environment)
                    ?: run {
                        val parts = splitParentAndNameForAbsolutePath(path)
                        if (parts != null && extractSafBookmarkNameOrNull(environment) != null) {
                            val (parentPath, name) = parts
                            val parentUri = resolveMutationPath(parentPath, environment)
                                ?: return@withContext ToolResult(
                                    toolName = tool.name,
                                    success = false,
                                    result = FileOperationData(operation = "mkdir", env = envLabel, path = path, successful = false, details = "Invalid repository path"),
                                    error = "Invalid repository path: $parentPath"
                                )
                            requireWorkspaceSource(tool, parentUri)
                            val created = createChildDocumentOrNull(parentUri, name, DocumentsContract.Document.MIME_TYPE_DIR)
                                ?: return@withContext ToolResult(
                                    toolName = tool.name,
                                    success = false,
                                    result = FileOperationData(operation = "mkdir", env = envLabel, path = path, successful = false, details = "Failed to create directory"),
                                    error = "Failed to create directory"
                                )
                            created
                        } else {
                            null
                        }
                    }
                    ?: return@withContext ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = FileOperationData(operation = "mkdir", env = envLabel, path = path, successful = false, details = "Invalid repository path"),
                        error = "Invalid repository path: $path"
                    )

                val cursor = contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
                    null,
                    null,
                    null
                )
                cursor?.use {
                    val mimeIdx = it.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    if (it.moveToFirst() && mimeIdx >= 0 && !it.isNull(mimeIdx)) {
                        val mime = it.getString(mimeIdx)
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            return@withContext ToolResult(
                                toolName = tool.name,
                                success = true,
                                result = FileOperationData(operation = "mkdir", env = envLabel, path = path, successful = true, details = "Directory already exists: $path"),
                                error = ""
                            )
                        }
                    }
                }

                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = FileOperationData(operation = "mkdir", env = envLabel, path = path, successful = false, details = "Unsupported repository mkdir target (use parentUri/name)"),
                    error = "Unsupported repository mkdir target (use parentUri/name)"
                )
            } catch (e: Exception) {
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = FileOperationData(operation = "mkdir", env = envLabel, path = path, successful = false, details = "Error creating directory: ${e.message}"),
                    error = "Error creating directory: ${e.message}"
                )
            }
        }
    }

    private class NewDocumentRetained(val uri: Uri, cause: Exception) :
        Exception("New document could not be verified or removed: $uri (${cause.message})", cause)

    @Synchronized
    private fun createNewNamedFile(parent: Uri, name: String): Uri {
        val before = children(parent)
        require(before.none { it.name == name }) { "Document already exists: $name" }
        val created = newDocument(parent, name, requireSafCreateMimeType(name))
        val key = documentKey(created)
        check(before.none { documentKey(it.uri) == key }) { "Provider returned a pre-existing document" }
        // SAF providers may adjust the name on collision. Only accept the requested name.
        try {
            val matches = children(parent).filter { it.name == name }
            check(matches.size == 1 && documentKey(matches.single().uri) == key) { "Provider could not create the exact name: $name" }
        } catch (error: Exception) {
            val removed = try { DocumentsContract.deleteDocument(contentResolver, created) } catch (_: Exception) { false }
            if (!removed) throw NewDocumentRetained(created, error)
            throw error
        }
        return created
    }

    suspend fun writeFile(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val content = tool.parameters.singleOrNull { it.name == "content" }?.value
            ?: return ToolInputs.missingWriteContent(tool, "content")
        val append = ToolInputs.append(tool) ?: return ToolInputs.invalidAppend(tool)
        val createOnly = ToolInputs.createOnly(tool) ?: return ToolInputs.invalidCreateOnly(tool)
        val environment = tool.parameters.find { it.name == "environment" }?.value

        if (path.isBlank()) {
            return ToolResult(
                toolName = tool.name,
                success = false,
                result = FileOperationData(
                    operation = if (append) "append" else "write",
                    env = resolveEnvLabel(environment),
                    path = "",
                    successful = false,
                    details = "Path parameter is required"
                ),
                correctableInput = true,
                error = "Path parameter is required"
            )
        }

        return withContext(Dispatchers.IO) {
            var newFile: Uri? = null
            try {
                val synthetic = splitSyntheticChildPath(path)
                val targetUri: Uri = if (createOnly) {
                    val (parent, name) = synthetic ?: if (!isContentUri(path)) splitParentAndNameForAbsolutePath(path)
                        ?: error("An existing root is not a new file") else error("An existing document URI cannot be created")
                    val parentUri = requireNotNull(resolveMutationPath(parent, environment)) { "Unknown parent: $parent" }
                    requireWorkspaceSource(tool, parentUri)
                    createNewNamedFile(toTreeDocumentUri(parentUri) ?: parentUri, name).also { newFile = it }
                } else if (tool.parameters.any { it.name == ToolInputs.WORKSPACE_SAF_SOURCE }) {
                    // Editor saves must use the resolved, checked document itself. A missing
                    // document must not turn this write into a create in a new directory.
                    val existing = resolveMutationPath(path, environment)
                    requireWorkspaceSource(tool, existing)
                    requireNotNull(existing)
                } else if (synthetic != null) {
                    val (parentStr, name) = synthetic
                    val parentUri = resolveMutationPath(parentStr, environment)
                        ?: return@withContext ToolResult(
                            toolName = tool.name,
                            success = false,
                            result = FileOperationData(
                                operation = if (append) "append" else "write",
                                env = resolveEnvLabel(environment),
                                path = path,
                                successful = false,
                                details = "Invalid repository path"
                            ),
                            error = "Invalid repository path: $parentStr"
                        )

                    val created = createChildDocumentOrNull(parentUri, name, requireSafCreateMimeType(name))
                        ?: return@withContext ToolResult(
                            toolName = tool.name,
                            success = false,
                            result = FileOperationData(
                                operation = if (append) "append" else "write",
                                env = resolveEnvLabel(environment),
                                path = path,
                                successful = false,
                                details = "Failed to create file"
                            ),
                            error = "Failed to create file"
                        )
                    created
                } else {
                    resolveMutationPath(path, environment)
                        ?: run {
                            val parts = splitParentAndNameForAbsolutePath(path)
                            if (parts != null && extractSafBookmarkNameOrNull(environment) != null) {
                                val (parentPath, name) = parts
                                val parentUri = resolveMutationPath(parentPath, environment)
                                    ?: return@withContext ToolResult(
                                        toolName = tool.name,
                                        success = false,
                                        result = FileOperationData(
                                            operation = if (append) "append" else "write",
                                            env = resolveEnvLabel(environment),
                                            path = path,
                                            successful = false,
                                            details = "Invalid repository path"
                                        ),
                                        error = "Invalid repository path: $parentPath"
                                    )
                                createChildDocumentOrNull(parentUri, name, requireSafCreateMimeType(name))
                                    ?: return@withContext ToolResult(
                                        toolName = tool.name,
                                        success = false,
                                        result = FileOperationData(
                                            operation = if (append) "append" else "write",
                                            env = resolveEnvLabel(environment),
                                            path = path,
                                            successful = false,
                                            details = "Failed to create file"
                                        ),
                                        error = "Failed to create file"
                                    )
                            } else {
                                null
                            }
                        }
                        ?: return@withContext ToolResult(
                            toolName = tool.name,
                            success = false,
                            result = FileOperationData(
                                operation = if (append) "append" else "write",
                                env = resolveEnvLabel(environment),
                                path = path,
                                successful = false,
                                details = "Invalid repository path"
                            ),
                            error = "Invalid repository path: $path"
                        )
                }

                val mime = queryMimeType(targetUri)
                if (createOnly) check(mime != DocumentsContract.Document.MIME_TYPE_DIR) { "Provider created a directory" }
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    return@withContext ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = FileOperationData(
                            operation = if (append) "append" else "write",
                            env = resolveEnvLabel(environment),
                            path = path,
                            successful = false,
                            details = "Target is a directory"
                        ),
                        error = "Target is a directory: $path"
                    )
                }

                if (createOnly && content.isEmpty()) {
                    // createDocument already created an empty file. Never reopen it for truncation.
                    return@withContext ToolResult(tool.name, true, FileOperationData(operation = "create",
                        env = resolveEnvLabel(environment), path = path, successful = true, details = "Created $path",
                        destination = targetUri.toString(), changed = true))
                }
                val mode = if (append) "wa" else "wt"
                val output = openOutputStreamOrNull(targetUri, mode)
                if (createOnly) checkNotNull(output) { "New document exists but could not be opened: $targetUri" }
                if (output == null) return@withContext ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = FileOperationData(
                            operation = if (append) "append" else "write",
                            env = resolveEnvLabel(environment),
                            path = path,
                            successful = false,
                            details = "Failed to open uri"
                        ),
                        error = "Failed to open uri: $path"
                    )

                output.use { it.write(content.toByteArray(Charsets.UTF_8)) }

                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result = FileOperationData(
                        operation = if (append) "append" else "write",
                        env = resolveEnvLabel(environment),
                        path = path,
                        successful = true,
                        details = "Successfully wrote file: $path"
                    ),
                    error = ""
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                val retained = (e as? NewDocumentRetained)?.uri ?: newFile
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = FileOperationData(
                        operation = if (append) "append" else "write",
                        env = resolveEnvLabel(environment),
                        path = path,
                        successful = false,
                        details = "Error writing file: ${e.message}",
                        destination = retained?.toString(),
                        changed = if (e is WorkspaceSourceChanged) false else retained?.let { true }
                    ),
                    error = "Error writing file: ${e.message}",
                    executionStatus = retained?.let { "partial" }
                )
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx < 0 || cursor.isNull(idx)) return@use null
                cursor.getString(idx)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun querySize(uri: Uri): Long? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx < 0 || cursor.isNull(idx)) return@use null
                cursor.getLong(idx)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryLastModifiedMillis(uri: Uri): Long? {
        return try {
            contentResolver.query(
                uri,
                arrayOf(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val idx = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                if (idx < 0 || cursor.isNull(idx)) return@use null
                cursor.getLong(idx)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun openBufferedReader(uri: Uri): BufferedReader? {
        val input = contentResolver.openInputStream(uri) ?: return null
        return InputStreamReader(input, Charsets.UTF_8).buffered()
    }

    private fun guessPermissions(): String {
        return "r--r--r--"
    }

    private fun formatLastModified(millis: Long?): String {
        if (millis == null || millis <= 0) return ""
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(millis))
        } catch (_: Exception) {
            ""
        }
    }

    private fun globToRegex(glob: String, caseInsensitive: Boolean): Regex {
        val regex = StringBuilder("^")
        for (i in glob.indices) {
            val c = glob[i]
            when (c) {
                '*' -> regex.append(".*")
                '?' -> regex.append(".")
                '.' -> regex.append("\\.")
                '\\' -> regex.append("\\\\")
                '[' -> regex.append("[")
                ']' -> regex.append("]")
                '(' -> regex.append("\\(")
                ')' -> regex.append("\\)")
                '{' -> regex.append("(")
                '}' -> regex.append(")")
                ',' -> regex.append("|")
                else -> regex.append(c)
            }
        }
        regex.append("$")
        return if (caseInsensitive) {
            Regex(regex.toString(), RegexOption.IGNORE_CASE)
        } else {
            Regex(regex.toString())
        }
    }

    private fun requireTreeUriOrError(tool: AITool, uri: Uri, actionName: String): ToolResult? {
        if (!android.provider.DocumentsContract.isTreeUri(uri)) {
            return ToolResult(
                toolName = tool.name,
                success = false,
                result = StringResultData(""),
                error = "$actionName requires a tree URI (content://.../tree/...)"
            )
        }
        return null
    }

    private fun toTreeUriOrNull(uri: Uri): Uri? {
        val authority = uri.authority ?: return null
        val treeId = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            ?: return null
        return android.provider.DocumentsContract.buildTreeDocumentUri(authority, treeId)
    }

    private fun resolveChildrenQueryUri(pathUri: Uri): Pair<Uri, String>? {
        val doc = toTreeDocumentUri(pathUri) ?: return null
        val id = DocumentsContract.getDocumentId(doc)
        return DocumentsContract.buildChildDocumentsUriUsingTree(doc, id) to id
    }

    suspend fun listFiles(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val environment = tool.parameters.find { it.name == "environment" }?.value
        val envLabel = resolveEnvLabel(environment)
        val docUri = resolveSafPathToDocumentUriOrNull(path, environment)
            ?: return ToolResult(
                toolName = tool.name,
                success = false,
                result = StringResultData(""),
                error = "Invalid repository path: $path"
            )

        val childrenQuery = resolveChildrenQueryUri(docUri)
            ?: return ToolResult(
                toolName = tool.name,
                success = false,
                result = StringResultData(""),
                error = "list_files requires a tree-backed document uri"
            )

        return withContext(Dispatchers.IO) {
            try {
                requireWorkspaceSource(tool, docUri)
                val childrenUri = childrenQuery.first
                val cursor = contentResolver.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
                        android.provider.DocumentsContract.Document.COLUMN_SIZE,
                        android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED
                    ),
                    null,
                    null,
                    null
                )
                    ?: return@withContext ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = "Failed to query child documents"
                    )

                val entries = mutableListOf<DirectoryListingData.FileEntry>()
                cursor.use {
                    val idIdx = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = it.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = it.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = it.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_SIZE)
                    val modIdx = it.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                    while (it.moveToNext()) {
                        val name = if (nameIdx >= 0 && !it.isNull(nameIdx)) it.getString(nameIdx) else null
                        if (name.isNullOrBlank()) continue
                        val mime = if (mimeIdx >= 0 && !it.isNull(mimeIdx)) it.getString(mimeIdx) else null
                        val isDir = mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR
                        val size = if (!isDir && sizeIdx >= 0 && !it.isNull(sizeIdx)) it.getLong(sizeIdx) else 0L
                        val lastModified = if (modIdx >= 0 && !it.isNull(modIdx)) it.getLong(modIdx) else 0L
                        entries.add(
                            DirectoryListingData.FileEntry(
                                name = name,
                                isDirectory = isDir,
                                size = size,
                                permissions = guessPermissions(),
                                lastModified = formatLastModified(lastModified),
                                safSource = if (idIdx < 0 || it.isNull(idIdx)) null else workspaceSafSource(
                                    DocumentsContract.buildDocumentUriUsingTree(docUri, it.getString(idIdx))
                                )
                            )
                        )
                    }
                }

                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result = DirectoryListingData(path = path, entries = entries, env = envLabel, safSource = workspaceSafSource(docUri)),
                    error = ""
                )
            } catch (e: Exception) {
                AppLogger.e("SafFileSystemTools", "Error listing files: $path", e)
                ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Error listing directory: ${e.message}")
            }
        }
    }

    suspend fun fileExists(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val environment = tool.parameters.find { it.name == "environment" }?.value
        val envLabel = resolveEnvLabel(environment)
        val uri = resolveSafPathToDocumentUriOrNull(path, environment)
            ?: return ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Invalid repository path: $path")

        return withContext(Dispatchers.IO) {
            try {
                val docUri = toTreeDocumentUri(uri) ?: uri
                val mime = queryMimeType(docUri)
                val isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR
                if (isDirectory) {
                    return@withContext ToolResult(
                        toolName = tool.name,
                        success = true,
                        result = FileExistsData(path = path, exists = true, isDirectory = true, size = 0L, env = envLabel),
                        error = ""
                    )
                }

                val pfd = contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    val size = pfd.statSize
                    pfd.close()
                    return@withContext ToolResult(
                        toolName = tool.name,
                        success = true,
                        result = FileExistsData(path = path, exists = true, isDirectory = false, size = if (size >= 0) size else 0L, env = envLabel),
                        error = ""
                    )
                }

                val name = queryDisplayName(uri)
                if (!name.isNullOrBlank()) {
                    val size = querySize(uri) ?: 0L
                    return@withContext ToolResult(
                        toolName = tool.name,
                        success = true,
                        result = FileExistsData(path = path, exists = true, isDirectory = false, size = size, env = envLabel),
                        error = ""
                    )
                }

                ToolResult(toolName = tool.name, success = true, result = FileExistsData(path = path, exists = false, env = envLabel), error = "")
            } catch (e: Exception) {
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = FileExistsData(path = path, exists = false, env = envLabel),
                    error = "Error checking file existence: ${e.message}"
                )
            }
        }
    }

    suspend fun fileInfo(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val environment = tool.parameters.find { it.name == "environment" }?.value
        val envLabel = resolveEnvLabel(environment)
        val uri = resolveSafPathToDocumentUriOrNull(path, environment)
            ?: return ToolResult(
                toolName = tool.name,
                success = false,
                result = FileInfoData(path, false, "", 0L, "", "", "", "", "", envLabel),
                error = "Invalid repository path: $path"
            )

        return withContext(Dispatchers.IO) {
            try {
                val displayName = queryDisplayName(uri) ?: ""
                val size = querySize(uri) ?: 0L
                val fileType = if (queryMimeType(toTreeDocumentUri(uri) ?: uri) == DocumentsContract.Document.MIME_TYPE_DIR) "directory" else "file"
                val lastModified = formatLastModified(queryLastModifiedMillis(uri))
                val rawInfo = buildString {
                    append("Uri: $path\n")
                    if (displayName.isNotBlank()) append("DisplayName: $displayName\n")
                    append("Type: $fileType\n")
                    append("Size: $size bytes\n")
                    if (lastModified.isNotBlank()) append("Last Modified: $lastModified\n")
                }

                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result = FileInfoData(
                        path = path,
                        exists = true,
                        fileType = fileType,
                        size = size,
                        permissions = guessPermissions(),
                        owner = "",
                        group = "",
                        lastModified = lastModified,
                        rawStatOutput = rawInfo,
                        env = envLabel
                    ),
                    error = ""
                )
            } catch (e: Exception) {
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = FileInfoData(path, false, "", 0L, "", "", "", "", "", envLabel),
                    error = "Error getting file information: ${e.message}"
                )
            }
        }
    }

    suspend fun deleteFile(tool: AITool): ToolResult = withContext(Dispatchers.IO) {
        val path = tool.parameters.find { it.name == "path" }?.value.orEmpty()
        val env = tool.parameters.find { it.name == "environment" }?.value
        val recursive = tool.parameters.find { it.name == "recursive" }?.value?.toBoolean() ?: false
        var changed = false
        var dispatched = false
        try {
            require(path.isNotBlank()) { "Path parameter is required" }
            val uri = requireNotNull(endpoint(path, env, destination = false).document) { "Invalid repository path: $path" }
            requireWorkspaceSource(tool, uri)
            val entry = documentEntry(uri)
            val tree = when {
                !entry.directory -> emptyMap()
                recursive -> sourceTree(entry)
                else -> {
                    require(children(uri).isEmpty()) { "Deleting a non-empty directory requires recursive=true" }
                    mapOf(documentKey(uri) to emptyList())
                }
            }
            deleteTree(entry, tree) { target ->
                dispatched = true
                deleteDocumentConfirmed(target)
                changed = true
            }
            ToolResult(tool.name, true, FileOperationData(operation = "delete", env = resolveEnvLabel(env),
                path = path, successful = true, details = "Successfully deleted $path", changed = true))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = error.message ?: "Could not delete $path"
            ToolResult(tool.name, false, FileOperationData(operation = "delete", env = resolveEnvLabel(env),
                path = path, successful = false, details = message, changed = if (dispatched && !changed) null else changed),
                error = message, correctableInput = path.isBlank(),
                executionStatus = if (changed) "partial" else if (dispatched) "unknown" else null)
        }
    }

    suspend fun findFiles(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val pattern = tool.parameters.find { it.name == "pattern" }?.value ?: ""
        val environment = tool.parameters.find { it.name == "environment" }?.value
        val envLabel = resolveEnvLabel(environment)
        val uri = resolveSafPathToDocumentUriOrNull(path, environment)
            ?: return ToolResult(
                toolName = tool.name,
                success = false,
                result = FindFilesResultData(path = path, pattern = pattern, files = emptyList(), env = envLabel),
                error = "Invalid repository path: $path"
            )

        val treeUri = toTreeUriOrNull(uri)
            ?: return ToolResult(
                toolName = tool.name,
                success = false,
                result = FindFilesResultData(path = path, pattern = pattern, files = emptyList(), env = envLabel),
                error = "find_files requires a tree-backed document uri"
            )

        val startDocId =
            runCatching { android.provider.DocumentsContract.getDocumentId(uri) }.getOrNull()
                ?: runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
                ?: return ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = FindFilesResultData(path = path, pattern = pattern, files = emptyList(), env = envLabel),
                    error = "Invalid document uri: $path"
                )
        if (pattern.isBlank()) {
            return ToolResult(
                toolName = tool.name,
                success = false,
                result = FindFilesResultData(path = path, pattern = pattern, files = emptyList(), env = envLabel),
                correctableInput = true,
                error = "Path and pattern parameters are required"
            )
        }

        val usePathPattern = tool.parameters.find { it.name == "use_path_pattern" }?.value?.toBoolean() ?: false
        val caseInsensitive = tool.parameters.find { it.name == "case_insensitive" }?.value?.toBoolean() ?: false
        val maxDepth = tool.parameters.find { it.name == "max_depth" }?.value?.toIntOrNull() ?: -1
        val regex = globToRegex(pattern, caseInsensitive)

        val baseRepoPath = if (isContentUri(path)) null else normalizeAbsolutePath(path)

        var scanned = 0
        var matched = 0
        var lastUpdateTimeMs = 0L
        var lastRel = ""

        fun updateProgress(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && lastUpdateTimeMs != 0L && now - lastUpdateTimeMs < 500L && scanned % 200 != 0) return
            ToolProgressBus.update(
                tool.name,
                -1f,
                "Searching... scanned $scanned, found $matched" + (if (lastRel.isNotBlank()) " (at $lastRel)" else "")
            )
            lastUpdateTimeMs = now
        }

        fun walk(parentDocId: String, relPrefix: String, depth: Int, out: MutableList<String>) {
            if (maxDepth >= 0 && depth > maxDepth) return
            val childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val cursor = contentResolver.query(
                childrenUri,
                arrayOf(
                    android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            ) ?: return
            cursor.use {
                val idIdx = it.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = it.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = it.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (it.moveToNext()) {
                    val docId = if (idIdx >= 0 && !it.isNull(idIdx)) it.getString(idIdx) else null
                    val name = if (nameIdx >= 0 && !it.isNull(nameIdx)) it.getString(nameIdx) else null
                    val mime = if (mimeIdx >= 0 && !it.isNull(mimeIdx)) it.getString(mimeIdx) else null
                    if (docId.isNullOrBlank() || name.isNullOrBlank()) continue

                    scanned++
                    val isDir = mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR
                    val rel = if (relPrefix.isBlank()) name else relPrefix + "/" + name
                    lastRel = rel
                    val testString = if (usePathPattern) rel else name
                    if (regex.matches(testString) && !isDir) {
                        val displayPath =
                            if (baseRepoPath != null) {
                                if (baseRepoPath == "/") "/$rel" else baseRepoPath.trimEnd('/') + "/" + rel
                            } else {
                                android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, docId).toString()
                            }
                        out.add(displayPath)
                        matched++
                    }
                    updateProgress()
                    if (isDir) {
                        walk(docId, rel, depth + 1, out)
                    }
                }
            }
        }

        return withContext(Dispatchers.IO) {
            try {
                ToolProgressBus.update(tool.name, -1f, "Searching...")
                val out = mutableListOf<String>()
                walk(startDocId, "", 0, out)
                ToolProgressBus.update(tool.name, 1f, "Search completed, found ${out.size}")
                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result = FindFilesResultData(path = path, pattern = pattern, files = out, env = envLabel),
                    error = ""
                )
            } catch (e: Exception) {
                ToolProgressBus.update(tool.name, 1f, "Search failed")
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = FindFilesResultData(path = path, pattern = pattern, files = emptyList(), env = envLabel),
                    error = "Error searching for files: ${e.message}"
                )
            }
        }
    }

    suspend fun grepCode(tool: AITool): ToolResult {
        return ToolResult(
            toolName = tool.name,
            success = false,
            result = StringResultData(""),
            error = "grep_code is handled by StandardFileSystemTools (find_files + read_file_full)."
        )
    }

    private fun addLineNumbers(content: String): String {
        val lines = content.lines()
        if (lines.isEmpty()) return ""
        val maxDigits = lines.size.toString().length
        return lines.mapIndexed { index, line ->
            "${(index + 1).toString().padStart(maxDigits, ' ')}| $line"
        }.joinToString("\n")
    }

    private fun addLineNumbers(content: String, startLineZeroBased: Int, totalLines: Int): String {
        val lines = content.lines()
        if (lines.isEmpty()) return ""
        val maxDigits = if (totalLines > 0) totalLines.toString().length else lines.size.toString().length
        return lines.mapIndexed { index, line ->
            "${(startLineZeroBased + index + 1).toString().padStart(maxDigits, ' ')}| $line"
        }.joinToString("\n")
    }

    private suspend fun readUpToBytes(uri: Uri, maxBytes: Int): Pair<ByteArray, Boolean> {
        return withContext(Dispatchers.IO) {
            val buf = ByteArray(maxBytes + 1)
            var total = 0
            val input = contentResolver.openInputStream(uri) ?: throw java.io.IOException("无法打开文件流。")
            BufferedInputStream(input).use { bis ->
                while (total < buf.size) {
                    val read = bis.read(buf, total, buf.size - total)
                    if (read <= 0) break
                    total += read
                }
            }
            val truncated = total > maxBytes
            val out = if (total <= maxBytes) buf.copyOf(total) else buf.copyOf(maxBytes)
            Pair(out, truncated)
        }
    }

    private suspend fun readDocument(tool: AITool, uri: Uri, path: String, env: String): ToolResult? {
        val name = if (path.startsWith("content://")) queryDisplayName(uri) ?: path else path
        val extension = name.substringAfterLast('/', name).substringAfterLast('.', "").lowercase()
        val format = if (extension in DocumentFileReader.formats) extension
            else DocumentFileReader.formatForMime(queryMimeType(uri))
        if (format == null) {
            val sample = readUpToBytes(uri, 512).first
            if (!DocumentFileReader.hasDocumentHeader(sample)) {
                if (tool.name == "read_file_part" && !FileUtils.isTextLike(sample))
                    return DocumentFileReader.unsupported(tool, env, path)
                return null
            }
        }
        return DocumentAccess.staged(context, tool, path, env, format) { temp ->
            val input = contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()
            input.use { source -> temp.outputStream().use { output -> source.copyTo(output) } }
        }
    }

    suspend fun readFileFull(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val textOnly = tool.parameters.find { it.name == "text_only" }?.value?.toBoolean() ?: false
        val environment = tool.parameters.find { it.name == "environment" }?.value
        val envLabel = resolveEnvLabel(environment)
        val uri = resolveSafPathToDocumentUriOrNull(path, environment)
            ?: return ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Invalid repository path: $path")

        return withContext(Dispatchers.IO) {
            try {
                requireWorkspaceSource(tool, uri)
                readDocument(tool, uri, path, envLabel)?.let { return@withContext it }
                if (textOnly) {
                    val sample = readUpToBytes(uri, 512).first
                    if (!FileUtils.isTextLike(sample)) {
                        return@withContext ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Skipped non-text file: $path")
                    }
                }
                val input = contentResolver.openInputStream(uri)
                    ?: return@withContext ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Failed to open uri: $path")
                val bytes = input.use { it.readBytes() }
                if (bytes.isNotEmpty() && !FileUtils.isTextLike(bytes.take(1024).toByteArray())) {
                    return@withContext ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "File does not appear to be a text file. Use specialized tools for binary files.")
                }
                DocumentFileReader.nonPdfPageError(tool, path, envLabel)?.let { return@withContext it }
                if (textOnly) return@withContext DocumentFileReader.editableText(tool, path, envLabel, bytes, querySize(uri))
                val content = bytes.toString(Charsets.UTF_8)
                ToolResult(toolName = tool.name, success = true, result = FileContentData(path = path, content = content, size = querySize(uri) ?: bytes.size.toLong(), env = envLabel), error = "")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                AppLogger.e("SafFileSystemTools", "Error reading repository file full: $path", e)
                ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Error reading file: ${e.message}")
            }
        }
    }

    suspend fun readFile(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val environment = tool.parameters.find { it.name == "environment" }?.value
        val envLabel = resolveEnvLabel(environment)
        val uri = resolveSafPathToDocumentUriOrNull(path, environment)
            ?: return ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Invalid repository path: $path")
        val maxFileSizeBytes = ToolExecutionLimits.MAX_FILE_READ_BYTES

        return withContext(Dispatchers.IO) {
            try {
                readDocument(tool, uri, path, envLabel)?.let { return@withContext it }
                val (bytes, truncated) = readUpToBytes(uri, maxFileSizeBytes)
                if (bytes.isNotEmpty() && !FileUtils.isTextLike(bytes.take(512).toByteArray())) {
                    return@withContext ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "[$envLabel] $path · 未识别为文本或支持的文档。请核对文件类型。")
                }
                val content = DocumentFileReader.utf8Prefix(bytes, truncated)
                DocumentFileReader.textPreview(tool, path, envLabel, content, truncated)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                AppLogger.e("SafFileSystemTools", "Error reading repository file: $path", e)
                ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Error reading file: ${e.message}")
            }
        }
    }

    suspend fun readFilePart(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val environment = tool.parameters.find { it.name == "environment" }?.value
        val envLabel = resolveEnvLabel(environment)
        val uri = resolveSafPathToDocumentUriOrNull(path, environment)
            ?: return ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Invalid repository path: $path")

        return withContext(Dispatchers.IO) {
            try {
                readDocument(tool, uri, path, envLabel)?.let { return@withContext it }
                val reader = openBufferedReader(uri)
                    ?: return@withContext ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Failed to open uri: $path")

                val allLines = reader.use { it.readLines() }
                val totalLines = allLines.size

                DocumentFileReader.textPart(tool, path, envLabel, totalLines) { first, last ->
                    allLines.subList(first - 1, last).joinToString("\n")
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                AppLogger.e("SafFileSystemTools", "Error reading repository file part: $path", e)
                ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Error reading file part: ${e.message}")
            }
        }
    }

    suspend fun readFileBinary(tool: AITool): ToolResult {
        val path = tool.parameters.find { it.name == "path" }?.value ?: ""
        val environment = tool.parameters.find { it.name == "environment" }?.value
        val envLabel = resolveEnvLabel(environment)
        val uri = resolveSafPathToDocumentUriOrNull(path, environment)
            ?: return ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Invalid repository path: $path")

        return withContext(Dispatchers.IO) {
            try {
                requireWorkspaceSource(tool, uri)
                val input = contentResolver.openInputStream(uri)
                    ?: return@withContext ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Failed to open uri: $path")
                val bytes = input.use { it.readBytes() }
                val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result = BinaryFileContentData(path = path, contentBase64 = base64, size = querySize(uri) ?: bytes.size.toLong(), env = envLabel),
                    error = ""
                )
            } catch (e: Exception) {
                AppLogger.e("SafFileSystemTools", "Error reading repository binary file: $path", e)
                ToolResult(toolName = tool.name, success = false, result = StringResultData(""), error = "Error reading binary file: ${e.message}")
            }
        }
    }
}
