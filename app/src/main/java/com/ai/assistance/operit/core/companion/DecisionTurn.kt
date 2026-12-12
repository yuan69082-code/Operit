package com.ai.assistance.operit.core.companion

import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.memory.DailyMemorySourceFilter
import org.json.JSONObject

/** A bounded view of the selected, persisted private turn. The caller only supplies the
 * locator of the last bubble. Earlier bubbles and later corrections come from the database. */
internal data class DecisionTurn(
    val chat: String, val message: Part, val parts: List<Part>, val user: String, val userAt: Long,
    val later: List<String>
) {
    val reply = parts.joinToString("\n") { it.visible }.trim()

    data class Part(val id: Long, val at: Long, val variant: Int, val sent: Long, val finished: Long,
                    val raw: String, val generation: Long, val local: Boolean, val author: String) {
        val visible by lazy {
            val parsed = DailyMemorySourceFilter.read(raw, 0, "", true)
            if (parsed.consumed != raw.codePointCount(0, raw.length)) ""
            else parsed.spans.joinToString("\n") { it.text }.trim()
        }

        fun verifies(source: JSONObject): Boolean {
            if (!local || generation <= 0 || source.getLong("generation") != generation ||
                source.getLong("message") != id ||
                source.getLong("at") != at || source.getInt("variant") != variant ||
                source.getString("author") != author) return false
            val start = source.getInt("start")
            return start in 0..raw.codePointCount(0, raw.length) &&
                raw.startsWith(source.getString("text"), raw.offsetByCodePoints(0, start))
        }
    }

    fun markLocal(db: SupportSQLiteDatabase, actor: String) {
        for (part in parts) if (part.generation > 0 && !part.local)
            db.execSQL("UPDATE dm_dirty SET reply_generation=generation WHERE actor=? AND message=? AND generation=?",
                arrayOf<Any>(actor,part.id,part.generation))
    }

    companion object {
        private const val selected = "CASE WHEN m.selectedVariantIndex=0 THEN m.content ELSE v.content END"
        private const val from = """ FROM messages m JOIN chats c ON c.id=m.chatId
            LEFT JOIN message_variants v ON v.chatId=m.chatId AND v.messageTimestamp=m.timestamp
                AND v.variantIndex=m.selectedVariantIndex
            LEFT JOIN dm_dirty d ON d.actor=c.characterCardId AND d.message=m.messageId
            WHERE c.characterCardId=? AND c.characterGroupId IS NULL AND m.chatId=? AND m.displayMode='NORMAL'"""
        private const val readParts = """SELECT m.messageId,m.timestamp,m.selectedVariantIndex,
            CASE WHEN m.selectedVariantIndex=0 THEN m.sentAt ELSE v.sentAt END,
            CASE WHEN m.selectedVariantIndex=0 THEN m.completedAt ELSE v.completedAt END,
            CASE WHEN length($selected)<=16384 THEN $selected END,
            d.generation,d.generation=d.reply_generation,m.sender $from"""

        fun read(db: SupportSQLiteDatabase, actor: String, chat: String, at: Long): DecisionTurn? {
            fun rows(where: String, point: Long, limit: Int): List<Part>? {
                return db.query("$readParts AND $where LIMIT $limit", arrayOf<Any>(actor, chat, point)).use { c ->
                    val items = mutableListOf<Part>()
                    while (c.moveToNext()) {
                        if (c.isNull(5)) return null // no truncated, ambiguous or absent variant evidence
                        items += Part(c.getLong(0),c.getLong(1),c.getInt(2),c.getLong(3),c.getLong(4),
                            c.getString(5),c.getLong(6),c.getInt(7)==1,c.getString(8))
                    }
                    items
                }
            }
            val message = rows("m.timestamp=? AND m.sender IN ('ai','assistant')", at, 2)?.singleOrNull() ?: return null
            if (message.finished <= 0L) return null
            val user = rows("m.timestamp<? AND m.sender='user' ORDER BY m.timestamp DESC,m.orderIndex DESC",at,1)
                ?.singleOrNull() ?: return null
            val replies = rows("m.timestamp>? AND m.sender IN ('ai','assistant') ORDER BY m.timestamp,m.orderIndex",user.at,25)
                ?: return null
            if (replies.size >= 25 || replies.none { it.id == message.id }) return null
            val (parts, other) = replies.partition { it.id == message.id ||
                (message.sent > 0 && message.sent == it.sent && message.finished == it.finished) }
            if (parts.any { it.visible.isBlank() } || other.any { it.at > at && it.visible.isBlank() }) return null
            return DecisionTurn(chat,message,parts,user.visible,user.at,other.filter { it.at > at }.map { it.visible })
        }
    }
}
