package com.ai.assistance.operit.ui.features.chat.components

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.api.voice.VoiceService
import com.ai.assistance.operit.api.voice.VoiceServiceFactory
import com.ai.assistance.operit.data.preferences.SpeechServiceProfilesPreferences
import com.ai.assistance.operit.data.preferences.VoiceCallAnalysisPreferences
import com.ai.assistance.operit.ui.features.chat.voice.VoiceCallRuntime
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.TtsCleaner
import com.ai.assistance.operit.util.TtsSegmenter
import com.ai.assistance.operit.util.VoiceCallMessageText.Recording
import com.ai.assistance.operit.util.WaifuMessageProcessor
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@Composable
internal fun rememberVoiceNotePlayer(chat: String): VoiceNotePlayer {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val player = remember(app, chat) { VoiceNotePlayer(app, chat, scope) }
    DisposableEffect(player) {
        val remove = VoiceCallAnalysisPreferences(app).observeBubbles { player.green = it }
        val stopObserving = player.observeHeard()
        onDispose { stopObserving(); remove(); player.stop() }
    }
    LaunchedEffect(VoiceCallRuntime.controller) {
        if (VoiceCallRuntime.controller != null) player.stop()
    }
    return player
}

/** One active clip per conversation, independent of lazy list recycling. */
internal class VoiceNotePlayer(
    private val context: Context, private val chat: String, private val scope: CoroutineScope,
) {
    enum class State { IDLE, LOADING, PLAYING, PAUSED }
    var green by mutableStateOf(true)
    var current by mutableStateOf<Long?>(null)
        private set
    var state by mutableStateOf(State.IDLE)
        private set
    var speed by mutableStateOf(1f)
        private set
    private var audio: ExoPlayer? = null
    private var speech: VoiceService? = null
    private var playback: Job? = null
    private var control: Job? = null
    private val listened by lazy { context.getSharedPreferences("voice_note_listened", Context.MODE_PRIVATE) }
    private var lastHeard by mutableStateOf<Long?>(null)
    fun heard(at: Long) = lastHeard == at || listened.getBoolean("$chat/$at", false)

    fun observeHeard(): () -> Unit {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != null && key.startsWith("$chat/")) lastHeard = key.substringAfterLast('/').toLongOrNull()
        }
        listened.registerOnSharedPreferenceChangeListener(listener)
        return { listened.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun cycleSpeed() {
        speed = when (speed) { 1f -> 1.25f; 1.25f -> 1.5f; 1.5f -> 2f; else -> 1f }
        audio?.setPlaybackSpeed(speed)
        if (speech != null) toast("助手语音下次播放使用 ${speed} 倍速")
    }

    fun stop() {
        current = null
        state = State.IDLE
        control?.cancel()
        playback?.cancel()
        audio?.release()
        audio = null
        speech?.shutdown()
        speech = null
    }

    private fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    private fun failed(error: Throwable) {
        AppLogger.e("VoiceNote", "Voice playback failed", error)
        stop()
        toast("语音播放失败，请检查录音或语音服务")
    }

    fun toggle(at: Long, recording: Recording?, words: String?) {
        if (VoiceCallRuntime.controller != null) return toast("请在通话结束后播放语音条")
        if (current == at && state != State.LOADING) {
            if (control?.isActive == true) return
            val pause = state == State.PLAYING
            control = scope.launch {
                try {
                    val filePlayer = audio
                    if (filePlayer != null) {
                        if (pause) filePlayer.pause() else filePlayer.play()
                    } else {
                        val voice = checkNotNull(speech)
                        check(if (pause) voice.pause() else voice.resume())
                    }
                    ensureActive()
                    state = if (pause) State.PAUSED else State.PLAYING
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { if (isActive) failed(error) }
            }
            return
        }
        val cancel = current == at
        stop()
        if (cancel) return
        current = at
        state = State.LOADING
        playback = scope.launch {
            try {
                if (recording != null) playFile(recording) else speak(at, checkNotNull(words))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (isActive) failed(error) }
        }
    }

    private suspend fun playFile(recording: Recording) {
        val file = withContext(Dispatchers.IO) {
            com.ai.assistance.operit.data.sync.CloudSyncAssets(context).voiceFile(recording.path)
        }
        val player = ExoPlayer.Builder(context).build()
        audio = player
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (audio === player && isPlaying) state = State.PLAYING
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (audio === player && playbackState == Player.STATE_ENDED) stop()
            }
            override fun onPlayerError(error: PlaybackException) {
                if (audio === player) failed(error)
            }
        })
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        player.setPlaybackSpeed(speed)
        player.prepare()
        player.play()
    }

    private suspend fun speak(at: Long, words: String) = coroutineScope {
        val profile = SpeechServiceProfilesPreferences(context).getCurrentTtsProfile()
        val cleaned = WaifuMessageProcessor.cleanContentForWaifu(TtsCleaner.clean(words, profile.cleanerRegexs))
        val parts = TtsSegmenter.split(cleaned)
        check(parts.isNotEmpty())
        val rate = speed
        val voice = withContext(NonCancellable) {
            withContext(Dispatchers.IO) { VoiceServiceFactory.createVoiceService(context) }
        }
        if (!isActive) {
            voice.shutdown()
            return@coroutineScope
        }
        try {
            speech = voice
            check(voice.initialize())
            val started = launch(start = CoroutineStart.UNDISPATCHED) {
                voice.speakingStateFlow.first { it }
                state = State.PLAYING
                lastHeard = at
                listened.edit().putBoolean("$chat/$at", true).apply()
            }
            for ((index, part) in parts.withIndex()) {
                snapshotFlow { state }.first { it != State.PAUSED }
                check(voice.speak(part, interrupt = index == 0, rate = rate))
            }
            // System TTS returns on enqueue, while network providers may await playback.
            withTimeoutOrNull(10_000) { started.join() } ?: error("语音未开始播放")
            while (voice.isSpeaking || state == State.PAUSED || control?.isActive == true) delay(80)
        } finally {
            if (speech === voice) {
                speech = null
                current = null
                state = State.IDLE
                voice.shutdown()
            }
        }
    }
}
