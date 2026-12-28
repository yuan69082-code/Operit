package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.DirectoryListingData
import com.ai.assistance.operit.core.tools.ToolInputs
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.preferences.ApiPreferences
import java.io.File
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowParcelFileDescriptor

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SafTransferReceiptTest {
    private val authority = "fixture.saf.transfer"
    private fun doc(tree: String, id: String) = "content://$authority/tree/$tree/document/$id"

    @get:Rule val temp = TemporaryFolder()

    private class Provider(val dir: File) : ContentProvider() {
        val parents = mutableMapOf<String, String?>("T" to null, "U" to null, "C" to "T", "S" to "T")
        val deletes = mutableListOf<String>()
        val names = mutableMapOf<String, String>()
        val bytes = mutableMapOf<String, File>()
        val reportedSizes = mutableMapOf<String, Long?>()
        val listViews = mutableMapOf<String, List<Bundle>>()
        val listCount = mutableMapOf<String, Int>()
        val opaqueReads = mutableSetOf<String>()
        val outputs = mutableListOf<String>()
        val created = mutableListOf<String>()
        var refuseDelete = false
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?) = MatrixCursor(requireNotNull(projection)).apply {
            val id = DocumentsContract.getDocumentId(uri)
            val listing = uri.lastPathSegment == "children"
            if (listing) {
                val count = listCount.getOrDefault(id, 0)
                listCount[id] = count + 1
                val views = listViews[id]
                val status = views?.getOrNull(count) ?: views?.lastOrNull()
                if (status != null && !status.isEmpty) {
                    setExtras(status)
                    return@apply
                }
            }
            val ids = if (listing) parents.filterValues { it == id }.keys else setOf(id)
            for (child in ids) addRow(projection.map { column ->
                when (column) {
                    Document.COLUMN_DOCUMENT_ID -> child
                    Document.COLUMN_DISPLAY_NAME -> names[child] ?: child
                    Document.COLUMN_MIME_TYPE -> if (child == "S" || child in bytes) "text/plain" else Document.MIME_TYPE_DIR
                    Document.COLUMN_SIZE -> if (child in reportedSizes) reportedSizes[child] else bytes[child]?.length()
                    else -> null
                }
            })
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val id = DocumentsContract.getDocumentId(uri)
            if ('w' in mode) outputs.add(id)
            if (id in opaqueReads && mode == "r") {
                val prefix = File(dir, "$id-prefix").apply { writeBytes(bytes.getValue(id).readBytes().copyOf(3)) }
                return ParcelFileDescriptor.open(prefix, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            return ParcelFileDescriptor.open(bytes.getValue(id), ParcelFileDescriptor.parseMode(mode))
        }
        fun file(id: String, parent: String, name: String, content: ByteArray) {
            parents[id] = parent
            names[id] = name
            bytes[id] = File(dir, id).apply { writeBytes(content) }
        }
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            val params = requireNotNull(extras)
            val uri = requireNotNull(params.getParcelable<Uri>("uri"))
            val id = DocumentsContract.getDocumentId(uri)
            if (method == "android:createDocument") {
                val child = "new-${created.size}"
                created.add(child)
                file(child, id, requireNotNull(params.getString(Document.COLUMN_DISPLAY_NAME)), byteArrayOf())
                return Bundle().apply { putParcelable("uri", DocumentsContract.buildDocumentUriUsingTree(uri, child)) }
            }
            check(method == "android:deleteDocument")
            deletes.add(id)
            if (refuseDelete) throw IllegalStateException("Synthetic provider refused $id")
            check(parents.containsKey(id))
            fun removeTree(target: String) {
                parents.filterValues { it == target }.keys.forEach(::removeTree)
                parents.remove(target)
            }
            removeTree(id)
            return Bundle()
        }
        override fun getType(uri: Uri): String? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) =
            error("DocumentsProvider mutations must use the document API")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) =
            error("unexpected update")
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("unexpected insert")
    }

    private fun setup(): Pair<Provider, SafFileSystemTools> {
        val context: Context = RuntimeEnvironment.getApplication()
        val provider = Provider(temp.root)
        provider.attachInfo(context, ProviderInfo().also { it.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val prefs = mock<ApiPreferences>()
        whenever(prefs.safBookmarksFlow).thenReturn(flowOf(listOf(ApiPreferences.SafBookmark("content://$authority/tree/T", "sample"))))
        return provider to SafFileSystemTools(context, prefs)
    }

    @Test fun movingAnEmptyChildNeverDeletesItsGrantRoot() = runBlocking {
        val (provider, fs) = setup()
        val action = AITool("move_file", listOf(ToolParameter("source", doc("T","C")), ToolParameter("destination", doc("U","U"))))
        val result = fs.moveFile(action)
        assertTrue(result.error, result.success)
        assertEquals(listOf("C"), provider.deletes)
        assertEquals(setOf("T","S","U"), provider.parents.keys)
    }

    @Test fun failedSourceRemovalRetainsBothDirectoriesAndReportsTheCopyPhase() = runBlocking {
        val (provider, fs) = setup()
        provider.refuseDelete = true
        val result = fs.moveFile(AITool("move_file", listOf(ToolParameter("source", doc("T","C")),
            ToolParameter("destination", doc("U","U")))))
        assertFalse(result.success)
        assertEquals("partial", result.executionStatus)
        assertEquals(listOf("C"), provider.deletes)
        assertEquals(setOf("T","S","U","C"), provider.parents.keys)
    }

    @Test fun missingDeletePathAndExistingCreateOnlyDocumentMakeNoMutation() = runBlocking {
        val (provider, fs) = setup()
        assertFalse(fs.deleteFile(AITool("delete_file")).success)
        val result = fs.writeFile(AITool("write_file", listOf(ToolParameter("path", doc("T","S")),
            ToolParameter("create_only", "true"), ToolParameter("content", ""))))
        assertFalse(result.success)
        assertTrue(provider.deletes.isEmpty())
        assertEquals(setOf("T","S","U","C"), provider.parents.keys)
    }

    private fun action(name: String, vararg fields: Pair<String, String>) =
        AITool(name, fields.map { ToolParameter(it.first, it.second) })

    @Test fun incompleteDirectoryResultsCannotAuthorizeMovingOrDeletingHiddenChildren() = runBlocking {
        val original = "fixture-15-byte".toByteArray()
        for (status in listOf(Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) },
            Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "offline") })) {
            val (provider, fs) = setup()
            provider.file("F", "C", "keep.txt", original)
            provider.listViews["C"] = listOf(status)
            assertFalse(fs.moveFile(action("move_file", "source" to doc("T", "C"), "destination" to doc("U", "U"))).success)
            for (recursive in listOf("false", "true")) {
                assertFalse(fs.deleteFile(action("delete_file", "path" to doc("T", "C"), "recursive" to recursive)).success)
            }
            assertTrue(provider.deletes.isEmpty())
            assertTrue(provider.created.isEmpty())
            assertEquals("C", provider.parents["F"])
            assertArrayEquals(original, provider.bytes.getValue("F").readBytes())
        }
    }

    @Test fun incompleteFinalRecheckPreservesTheDirectory() = runBlocking {
        val (provider, fs) = setup()
        provider.listViews["C"] = listOf(Bundle(), Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) })
        val result = fs.deleteFile(action("delete_file", "path" to doc("T", "C")))
        assertFalse(result.success)
        assertTrue("C" in provider.parents)
        assertTrue(provider.deletes.isEmpty())
    }

    @Test fun loadingBeforeRecursiveRemovalKeepsPreviouslyListedChildren() = runBlocking {
        val (provider, fs) = setup()
        val original = "fixture-15-byte".toByteArray()
        provider.file("F", "C", "keep.txt", original)
        provider.listViews["C"] = listOf(Bundle(), Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) })
        val result = fs.deleteFile(action("delete_file", "path" to doc("T", "C"), "recursive" to "true"))
        assertFalse(result.success)
        assertTrue(provider.deletes.isEmpty())
        assertEquals("C", provider.parents["F"])
        assertArrayEquals(original, provider.bytes.getValue("F").readBytes())
    }

    @Test fun ambiguousAncestorRequiresAnExplicitDocumentId() = runBlocking {
        val (provider, fs) = setup()
        provider.parents["D"] = "T"
        provider.names["D"] = "C"
        val original = "fixture-15-byte".toByteArray()
        provider.file("F", "C", "keep.txt", original)
        provider.file("G", "D", "keep.txt", original)
        assertFalse(fs.deleteFile(action("delete_file", "path" to "/C/keep.txt", "environment" to "repo:sample")).success)
        assertFalse(fs.moveFile(action("move_file", "source" to "/C/keep.txt", "destination" to "/new.txt",
            "environment" to "repo:sample")).success)
        assertTrue(provider.deletes.isEmpty())
        assertTrue(provider.created.isEmpty())
        assertTrue(provider.outputs.isEmpty())
        assertTrue(fs.deleteFile(action("delete_file", "path" to doc("T", "G"))).success)
        assertEquals(listOf("G"), provider.deletes)
        assertArrayEquals(original, provider.bytes.getValue("F").readBytes())
    }

    @Test fun knownLengthMismatchRetainsSourceAndPreservesExistingDestination() = runBlocking {
        val (provider, fs) = setup()
        provider.file("F", "C", "keep.txt", byteArrayOf(1, 2, 3))
        provider.reportedSizes["F"] = 15
        val previous = "previous".toByteArray()
        provider.file("B", "U", "out.txt", previous)
        val existing = fs.moveFile(action("move_file", "source" to doc("T", "F"), "destination" to doc("U", "B")))
        assertFalse(existing.success)
        assertTrue(provider.outputs.isEmpty())
        assertArrayEquals(previous, provider.bytes.getValue("B").readBytes())
        val directory = fs.moveFile(action("move_file", "source" to doc("T", "C"), "destination" to doc("U", "U")))
        assertFalse(directory.success)
        assertEquals("partial", directory.executionStatus)
        assertTrue(provider.deletes.isEmpty())
        assertEquals("C", provider.parents["F"])
    }

    @Test fun duplicatePayloadsLeaveTheDocumentUnopened() = runBlocking {
        val (provider, fs) = setup()
        val original = "fixture-15-byte".toByteArray()
        provider.file("S", "T", "same.txt", original)
        val path = "path" to doc("T", "S")
        assertFalse(fs.writeFile(action("write_file", path, "content" to "", "content" to "other")).success)
        assertFalse(fs.writeFileBinary(action("write_file_binary", path, "base64Content" to "", "base64Content" to "QQ==")).success)
        assertTrue(provider.outputs.isEmpty())
        assertArrayEquals(original, provider.bytes.getValue("S").readBytes())
    }

    @Test fun blankEndpointOverridesKeepTheMixedLocalAndRepositoryRoute() = runBlocking {
        val (provider, fs) = setup()
        val original = "fixture-15-byte".toByteArray()
        provider.file("F", "C", "keep.txt", original)
        val target = File(temp.root, "target")
        val result = fs.copyFile(action("copy_file", "source" to doc("T", "F"), "destination" to target.absolutePath,
            "environment" to "repo:sample", "source_environment" to " "))
        assertTrue(result.error, result.success)
        assertArrayEquals(original, target.readBytes())
        assertTrue(provider.deletes.isEmpty())
    }

    @Test fun nullableSizeWithVerifiableDescriptorStillAllowsACompleteMove() = runBlocking {
        val (provider, fs) = setup()
        val original = "fixture-15-byte".toByteArray()
        provider.file("F", "C", "keep.txt", original)
        provider.reportedSizes["F"] = null
        provider.file("B", "U", "out.txt", byteArrayOf())
        val result = fs.moveFile(action("move_file", "source" to doc("T", "F"), "destination" to doc("U", "B")))
        assertTrue(result.error, result.success)
        assertArrayEquals(original, provider.bytes.getValue("B").readBytes())
        assertEquals(listOf("F"), provider.deletes)
    }

    // ContentResolver wraps the provider's descriptor. Robolectric 4.14.1 reads the
    // backing file length on that wrapper, even for a pipe. Model non-seekable
    // streams at the consumer boundary for this test only. The other test above
    // still exercises a regular file with a verifiable descriptor.
    @Implements(ParcelFileDescriptor::class)
    class PipeDescriptor : ShadowParcelFileDescriptor() {
        companion object {
            // The resolver's inner descriptor may use the base shadow. A static
            // mapping avoids casting that receiver to PipeDescriptor.
            @JvmStatic
            @Implementation(methodName = "getStatSize")
            fun unknownSize(): Long = -1L
        }
    }

    @Config(shadows = [PipeDescriptor::class])
    @Test fun opaqueEarlyEofPreventsSingleAndWholeDirectoryMovesBeforeAnyMutation() = runBlocking {
        val original = "fixture-15-byte".toByteArray()
        val previous = "previous".toByteArray()
        for (directory in listOf(false, true)) {
            val (provider, fs) = setup()
            provider.file("E", "C", "first.txt", original)
            provider.file("F", "C", "keep.txt", original)
            provider.file("B", "U", "out.txt", previous)
            provider.reportedSizes["F"] = null
            provider.opaqueReads.add("F")
            val resolver = RuntimeEnvironment.getApplication().contentResolver
            val source = Uri.parse(doc("T", "F"))
            assertEquals(-1L, requireNotNull(resolver.openFileDescriptor(source, "r")).use { it.statSize })
            assertArrayEquals(original.copyOf(3), requireNotNull(resolver.openInputStream(source)).use { it.readBytes() })
            val result = fs.moveFile(action("move_file", "source" to doc("T", if (directory) "C" else "F"),
                "destination" to doc("U", if (directory) "U" else "B")))
            assertFalse("directory=$directory, result=$result", result.success)
            assertTrue(result.error, result.error.orEmpty().contains("keep.txt"))
            assertEquals(false, (result.result as com.ai.assistance.operit.core.tools.FileOperationData).changed)
            assertTrue(provider.deletes.isEmpty())
            assertTrue(provider.outputs.isEmpty())
            assertTrue(provider.created.isEmpty())
            assertArrayEquals(previous, provider.bytes.getValue("B").readBytes())
            assertArrayEquals(original, provider.bytes.getValue("F").readBytes())
        }
    }

    @Test fun unconfirmedDestinationLengthPreservesTheSourceAndReportsPartialCopy() = runBlocking {
        val (provider, fs) = setup()
        val original = "fixture-15-byte".toByteArray()
        provider.file("F", "C", "keep.txt", original)
        provider.file("B", "U", "out.txt", byteArrayOf())
        provider.reportedSizes["B"] = 3L
        val result = fs.moveFile(action("move_file", "source" to doc("T", "F"), "destination" to doc("U", "B")))
        assertFalse(result.success)
        assertEquals("partial", result.executionStatus)
        assertTrue(provider.deletes.isEmpty())
        assertEquals(listOf("B"), provider.outputs)
        assertArrayEquals(original, provider.bytes.getValue("F").readBytes())
    }

    @Test fun aReplacedOrRemovedDocumentIsNeverOpenedOrRecreatedByAnOldEditor() = runBlocking {
        val (provider, fs) = setup()
        val keep = "KEEP-0123456789".toByteArray()
        val env = "environment" to "repo:sample"
        val path = "path" to "/same.txt"
        provider.file("F", "T", "same.txt", keep)
        suspend fun marker(): String {
            val listing = fs.listFiles(action("list_files", env, "path" to "/")).result as DirectoryListingData
            return requireNotNull(listing.entries.single { it.name == "same.txt" }.safSource)
        }
        val original = marker()
        val save = action("write_file", env, path, "content" to "draft", ToolInputs.WORKSPACE_SAF_SOURCE to original)
        provider.names["F"] = "renamed.txt"
        assertFalse(fs.writeFile(save).success)
        assertTrue(provider.created.isEmpty())
        provider.file("G", "T", "same.txt", keep)
        assertFalse(fs.writeFile(save).success)
        assertTrue(provider.outputs.isEmpty())
        assertArrayEquals(keep, provider.bytes.getValue("F").readBytes())
        assertArrayEquals(keep, provider.bytes.getValue("G").readBytes())
        val current = marker()
        assertNotEquals(original, current)
        assertTrue(fs.writeFile(action("write_file", env, path, "content" to "", ToolInputs.WORKSPACE_SAF_SOURCE to current)).success)
        assertEquals(listOf("G"), provider.outputs)
        assertEquals(0L, provider.bytes.getValue("G").length())
    }
}
