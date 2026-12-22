package com.ai.assistance.operit.core.companion

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.ai.assistance.operit.BuildConfig
import com.ai.assistance.operit.api.chat.AIForegroundService
import com.ai.assistance.operit.core.engine.EngineWindow
import com.ai.assistance.operit.data.sync.CloudChatSync
import com.ai.assistance.operit.util.ProcessExitDiagnostics
import java.text.DateFormat
import java.util.Date
import java.util.UUID

/** Local opt-in. A service restart and an alarm may both arrive for one process exit. */
internal object AppRestart {
    const val BACK = "用户手动双击返回，关闭了主界面，后台服务可能仍在运行"
    const val REMOVED = "用户手动从最近任务中划掉了主界面，后台服务可能仍在运行"
    const val EXIT = "用户手动点击通知栏退出了应用"
    const val CRASH = "应用因未捕获异常崩溃"
    const val PREFIX = "app-restart:"
    const val SOURCE = "退出恢复"
    private const val DELAY = 3_000L
    private const val TAG = "AppRestart"
    private val session = UUID.randomUUID().toString()

    private fun prefs(context: Context) = context.getSharedPreferences("assistant_restart_local", Context.MODE_PRIVATE)
    fun selected(context: Context): String? = prefs(context).getString("role", null)
    fun blocked(context: Context) = prefs(context).getBoolean("blocked", false)
    fun active(context: Context): Boolean {
        val role = selected(context) ?: return false
        if (blocked(context)) return false
        val options = CompanionStore(context).preferences
        return options.getBoolean("internal_state:$role", false) && options.getBoolean("autonomous_enabled", true) &&
            options.getLong("autonomous_pause_until", 0) <= System.currentTimeMillis()
    }

    private fun SharedPreferences.Editor.identify(now: Long): SharedPreferences.Editor =
        putString("session", session).putInt("pid", Process.myPid()).putLong("since", now)
            .putInt("version", BuildConfig.VERSION_CODE)

    fun configure(context: Context, role: String, enable: Boolean) {
        if (enable) {
            require(role.isNotBlank() && InternalStateStore(context).enabled(role)) { "请先开启这位助手的内部状态" }
            require(!EngineWindow.associated(context, role)) { "此助手已关联外部引擎" }
            require(CloudChatSync.get(context).runsSharedWork(role)) { "请在运行此助手的主设备上开启" }
            require(AssistantWindowRouter.chat(context, role) != null) { "请先打开这位助手的私聊" }
        }
        synchronized(this) {
            if (!enable && selected(context) != role) return
            val edit = prefs(context).edit().clear()
            if (enable) edit.putString("role", role).identify(System.currentTimeMillis())
            check(edit.commit()) { "恢复设置未保存" }
            cancelAlarm(context)
        }
        CompanionRuntime.restartSettingsChanged()
        AIForegroundService.refreshBackgroundKeepAlive(context)
    }

    private fun mainProcess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() == context.packageName
        else context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
            .any { it.pid == Process.myPid() && it.processName == context.packageName }

    /** Only write a small marker here. Never read SQLite or wait for a model in a crash handler. */
    fun record(context: Context, cause: String, crash: Throwable? = null): Boolean = try {
        if (!active(context) || !mainProcess(context)) false
        else if (!register(context, cause, System.currentTimeMillis(), crash)) false
        else {
            if (cause == EXIT || cause == CRASH) scheduleAlarm(context) else signalAfter(context, DELAY)
            true
        }
    } catch (failure: Exception) {
        Log.e(TAG, "无法登记退出恢复", failure)
        false
    }

    @Synchronized
    internal fun register(context: Context, cause: String, now: Long, crash: Throwable? = null): Boolean {
        if (!active(context)) return false
        val p = prefs(context)
        val role = selected(context) ?: return false
        val terminal = cause == EXIT || cause == CRASH
        if (p.getString("session", null) == session &&
            (p.getBoolean("terminal", false) || !terminal && now - p.getLong("at", 0) in 0 until DELAY)) return true
        val edit = p.edit().identify(now)
        if (cause == CRASH && trip(p, edit, now)) return false
        // A throwable message or stack may contain private request data. Only identify its type.
        val reason = if (cause == CRASH && crash != null) "$cause（${crash.javaClass.name.take(100)}）" else cause
        edit.event(AssistantWindowRouter.chat(context, role), now, reason).putBoolean("terminal", terminal)
        check(edit.commit())
        return true
    }

    private fun SharedPreferences.Editor.event(chat: String?, at: Long, cause: String): SharedPreferences.Editor =
        putString("id", PREFIX + UUID.randomUUID()).putString("chat", chat).putLong("at", at)
            .putString("cause", cause).remove("progress")

    // A failing recovery must not schedule an unlimited sequence of launches or model calls.
    private fun trip(p: SharedPreferences, edit: SharedPreferences.Editor, now: Long): Boolean {
        val count = if (now - p.getLong("last_crash", 0) in 0..120_000L) p.getInt("crashes", 0) + 1 else 1
        edit.putLong("last_crash", now).putInt("crashes", count)
        if (count < 3) return false
        check(edit.putBoolean("blocked", true).remove("id").remove("progress").commit())
        return true
    }

    private fun alarm(context: Context, flag: Int): PendingIntent? = PendingIntent.getForegroundService(
        context, 3071, Intent(context, AIForegroundService::class.java).setAction("operit.restore.ASSISTANT"),
        PendingIntent.FLAG_IMMUTABLE or flag)

    private fun cancelAlarm(context: Context) {
        alarm(context, PendingIntent.FLAG_NO_CREATE)?.let { it.cancel() }
    }

