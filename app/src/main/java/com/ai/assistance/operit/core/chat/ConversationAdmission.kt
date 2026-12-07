package com.ai.assistance.operit.core.chat

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Main and floating composers share one admission point for each conversation. */
internal class ConversationAdmission {
    private val gates = ConcurrentHashMap<String, Mutex>()
    suspend fun <T> enter(chat: String, awaitReady: suspend () -> Unit, start: () -> T): T =
        gates.getOrPut(chat) { Mutex() }.withLock {
            awaitReady()
            start()
        }
}
