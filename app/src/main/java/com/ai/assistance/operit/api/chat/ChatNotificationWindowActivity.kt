package com.ai.assistance.operit.api.chat

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.ai.assistance.operit.core.application.OperitApplication
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.services.FloatingChatService
import com.ai.assistance.operit.ui.floating.FloatingMode
import com.ai.assistance.operit.util.BugNotebook
import kotlinx.coroutines.launch

/** A notification must open an Activity directly, not a service/broadcast activity trampoline. */
class ChatNotificationWindowActivity : ComponentActivity() {
    private var waitingForPermission = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        (application as OperitApplication).initializeMainApplication()
        openWindow()
    }

    override fun onResume() {
        super.onResume()
        if (waitingForPermission) {
            waitingForPermission = false
            if (Settings.canDrawOverlays(this)) openWindow() else finishAndRemoveTask()
        }
    }

    private fun openWindow() {
        val chat = intent.getStringExtra(ChatNotificationActions.CHAT_ID)
        if (intent.action != ChatNotificationActions.OPEN_FLOATING || chat.isNullOrBlank()) { finishAndRemoveTask(); return }
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this).setMessage("打开聊天小窗需要允许 Operit 显示在其他应用上层。")
                .setPositiveButton("去设置") { _, _ ->
                    waitingForPermission = true
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }.setNegativeButton("取消") { _, _ -> finishAndRemoveTask() }.setOnCancelListener { finishAndRemoveTask() }.show()
            return
        }
        lifecycleScope.launch {
            try {
                val history = ChatHistoryManager.getInstance(applicationContext)
                check(history.chatExists(chat)) { "这条聊天已不存在" }
                // Cold-start global selection must agree with the notification's explicit target.
                history.setCurrentChatId(chat)
                startForegroundService(Intent(this@ChatNotificationWindowActivity, FloatingChatService::class.java)
                    .putExtra(FloatingChatService.EXTRA_TARGET_CHAT_ID, chat).putExtra("INITIAL_MODE", FloatingMode.WINDOW.name))
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                BugNotebook.capture(applicationContext, "Notification", "通知小窗打开失败", failure, chat = chat)
                Toast.makeText(this@ChatNotificationWindowActivity, "小窗未打开：${failure.message}", Toast.LENGTH_LONG).show()
            } finally {
                // This bridge has its own task, so removing it reveals the previous external
                // app and leaves both MainActivity and the application-owned reply task alone.
                finishAndRemoveTask()
            }
        }
    }
}
