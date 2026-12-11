package com.ai.assistance.operit.data.ledger

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ai.assistance.operit.api.chat.AIForegroundService
import com.ai.assistance.operit.core.companion.CompanionPlayStore
import com.ai.assistance.operit.util.AppLogger
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Persisted wallet changes are batched before entering the existing subject notification inbox.
 * A worker only delivers data; model turns retain the normal single-owner autonomy controls. */
object LedgerNotifications {
    private const val WORK = "personal-wallet-changes"
    private const val TAG = "WalletNotifications"
    private const val QUIET_MILLIS = 30_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Mutex()
    private val editors = mutableSetOf<String>()
    private val failure = MutableStateFlow<String?>(null)
    val error = failure.asStateFlow()

    fun setEditing(context: Context, token: String, editing: Boolean) {
        val changed = synchronized(editors) {
            if (editing) editors.add(token) else editors.remove(token)
        }
        if (changed) schedule(context)
    }

    private fun isEditing(): Boolean = synchronized(editors) { editors.isNotEmpty() }

    /** Called at the exact successful grant-change boundary, before the wallet lock is
     * released. A quick unbind/rebind must not revive notifications from the old grant. */
    fun participationChanged(context: Context) {
        try {
            CompanionPlayStore(context.applicationContext).retainWalletNotifications(null)
        } catch (problem: Exception) {
            report(problem)
        }
    }

    /** Safe to call after a ledger commit: enqueue failures never turn saved money into a
     * reported failed transaction. The durable outbox is retried on explicit retry/startup. */
    fun schedule(context: Context) {
        val app = context.applicationContext
        scope.launch {
            try {
                queue.withLock { enqueue(app) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (problem: Exception) {
                report(problem)
            }
        }
    }

    private suspend fun enqueue(context: Context) {
        val store = LedgerStore.get(context)
        val due = store.nextNoticeDueAt()
        val ready = store.state.value as? LedgerLoadState.Ready
        if (ready != null) {
            val recipient = ready.participation.assistantId.takeIf { ready.participation.notifyChanges }
            CompanionPlayStore(context).retainWalletNotifications(recipient)
        }
        if (due == null) {
            failure.value = null
            return
        }
        val now = System.currentTimeMillis()
        val delay = maxOf(0L, due - now, if (isEditing()) QUIET_MILLIS else 0L)
        val request = OneTimeWorkRequestBuilder<LedgerNotificationWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, request)
            .result.get()
        failure.value = null
    }

    internal suspend fun deliver(context: Context): Boolean = queue.withLock {
        try {
            if (isEditing()) {
                enqueue(context)
                return@withLock true
            }
            val store = LedgerStore.get(context)
            val delivered = try {
                store.deliverNotice(System.currentTimeMillis()) { batch ->
                    if (isEditing()) throw EditingInProgress()
                    // Keep financial detail behind wallet authorization, including after unbinding.
                    // Inbox history contains a change receipt, never a second copy of the accounts.
                    val body = "钱包有${batch.changeCount}次已保存变动（版本${batch.fromRevision}–${batch.toRevision}），本批已合并。" +
                        "用 companion_wallet status/list/get 核对当前账目；这是一条变动通知，不要把它当作新交易再记一遍。"
                    CompanionPlayStore(context).publishWalletNotification(batch.assistantId, batch.batchId, body)
                }
            } catch (_: EditingInProgress) {
                false
            }
            failure.value = null
            if (delivered) AIForegroundService.refreshBackgroundKeepAlive(context)
            // A later batch may have been saved while a previous delivery was pending.
            // The unique work and stable notice identity prevent two workers from duplicating it.
            if (store.nextNoticeDueAt() != null) enqueue(context)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (problem: Exception) {
            report(problem)
            false
        }
    }

    private fun report(problem: Exception) {
        AppLogger.e(TAG, "Wallet notice pending: ${problem.javaClass.simpleName}")
        failure.value = "变动提醒暂未完成。可以在钱包中核对状态后重试提醒。"
    }

    private class EditingInProgress : Exception()
}

class LedgerNotificationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result =
        if (LedgerNotifications.deliver(applicationContext)) Result.success() else Result.failure()
}
