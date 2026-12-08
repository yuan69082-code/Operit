package com.ai.assistance.operit.core.memory

import android.content.Context
import java.io.IOException

/** Storage reserve, separate from a record-count quota. Does not erase history. */
internal object DailyMemoryResources {
    const val DEFAULT_RESERVE_MIB = 128
    fun reserve(context: Context): Long = context.getSharedPreferences("daily_memory_resources", Context.MODE_PRIVATE)
        .getInt("reserve_mib", DEFAULT_RESERVE_MIB).coerceIn(32, 2048) * 1024L * 1024L
    fun setReserve(context: Context, mib: Int) {
        require(mib in 32..2048)
        check(context.getSharedPreferences("daily_memory_resources", Context.MODE_PRIVATE).edit().putInt("reserve_mib", mib).commit())
    }
    fun requireSpace(context: Context, additional: Long = 0) {
        require(additional >= 0)
        if (context.filesDir.usableSpace < reserve(context) + additional)
            throw IOException("设备存储不足，后台记忆处理暂停；已有记录保留。释放空间或调整预留后续接，未完成部分不会标成功。")
    }
}
