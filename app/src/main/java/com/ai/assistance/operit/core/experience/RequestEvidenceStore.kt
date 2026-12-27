package com.ai.assistance.operit.core.experience

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.SystemClock
import android.util.Xml
import com.ai.assistance.operit.util.AppLogger
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/** Receipt history belongs on disk, not in SharedPreferences' process-wide resident map. */
internal class RequestEvidenceStore(context: Context, private val namespace: String) {
    private val context = context.applicationContext
    private val lock = locks.computeIfAbsent(this.context.getDatabasePath(DATABASE).absolutePath) { Any() }

    init {
        require(namespace == RECALL || namespace == DIAGNOSTICS)
    }

    fun get(key: String): String? = access { readValue(it, key) }

    /** Point lookups for optional numeric receipts. Never scan or materialize
     * unrelated entries, some of which contain large request diagnostics. */
    fun readNumbers(keys: List<String>): Map<String, Long> = access { db ->
        buildMap<String, Long> {
            keys.chunked(400).forEach { batch ->
                val marks = batch.joinToString(",") { "?" }
                db.rawQuery(
                    "SELECT key, value FROM evidence WHERE namespace = ? AND key IN ($marks) AND length(value) BETWEEN 1 AND 19",
                    (listOf(namespace) + batch).toTypedArray(),
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        cursor.getString(1).toLongOrNull()?.let { value -> this.put(cursor.getString(0), value) }
                    }
                }
            }
        }
    }

    fun put(key: String, value: String) = putAll(mapOf(key to value))

    fun putAll(values: Map<String, String>) = access { db ->
        transaction(db) { values.forEach { (key, value) -> writeValue(db, key, value) } }
    }

    fun update(key: String, change: (String?) -> String) = access { db ->
        transaction(db) { writeValue(db, key, change(readValue(db, key))) }
    }

    fun valuesWithPrefix(prefix: String): List<String> = access { db ->
        // Compare literal UTF-8 prefixes: LIKE treats %/_ as patterns, and TEXT substr
        // counts code points rather than Kotlin's UTF-16 units.
        val keys = db.rawQuery(
            "SELECT CAST(key AS BLOB) FROM evidence WHERE namespace = ? " +
                "AND substr(CAST(key AS BLOB), 1, length(CAST(? AS BLOB))) = CAST(? AS BLOB) ORDER BY rowid",
            arrayOf(namespace, prefix, prefix),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getBlob(0).toString(Charsets.UTF_8)) } }
        keys.map { key -> requireNotNull(readValue(db, key)) }
    }

    private fun <T> access(block: (SQLiteDatabase) -> T): T = synchronized(lock) {
        // A restore can replace the database files. Do not keep an open handle or
        // receipt cache alive between operations, including across activity lifetimes.
        val helper = Helper(context)
        try {
            val db = helper.writableDatabase
            migrate(db)
            block(db)
        } finally {
            helper.close()
        }
    }

    private fun migrate(db: SQLiteDatabase) {
        val migrated = db.rawQuery("SELECT 1 FROM migrations WHERE namespace = ?", arrayOf(namespace))
            .use { it.moveToFirst() }
        if (migrated) return
        val base = File(context.dataDir, "shared_prefs/$namespace.xml")
        val backup = File(base.path + ".bak")
        val source = when {
            backup.exists() -> backup // SharedPreferences treats its backup as the committed file.
            base.exists() -> base
            else -> null
        }
        val started = SystemClock.elapsedRealtime()
        var rows = 0
        transaction(db) {
            if (source != null) source.inputStream().buffered().use { input ->
                val parser = Xml.newPullParser()
                parser.setInput(input, Charsets.UTF_8.name())
                parser.nextTag()
                parser.require(XmlPullParser.START_TAG, null, "map")
                while (parser.nextTag() != XmlPullParser.END_TAG) {
                    parser.require(XmlPullParser.START_TAG, null, "string")
                    val key = requireNotNull(parser.getAttributeValue(null, "name"))
                    // Only one legacy entry is materialized. Calling getSharedPreferences
                    // here would load and retain the entire old history before migration.
                    writeValue(db, key, parser.nextText())
                    rows++
                }
                parser.require(XmlPullParser.END_TAG, null, "map")
                while (parser.next() != XmlPullParser.END_DOCUMENT) {
                    check(parser.eventType == XmlPullParser.TEXT && parser.isWhitespace)
                }
            }
            db.execSQL("INSERT INTO migrations(namespace) VALUES (?)", arrayOf(namespace))
        }
        // Leave the original XML intact. The committed marker prevents re-import;
        // an interrupted migration rolls back both rows and marker for an exact retry.
        AppLogger.i("RequestEvidenceStore", "Migrated namespace=$namespace legacyBytes=${source?.length() ?: 0L} " +
            "rows=$rows elapsedMs=${SystemClock.elapsedRealtime() - started}")
    }

    private fun writeValue(db: SQLiteDatabase, key: String, value: String) {
        val values = ContentValues(1).apply { put("value", value) }
        if (db.update("evidence", values, "namespace = ? AND key = ?", arrayOf(namespace, key)) == 0) {
            db.execSQL("INSERT INTO evidence(namespace, key, value) VALUES (?, ?, ?)", arrayOf(namespace, key, value))
        }
    }

    private fun readValue(db: SQLiteDatabase, key: String): String? {
        val bytes = db.rawQuery("SELECT length(CAST(value AS BLOB)) FROM evidence WHERE namespace = ? AND key = ?",
            arrayOf(namespace, key)).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
            ?: return null
        // A single old receipt can exceed CursorWindow's size. Fetch bounded byte
        // slices and decode incrementally so UTF-8 characters split across slices survive.
        val input = object : InputStream() {
            private var offset = 1L
            private var chunk = ByteArray(0)
            private var position = 0

            private fun availableChunk(): Boolean {
                if (position < chunk.size) return true
                if (offset > bytes) return false
                chunk = db.rawQuery(
                    "SELECT substr(CAST(value AS BLOB), ?, ?) FROM evidence WHERE namespace = ? AND key = ?",
                    arrayOf(offset.toString(), CHUNK_BYTES.toString(), namespace, key),
                ).use { cursor ->
                    check(cursor.moveToFirst()) { "Receipt disappeared during read" }
                    cursor.getBlob(0)
                }
                check(chunk.isNotEmpty()) { "Receipt byte slice was empty" }
                offset += chunk.size
                position = 0
                return true
            }

            override fun read(): Int = if (availableChunk()) chunk[position++].toInt() and 0xff else -1

            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (!availableChunk()) return -1
                val count = minOf(len, chunk.size - position)
                chunk.copyInto(buffer, off, position, position + count)
                position += count
                return count
            }
        }
        return input.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun <T> transaction(db: SQLiteDatabase, block: () -> T): T {
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, DATABASE, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE evidence(namespace TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(namespace, key))")
            db.execSQL("CREATE TABLE migrations(namespace TEXT PRIMARY KEY NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            error("Unsupported request evidence database version: $oldVersion to $newVersion")
        }
    }

    companion object {
        const val RECALL = "request_recall_evidence"
        const val DIAGNOSTICS = "experience_request_diagnostics"
        private const val DATABASE = "request_evidence.sqlite"
        private const val CHUNK_BYTES = 64 * 1024
        private val locks = ConcurrentHashMap<String, Any>()
    }
}
