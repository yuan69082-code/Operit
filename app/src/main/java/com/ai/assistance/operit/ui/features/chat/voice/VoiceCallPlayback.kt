package com.ai.assistance.operit.ui.features.chat.voice

import com.ai.assistance.operit.api.voice.CallSpeechProgress
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.ChatUtils
import kotlinx.coroutines.Deferred

/** One call turn, owned by the call coroutine. A sentence number keeps two
 * identical utterances distinct while making repeated receipts harmless. */
internal class VoiceCallPlayback {
    private class Sentence(text: String) {
        val part = CallSpokenPart(text)
        var queued: Deferred<Boolean>? = null
        var started = false
        var played = false
    }

    private val sentences = mutableListOf<Sentence>()
    private var closed = false
    val playedAny get() = sentences.any { it.played }

    val spoken get() = sentences.joinToString("") { it.part.spoken(it.played) }
    val unspoken get() = sentences.joinToString("") { it.part.pending(it.played) }.take(300)

    fun checkpoint(progress: CallSpeechProgress?) {
        if (closed || progress == null) return
        val active = sentences.lastOrNull { it.started } ?: return
        if (!active.played) active.part.sample(progress.elapsedMillis, progress.confirmedPrefix)
    }

    fun generated(text: String): Int {
        check(!closed && text.isNotBlank())
        sentences += Sentence(text)
        return sentences.lastIndex
    }

    fun queued(index: Int, receipt: Deferred<Boolean>) {
        if (!closed) sentences[index].queued = receipt
    }

    fun started(index: Int) {
        if (!closed) sentences[index].started = true
    }

    fun completed(index: Int) {
        if (!closed) sentences[index].played = true
    }

    /** Called once after stopping playback, including on hangup. Do not wait
     * for synthesis or estimate a word boundary from elapsed audio time. */
    suspend fun finish(): String? {
        if (closed || sentences.isEmpty()) return null
        closed = true
        for (sentence in sentences) {
            val receipt = sentence.queued ?: continue
            // Playback may have finished just before cancellation of the waiter.
            if (receipt.isCompleted && !receipt.isCancelled && receipt.await()) sentence.played = true
        }
        return buildString {
            append(spoken)
            if (sentences.any { !it.played }) {
                if (isNotEmpty()) appendLine()
                if (sentences.any { it.started && !it.played }) {
                    val elapsed = sentences.last { it.started && !it.played }.part.millis()
                    append("[通话事件] 播放中断。")
                    if (elapsed > 0) append("中断的这句已播放约 $elapsed 毫秒。")
                    append("未确认的文字没有计入原话，不能假定对方已听到。")
                } else {
                    append("[通话事件] 有已生成但未确认播完的内容，未计入原话。")
                }
            }
        }
    }

    companion object {
        /** Tool calls and results are factual records independent of the audio. */
        fun toolHistory(raw: String): String = ChatMarkupRegex.toolOrToolResultBlock
            .findAll(ChatUtils.removeThinkingContent(raw)).joinToString("\n") { it.value }
    }
}