    private fun scheduleAlarm(context: Context) {
        // Only use an already granted exact-alarm capability. Native crashes rely on
        // Android recreating the user-visible sticky service; they cannot run this code.
        try {
            val manager = context.getSystemService(AlarmManager::class.java)
            if (Build.VERSION.SDK_INT >= 31 && !manager.canScheduleExactAlarms()) return
            manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + DELAY, requireNotNull(alarm(context, PendingIntent.FLAG_UPDATE_CURRENT)))
        } catch (failure: Exception) { Log.w(TAG, "系统未接受恢复定时请求", failure) }
    }

    private fun signalAfter(context: Context, delay: Long) {
        val app = context.applicationContext
        val id = prefs(app).getString("id", null) ?: return
        Handler(Looper.getMainLooper()).postDelayed({
            if (active(app) && prefs(app).getString("id", null) == id) CompanionRuntime.signalRestart()
        }, delay.coerceIn(0, DELAY))
    }

    /** Only match the previous opted-in process. Ignore upgrades, old crashes and service recreation. */
    internal fun matches(exit: ProcessExitDiagnostics.Exit, pid: Int, since: Long, now: Long): Boolean =
        exit.pid == pid && pid > 0 && since > 0 && exit.at in since..now &&
            exit.reason != ApplicationExitInfo.REASON_PACKAGE_UPDATED

    fun recover(context: Context) {
        if (!active(context)) return
        val p = prefs(context)
        if (p.getString("session", null) != session) {
            val exit = if (p.getBoolean("terminal", false)) null else ProcessExitDiagnostics.recordLastMainExit(context)
            reconcile(context, exit, System.currentTimeMillis())
            cancelAlarm(context)
            if (blocked(context)) {
                AIForegroundService.refreshBackgroundKeepAlive(context)
                return
            }
        }
        if (p.contains("id")) {
            snapshot(context, p)
            signalAfter(context, p.getLong("at", 0) + DELAY - System.currentTimeMillis())
        }
    }

    @Synchronized
    internal fun reconcile(context: Context, exit: ProcessExitDiagnostics.Exit?, now: Long) {
        val p = prefs(context)
        val role = selected(context) ?: return
        if (p.getString("session", null) == session || !active(context)) return
        val edit = p.edit().identify(now).remove("terminal")
        if (p.getInt("version", -1) != BuildConfig.VERSION_CODE) {
            edit.remove("id").remove("progress")
        } else if (!p.getBoolean("terminal", false) && exit == null && p.contains("session") && !p.contains("id")) {
            edit.event(AssistantWindowRouter.chat(context, role), now,
                "检测到应用进程重新启动，安卓未提供上次退出时间和原因，无法确认是否为手动退出")
        } else if (!p.getBoolean("terminal", false) && exit != null &&
            matches(exit, p.getInt("pid", -1), p.getLong("since", 0), now)) {
            val crash = exit.reason == ApplicationExitInfo.REASON_CRASH ||
                exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || exit.reason == ApplicationExitInfo.REASON_ANR
            if (crash && trip(p, edit, exit.at)) return
            // Some devices kill the process immediately after dispatching onTaskRemoved.
            if (crash || exit.at - p.getLong("at", 0) !in 0..DELAY) {
                edit.event(AssistantWindowRouter.chat(context, role), exit.at, exit.label)
            }
        }
        check(edit.commit())
    }

    // Snapshot before normal recovery turns the interrupted runs into paused records.
    private fun snapshot(context: Context, p: SharedPreferences) {
        val id = p.getString("id", null) ?: return
        if (p.contains("progress")) return
        val role = selected(context) ?: return
        val chat = p.getString("chat", null) ?: return
        val text = try { LastWakeProgress.describe(context, role, chat, p.getLong("at", 0)) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: Exception) {
            Log.e(TAG, "上次进度未能核实", failure)
            "本次未能读取上次唤醒进度，结果未确认，不能重放。"
        }
        synchronized(this) {
            if (id == p.getString("id", null)) check(p.edit().putString("progress", text).commit())
        }
    }

    // One local ticket owns admission. The normal wake journal still records each attempt.
    internal fun pending(context: Context, role: String, chat: String, now: Long): SubjectLife.Work? {
        val p = prefs(context)
        val id = p.getString("id", null) ?: return null
        if (now < p.getLong("at", 0) + DELAY || !authorized(context, role, chat, id)) return null
        snapshot(context, p)
        val saved = p.all
        if (saved["id"] != id || saved["role"] != role || saved["chat"] != chat) return null
        val time = DateFormat.getDateTimeInstance().format(Date(saved["at"] as Long))
        val text = "本机退出记录（$time）：" + saved["cause"] + "。\n" + saved["progress"]
        return SubjectLife.Work(role, chat, id, text)
    }

    internal fun authorized(context: Context, role: String, chat: String, id: String): Boolean =
        active(context) && selected(context) == role && prefs(context).getString("chat", null) == chat &&
            prefs(context).getString("id", null) == id && AssistantWindowRouter.chat(context, role) == chat &&
            CloudChatSync.get(context).runsSharedWork(role) && !EngineWindow.associated(context, role)

    // A foreground turn can interrupt preparation or compression. Retain the ticket until
    // the last synchronous submission boundary, never retry a possibly sent request.
    @Synchronized
    internal fun consume(context: Context, id: String): Boolean {
        val p = prefs(context)
        if (id != p.getString("id", null)) return false
        return p.edit().remove("id").remove("progress").commit()
    }
}
