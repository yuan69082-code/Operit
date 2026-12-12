package com.ai.assistance.operit.api.chat

import android.content.Context
import android.os.PowerManager
import com.ai.assistance.operit.util.AppLogger

/** A short CPU lease per in-flight job. Independent jobs cannot release each other. */
internal object ActiveSendPower {
    fun acquire(context: Context): PowerManager.WakeLock? = try {
        (context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Operit:ActiveSend").apply {
                setReferenceCounted(false)
                acquire(30 * 60_000L)
            }
    } catch (failure: SecurityException) {
        AppLogger.w("ActiveSendPower", "Device denied CPU lease", failure)
        null
    }
}
