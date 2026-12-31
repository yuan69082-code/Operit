package com.ai.assistance.operit.core.chronology

import android.content.Context
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.core.memory.DailyMemorySourceFilter
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class SummaryYearSource(context: Context, private val role: String) : YearSource {
    override val prefix = "summary:"
    private val room by lazy { AppDatabase.getDatabase(context) }

    private suspend fun <T> transaction(work: (SummaryYearSql) -> T): T = withContext(Dispatchers.IO) {
        room.runInTransaction(java.util.concurrent.Callable {
            val sql = SummaryYearSql(room.openHelper.writableDatabase)
            sql.install()
            work(sql)
        })
    }

    override suspend fun fields() = transaction { sql ->
        sql.rows(role).map { row ->
            val created = Instant.ofEpochMilli(row.at).atZone(ZoneId.systemDefault()).toLocalDate()
            YearReview.Field(prefix + row.id, "content", "聊天摘要 · 生成于 $created", row.snapshot,
                CalendarYears.Context(CalendarYears.Source.MARKDOWN, created.takeIf { row.at > 0 }))
        }
    }

    // Read the selected role's unlocked direct messages only. Stream the originals
    // outside the writer transaction and retain only the dated event index.
    override suspend fun chatEvidence(index: LegacyYears) = withContext(Dispatchers.IO) {
        val db = room.openHelper.readableDatabase
        val zone = ZoneId.systemDefault()
        val sql = """SELECT m.timestamp,m.sender,m.content FROM messages m JOIN chats c ON c.id=m.chatId
            WHERE c.characterCardId=? AND COALESCE(c.characterGroupId,'')='' AND c.locked=0
              AND m.sender IN ('user','ai','assistant') AND m.displayMode='NORMAL' AND m.timestamp>0
              AND m.selectedVariantIndex=0 AND length(m.content) BETWEEN 3 AND 64000
              AND (instr(m.content,'月')>0 OR m.content GLOB '*[12][0-9][0-9][0-9]-[0-9]*')
              AND NOT EXISTS(SELECT 1 FROM message_variants v WHERE v.chatId=m.chatId
                  AND v.messageTimestamp=m.timestamp)"""
        db.query(sql, arrayOf<Any>(role)).use { rows ->
            while (rows.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val text = rows.getString(2)
                if (DailyMemorySourceFilter.mechanical(rows.getString(1), text)) continue
                val day = Instant.ofEpochMilli(rows.getLong(0)).atZone(zone).toLocalDate()
                val clean = DailyMemorySourceFilter.read(text, 0, "", true)
                // A clipped Markdown quote or a split code block loses its boundaries.
                if (clean.consumed == text.codePointCount(0, text.length) && clean.spans.size == 1 &&
                    clean.spans.first().start == 0) index.chat(clean.spans.first().text, day)
            }
        }
    }

    override suspend fun compareAndSet(
        revision: YearRevisionJournal.Revision, expected: YearRevisionJournal.Snapshot,
        replacement: String, mutationId: String
    ): String? {
        require(revision.roleId == role && revision.field == "content" && revision.recordId.startsWith(prefix))
        val id = revision.recordId.removePrefix(prefix).toLong()
        return transaction { it.revise(role, id, expected, replacement, mutationId) }
    }
}
