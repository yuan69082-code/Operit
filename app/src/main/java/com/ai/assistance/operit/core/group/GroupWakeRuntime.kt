package com.ai.assistance.operit.core.group

import android.content.Context
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.data.preferences.CharacterGroupCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.ui.features.chat.voice.VoiceCallRuntime
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.*

/** Owned by the existing foreground service; due work remains persisted across process death. */
object GroupWakeRuntime {
    private var running = false
    private var background: Pair<String, Job>? = null
    fun stopBackground(context: Context) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val owned = background ?: return@post
            val coordinator = ChatRuntimeHolder.getInstance(context).getCore(ChatRuntimeSlot.MAIN).getMessageCoordinationDelegate()
            if (coordinator.groupJob(owned.first) === owned.second) coordinator.stopGroup(owned.first)
            background = null
        }
    }
    suspend fun run(context: Context) = withContext(Dispatchers.Main.immediate) {
        if (running) return@withContext
        running = true
        val store = withContext(Dispatchers.IO) { GroupStore(context) }
        try {
            withContext(Dispatchers.IO) { store.ids() }.forEach { chat ->
              try {
                withContext(Dispatchers.IO) {
                com.ai.assistance.operit.core.tasks.TaskEvents.recover(com.ai.assistance.operit.core.tasks.TaskBoard(context, chat, true))
                if (store.read(chat).optString("status") == "running") {
                    store.update(chat) { it.put("status", "paused").remove("speaker") }
                    store.log(chat, "恢复", "上次运行被中断，已保留进度，点击继续")
                }
                }
              } catch (cancelled: CancellationException) { throw cancelled }
              catch (failure: Exception) {
                  com.ai.assistance.operit.util.BugNotebook.capture(context, "GroupWake", "群聊恢复失败", failure, chat = chat)
              }
            }
            while (isActive) {
                delay(10_000)
                try {
                    // Disk-backed settings and group scans must not block page rendering.
                    if (!withContext(Dispatchers.IO) { com.ai.assistance.operit.core.companion.AutonomousRuntimeControl(context).allowed() }) {
                        stopBackground(context); continue
                    }
                    val holder = ChatRuntimeHolder.getInstance(context)
                    val core = holder.getCore(ChatRuntimeSlot.MAIN)
                    val coordinator = core.getMessageCoordinationDelegate()
                    val chatIds = withContext(Dispatchers.IO) { store.ids() }
                    for (chatId in chatIds) {
                      try {
                        val state = withContext(Dispatchers.IO) { store.read(chatId) }
                        val chatGroup = withContext(Dispatchers.IO) {
                        val chatGroupId = ChatHistoryManager.getInstance(context).getChatMetadata(chatId)?.characterGroupId
                        chatGroupId?.let { CharacterGroupCardManager.getInstance(context).getCharacterGroupCard(it) }
                        }
                        if (chatGroup == null || chatGroup.ended) continue
                        val outbound = state.optJSONArray("outbox")?.optJSONObject(0)
                        val task = withContext(Dispatchers.IO) { com.ai.assistance.operit.core.tasks.TaskBoard(context, chatId, true).pending() }
                        val wakes = state.optJSONObject("wakes") ?: org.json.JSONObject()
                        val due = if (!state.optBoolean("proactive")) emptyList() else wakes.keys().asSequence().filter {
                            val wake = wakes.getJSONObject(it)
                            !wake.optBoolean("paused") && wake.optLong("at") <= System.currentTimeMillis()
                        }.toList()
                        if (due.isEmpty() && outbound == null && task == null) continue
                        if (holder.activeConversationCount.value > 0 || VoiceCallRuntime.controller != null ||
                            com.ai.assistance.operit.ui.features.chat.voice.VoiceCallIncoming.pending != null ||
                            com.ai.assistance.operit.core.companion.CompanionRuntime.hasActiveWork() ||
                            chatIds.any { coordinator.isGroupRunning(it) }) {
                            if (System.currentTimeMillis() - state.optLong("last_deferred") > 60_000) {
                                withContext(Dispatchers.IO) {
                                    store.log(chatId, "延后", "正在对话或通话，等待空闲，避免重复回复")
                                    store.update(chatId) { it.put("last_deferred", System.currentTimeMillis()) }
                                }
                            }
                            continue
                        }
                        // Background plans and private-to-group messages must not take over a
                        // live game's player queue. They remain pending until the game ends.
                        if ((outbound != null || task != null) && withContext(Dispatchers.IO) { GroupGames(context).pending(chatId) } != null) continue
                        if (outbound != null) {
                            coordinator.deliverGroupMessage(chatId, outbound)
                            coordinator.groupJob(chatId)?.let { background = chatId to it }
                            break
                        }
                        if (task != null) {
                            coordinator.processGroupTask(chatId, task)
                            coordinator.groupJob(chatId)?.let { background = chatId to it }
                            break
                        }
                        val members = chatGroup.members
                        val actor = due.first()
                        val purpose = wakes.getJSONObject(actor).optString("purpose")
                        withContext(Dispatchers.IO) { store.cancelWake(chatId, actor) }
                        if (members.none { it.characterCardId == actor }) {
                            store.log(chatId, "取消", "助手已离群，取消其主动活动", actor)
                            continue
                        }
                        if (!GroupModeration(context).mayPublish(chatId, actor)) {
                            store.log(chatId, "取消", "禁言期间不主动唤醒", actor)
                            continue
                        }
                        if (com.ai.assistance.operit.core.engine.EngineWindow.associated(context, actor)) {
                            com.ai.assistance.operit.core.engine.EngineWindow.offer(context, actor, chatId,
                                "helper.group_wake_requested", org.json.JSONObject().put("reason", purpose))
                            store.log(chatId, "交接", "主体关联期间不启动软件自主讨论；授权事件交由引擎窗口记录", actor)
                            continue
                        }
                        coordinator.startGroupDiscussion(chatId, actor,
                            "主动唤醒：$purpose。先看最新群消息，不重复前次内容，可安静。结束前用 group_chat schedule 安排下次或 cancel_schedule 暂停。")
                        coordinator.groupJob(chatId)?.let { background = chatId to it }
                        break
                      } catch (cancelled: CancellationException) { throw cancelled }
                      catch (failure: Exception) {
                          // One malformed group must not starve all later groups in this pass.
                          com.ai.assistance.operit.util.BugNotebook.capture(context, "GroupWake", "群聊事件未完成", failure, chat = chatId)
                      }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { AppLogger.e("GroupWake", "Group wake failed", failure) }
            }
        } finally { running = false }
    }
}
