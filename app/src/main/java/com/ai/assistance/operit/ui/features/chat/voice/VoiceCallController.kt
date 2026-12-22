package com.ai.assistance.operit.ui.features.chat.voice

import com.ai.assistance.operit.data.preferences.observedSharedPreferences

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.AIForegroundService
import com.ai.assistance.operit.api.speech.SpeechService
import com.ai.assistance.operit.api.speech.CallCadence
import com.ai.assistance.operit.api.speech.SpeechServiceFactory
import com.ai.assistance.operit.api.voice.VoiceService
import com.ai.assistance.operit.api.voice.CallProgressSource
import com.ai.assistance.operit.api.voice.QueuedVoiceService
import com.ai.assistance.operit.api.voice.SimpleVoiceProvider
import com.ai.assistance.operit.api.voice.VoiceServiceFactory
import com.ai.assistance.operit.data.model.VoiceCallUserOutcome
import com.ai.assistance.operit.data.preferences.SpeechServiceProfilesPreferences
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatViewModel
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.TtsCleaner
import com.ai.assistance.operit.util.ChatUtils
import com.ai.assistance.operit.util.WaifuMessageProcessor
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.flow.*

/** Service-owned call. Audio analysis has independent continuous capture and playback. */
class VoiceCallController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val viewModel: ChatViewModel,
    val chatId: String,
    val nativeAudio: Boolean,
    val audioAnalysis: Boolean = false,
    private val callerRoleCardId: String? = null,
    private val incoming: Boolean = false,
    private val onStopped: () -> Unit,
) {
    enum class Phase { CONNECTING, RINGING, LISTENING, RECOGNIZING, THINKING, SPEAKING, MUTED, ERROR, ENDED }
    enum class EndBy { USER, AI, SYSTEM }

    var phase by mutableStateOf(Phase.CONNECTING)
        private set
    var transcript by mutableStateOf("")
        private set
    var interimCaption by mutableStateOf("")
        private set
    var captionWarning by mutableStateOf("")
        private set
    @Volatile private var captionTurn = 0L
    @Volatile private var captionIntent = CallCadence.Intent.NONE
    private var captionJob: Job? = null

    val supportsAsides get() = continuousCapture && !manualMode && captionWarning.isBlank()
    var asidesEnabled by mutableStateOf(false)
        private set
    private val asideGate = CallAsideGate()
    private val asideReady = Channel<CallInput>(Channel.CONFLATED)
    private var asideJob: Job? = null
    @Volatile private var asidePlaying = false

    fun enableAsides(enabled: Boolean) {
        asidesEnabled = enabled && supportsAsides && isConnected && isRunning
        if (!asidesEnabled) cancelAside(stopPlaying = true)
    }

    private fun cancelAside(stopPlaying: Boolean) {
        asideJob?.cancel()
        asideReady.tryReceive()
        if (asidePlaying && (stopPlaying || phase == Phase.THINKING)) turnJob?.cancel()
    }

    private fun maySpeak(id: Long) = asidesEnabled && supportsAsides && continuousListening &&
        openingDelivered && !textEditorOpen && phase == Phase.LISTENING && !asidePlaying &&
        timeline.speakingFirst(id) && chatId !in viewModel.activeStreamingChatIds.value

    private fun considerAside(id: Long, words: String) {
        if (!asideGate.claim(id, android.os.SystemClock.elapsedRealtime(), words, maySpeak(id))) return
        asideJob = scope.launch {
            try {
                val line = withTimeoutOrNull(3500L) {
                    CallAside.decide(context, chatId, participantName, lastSpoken, words,
                        direct = nativeAudio && !audioAnalysis)
                }
                ensureActive()
                if (!line.isNullOrBlank() && asideGate.accepts(id, maySpeak(id), interimCaption)) {
                    asideReady.trySend(CallInput(text = line, observation = true, asideId = id))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("VoiceCall", "Listening cue unavailable", e)
            }
        }
    }

    private fun resetCaption() {
        asideGate.end()
        cancelAside(stopPlaying = muted.value)
        captionTurn = 0
        captionIntent = CallCadence.Intent.NONE
        interimCaption = ""
    }

    var reply by mutableStateOf("")
        private set
    var participantName by mutableStateOf("Vio Life")
        private set
    var participantAvatarUri by mutableStateOf<String?>(null)
        private set
    var errorMessage by mutableStateOf("")
        private set
    var analysisWarning by mutableStateOf("")
        private set
    var microphoneLevel by mutableStateOf(0f)
        private set
    var recordingMillis by mutableStateOf(0L)
        private set
    var soundDetected by mutableStateOf(false)
        private set
    private val submitRecording = java.util.concurrent.atomic.AtomicBoolean(false)
    var manualMode by mutableStateOf(context.observedSharedPreferences("voice_call_input", Context.MODE_PRIVATE).getBoolean("manual", false))
        private set
    var manualRecording by mutableStateOf(false)
        private set
    private val manualReady = Channel<Unit>(Channel.CONFLATED)

    fun setManualInput(enabled: Boolean) {
        if (manualMode == enabled || manualRecording || phase !in setOf(Phase.LISTENING, Phase.MUTED)) return
        resetCaption()
        timeline.clearAudio(true)
        submitRecording.set(false)
        recordingMillis = 0
        manualMode = enabled
        if (enabled) enableAsides(false)
        context.observedSharedPreferences("voice_call_input", Context.MODE_PRIVATE).edit().putBoolean("manual", enabled).apply()
        microphoneEpoch.incrementAndGet()
        if (phase == Phase.LISTENING || phase == Phase.RECOGNIZING) turnJob?.cancel()
        lastSoundAt = android.os.SystemClock.elapsedRealtime()
    }

    fun startManualRecording() {
        if (!manualMode || manualRecording || !isConnected || muted.value || phase != Phase.LISTENING) return
        recordingMillis = 0
        microphoneEpoch.incrementAndGet()
        submitRecording.set(false)
        if (continuousCapture) manualTurnId = reserveSpeech() else markRecognition()
        manualRecording = true
        manualReady.trySend(Unit)
    }
    private val microphoneEpoch = java.util.concurrent.atomic.AtomicInteger()
    val isConfirmingVoice: Boolean get() = audioAnalysis && voiceReference == null
    var recordingNotice by mutableStateOf("")
        private set
    private var voiceReference by mutableStateOf<java.io.File?>(null)
    var cameraEnabled by mutableStateOf(false)
        private set
    var cameraWarning by mutableStateOf("")
        private set
    var supportsCameraImages by mutableStateOf(false)
        private set
    var supportsCameraVideo by mutableStateOf(false)
        private set
    var cameraIntervalSeconds by mutableStateOf(10)
        private set
    var cameraVideoMode by mutableStateOf(false)
        private set
    var camera by mutableStateOf<VoiceCallCamera?>(null)
        private set
    var cameraDelivery by mutableStateOf("")
        private set
    private var cameraGeneration = 0
    private class Visual(var file: java.io.File?, val video: Boolean, val generation: Int,
                              val at: Long = android.os.SystemClock.elapsedRealtime()) {
        var snapshot: Job? = null
        var released = false
        var until = at
    }

    private fun inputFrame(): Visual? = when {
        !cameraEnabled -> null
        cameraVideoMode -> currentFrame()
        else -> Visual(null, false, cameraGeneration)
    }

    // Freeze the input interval before asynchronous analysis or waiting in the reply queue.
    private fun prepareFrame(frame: Visual?) {
        val lens = camera ?: return
        if (frame == null || frame.file != null || frame.released || frame.snapshot != null ||
            frame.generation != cameraGeneration) return
        frame.until = android.os.SystemClock.elapsedRealtime()
        frame.snapshot = scope.launch {
            try {
                val file = lens.snapshotForSpeech(frame.at, frame.until)
                if (frame.released || frame.generation != cameraGeneration) file?.delete()
                else frame.file = file
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("VoiceCall", "Call snapshot unavailable", e)
                if (!frame.released && cameraGeneration == frame.generation) cameraWarning = "本句画面处理失败，仍可继续通话。"
            }
        }
    }

    private var pendingVisual: Visual? = null
    // Standalone camera turns are transient; subsequent speech still needs the latest frame.
    private var latestVisual: Visual? = null
    private var activeVisual: Visual? = null
    private val visualReady = Channel<Unit>(Channel.CONFLATED)
    private val typedReady = Channel<Unit>(Channel.CONFLATED)
    private val silenceReady = Channel<Unit>(Channel.CONFLATED)
    private val companionOptions = com.ai.assistance.operit.core.companion.CompanionStore(context)
    private var lastSoundAt = android.os.SystemClock.elapsedRealtime()
    private var silenceJob: Job? = null
    private var silenceTurnActive = false
    private val timeline: CallTimeline<CallInput, Visual> = CallTimeline(
        { input -> input.recordings.forEach { it.delete() } }, { frame -> releaseVisual(frame) })
    private var speechNumber = 0L
    private var manualTurnId = 0L
    private fun reserveSpeech(): Long {
        observation = null
        val id = ++speechNumber
        if (!timeline.begin(id, inputFrame())) continuousWarning = "待处理发言已满，本次未送出，请稍后再说。"
        else if (!manualMode) {
            resetCaption()
            captionTurn = id
            asideGate.start(id, android.os.SystemClock.elapsedRealtime())
        }
        return id
    }
    private var observation: CallInput? = null
    private var recognitionFrame: Visual? = null
    private var recognitionCadence: CallCadence? = null
    private var recognitionStarted = false
    private val recognizingSpeech get() = recognitionStarted || recognitionCadence?.started() == true

    private fun currentFrame() = latestVisual?.takeIf {
        android.os.SystemClock.elapsedRealtime() - it.at <= cameraIntervalSeconds * 1000L
    }

    private fun releaseVisual(frame: Visual?) {
        if (frame != null && frame !== latestVisual && frame !== activeVisual &&
            frame !== recognitionFrame && !timeline.holds(frame)) {
            frame.released = true
            frame.snapshot?.cancel()
            frame.file?.delete()
        }
    }

    private fun markRecognition() {
        if (!recognitionStarted) {
            recognitionStarted = true
            recognitionFrame = inputFrame()
        }
    }

    private fun clearRecognitionFrame(endTurn: Boolean = true) {
        val old = recognitionFrame
        recognitionFrame = null
        if (endTurn) recognitionStarted = false
        releaseVisual(old)
    }

    var typedDraft by mutableStateOf("")
        private set
    var pendingTypedCount by mutableStateOf(0)
        private set

    private var textEditorOpen = false
    private val typing get() = textEditorOpen && typedDraft.isNotBlank()
    private fun hasPendingInput() = CallInputState.pending(
        manualRecording, speechTurnActive.get() || recognizingSpeech, !timeline.isEmpty(), typing)

    private fun noteTextActivity() {
        cancelAside(stopPlaying = false)
        lastSoundAt = android.os.SystemClock.elapsedRealtime()
        silenceReady.tryReceive()
        observation = null
        if (silenceTurnActive && phase == Phase.THINKING) turnJob?.cancel()
    }

    fun setEditingText(active: Boolean) {
        if (textEditorOpen == active) return
        textEditorOpen = active
        noteTextActivity()
    }

    fun updateTypedDraft(text: String) {
        typedDraft = text
        noteTextActivity()
    }

    fun sendTypedDraft(): Boolean {
        val text = typedDraft.trim()
        if (!isConnected || !isRunning || phase == Phase.ERROR || phase == Phase.ENDED || text.isEmpty()) return false
        val frame = inputFrame()
        if (!timeline.text(CallInput(text = text, typed = true), frame)) {
            viewModel.showToast("待发送文字较多，请等当前回复结束")
            return false
        }
        prepareFrame(frame)
        noteTextActivity()
        pendingTypedCount = timeline.texts()
        typedDraft = ""
        typedReady.trySend(Unit)
        return true
    }

    var isRunning by mutableStateOf(false)
        private set
    private val muted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = muted.asStateFlow()
    var continuousWarning by mutableStateOf("")
        private set
    private val continuousCapture get() = audioAnalysis || nativeAudio
    val continuousListening: Boolean get() = continuousCapture && (!manualMode || manualRecording) && isConnected && isRunning && !muted.value &&
        phase != Phase.ERROR && phase != Phase.ENDED
    private var continuousJob: Job? = null
    private val heardReady = Channel<Unit>(Channel.CONFLATED)
    private val speechTurnActive = java.util.concurrent.atomic.AtomicBoolean(false)
    private var sessionJob: Job? = null
    private var turnJob: Job? = null
    private var playbackNow: VoiceCallPlayback? = null
    private var unspoken = ""
    private var lastSpoken = ""
    private fun rememberProgress() {
        playbackNow?.checkpoint((voice as? CallProgressSource)?.callProgress)
    }
    private var replyNumber = 0L
    @Volatile private var activeReply = 0L
    private var speech: SpeechService? = null
    private var voice: VoiceService? = null
    var startedAt by mutableStateOf(0L)
        private set
    var isConnected by mutableStateOf(false)
        private set
    private var accepted = incoming
    private var dialRecorded = false
    private var endRecorded = false
    private var endedBy: EndBy? = null
    private var openingDelivered = false
    private var roleCardId: String? = callerRoleCardId

    fun start() {
        if (phase == Phase.ENDED) return
        if (sessionJob?.isActive == true) return
        errorMessage = ""
        analysisWarning = ""
        phase = Phase.CONNECTING
        isRunning = true
        viewModel.setVoiceCallActive(true)
        sessionJob = scope.launch {
            try {
                // The caller may still be finishing the tool round that rang us.
                // Accept immediately, but never put two model requests on the same chat.
                if (incoming) viewModel.activeStreamingChatIds.first { chatId !in it }
                check(!viewModel.activeStreamingChatIds.value.contains(chatId)) {
                    context.getString(R.string.voice_call_busy)
                }
                if (roleCardId == null) {
                    roleCardId = (com.ai.assistance.operit.data.preferences.ActivePromptManager
                        .getInstance(context).getActivePrompt() as? com.ai.assistance.operit.data.model.ActivePrompt.CharacterCard)?.id
                }
                roleCardId?.let { id ->
                    participantName = com.ai.assistance.operit.data.preferences.CharacterCardManager
                        .getInstance(context).getCharacterCard(id).name
                    participantAvatarUri = com.ai.assistance.operit.data.preferences.UserPreferencesManager
                        .getInstance(context).getAiAvatarForCharacterCardFlow(id).first()
                }
                val analyzer = VoiceCallAudioAnalysis(context)
                supportsCameraImages = viewModel.activeChatModelConfig.value?.enableDirectImageProcessing == true
                supportsCameraVideo = viewModel.activeChatModelConfig.value?.enableDirectVideoProcessing == true
                if (audioAnalysis) analyzer.requireConfigured()
                if (nativeAudio && !audioAnalysis) {
                    roleCardId = viewModel.directVoiceRoute(chatId, roleCardId).owner
                }
                AIForegroundService.setWakeListeningSuspendedForVoiceCall(context, true)
                if (!accepted) {
                    if (!dialRecorded) {
                        dialRecorded = true
                        VoiceCallEvents.record(context, chatId, "user", context.getString(R.string.message_role_user), "拨打电话，等待接听").join()
                    }
                    val callerName = com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
                        .getInstance(context).globalUserName.first().orEmpty().ifBlank { context.getString(R.string.message_role_user) }
                    while (!accepted) {
                        phase = Phase.RINGING
                        val raw = viewModel.sendVoiceCallTurn(
                            "$callerName 给你打电话了，是否选择接听？电话仍在等待，用户可以取消。",
                            chatId, null, roleCardId, decision = true,
                        ) { /* Do not speak or display model control data before acceptance. */ }
                        currentCoroutineContext().ensureActive()
                        val decision = VoiceCallDecision.parse(raw)
                        when (decision.action) {
                            VoiceCallDecision.Action.ACCEPT -> {
                                accepted = true
                                VoiceCallEvents.record(context, chatId, "ai", participantName, "已接听").join()
                            }
                            VoiceCallDecision.Action.REJECT -> {
                                VoiceCallEvents.record(context, chatId, "ai", participantName,
                                    "拒接" + if (decision.reason.isBlank()) "" else "\n${decision.reason}").join()
                                reply = decision.reason
                                viewModel.showToast("对方已拒接")
                                phase = Phase.ENDED
                                return@launch
                            }
                            VoiceCallDecision.Action.WAIT -> delay(decision.waitMillis)
                        }
                    }
                }
                if (!isConnected) {
                    isConnected = true
                    startedAt = android.os.SystemClock.elapsedRealtime()
                }
                phase = Phase.CONNECTING
                delay(180)
                val recognizer = if (nativeAudio || audioAnalysis) null else SpeechServiceFactory.createSpeechService(context).also {
                    speech = it
                    check(it.initialize()) { context.getString(R.string.voice_call_stt_failed) }
                }
                val speaker = VoiceServiceFactory.createVoiceService(context).also { voice = it }
                check(speaker.initialize()) { context.getString(R.string.voice_call_tts_failed) }
                val profiles = SpeechServiceProfilesPreferences(context)
                val cleanerRegexs = profiles.getCurrentTtsProfile().cleanerRegexs
                silenceJob = launch {
                    while (isActive) {
                        delay(1000)
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (VoiceCallSilencePolicy.resetsClock(phase, companionOptions.silenceEnabled, muted.value,
                            hasPendingInput())) {
                            lastSoundAt = now
                            silenceReady.tryReceive()
                        } else if (phase == Phase.LISTENING && now - lastSoundAt >= companionOptions.silenceSeconds * 1000L) {
                            silenceReady.trySend(Unit)
                        } else {
                            // Empty STT requests may enter RECOGNIZING repeatedly without any speech.
                            // Waiting for that HTTP result must not erase time already spent in silence.
                            silenceReady.tryReceive()
                        }
                    }
                }
                if (continuousCapture) {
                    val captions = CallLiveCaptions(context)
                    captionWarning = ""
                    captionJob = launch {
                        try {
                            // A call opened in manual mode does not need the local recognizer.
                            androidx.compose.runtime.snapshotFlow { manualMode }.first { !it }
                            captions.run { id, epoch, words ->
                                if (id > 0 && id == captionTurn && microphoneEpoch.get() == epoch &&
                                    !muted.value && !manualMode && phase != Phase.ENDED) {
                                    interimCaption = words
                                    captionIntent = CallCadence.classify(words)
                                    if (asidesEnabled) considerAside(id, words)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            resetCaption()
                            AppLogger.w("VoiceCall", "Local call captions unavailable", e)
                            captionWarning = "本机临时字幕不可用，通话仍在收音。"
                        }
                    }
                    continuousJob = launch {
                        try {
                        VoiceCallContinuousAudio(
                            context, analyzer,
                            onDirect = if (nativeAudio) ::queueDirect else null,
                            isMuted = { muted.value },
                            inputEpoch = { microphoneEpoch.get() },
                            captions = captions,
                            partialIntent = { id -> if (id > 0 && captionTurn == id) captionIntent else CallCadence.Intent.NONE },
                            onSealed = { clip -> withContext(Dispatchers.Main.immediate) {
                                if (clip.inputEpoch == microphoneEpoch.get()) {
                                    if (clip.turnId == captionTurn) resetCaption()
                                    prepareFrame(timeline.frame(clip.turnId))
                                }
                            } },
                            playbackText = { if (speaker.isSpeaking) reply else "" },
                            playbackId = { if (!asidePlaying && speaker.isSpeaking) activeReply else 0L },
                            onInterruption = { id, epoch -> withContext(Dispatchers.Main.immediate) {
                                if (epoch == microphoneEpoch.get() && phase == Phase.SPEAKING && speaker.isSpeaking &&
                                    CallInterruption.current(id, activeReply, muted.value, manualMode)) interrupt()
                            } },
                            referenceSnapshot = {
                                // Snapshot on the owner thread so a voice reset cannot delete it mid-copy.
                                withContext(Dispatchers.Main) {
                                    voiceReference?.let { source ->
                                        java.io.File.createTempFile("live-reference-", ".wav", context.cacheDir)
                                            .also { source.copyTo(it, overwrite = true) }
                                    }
                                }
                            },
                            shouldSubmit = { submitRecording.getAndSet(false) },
                            manualMode = { manualMode },
                            captureAllowed = { !manualMode || manualRecording },
                            onManualSubmitted = { withContext(Dispatchers.Main) {
                                manualRecording = false
                                microphoneLevel = 0f
                                submitRecording.set(false)
                                if (manualMode && phase == Phase.LISTENING) phase = Phase.RECOGNIZING
                            } },
                            onEcho = { enabled -> withContext(Dispatchers.Main) {
                                continuousWarning = if (enabled) "" else "设备未提供可控回声消除，扬声器声音可能被再次录入；建议使用耳机。"
                            } },
                            onProgress = { rms, elapsed, sound -> withContext(Dispatchers.Main) {
                                // Speech VAD owns this clock in continuous mode; a fan/background sound is not user speech.
                                microphoneLevel = (rms * 30f).coerceIn(0f, 1f)
                                recordingMillis = elapsed
                                soundDetected = sound
                            } },
                            onTurnStart = { epoch -> withContext(Dispatchers.Main.immediate) {
                                when {
                                    muted.value || epoch != microphoneEpoch.get() -> 0L
                                    manualMode -> manualTurnId
                                    else -> reserveSpeech()
                                }
                            } },
                            onDiscarded = { id -> scope.launch {
                                if (id == captionTurn) resetCaption()
                                timeline.cancel(id)
                                if (manualMode && !timeline.hasSpeech() && phase == Phase.RECOGNIZING) phase = Phase.LISTENING
                                heardReady.trySend(Unit)
                            } },
                            onSkipped = { count -> withContext(Dispatchers.Main) {
                                continuousWarning = "待处理语音已满，有 $count 个新片段未送出，请稍后再说。"
                            } },
                            onInvalidAnalysis = { reason -> withContext(Dispatchers.Main) {
                                continuousWarning = "$reason 这段未送出，仍在收音，请再说一遍。"
                                if (manualMode && phase == Phase.RECOGNIZING) phase = Phase.LISTENING
                            } },
                            onSpeechState = { active -> withContext(Dispatchers.Main.immediate) {
                                val previous = speechTurnActive.getAndSet(active)
                                if (previous != active) AppLogger.d("VoiceCall", "Speech gate active=$active queued=${timeline.hasSpeech()}")
                                // A real utterance supersedes an in-flight silence response.
                                if (active && silenceTurnActive && phase == Phase.THINKING) {
                                    turnJob?.cancel()
                                }
                                // A queued observation must wait while a new sentence is being spoken.
                                if (!active) heardReady.trySend(Unit)
                            } },
                            onAnalysis = { analysis, clip -> withContext(Dispatchers.Main) {
                                if (analysis.userText.isNotBlank() || analysis.soundActivity) {
                                    if (voiceReference == null && analysis.userText.isNotBlank() &&
                                        analysis.speakerMatch == "matched" && analysis.utterances.all { it.speaker == "caller" } &&
                                        clip.playbackText.isBlank()) saveVoiceReference(clip.file)
                                    val path = if (analysis.userText.isBlank()) "" else withContext(Dispatchers.IO) {
                                        java.io.File.createTempFile("retained-live-", ".wav", clip.file.parentFile)
                                            .also { clip.file.copyTo(it, overwrite = true) }.absolutePath
                                    }
                                    if (muted.value || phase == Phase.ENDED || clip.inputEpoch != microphoneEpoch.get()) {
                                        if (path.isNotBlank()) java.io.File(path).delete()
                                        return@withContext
                                    }
                                    val observed = analysis.toContext() +
                                        "\n【采集片段】通话第 ${clip.beginMillis} 至 ${clip.endMillis} 毫秒；" +
                                        (if (clip.windowEnded) "长发言的中间片段，尚未轮到回复。" else "检测到随发言节奏调整的停顿，或仅声音观察到期、用户手动提交；这是候选轮次边界，不保证语义说完。")
                                    val part = CallInput(text = observed + (if (path.isBlank()) "" else "\n【语音文件】$path"),
                                        heard = true, observation = analysis.userText.isBlank(), caption = analysis.userText,
                                        recordings = if (path.isBlank()) emptyList() else listOf(java.io.File(path)))
                                    if (part.observation) {
                                        if (clip.speechTurn) timeline.append(clip.turnId, null, !clip.windowEnded)
                                        if (timeline.isEmpty() && !typing && !clip.windowEnded) observation = part
                                    } else {
                                        observation = null
                                        // A quiet word may have been missed by local VAD.
                                        val id = if (clip.speechTurn) clip.turnId else ++speechNumber
                                        if (!clip.speechTurn && !timeline.begin(id, null)) {
                                            continuousWarning = "待处理发言已满，本次未送出，请稍后再说。"
                                        }
                                        if (!appendSpeech(id, part, !clip.windowEnded)) part.recordings.forEach { it.delete() }
                                    }
                                } else if (clip.speechTurn) {
                                    // An empty closing window still closes the same long sentence.
                                    timeline.append(clip.turnId, null, !clip.windowEnded)
                                }
                                heardReady.trySend(Unit)
                                if (manualMode && !timeline.hasSpeech() && phase == Phase.RECOGNIZING) phase = Phase.LISTENING
                            } },
                        ).run()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            AppLogger.e("VoiceCall", "Continuous capture or analysis failed", error)
                            errorMessage = "持续收音或音频分析失败：" + error.message.orEmpty()
                            phase = Phase.ERROR
                            turnJob?.cancel()
                            // Wake a session waiting on mute/input so its finally releases the microphone.
                            sessionJob?.cancel()
                        }
                    }
                }
                var greetIncoming = !openingDelivered
                while (isActive && phase != Phase.ERROR) {
                    if (muted.value && timeline.texts() == 0) {
                        phase = Phase.MUTED
                        coroutineScope {
                            val unmuted = async { muted.first { !it } }
                            try { select<Unit> {
                                unmuted.onAwait { }
                                visualReady.onReceive { }
                                typedReady.onReceive { }
                            } } finally { unmuted.cancel() }
                        }
                        if (muted.value && timeline.texts() == 0 && !canSendFrameAlone()) continue
                    }
                    coroutineScope {
                        turnJob = launch {
                            var audioFile: java.io.File? = null
                            var directFiles = emptyList<java.io.File>()
                            var visual: Visual? = null
                            var visualOnly = false
                            var sentTurn = false
                            var observationOnly = false
                            val playback = VoiceCallPlayback()
                            val owner = currentCoroutineContext().job
                            try {
                                phase = if (muted.value) Phase.MUTED else Phase.LISTENING
                                transcript = ""
                                if (!continuousCapture) {
                                    microphoneLevel = 0f
                                    recordingMillis = 0
                                    soundDetected = false
                                    submitRecording.set(false)
                                }
                                val input = if (greetIncoming) null else {
                                    takeNextInput() ?: if (muted.value) CallInput(visualOnly = true) else awaitCallInput(recognizer)
                                }
                                asidePlaying = (input?.asideId ?: 0L) > 0L
                                visualOnly = input?.visualOnly == true
                                silenceTurnActive = input?.silence == true
                                observationOnly = visualOnly || input?.observation == true
                                visual = when {
                                    visualOnly -> pendingVisual
                                    input == null || input.silence -> currentFrame()
                                    else -> input.frame?.takeIf { it.generation == cameraGeneration }
                                }
                                activeVisual = visual
                                if (visual === pendingVisual && visual != null) {
                                    pendingVisual = null
                                    visualReady.tryReceive()
                                }
                                if (visualOnly && visual == null) return@launch
                                val text = if (greetIncoming) {
                                    greetIncoming = false
                                    if (incoming) "[通话事件] 用户已接听你主动发起的电话，现在已经接通。请先对用户开口，不复述事件说明。"
                                    else "[通话事件] 你已选择接听用户打来的电话，现在已经接通。请先对用户开口，不必等用户说第一句话，不复述事件说明。"
                                } else if (visualOnly) {
                                    "[通话画面更新] 摄像头提供了新的画面；用户并没有开口。"
                                } else if (input?.typed == true) {
                                    // Typed words have no audio observations and never establish a voice reference.
                                    "[语音通话打字]\n${input.text}"
                                } else if (input?.silence == true || asidePlaying) {
                                    checkNotNull(input)
                                    input.text
                                } else if (nativeAudio) {
                                    directFiles = checkNotNull(input).recordings
                                    withContext(Dispatchers.IO) { audioFile = VoiceNoteWave.join(directFiles) }
                                    com.ai.assistance.operit.util.VoiceCallMessageText.DIRECT_CALL
                                } else input?.text.orEmpty()
                                if (text.isBlank()) return@launch
                                sentTurn = true
                                // Sound observations belong to chat context, not the spoken-word caption.
                                transcript = if (input?.heard == true) input.caption else if (asidePlaying || input?.silence == true || visualOnly || text.startsWith("[通话事件]")) "" else
                                    com.ai.assistance.operit.util.VoiceCallMessageText.forDisplay(text).removePrefix("[语音通话]").trim()
                                reply = ""
                                activeReply = ++replyNumber
                                playbackNow = playback
                                val prior = unspoken.takeIf { it.isNotBlank() && input != null && !observationOnly }
                                if (prior != null) unspoken = ""
                                phase = Phase.THINKING
                                visual?.snapshot?.join()
                                val delivery = visual?.takeIf { it.generation == cameraGeneration && it.file != null }
                                if (delivery != null) {
                                    cameraDelivery = "正在向模型发送画面"
                                    if (delivery.snapshot != null && (pendingVisual?.at ?: Long.MAX_VALUE) <= delivery.until) {
                                        pendingVisual = null
                                        visualReady.tryReceive()
                                    }
                                }
                                coroutineScope {
                                    val sentences = Channel<Triple<Int, String, Deferred<Boolean>?>>(2)
                                    val cueTimeout = if (asidePlaying) launch {
                                        delay(5000)
                                        owner.cancel()
                                    } else null
                                    val generation = async {
                                        val publicText = VoiceCallPublicText.StreamCleaner()
                                        try {
                                            val deliver: suspend (String) -> Unit = { sentence ->
                                                // Display and speech share the same public text; protocol
                                                // metadata and thinking never enter the call captions.
                                                val cleaned = WaifuMessageProcessor.cleanContentForWaifu(
                                                    TtsCleaner.clean(
                                                        publicText.clean(ChatUtils.stripOpenAiResponsesProtocolMarkup(sentence)),
                                                        cleanerRegexs,
                                                    )
                                                )
                                                if (cleaned.isNotBlank()) {
                                                    val index = playback.generated(cleaned)
                                                    val queued = (speaker as? QueuedVoiceService)?.enqueueSpeech(cleaned) {
                                                        withContext(Dispatchers.Main) {
                                                            if (owner.isActive && phase != Phase.ENDED && phase != Phase.ERROR) {
                                                                playback.started(index)
                                                                phase = Phase.SPEAKING
                                                                reply = cleaned
                                                            }
                                                        }
                                                    }
                                                    if (queued != null) playback.queued(index, queued)
                                                    sentences.send(Triple(index, cleaned, queued))
                                                }
                                            }
                                            if (asidePlaying) {
                                                deliver(text)
                                                text
                                            } else viewModel.sendVoiceCallTurn(text, chatId, if (audioAnalysis) null else audioFile?.absolutePath, roleCardId, audioAnalysis && input?.typed != true,
                                                delivery?.file?.absolutePath, delivery?.video == true, visualOnly, typed = input?.typed == true,
                                                continuous = CallInputState.continuous(continuousCapture, manualMode, muted.value), observation = input?.observation == true, silence = input?.silence == true,
                                                unspoken = prior, onTranscript = { words -> if (phase != Phase.ENDED) transcript = words }, onText = deliver)
                                        } finally {
                                            sentences.close()
                                        }
                                    }
                                    try {
                                        for ((index, sentence, queued) in sentences) {
                                            // Show the received reply while synthesis prepares audio. Previously
                                            // a failed player hid both the answer and the source of the silence.
                                            reply = sentence
                                            val played = if (queued != null) queued.await() else {
                                                playback.started(index)
                                                phase = Phase.SPEAKING
                                                reply = sentence
                                                if (speaker is SimpleVoiceProvider) {
                                                    val receipt = speaker.speakForCall(sentence)
                                                    playback.queued(index, receipt)
                                                    receipt.await()
                                                } else speaker.speak(sentence, interrupt = false)
                                            }
                                            check(played) { context.getString(R.string.voice_call_tts_failed) }
                                            playback.completed(index)
                                        }
                                        val completed = ChatUtils.stripOpenAiResponsesProtocolMarkup(
                                            ChatUtils.removeThinkingContent(generation.await())
                                        ).trim()
                                        if (delivery?.generation == cameraGeneration) cameraDelivery = "模型请求已完成（${if (visual?.video == true) "视频" else "图片"}）"
                                        openingDelivered = true
                                        if (completed.endsWith("<voice_call_end/>")) finish(EndBy.AI)
                                    } catch (cancelled: CancellationException) {
                                        // Stop audibly now, before joining a cancelled model/tool request.
                                        withContext(NonCancellable) {
                                            VoiceCallCleanup.release({ speaker.stop(); Unit }).forEach {
                                                AppLogger.e("VoiceCall", "Interrupted playback stop failed", it)
                                            }
                                        }
                                        throw cancelled
                                    } finally {
                                        cueTimeout?.cancel()
                                    }
                                }
                            } catch (timeout: TimeoutCancellationException) {
                                currentCoroutineContext().ensureActive()
                                // A timed-out provider turn is not a user hang-up. Do not
                                // send that clip again or cancel a different chat request.
                                AppLogger.w("VoiceCall", "Timed out waiting for a call turn", timeout)
                                analysisWarning = "这轮通话等待超时，未重复发送。请接着说。"
                                if (!openingDelivered) {
                                    errorMessage = "接通时等待回复超时，可重试或挂断。"
                                    phase = Phase.ERROR
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (asidePlaying) {
                                    AppLogger.w("VoiceCall", "Listening cue playback failed", e)
                                    return@launch
                                }
                                AppLogger.e("VoiceCall", "Call turn failed", e)
                                errorMessage = e.message.orEmpty()
                                if (visual?.generation == cameraGeneration) cameraDelivery = "画面请求失败：${e.message.orEmpty()}"
                                phase = Phase.ERROR
                            } finally {
                                playbackNow = null
                                activeReply = 0L
                                // Cancellation may arrive during synthesis or an STT network request.
                                // Join cleanup before allowing the next turn to acquire the microphone.
                                withContext(NonCancellable) {
                                    val cleanupErrors = VoiceCallCleanup.release({ recognizer?.cancelRecognition(); Unit }, { speaker.stop(); Unit })
                                    cleanupErrors.forEach { AppLogger.e("VoiceCall", "Call turn resource release failed", it) }
                                    if (cleanupErrors.isNotEmpty()) {
                                        errorMessage = "通话资源释放失败，请重试或挂断；已保存内容保留。"
                                        phase = Phase.ERROR
                                    }
                                    // Keep analysis recordings: their paths are part of the persisted turn.
                                    if (!audioAnalysis) audioFile?.delete()
                                    directFiles.forEach { if (it != audioFile) it.delete() }
                                    activeVisual = null
                                    clearRecognitionFrame()
                                    releaseVisual(visual)
                                    silenceTurnActive = false
                                    // Keep the last confirmed sentence on cancellation. The next turn
                                    // and the hangup event must both see the same settled history.
                                    val cue = asidePlaying
                                    asidePlaying = false
                                    playback.finish()?.takeIf { !cue || playback.spoken.isNotBlank() }?.let { text ->
                                        if (playback.spoken.isNotBlank()) lastSpoken = playback.spoken.takeLast(180)
                                        if (!cue && !owner.isActive && phase != Phase.ENDED && phase != Phase.ERROR) {
                                            unspoken = playback.unspoken
                                        }
                                        VoiceCallEvents.recordPlayback(context, chatId, roleCardId, participantName, text)
                                    }
                                    if (playback.playedAny) openingDelivered = true
                                    // Blank STT results must not restart the silence timer forever.
                                    if (sentTurn && (!observationOnly || playback.playedAny)) lastSoundAt = android.os.SystemClock.elapsedRealtime()
                                }
                            }
                        }
                        turnJob?.join()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("VoiceCall", "Call initialization failed", e)
                errorMessage = e.message.orEmpty()
                phase = Phase.ERROR
            } finally {
                withContext(NonCancellable) {
                    try {
                        VoiceCallCleanup.release({ speech?.cancelRecognition(); Unit }, { voice?.stop(); Unit })
                            .forEach { AppLogger.e("VoiceCall", "Call resource release failed", it) }
                    } finally {
                        continuousJob?.cancelAndJoin()
                        captionJob?.cancelAndJoin()
                        captionJob = null
                        enableAsides(false)
                        asideJob?.cancelAndJoin()
                        asideJob = null
                        resetCaption()
                        silenceJob?.cancelAndJoin()
                        silenceJob = null
                        while (silenceReady.tryReceive().isSuccess) { }
                        continuousJob = null
                        timeline.clear()
                        manualRecording = false
                        submitRecording.set(false)
                        recordingMillis = 0
                        microphoneLevel = 0f
                        soundDetected = false
                        observation = null
                        clearRecognitionFrame()
                        speechTurnActive.set(false)
                        while (heardReady.tryReceive().isSuccess) { }
                        VoiceCallCleanup.release({ speech?.shutdown(); Unit }, { voice?.shutdown(); Unit }, { disableCamera() })
                            .forEach { AppLogger.e("VoiceCall", "Call device shutdown failed", it) }
                        speech = null
                        voice = null
                        unspoken = ""
                        lastSpoken = ""
                        voiceReference?.delete()
                        voiceReference = null
                        pendingTypedCount = 0
                        while (typedReady.tryReceive().isSuccess) { /* No text survives a finished call. */ }
                        viewModel.setVoiceCallActive(false)
                        try {
                            VoiceCallCleanup.release({ AIForegroundService.setWakeListeningSuspendedForVoiceCall(context, false) })
                                .forEach { AppLogger.e("VoiceCall", "Wake listener resume failed", it) }
                        } finally {
                            isRunning = false
                            try { recordEndEvent()?.join() } finally { onStopped() }
                        }
                    }
                }
            }
        }
    }

    private suspend fun saveVoiceReference(recording: java.io.File) {
        var copy: java.io.File? = null
        try {
            withContext(Dispatchers.IO) {
                val file = java.io.File.createTempFile("call-voice-reference-", ".wav", context.cacheDir)
                copy = file
                recording.copyTo(file, overwrite = true)
            }
            currentCoroutineContext().ensureActive()
            voiceReference = checkNotNull(copy)
        } finally {
            if (copy !== voiceReference) copy?.delete()
        }
    }

    private data class CallInput(val frame: Visual? = null, val text: String = "", val visualOnly: Boolean = false,
        val typed: Boolean = false, val heard: Boolean = false, val observation: Boolean = false, val caption: String = "", val silence: Boolean = false,
        val asideId: Long = 0,
        val recordings: List<java.io.File> = emptyList(),
        val createdAt: Long = android.os.SystemClock.elapsedRealtime())

    private fun takeSilenceInput(): CallInput? {
        val elapsed = android.os.SystemClock.elapsedRealtime() - lastSoundAt
        if (!companionOptions.silenceEnabled || muted.value || !isConnected || phase != Phase.LISTENING ||
            hasPendingInput() || observation != null ||
            elapsed < companionOptions.silenceSeconds * 1000L) return null
        lastSoundAt = android.os.SystemClock.elapsedRealtime()
        return CallInput(text = "[通话静默] 约 ${elapsed / 1000} 秒未检测到新的说话活动；用户并未发送消息。你可以自然接话，或仅输出 <voice_call_quiet/> 继续陪伴。不要推断沉默的原因。",
            silence = true, observation = true)
    }

    private fun appendSpeech(id: Long, part: CallInput, last: Boolean): Boolean {
        if (timeline.full(id)) {
            timeline.cancel(id)
            continuousWarning = "连续发言过长，这句未送出，请分段再说。"
            heardReady.trySend(Unit)
            return false
        }
        return timeline.append(id, part, last)
    }

    // Runs on the call owner thread. A true result transfers ownership until delivery or mute.
    private fun queueDirect(clip: VoiceCallAudioRecorder.Clip): Boolean {
        if (muted.value || phase == Phase.ENDED || clip.inputEpoch != microphoneEpoch.get()) return false
        val accepted = appendSpeech(clip.turnId, CallInput(recordings = listOf(clip.file)), !clip.windowEnded)
        if (accepted && !clip.windowEnded) heardReady.trySend(Unit)
        return accepted
    }

    private fun takeNextInput(): CallInput? {
        val turn = timeline.poll()
        if (turn == null) {
            if (!timeline.isEmpty() || muted.value || speechTurnActive.get()) return null
            return observation?.takeIf { !typing &&
                android.os.SystemClock.elapsedRealtime() - it.createdAt <= 3000L }.also { observation = null }
        }
        pendingTypedCount = timeline.texts()
        if (pendingTypedCount == 0) typedReady.tryReceive()
        val clips = turn.parts
        val frame = turn.frame
        if (turn.id == 0L) return clips.single().copy(frame = frame)
        AppLogger.d("VoiceCall", "Delivering speech: count=${clips.size}")
        if (nativeAudio) return CallInput(frame = frame, recordings = clips.flatMap { it.recordings })
        val original = clips.map { it.caption }.filter { it.isNotBlank() }.joinToString(" ")
        val header = if (original.isBlank()) "[通话声音观察]" else "[语音通话转写] 【原话】$original"
        return CallInput(frame = frame, text = header + "\n【声音】连续片段，按采集时间排序；不要补齐被截断的词句。\n" +
            clips.joinToString("\n") { it.text }, heard = true, observation = original.isBlank(), caption = original,
            recordings = clips.flatMap { it.recordings })
    }

    private fun canSendFrameAlone() = VoiceCallVideoPolicy.canSendFrameAlone(
        phase = phase,
        hasFrame = cameraEnabled && pendingVisual != null,
        hasText = typing || timeline.texts() > 0,
        manualRecording = manualRecording,
        hasSpeech = if (continuousCapture) speechTurnActive.get() || timeline.hasSpeech()
            else recognizingSpeech || transcript.isNotBlank(),
    )

    private suspend fun awaitCallInput(recognizer: SpeechService?): CallInput = coroutineScope {
        if (continuousCapture) {
            while (true) {
                val input = select<CallInput?> {
                    heardReady.onReceive { takeNextInput() }
                    asideReady.onReceive { cue ->
                        cue.takeIf { asideGate.accepts(it.asideId, maySpeak(it.asideId), interimCaption) }
                    }
                    typedReady.onReceive { takeNextInput() }
                    silenceReady.onReceive { takeSilenceInput() }
                    visualReady.onReceive { if (canSendFrameAlone()) CallInput(visualOnly = true) else null }
                }
                if (input != null) return@coroutineScope input
                // Null means the speaker is still talking or a stale wake-up was consumed.
            }
        }
        val recorded = async {
            if (manualMode) {
                while (!manualRecording) manualReady.receive()
            }
            try {
                val words = recognizeTurn(checkNotNull(recognizer))
                if (words.isNotBlank()) prepareFrame(recognitionFrame)
                CallInput(frame = recognitionFrame, text = words)
            } finally { manualRecording = false }
        }
        var input: CallInput? = null
        while (input == null) {
            input = select<CallInput?> {
                recorded.onAwait { it }
                silenceReady.onReceive {
                    val silent = takeSilenceInput()
                    if (silent != null) recorded.cancelAndJoin()
                    silent
                }
                typedReady.onReceive {
                    // A typed reply cannot cancel an utterance already being recorded or transcribed.
                    // Give a concurrently arriving VAD frame time to confirm speech, just once.
                    if (!recognizingSpeech && microphoneLevel > .12f) delay(128)
                    if (recorded.isCompleted || manualRecording || recognizingSpeech || phase == Phase.RECOGNIZING ||
                        recognizer?.currentState == SpeechService.RecognitionState.PROCESSING) null
                    else {
                        recorded.cancelAndJoin()
                        takeNextInput()
                    }
                }
                visualReady.onReceive {
                    // Keep selecting text and audio together. Waiting on recorded alone strands typed input.
                    if (!canSendFrameAlone()) null
                    else {
                        recorded.cancelAndJoin()
                        takeNextInput() ?: CallInput(visualOnly = true)
                    }
                }
            }
        }
        input
    }

    fun enableCamera(video: Boolean, intervalSeconds: Int) =
        startCamera(video, intervalSeconds, CameraCharacteristics.LENS_FACING_FRONT, null)

    fun switchCamera() {
        val current = camera ?: return
        val target = current.switchTarget ?: return
        if (!cameraEnabled || !isConnected || phase == Phase.ERROR || phase == Phase.ENDED) return
        startCamera(cameraVideoMode, cameraIntervalSeconds, target, current.closedSignal)
    }

    private fun startCamera(video: Boolean, intervalSeconds: Int, facing: Int, previousClosed: Deferred<Unit>?) {
        if (!isRunning) return
        check(isConnected) { "请先等待对方接听" }
        check(if (video) supportsCameraVideo else supportsCameraImages) { "当前聊天模型没有启用对应的视觉能力" }
        check(intervalSeconds == 10 || intervalSeconds == 30) { "请选择10秒或30秒" }
        disableCamera()
        cameraEnabled = true
        cameraDelivery = "正在采集第一帧"
        cameraWarning = ""
        cameraVideoMode = video
        cameraIntervalSeconds = intervalSeconds
        val generation = cameraGeneration
        val capture = VoiceCallCamera(context, scope, video, intervalSeconds, facing = facing,
            onMedia = { file, isVideo ->
                if (!cameraEnabled || generation != cameraGeneration) file.delete() else {
                    val previous = latestVisual
                    val captured = Visual(file, isVideo, generation)
                    latestVisual = captured
                    releaseVisual(previous)
                    pendingVisual = captured
                    cameraDelivery = "新画面已采集，等待发送"
                    // Do not queue an immediate visual reply behind TTS: leave time to speak.
                    if (phase == Phase.LISTENING || phase == Phase.MUTED) visualReady.trySend(Unit)
                }
            },
            onError = { if (generation == cameraGeneration) { cameraWarning = it; disableCamera() } })
        camera = capture
        capture.start(previousClosed)
    }

    fun disableCamera() {
        cameraGeneration++
        cameraEnabled = false
        cameraDelivery = ""
        camera?.stop()
        camera = null
        val old = latestVisual
        latestVisual = null
        timeline.clearFrames()
        clearRecognitionFrame(endTurn = false)
        releaseVisual(old)
        pendingVisual = null
        while (visualReady.tryReceive().isSuccess) { /* Drop old camera wake-ups. */ }
    }

    fun reportServiceError(message: String) {
        if (!isRunning && phase != Phase.ENDED) {
            errorMessage = message
            phase = Phase.ERROR
        }
    }

    fun reportCameraError(message: String) { cameraWarning = message; disableCamera() }

    fun reconfirmVoice() {
        if (!audioAnalysis || isConfirmingVoice || (phase != Phase.LISTENING && phase != Phase.MUTED)) return
        turnJob?.cancel()
        voiceReference?.delete()
        voiceReference = null
        recordingNotice = ""
    }

    fun sendRecordingNow() {
        if (muted.value || recordingMillis <= 0 || (manualMode && !manualRecording)) return
        if (continuousListening || ((nativeAudio || manualMode) && phase == Phase.LISTENING)) {
            submitRecording.set(true)
            if (!nativeAudio && !audioAnalysis) scope.launch { speech?.stopRecognition() }
        }
    }

    private suspend fun recognizeTurn(recognizer: SpeechService): String = coroutineScope {
        val result = CompletableDeferred<String>()
        val cadence = if (manualMode) null else CallCadence()
        recognitionCadence = cadence
        var manualTimer: Job? = null
        // Reuse the STT microphone meter; no second recorder is needed for animation.
        val levels = launch {
            recognizer.volumeLevelFlow.collect {
                microphoneLevel = it.coerceIn(0f, 1f)
                // The meter is not a speech detector. Background noise alone could block typed replies forever.
                if (cadence?.started() == true) {
                    markRecognition()
                    soundDetected = true
                }
            }
        }
        // Ignore the replayed result from the previous turn; subscribe before starting recording.
        val results = launch(start = CoroutineStart.UNDISPATCHED) {
            recognizer.recognitionResultFlow.drop(1).collect {
                if (it.text.isNotBlank()) { transcript = it.text; cadence?.words(it.text); markRecognition() }
                if (it.isFinal) result.complete(it.text.trim())
            }
        }
        val errors = launch(start = CoroutineStart.UNDISPATCHED) {
            recognizer.recognitionErrorFlow.drop(1).collect {
                if (it.code != 0) result.completeExceptionally(IllegalStateException(it.message))
            }
        }
        val states = launch(start = CoroutineStart.UNDISPATCHED) {
            recognizer.recognitionStateFlow.drop(1).collect {
                if (it == SpeechService.RecognitionState.PROCESSING && phase == Phase.LISTENING) {
                    prepareFrame(recognitionFrame)
                    phase = Phase.RECOGNIZING
                }
                // Some local recognizers return to idle without publishing an empty final.
                if (!manualMode && it == SpeechService.RecognitionState.IDLE) {
                    val last = recognizer.recognitionResultFlow.value
                    result.complete(if (last.isFinal) last.text.trim() else "")
                }
            }
        }
        try {
            transcript = ""
            if (manualMode) markRecognition()
            check(recognizer.startRecognition(
                continuousMode = false,
                partialResults = true,
                silenceDurationMs = if (manualMode) Int.MAX_VALUE else 2000,
                callCadence = cadence,
            )) { context.getString(R.string.voice_call_stt_failed) }
            if (manualMode) manualTimer = launch {
                val start = android.os.SystemClock.elapsedRealtime()
                while (!result.isCompleted && phase == Phase.LISTENING) {
                    delay(100)
                    recordingMillis = android.os.SystemClock.elapsedRealtime() - start
                }
            }
            result.await()
        } finally {
            recognitionCadence = null
            manualTimer?.cancel()
            try { withContext(NonCancellable) { recognizer.cancelRecognition() } }
            finally {
                levels.cancel()
                microphoneLevel = 0f
                results.cancel()
                errors.cancel()
                states.cancel()
            }
        }
    }

    fun toggleMute() {
        if (!isConnected) return
        microphoneEpoch.incrementAndGet()
        resetCaption()
        muted.value = !muted.value
        if (muted.value && asidePlaying) turnJob?.cancel()
        submitRecording.set(false)
        recordingMillis = 0
        soundDetected = false
        microphoneLevel = 0f
        lastSoundAt = android.os.SystemClock.elapsedRealtime()
        if (muted.value) {
            if (silenceTurnActive && phase == Phase.THINKING) turnJob?.cancel()
            manualRecording = false
            timeline.clearAudio(false)
            observation = null
            while (heardReady.tryReceive().isSuccess) { }
        }
        if (muted.value && (phase == Phase.LISTENING || phase == Phase.RECOGNIZING)) {
            turnJob?.cancel()
        }
    }

    fun interrupt() {
        if (phase != Phase.THINKING && phase != Phase.SPEAKING) return
        rememberProgress()
        // sendVoiceCallTurn owns cancellation of its exact request. Playback
        // can outlive generation while another request already owns this chat.
        turnJob?.cancel()
    }

    fun finish(by: EndBy = EndBy.USER) {
        if (phase == Phase.ENDED) return
        rememberProgress()
        cancelAside(stopPlaying = true)
        endedBy = by
        manualRecording = false
        phase = Phase.ENDED
        sessionJob?.cancel()
        // A paused call has already left the session's finally block.
        if (!isRunning) recordEndEvent()
    }

    private fun recordEndEvent(): Job? {
        val by = endedBy ?: return null
        if (endRecorded) return null
        endRecorded = true
        val sender = if (by == EndBy.AI) "ai" else "user"
        val name = if (by == EndBy.AI) participantName else context.getString(R.string.message_role_user)
        val event = if (by == EndBy.SYSTEM) "通话因服务停止而结束"
            else if (isConnected) "通话结束" else "已取消拨号，未接通"
        if (by == EndBy.USER) {
            // Send once through the conversation pipeline; a history-only entry never wakes AI.
            VoiceCallEvents.sendUserOutcome(context, chatId, roleCardId,
                if (isConnected) VoiceCallUserOutcome.HUNG_UP else VoiceCallUserOutcome.CANCELLED)
            return null
        }
        return VoiceCallEvents.record(context, chatId, sender, name, event)
    }
}
