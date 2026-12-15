package com.ai.assistance.operit.ui.features.chat.components

import android.Manifest
import android.content.pm.PackageManager
import android.view.MotionEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewModelScope
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatViewModel
import com.ai.assistance.operit.ui.features.chat.voice.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun isVoiceSwipeCancel(deltaYpx: Float, thresholdPx: Float): Boolean =
    deltaYpx <= -thresholdPx

private enum class VoiceEnd { REVIEW, CANCEL, INTERRUPTED }

private class Recording(val pointerId: Int, val startY: Float, val tap: Boolean) {
    @Volatile var end: VoiceEnd? = null
    var cancelArmed = false
    var started = false

    fun finish(reason: VoiceEnd) {
        if (end == null) end = reason
    }
}

/** A tap recording outlives ACTION_UP. Navigation, screen lock and loss of focus
 * stop the recorder and leave a draft in the original conversation. */
@Composable
fun rememberVoiceMessageGesture(viewModel: ChatViewModel, enabled: Boolean, onTap: (() -> Unit)? = null): Modifier {
    val context = LocalContext.current
    val view = LocalView.current
    val prefs = remember { com.ai.assistance.operit.data.preferences.VoiceCallAnalysisPreferences(context) }
    val swipeCancelPx = with(LocalDensity.current) { 80.dp.toPx() }
    val chatId by viewModel.currentChatId.collectAsState()
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.showToast(if (granted) "麦克风已开启，请重新录音" else "发送语音需要麦克风权限")
    }
    var session by remember { mutableStateOf<Recording?>(null) }
    DisposableEffect(lifecycle, enabled, chatId) {
        fun interrupt() {
            session?.finish(VoiceEnd.INTERRUPTED)
            if (session?.started == false) session = null
            view.parent?.requestDisallowInterceptTouchEvent(false)
        }
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) interrupt()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            interrupt()
        }
    }
    if (!enabled) return Modifier
    return Modifier.pointerInteropFilter { event ->
        val current = session
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val target = chatId
                if (current != null || viewModel.voiceRecording.value.active) {
                    if (current?.tap == true) current.finish(VoiceEnd.REVIEW)
                    true
                } else if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) || target == null) {
                    false
                } else {
                    val tap = prefs.tapToRecord
                    // A visible stop button still stops the response. In hold mode it also
                    // supports the existing long press to queue speech during a response.
                    val stopResponse = onTap
                    val recording = Recording(event.getPointerId(0), event.getY(0), tap)
                    session = recording
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    if (tap && stopResponse != null) return@pointerInteropFilter true
                    viewModel.viewModelScope.launch {
                        try {
                            if (stopResponse != null) {
                                delay(300)
                                if (recording.end != null) return@launch
                            }
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                                != PackageManager.PERMISSION_GRANTED) {
                                permission.launch(Manifest.permission.RECORD_AUDIO)
                                return@launch
                            }
                            check(VoiceCallRuntime.controller == null && VoiceCallIncoming.pending == null) {
                                "请先结束通话或处理来电"
                            }
                            // Capture from the first press on a mic. A 300 ms delay here can
                            // discard the whole word before a short recording even starts.
                            recording.started = true
                            val recorder = VoiceCallAudioRecorder(context.applicationContext)
                            viewModel.beginVoiceRecording(tap) { cancel ->
                                recording.finish(if (cancel) VoiceEnd.CANCEL else VoiceEnd.REVIEW)
                            }
                            val file = recorder.recordTurn(
                                shouldSubmit = { recording.end != null },
                                manual = true,
                                onProgress = { rms, millis, _ -> viewModel.updateVoiceRecording(true, rms, millis) }
                            )
                            when (recording.end ?: VoiceEnd.INTERRUPTED) {
                                VoiceEnd.REVIEW -> viewModel.sendVoiceMessage(file, recorder.lastQuietIntervals, target)
                                VoiceEnd.INTERRUPTED -> viewModel.saveInterruptedVoiceMessage(file, recorder.lastQuietIntervals, target)
                                VoiceEnd.CANCEL -> file.delete()
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            com.ai.assistance.operit.util.AppLogger.e("VoiceMessage", "Recording failed", error)
                            viewModel.showToast(error.message.orEmpty())
                        } finally {
                            if (recording.started) viewModel.updateVoiceRecording(false)
                            if (session === recording) session = null
                            view.parent?.requestDisallowInterceptTouchEvent(false)
                        }
                    }
                    true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (current != null && !current.tap && current.end == null) {
                    val index = event.findPointerIndex(current.pointerId)
                    if (index < 0) current.finish(VoiceEnd.INTERRUPTED)
                    else {
                        val armed = isVoiceSwipeCancel(event.getY(index) - current.startY, swipeCancelPx)
                        if (current.cancelArmed != armed) {
                            current.cancelArmed = armed
                            viewModel.updateVoiceCancelArmed(armed)
                        }
                    }
                }
                current != null
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (current != null && (event.actionMasked == MotionEvent.ACTION_CANCEL ||
                        event.getPointerId(event.actionIndex) == current.pointerId)) {
                    when {
                        event.actionMasked == MotionEvent.ACTION_CANCEL -> current.finish(VoiceEnd.INTERRUPTED)
                        current.cancelArmed -> current.finish(VoiceEnd.CANCEL)
                        !current.started && current.end == null -> {
                            current.finish(VoiceEnd.CANCEL)
                            onTap?.invoke()
                        }
                        !current.tap -> current.finish(VoiceEnd.REVIEW)
                    }
                    if (!current.started) session = null
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                current != null
            }
            else -> current != null
        }
    }
}
