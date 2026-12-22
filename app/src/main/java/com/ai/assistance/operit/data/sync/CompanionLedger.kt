package com.ai.assistance.operit.data.sync

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.core.util.AtomicFile
import java.io.Closeable
import java.io.File
import java.io.Writer
import org.json.JSONObject

/** Separate from AppDatabase and all chat transactions. A lost ACK can be recognized even
 * after another local edit. A cursor advances only after the corresponding local write. */
internal class CompanionLedger(context: Context, role: String, subject: String) : Closeable {
    private val dir = File(context.filesDir, "companion-cloud/" + signature("$role\u0000$subject")).apply { mkdirs() }
    private val db = SQLiteDatabase.openOrCreateDatabase(File(dir, "progress.sqlite"), null)
    init {
        db.execSQL("CREATE TABLE IF NOT EXISTS head(d TEXT,k TEXT,r INTEGER,h TEXT,PRIMARY KEY(d,k))")
        db.execSQL("CREATE TABLE IF NOT EXISTS sent(d TEXT,k TEXT,h TEXT,wire TEXT,PRIMARY KEY(d,k))")
        db.execSQL("CREATE TABLE IF NOT EXISTS incoming(d TEXT,k TEXT,r INTEGER,packet TEXT NOT NULL,PRIMARY KEY(d,k))")
        db.execSQL("CREATE TABLE IF NOT EXISTS pull(d TEXT PRIMARY KEY,r INTEGER)")
        db.execSQL("CREATE TABLE IF NOT EXISTS copies(d TEXT,k TEXT,h TEXT,created INTEGER,PRIMARY KEY(d,k,h))")
    }

    data class Head(val revision: Long, val hash: String)
    fun head(d: String, k: String): Head =
        db.rawQuery("SELECT r,h FROM head WHERE d=? AND k=?", arrayOf(d,k)).use {
            if (it.moveToFirst()) Head(it.getLong(0),it.getString(1)) else Head(0, "-")
        }
    fun live(d: String) = db.rawQuery("SELECT k FROM head WHERE d=? AND h!='-' UNION SELECT k FROM sent WHERE d=?",
        arrayOf(d,d)).use { c -> buildSet { while(c.moveToNext()) add(c.getString(0)) } }

    fun cursor(d: String) = db.rawQuery("SELECT r FROM pull WHERE d=?", arrayOf(d)).use {
        if (it.moveToFirst()) it.getLong(0) else 0L
    }
    fun advance(d: String, r: Long) = db.execSQL("INSERT OR REPLACE INTO pull VALUES(?,?)", arrayOf(d,r))

    // Persist an extension before advancing the shared wire cursor. Large evidence or
    // an unavailable attachment can then retry without blocking the other modules.
    fun enqueue(d: String, k: String, revision: Long, value: JSONObject) {
        db.execSQL("INSERT OR REPLACE INTO incoming VALUES(?,?,?,?)", arrayOf(d,k,revision,value.toString()))
    }
    fun next(d: String): JSONObject? = db.rawQuery(
        "SELECT k,r,packet FROM incoming WHERE d=? ORDER BY r LIMIT 1",arrayOf(d)).use {
        if (!it.moveToFirst()) null else JSONObject().put("key",it.getString(0))
            .put("revision",it.getLong(1)).put("value",JSONObject(it.getString(2)))
    }
    fun consumed(d: String, revision: Long) {
        db.execSQL("DELETE FROM incoming WHERE d=? AND r=?",arrayOf(d,revision))
    }

    private fun file(hash: String) = AtomicFile(File(dir, "$hash.json"))
    private fun save(hash: String, text: String) {
        val out = file(hash)
        if (out.baseFile.exists()) return
        val stream = out.startWrite()
        try {
            stream.write(text.toByteArray())
            out.finishWrite(stream)
        } catch (error: Throwable) { out.failWrite(stream); throw error }
    }
    private fun mergeable(k: String) = k.startsWith("mail:") || k.startsWith("writing:") ||
        k.startsWith("sealed:") || k == "wallet" || k.startsWith("portable:") || k.startsWith("book:") || k.startsWith("private_time_plan:") || k.startsWith("calendar_repeats:")
    fun ancestor(k: String, head: Head): JSONObject? =
        if (mergeable(k) && head.hash != "-") JSONObject(file(head.hash).readFully().toString(Charsets.UTF_8)) else null

    private fun wire(packet: JSONObject?): String {
        if (packet == null) return "-"
        return signature(packet.getString("owner") + "\u0000" +
            if (packet.has("json")) packet.getString("json") else packet.getString("gzip"))
    }
    fun stage(d: String, k: String, text: String?, packet: JSONObject?) {
        val hash = signature(text)
        if (text != null && mergeable(k)) save(hash, text)
        db.execSQL("INSERT OR REPLACE INTO sent VALUES(?,?,?,?)", arrayOf(d,k,hash,wire(packet)))
    }

    fun acknowledged(d: String, k: String, revision: Long, remote: JSONObject? = null, checkWire: Boolean = false): Boolean {
        val hash = db.rawQuery("SELECT h,wire FROM sent WHERE d=? AND k=?", arrayOf(d,k)).use {
            if (!it.moveToFirst() || (checkWire && it.getString(1) != wire(remote))) return false
            it.getString(0)
        }
        mark(d,k,revision,hash)
        return true
    }

    fun received(d: String, k: String, revision: Long, text: String?) {
        val hash = signature(text)
        if (text != null && mergeable(k)) save(hash, text)
        mark(d,k,revision,hash)
    }
    private fun mark(d: String, k: String, revision: Long, hash: String) {
        val old = if (mergeable(k)) head(d,k).hash else "-"
        db.beginTransaction()
        try {
            db.execSQL("INSERT OR REPLACE INTO head VALUES(?,?,?,?)", arrayOf(d,k,revision,hash))
            db.execSQL("DELETE FROM sent WHERE d=? AND k=?", arrayOf(d,k))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (old != "-" && old != hash && !db.rawQuery(
                "SELECT 1 FROM copies WHERE h=? UNION SELECT 1 FROM head WHERE h=? UNION SELECT 1 FROM sent WHERE h=? LIMIT 1",
                arrayOf(old,old,old)).use { it.moveToFirst() }) file(old).delete()
    }
    fun preserve(d: String, k: String, text: String?) {
        val hash = signature(text)
        if (text != null) save(hash, text)
        db.execSQL("INSERT OR IGNORE INTO copies VALUES(?,?,?,?)", arrayOf(d,k,hash,System.currentTimeMillis()))
    }
    fun copies() = db.rawQuery("SELECT count(*) FROM copies", null).use { it.moveToFirst(); it.getInt(0) }
    fun export(writer: Writer) {
        db.rawQuery("SELECT d,k,h,created FROM copies WHERE d NOT IN ('private','mind','calls','diagnostics') ORDER BY created", null).use { c ->
            while (c.moveToNext()) {
                val hash = c.getString(2)
                val value = if (hash == "-") JSONObject.NULL else JSONObject(file(hash).readFully().toString(Charsets.UTF_8))
                writer.write(JSONObject().put("kind",c.getString(0)).put("key",c.getString(1))
                    .put("created",c.getLong(3)).put("payload",value).toString() + "\n")
            }
        }
    }

    override fun close() = db.close()
}
