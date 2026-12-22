package com.ai.assistance.operit.ui.features.chat.voice

import org.junit.Test

class CallAsidePolicyTest {
    @Test fun doNotInterjectOnStopAgreementOrQuestions() = CallAsideChecks.letCallerSpeak()
    @Test fun onlyExplicitShortSpeechCanBeReadAloud() = CallAsideChecks.onlyShortSpeech()
}
