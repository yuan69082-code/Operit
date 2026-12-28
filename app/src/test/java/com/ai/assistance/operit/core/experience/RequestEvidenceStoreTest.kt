package com.ai.assistance.operit.core.experience

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.util.Xml
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(OperitStorageTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class RequestEvidenceStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun context(root: File) = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getApplicationContext(): Context = this
        override fun getDataDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, "databases/$name").also { it.parentFile!!.mkdirs() }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            throw AssertionError("Receipt storage must not instantiate SharedPreferences: $name")
    }

    private fun legacy(context: Context, namespace: String, entries: Map<String, String>, backup: Boolean = false): File {
        val file = File(context.dataDir, "shared_prefs/$namespace.xml" + if (backup) ".bak" else "")
        file.parentFile!!.mkdirs()
        file.outputStream().buffered().use { output ->
            val xml = Xml.newSerializer()
            xml.setOutput(output, "UTF-8")
            xml.startDocument("UTF-8", true)
            xml.startTag(null, "map")
            entries.forEach { (key, value) ->
                xml.startTag(null, "string").attribute(null, "name", key).text(value).endTag(null, "string")
            }
            xml.endTag(null, "map")
            xml.endDocument()
        }
        return file
    }

    private fun count(context: Context, table: String, namespace: String): Int {
        val db = SQLiteDatabase.openDatabase(context.getDatabasePath("request_evidence.sqlite").path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            return db.rawQuery("SELECT count(*) FROM $table WHERE namespace = ?", arrayOf(namespace))
                .use { it.moveToFirst(); it.getInt(0) }
        } finally { db.close() }
    }

    @Test fun numericReceiptsStayBoundedAcrossBatchesAndNamespaces() {
        val context = context(temporary.newFolder())
        val store = RequestEvidenceStore(context, RequestEvidenceStore.DIAGNOSTICS)
        val rows = (0..404).associate { "write-$it" to it.toString() }
        store.putAll(rows + mapOf("non-number" to "none", "large" to "9".repeat(5000)))
        RequestEvidenceStore(context, RequestEvidenceStore.RECALL).put("write-0", "123")
        assertEquals(rows.mapValues { it.value.toLong() },
            store.readNumbers(rows.keys.toList() + listOf("missing", "large", "non-number")))
        assertTrue(store.readNumbers(emptyList()).isEmpty())
    }

    @Test fun committedBackupWinsAndReopenedStoreNeverImportsOverNewRecords() {
        val context = context(temporary.newFolder())
        val namespace = RequestEvidenceStore.RECALL
        val base = legacy(context, namespace, mapOf("chat:1:role" to "interrupted write", "uncommitted" to "absent"))
        val original = "原文 🪶\n<&> \"quoted\""
        val backup = legacy(context, namespace, linkedMapOf("chat:1:role" to original, "empty" to ""), backup = true)
        val baseBytes = base.readBytes()
        val backupBytes = backup.readBytes()

        val store = RequestEvidenceStore(context, namespace)
        assertEquals(original, store.get("chat:1:role"))
        assertEquals("", store.get("empty"))
        assertNull(store.get("uncommitted"))
        assertEquals(2, count(context, "evidence", namespace))
        assertEquals(1, count(context, "migrations", namespace))
        assertArrayEquals(baseBytes, base.readBytes())
        assertArrayEquals(backupBytes, backup.readBytes())

        store.put("chat:1:role", "new committed receipt")
        backup.writeText("not XML anymore")
        assertEquals("new committed receipt", RequestEvidenceStore(context, namespace).get("chat:1:role"))
        assertEquals(2, count(context, "evidence", namespace))
    }

    @Test fun failedImportRollsBackRowsAndMarkerBeforeExactRetry() {
        val context = context(temporary.newFolder())
        val namespace = RequestEvidenceStore.RECALL
        RequestEvidenceStore(context, RequestEvidenceStore.DIAGNOSTICS).put("active:chat:role", "chat:1:role")
        val file = legacy(context, namespace, emptyMap())
        file.writeText("<map><string name=\"first\">valid first row</string><string name=\"broken\">unfinished")
        val store = RequestEvidenceStore(context, namespace)
        try {
            store.get("first")
            fail("Malformed legacy XML must not be marked migrated")
        } catch (_: org.xmlpull.v1.XmlPullParserException) { }
        assertEquals(0, count(context, "evidence", namespace))
        assertEquals(0, count(context, "migrations", namespace))
        assertEquals("chat:1:role", RequestEvidenceStore(context, RequestEvidenceStore.DIAGNOSTICS).get("active:chat:role"))

        legacy(context, namespace, linkedMapOf("first" to "valid first row", "second" to "restored second row"))
        assertEquals("valid first row", store.get("first"))
        assertEquals("restored second row", store.get("second"))
        assertEquals(2, count(context, "evidence", namespace))
        assertEquals(1, count(context, "migrations", namespace))
    }

    @Test fun prefixQueriesAreLiteralUnicodeAwareAndNamespaceIsolated() {
        val context = context(temporary.newFolder())
        val store = RequestEvidenceStore(context, RequestEvidenceStore.RECALL)
        val prefix = "chat🪶%_:19:"
        store.putAll(linkedMapOf(prefix + "role-a" to "first", prefix + "role-b" to "second",
            "chat🪶XX:19:role" to "wildcard lookalike", "chat🪶%_:190:role" to "other timestamp",
            "other:$prefix" to "suffix only", "nul\u0000:role" to "nul key"))
        RequestEvidenceStore(context, RequestEvidenceStore.DIAGNOSTICS).put(prefix + "role-a", "other namespace")
        assertEquals(listOf("first", "second"), store.valuesWithPrefix(prefix))
        assertEquals(listOf("nul key"), store.valuesWithPrefix("nul\u0000:"))
        assertTrue(store.valuesWithPrefix("missing:").isEmpty())
        assertNull(store.get("missing"))
        store.put(prefix + "role-a", "updated")
        assertEquals(listOf("updated", "second"), store.valuesWithPrefix(prefix))
    }

    @Test fun malformedDiagnosticHistoryDoesNotStopCallerAndCanBeRetriedIntact() {
        val context = context(temporary.newFolder())
        val namespace = RequestEvidenceStore.DIAGNOSTICS
        val file = legacy(context, namespace, emptyMap())
        file.writeText("<map><string name=\"active:chat:role\">chat:1:role</string><string name=\"broken\">unfinished")
        val originalBytes = file.readBytes()
        val trace = RequestDiagnostics(context)

        assertNull(trace.active("chat", "role"))
        RequestDiagnostics.append(context, "chat", "during failure", "must not abort the caller")
        assertArrayEquals(originalBytes, file.readBytes())
        assertEquals(0, count(context, "evidence", namespace))
        assertEquals(0, count(context, "migrations", namespace))

        legacy(context, namespace, linkedMapOf("active:chat:role" to "chat:1:role",
            "chat:1:role" to "{\"role\":\"role\",\"events\":[]}"))
        assertEquals("chat:1:role", trace.active("chat", "role"))
        RequestDiagnostics.append(context, "chat", "after repair", "new event")
        val saved = org.json.JSONObject(requireNotNull(RequestEvidenceStore(context, namespace).get("chat:1:role")))
        val events = saved.getJSONArray("events")
        assertEquals(1, events.length())
        assertEquals("after repair", events.getJSONObject(0).getString("stage"))
        assertEquals("new event", events.getJSONObject(0).getString("detail"))
        assertEquals(1, count(context, "migrations", namespace))
    }

    @Test fun largeMigratedReceiptAndSplitUtf8CharactersSurviveBoundedCursorReads() {
        val context = context(temporary.newFolder())
        // The first emoji straddles the 64 KiB byte-slice boundary; the row exceeds
        // Android's ordinary CursorWindow and must never be fetched as one column.
        val original = "a".repeat(65535) + "🪶中".repeat(350000)
        assertTrue(original.toByteArray(Charsets.UTF_8).size > 2 * 1024 * 1024)
        legacy(context, RequestEvidenceStore.RECALL, mapOf("large:receipt" to original))
        val store = RequestEvidenceStore(context, RequestEvidenceStore.RECALL)
        assertEquals(original, store.get("large:receipt"))
        val updated = original + "\u0000尾🪶"
        store.update("large:receipt") { current -> requireNotNull(current) + "\u0000尾🪶" }
        assertEquals(updated, RequestEvidenceStore(context, RequestEvidenceStore.RECALL).get("large:receipt"))
        assertEquals(listOf(updated), store.valuesWithPrefix("large:"))
    }

    @Test fun nextOperationReadsReplacedSnapshotDatabaseInsteadOfKeepingOldHandle() {
        val context = context(temporary.newFolder())
        val store = RequestEvidenceStore(context, RequestEvidenceStore.RECALL)
        store.put("chat:1:role", "snapshot")
        val database = context.getDatabasePath("request_evidence.sqlite")
        val snapshot = temporary.newFile("snapshot.sqlite")
        database.copyTo(snapshot, overwrite = true)
        store.put("chat:1:role", "later value")
        snapshot.copyTo(database, overwrite = true)
        assertEquals("snapshot", store.get("chat:1:role"))
    }
}
