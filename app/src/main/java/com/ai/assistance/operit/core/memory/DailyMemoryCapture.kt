package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.AppDatabase
import org.json.JSONObject

/** Triggers persist only pointers, inside the original message transaction. No
 * model or whole-message copy runs on the chat save path. */
internal class DailyMemoryCapture(private val db: SupportSQLiteDatabase) {
    constructor(context: Context) : this(AppDatabase.getDatabase(context).openHelper.writableDatabase)
    companion object {
        private const val CHUNK_POINTS = 2960
        private const val CLOCK = "CAST(strftime('%s','now') AS INTEGER)*1000"
        fun install(db: SupportSQLiteDatabase) {
            // Also support an interrupted development upgrade: auxiliary columns
            // are additive and do not alter Room's established entity schema.
            fun add(table: String, columns: Map<String, String>) {
                val existing = db.query("PRAGMA table_info($table)").use { c -> buildSet {
                    while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("name")))
                } }
                columns.filterKeys { it !in existing }.forEach { (key, type) -> db.execSQL("ALTER TABLE $table ADD COLUMN $key $type") }
            }
            add("dm_config", mapOf("source_floor" to "INTEGER NOT NULL DEFAULT 0", "legacy_profile" to "TEXT NOT NULL DEFAULT ''"))
            add("dm_dirty", mapOf("captured" to "INTEGER NOT NULL DEFAULT 0", "position" to "INTEGER NOT NULL DEFAULT 0", "parser" to "TEXT NOT NULL DEFAULT ''", "retry_at" to "INTEGER NOT NULL DEFAULT 0", "error" to "TEXT NOT NULL DEFAULT ''"))
            db.execSQL("CREATE INDEX IF NOT EXISTS dm_dirty_queue ON dm_dirty(actor,retry_at,changed,message) WHERE captured<generation")
            for ((name, event, table, condition, selection) in listOf(
                listOf("insert", "INSERT", "messages", "1", "m.messageId=NEW.messageId"),
                listOf("update", "UPDATE OF content,selectedVariantIndex,timestamp,completedAt", "messages",
                    "OLD.content IS NOT NEW.content OR OLD.selectedVariantIndex IS NOT NEW.selectedVariantIndex OR OLD.timestamp IS NOT NEW.timestamp", "m.messageId=NEW.messageId"),
                listOf("variant_insert", "INSERT", "message_variants", "1", "m.chatId=NEW.chatId AND m.timestamp=NEW.messageTimestamp AND m.selectedVariantIndex=NEW.variantIndex"),
                listOf("variant_update", "UPDATE OF content", "message_variants", "OLD.content IS NOT NEW.content", "m.chatId=NEW.chatId AND m.timestamp=NEW.messageTimestamp AND m.selectedVariantIndex=NEW.variantIndex")
            )) {
                val selected = "SELECT m.messageId FROM messages m JOIN chats h ON h.id=m.chatId JOIN dm_config c ON c.actor=h.characterCardId WHERE $selection AND c.enabled=1 AND h.characterGroupId IS NULL AND m.sender IN ('user','ai','assistant') AND m.displayMode='NORMAL' AND m.timestamp>=c.source_floor"
                db.execSQL("""CREATE TRIGGER IF NOT EXISTS dm_capture_$name AFTER $event ON $table WHEN $condition BEGIN
                    UPDATE dm_dirty SET generation=generation+1,changed=$CLOCK,position=0,parser='',retry_at=0,error=''
                      WHERE message IN ($selected) AND actor=(SELECT characterCardId FROM chats WHERE id=(SELECT chatId FROM messages WHERE messageId=dm_dirty.message));
                    INSERT INTO dm_dirty(actor,message,generation,changed)
                      SELECT h.characterCardId,m.messageId,1,$CLOCK FROM messages m JOIN chats h ON h.id=m.chatId
                      WHERE m.messageId IN ($selected) AND NOT EXISTS(SELECT 1 FROM dm_dirty d WHERE d.actor=h.characterCardId AND d.message=m.messageId);
                    END""")
            }
            db.execSQL("CREATE TRIGGER IF NOT EXISTS dm_capture_delete AFTER DELETE ON messages BEGIN DELETE FROM dm_dirty WHERE message=OLD.messageId; END")
        }
    }
    private val store = DailyMemoryStore(db)
    fun seed(actor: String, floor: Long, now: Long) {
        db.execSQL("""INSERT INTO dm_dirty(actor,message,generation,changed)
            SELECT ?,m.messageId,1,? FROM messages m JOIN chats h ON h.id=m.chatId
            WHERE h.characterCardId=? AND h.characterGroupId IS NULL AND m.sender IN ('user','ai','assistant') AND m.displayMode='NORMAL' AND m.timestamp>=?
            AND NOT EXISTS(SELECT 1 FROM dm_dirty d WHERE d.actor=? AND d.message=m.messageId)""",
            arrayOf<Any>(actor, now, actor, floor, actor))
    }

    fun select(actor: String, chat: String, at: Long, now: Long) {
        require(store.routesChat(chat) == actor) { "聊天不属于当前记忆助手" }
        db.execSQL("""INSERT INTO dm_dirty(actor,message,generation,changed)
            SELECT ?,messageId,1,? FROM messages m WHERE chatId=? AND timestamp=? AND sender IN ('user','ai','assistant') AND displayMode='NORMAL'
            AND NOT EXISTS(SELECT 1 FROM dm_dirty d WHERE d.actor=? AND d.message=m.messageId)""",
            arrayOf<Any>(actor, now - 60_000L, chat, at, actor))
    }

    /** One bounded read + immutable spans + parser progress share a transaction.
     * Selected variant absence waits; it must never substitute variant zero. */
    fun step(actor: String, now: Long, activeChats: Set<String> = emptySet()): Boolean = store.transaction {
        val idle = if (activeChats.isEmpty()) "1" else "(m.sender='user' OR m.chatId NOT IN (${activeChats.joinToString { "?" }}))"
        val sql = """SELECT d.message,d.generation,d.position,d.parser,m.chatId,m.timestamp,m.sender,m.selectedVariantIndex,
            substr(CASE WHEN m.selectedVariantIndex=0 THEN m.content ELSE v.content END,d.position+1,${CHUNK_POINTS + 1}) AS part
            FROM dm_dirty d JOIN messages m ON m.messageId=d.message JOIN chats h ON h.id=m.chatId
            JOIN dm_config c ON c.actor=d.actor
            LEFT JOIN message_variants v ON v.chatId=m.chatId AND v.messageTimestamp=m.timestamp AND v.variantIndex=m.selectedVariantIndex
            WHERE d.actor=? AND c.enabled=1 AND h.characterCardId=d.actor AND h.characterGroupId IS NULL
            AND m.displayMode='NORMAL'
            AND d.captured<d.generation AND d.retry_at<=? AND d.changed<=?
            AND (m.selectedVariantIndex=0 OR v.variantId IS NOT NULL)
            AND $idle
            ORDER BY d.changed,d.message LIMIT 1"""
        val arguments = listOf<Any>(actor, now, now - 60_000L) + activeChats
        val row = db.query(sql, arguments.toTypedArray()).use { c ->
            if (!c.moveToFirst()) return@transaction false
            JSONObject().apply { c.columnNames.forEachIndexed { i, key ->
                if (key in setOf("parser", "chatId", "sender", "part")) put(key, c.getString(i)) else put(key, c.getLong(i))
            } }
        }
        val message = row.getLong("message")
        val generation = row.getLong("generation")
        try {
            val fetched = row.getString("part")
            val points = fetched.codePointCount(0, fetched.length)
            val end = points <= CHUNK_POINTS
            val part = if (end) fetched else fetched.substring(0, fetched.offsetByCodePoints(0, CHUNK_POINTS))
            val position = row.getInt("position")
            val result = DailyMemorySourceFilter.read(part, position, row.getString("parser"), end)
            result.spans.forEach { span ->
                if (span.text.isBlank()) return@forEach
                // The stable message identity, literal range and content digest
                // survive stream rewrites and replays without duplicating a point.
                val identity = "${row.getString("chatId")}:${row.getLong("timestamp")}:${row.getString("sender")}:${row.getInt("selectedVariantIndex")}:${span.start}:${DailyMemoryContract.hash(span.text)}"
                store.putSource(actor, JSONObject().put("id", DailyMemoryContract.hash("$actor:$identity"))
                    .put("chat", row.getString("chatId")).put("message", message).put("generation", generation)
                    .put("variant", row.getInt("selectedVariantIndex")).put("author", row.getString("sender"))
                    .put("at", row.getLong("timestamp")).put("start", span.start).put("text", span.text))
            }
            val next = position + result.consumed
            db.execSQL("UPDATE dm_dirty SET position=?,parser=?,captured=CASE WHEN ? THEN generation ELSE captured END,error='' WHERE actor=? AND message=? AND generation=?",
                arrayOf<Any>(next, result.state, if (end && result.consumed == points) 1 else 0, actor, message, generation))
        } catch (e: IllegalArgumentException) {
            db.execSQL("UPDATE dm_dirty SET retry_at=?,error=? WHERE actor=? AND message=? AND generation=?",
                arrayOf<Any>(now + 30 * 60_000L, e.message.orEmpty().take(500), actor, message, generation))
        }
        true
    }
}
