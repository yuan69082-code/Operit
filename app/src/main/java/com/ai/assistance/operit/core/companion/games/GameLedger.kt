package com.ai.assistance.operit.core.companion.games

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/** A role-scoped append-only log. Replay selects the recorded state instead
 * of running a random draw again. Raw states stay behind the seat projection. */
internal class GameLedger private constructor(context: Context) :
    SQLiteOpenHelper(context, "companion_games.db", null, 1) {
    companion object {
        @Volatile private var instance: GameLedger? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: GameLedger(context.applicationContext).also { instance = it }
        }
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE events(scope TEXT,seq INTEGER,match TEXT,step INTEGER,
            state TEXT NOT NULL,event TEXT NOT NULL,public_text TEXT,owner INTEGER,command TEXT,
            PRIMARY KEY(scope,seq))""")
        db.execSQL("CREATE INDEX by_match ON events(scope,match,seq)")
        db.execSQL("""CREATE TABLE games(scope TEXT,match TEXT,seq INTEGER,title TEXT,status TEXT,result TEXT,
            at INTEGER,PRIMARY KEY(scope,match))""")
        db.execSQL("CREATE INDEX by_last ON games(scope,seq)")
        db.execSQL("CREATE TABLE experiences(scope TEXT,seq INTEGER,PRIMARY KEY(scope,seq))")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("需要迁移对局存档")
    fun current(scope: String): JSONObject = readableDatabase.rawQuery(
        "SELECT state FROM events WHERE scope=? ORDER BY seq DESC LIMIT 1", arrayOf(scope)
    ).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else GameRound.empty() }

    fun snapshot(scope: String, seq: Long): JSONObject = readableDatabase.rawQuery(
        "SELECT state FROM events WHERE scope=? AND seq=?", arrayOf(scope,seq.toString())
    ).use { require(it.moveToFirst()) { "对局记录尚未同步" }; JSONObject(it.getString(0)) }

    fun append(scope: String, packets: JSONArray) {
        if (packets.length() == 0) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            var last = current(scope)
            for (i in 0 until packets.length()) {
                val p = packets.getJSONObject(i)
                val s = p.getJSONObject("state")
                val event = p.getJSONObject("event")
                val seq = s.getLong("revision")
                val id = s.getString("id")
                require(seq == last.getLong("revision") + 1 && seq == event.getLong("seq")) { "对局进度不连续，请同步" }
                require(id.isEmpty() || s.getString("kind") in GameRound.catalog) { "请升级游戏屋后继续同步" }
                val status = s.getString("status")
                db.execSQL("INSERT INTO events VALUES(?,?,?,?,?,?,?,?,?)", arrayOf(scope,seq,id,event.getInt("step"),
                    s.toString(),event.toString(),event.getString("text"),event.getInt("actor"),event.optString("command","")))
                if (id.isNotBlank()) {
                    db.execSQL("INSERT OR REPLACE INTO games VALUES(?,?,?,?,?,?,?)",arrayOf(scope,id,seq,
                        s.getString("title"),status,s.getString("result"),s.getLong("at")))
                    if (status == "ended" && last.getString("status") != "ended" && s.has("position"))
                        db.execSQL("INSERT INTO experiences VALUES(?,?)",arrayOf(scope,seq))
                }
                last = s
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun nextExperience(scope: String): Long? = readableDatabase.rawQuery(
        "SELECT seq FROM experiences WHERE scope=? ORDER BY seq LIMIT 1",arrayOf(scope)
    ).use { if (it.moveToFirst()) it.getLong(0) else null }
    fun acknowledged(scope: String, seq: Long) =
        writableDatabase.execSQL("DELETE FROM experiences WHERE scope=? AND seq=?",arrayOf(scope,seq))

    fun archives(scope: String, offset: Int): JSONObject {
        require(offset >= 0)
        val rows = JSONArray()
        readableDatabase.rawQuery("SELECT match,title,status,result,at FROM games WHERE scope=? ORDER BY seq DESC LIMIT 21 OFFSET ?",
            arrayOf(scope,offset.toString())).use { c ->
            while (c.moveToNext()) rows.put(JSONObject().put("id",c.getString(0)).put("title",c.getString(1))
                .put("status",c.getString(2)).put("result",c.getString(3)).put("at",c.getLong(4)))
        }
        return page(rows,20)
    }

    private fun page(rows: JSONArray, limit: Int): JSONObject {
        val more = rows.length() > limit
        if (more) rows.remove(limit)
        return JSONObject().put("rows",rows).put("more",more)
    }

    fun records(scope: String, id: String, seat: Int, offset: Int, query: String, through: Long = Long.MAX_VALUE,
                limit: Int = 20, recent: Boolean = false): JSONObject {
        // Seat -1 is a public tool receipt. It never owns a private command.
        require(seat in -1..1 && offset >= 0 && query.length <= 120 && limit in 1..24)
        if (id.isBlank()) return page(JSONArray(),limit)
        val args = mutableListOf(scope,id,through.toString())
        val filter = when {
            query.isEmpty() -> ""
            query.matches(Regex("#[0-9]+")) -> { args.add(query.substring(1)); " AND step=?" }
            else -> {
                // Never reveal hidden commands via search counts.
                args.addAll(listOf(query,seat.toString(),query))
                " AND (instr(public_text,?)>0 OR (owner=? AND instr(command,?)>0))"
            }
        }
        val rows = JSONArray()
        args.add(offset.toString())
        readableDatabase.rawQuery("SELECT event FROM events WHERE scope=? AND match=? AND seq<=? AND public_text<>''" +
            filter + " ORDER BY seq DESC LIMIT ${limit+1} OFFSET ?",args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val event = JSONObject(c.getString(0))
                val command = event.remove("command") as? String
                if (seat >= 0 && seat == event.getInt("actor") && !command.isNullOrEmpty() && event.getString("text") != command &&
                    !(recent && command.startsWith("画 ") && command.length > 200))
                    event.put("text",event.getString("text")+"\n自己的操作 · "+command)
                rows.put(event)
            }
        }
        val result = page(rows,limit)
        if (recent) result.put("rows",JSONArray((rows.length()-1 downTo 0).map { rows.getJSONObject(it) }))
        return result
    }
}
