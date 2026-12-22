package com.ai.assistance.operit.ui.features.chat.voice

import android.content.Context
import com.k2fsa.sherpa.ncnn.RecognizerConfig
import com.k2fsa.sherpa.ncnn.SherpaNcnn
import com.k2fsa.sherpa.ncnn.getDecoderConfig
import com.k2fsa.sherpa.ncnn.getFeatureExtractorConfig
import com.k2fsa.sherpa.ncnn.getModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One local decoder per continuous call. These previews never go into chat history. */
class CallLiveCaptions(context: Context) {
    @Volatile var available: Boolean = false
        private set

    private val assets = context.applicationContext.assets
    private val buffer = CallCaptionBuffer()
    private val ready = Channel<Unit>(Channel.CONFLATED)

    fun offer(turnId: Long, epoch: Int, pcm: ShortArray, count: Int) {
        if (buffer.offer(turnId, epoch, pcm, count)) ready.trySend(Unit)
    }

    fun offerPcm16(turnId: Long, epoch: Int, bytes: ByteArray) {
        if (buffer.offerPcm16(turnId, epoch, bytes)) ready.trySend(Unit)
    }

    fun end(turnId: Long) {
        buffer.end(turnId)
        ready.trySend(Unit)
    }

    suspend fun run(onPartial: suspend (turnId: Long, epoch: Int, text: String) -> Unit) {
        try {
            withContext(Dispatchers.Default) {
                val recognizer = openDecoder()
                try {
                    currentCoroutineContext().ensureActive()
                    available = true
                    var decoding: CallCaptionBuffer.Segment? = null
                    var last = ""
                    for (signal in ready) {
                        currentCoroutineContext().ensureActive()
                        val batch = buffer.drain()
                        if (decoding != null && !buffer.current(decoding)) {
                            // Recreate the stream, including feature-extractor and language state.
                            recognizer.reset(recreate = true)
                            decoding = null
                            last = ""
                        }
                        if (batch == null || !buffer.current(batch.segment)) continue
                        decoding = batch.segment
                        val samples = FloatArray(batch.pcm.size) { batch.pcm[it] / 32768f }
                        recognizer.acceptSamples(samples)
                        while (recognizer.isReady() && buffer.current(batch.segment)) {
                            currentCoroutineContext().ensureActive()
                            recognizer.decode()
                        }
                        val words = recognizer.text.trim()
                        if (words.isEmpty() || words == last) continue
                        last = words
                        withContext(Dispatchers.Main.immediate) {
                            // Mute, hangup or another turn may have happened during JNI decoding.
                            if (buffer.current(batch.segment)) {
                                onPartial(batch.segment.turn, batch.segment.epoch, words)
                            }
                        }
                    }
                } finally {
                    available = false
                    recognizer.release()
                }
            }
        } catch (error: LinkageError) {
            throw IllegalStateException("本机无法加载实时字幕识别组件", error)
        } finally {
            buffer.close()
            ready.cancel()
        }
    }

    private fun openDecoder(): SherpaNcnn {
        // The bundled bilingual profile uses relative paths. Load directly from APK assets,
        // without opening another AudioRecord or copying model files on each call.
        val profile = checkNotNull(getModelConfig(type = 2, useGPU = false)) { "缺少中英文字幕模型配置" }
        fun asset(path: String): String {
            val name = "models/$path"
            assets.open(name).use { check(it.read() >= 0) { "实时字幕模型文件为空：$name" } }
            return name
        }
        val model = profile.copy(
            encoderParam = asset(profile.encoderParam), encoderBin = asset(profile.encoderBin),
            decoderParam = asset(profile.decoderParam), decoderBin = asset(profile.decoderBin),
            joinerParam = asset(profile.joinerParam), joinerBin = asset(profile.joinerBin),
            tokens = asset(profile.tokens), numThreads = 1,
        )
        return SherpaNcnn(
            config = RecognizerConfig(
                featConfig = getFeatureExtractorConfig(sampleRate = 16000f, featureDim = 80),
                modelConfig = model,
                decoderConfig = getDecoderConfig(method = "greedy_search", numActivePaths = 4),
                enableEndpoint = false,
            ),
            assetManager = assets,
        )
    }
}
