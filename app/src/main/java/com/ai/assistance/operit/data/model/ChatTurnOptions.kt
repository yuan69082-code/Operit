package com.ai.assistance.operit.data.model

data class ChatTurnOptions(
    val subjectInboxId: String? = null,
    val subjectDispatch: Boolean = false,
    val subjectInputTimestamp: Long? = null,
    val acceptedAttachments: List<AttachmentInfo>? = null,
    val acceptedReplyTo: ChatMessage? = null,
    val persistTurn: Boolean = true,
    val voiceMessageTimestamp: Long? = null,
    val onUserMessagePersisted: (() -> Unit)? = null,
    val onUserMessageRejected: ((String) -> Unit)? = null,
    val notifyReply: Boolean? = null,
    val hideUserMessage: Boolean = false,
    val disableWarning: Boolean = false,
    val voiceCall: Boolean = false,
    val voiceCallOutcome: VoiceCallUserOutcome? = null,
    val voiceCallAudioPath: String? = null,
    val voiceCallVisualPath: String? = null,
    val voiceCallVisualIsVideo: Boolean = false,
    val voiceCallVisualOnly: Boolean = false,
    val onVoiceCallVisualStored: ((String) -> Unit)? = null,
    val voiceCallAudioAnalyzed: Boolean = false,
    val voiceCallTyped: Boolean = false,
    val voiceCallContinuous: Boolean = false,
    val voiceCallObservation: Boolean = false,
    val voiceCallSilence: Boolean = false,
    val voiceCallEvent: Boolean = false,
    val voiceCallDecision: Boolean = false,
    // Transient delivery callback; never persisted as conversation data.
    val onVoiceCallText: (suspend (String) -> Unit)? = null,
    val onVoiceCallTranscript: ((String) -> Unit)? = null,
    val onVoiceCallComplete: ((String) -> Unit)? = null,
    val proactiveWake: Boolean = false,
    val onCompanionComplete: ((String) -> Unit)? = null,
    val onCompanionFailure: ((Throwable) -> Unit)? = null,
    val notificationReply: Boolean = false,
    val queuedMessageId: Long? = null,
    val interject: Boolean = false,
    val voiceCallActive: (() -> Boolean)? = null,
    val onVoiceCallToolContinuation: (() -> Unit)? = null,
    // Previous output, private to the next call request. Never add this to the user record.
    val voiceCallUnspoken: String? = null
) {
    val detachedText: Boolean get() = notificationReply || queuedMessageId != null
    val voiceCallEnded: Boolean get() = voiceCallOutcome != null
}
