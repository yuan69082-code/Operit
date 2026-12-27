package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.preferences.ApiPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SafTransferReceiptTest {
    private val authority = "fixture.saf.transfer"
    private fun doc(tree: String, id: String) = "content://$authority/tree/$tree/document/$id"

    private class Provider : ContentProvider() {
        val parents = mutableMapOf<String, String?>("T" to null, "U" to null, "C" to "T", "S" to "T")
        val deletes = mutableListOf<String>()
        var refuseDelete = false
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?) = MatrixCursor(requireNotNull(projection)).apply {
            val id = DocumentsContract.getDocumentId(uri)
            val ids = if (uri.lastPathSegment == "children") parents.filterValues { it == id }.keys else setOf(id)
            for (child in ids) addRow(projection.map { column ->
                when (column) {
                    Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME -> child
                    Document.COLUMN_MIME_TYPE -> if (child == "S") "text/plain" else Document.MIME_TYPE_DIR
                    else -> null
                }
            })
        }
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            check(method == "android:deleteDocument")
            val uri = requireNotNull(extras?.getParcelable<Uri>("uri"))
            val id = DocumentsContract.getDocumentId(uri)
            deletes.add(id)
            if (refuseDelete) throw IllegalStateException("Synthetic provider refused $id")
            check(parents.containsKey(id))
            parents.remove(id)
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
        val provider = Provider()
        provider.attachInfo(context, ProviderInfo().also { it.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        return provider to SafFileSystemTools(context, mock<ApiPreferences>())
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
}
