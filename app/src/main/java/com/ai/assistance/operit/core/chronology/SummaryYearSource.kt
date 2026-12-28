package com.ai.assistance.operit.core.chronology

import android.content.Context
import com.ai.assistance.operit.data.db.AppDatabase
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
                CalendarYears.Context(CalendarYears.Source.MARKDOWN))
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
