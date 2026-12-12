package com.ai.assistance.operit.ui.features.chat.voice

import android.content.Context
import java.io.File
import com.ai.assistance.operit.terminal.TerminalManager
import com.ai.assistance.operit.terminal.provider.type.LocalTerminalProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Runs the requested Python stack on the phone's Linux environment, never a remote server. */
class VoiceLocalAnalysis(private val context: Context) {
    suspend fun analyze(recording: File, onStage: (String) -> Unit): String = withContext(Dispatchers.IO) {
        check(TerminalManager.getInstance(context).initializeEnvironment()) {
            "本地声学分析需要 Operit 终端：请在终端设置完成 Linux / Python 环境安装后重试。原录音已保存。"
        }
        // Select the local provider explicitly; a user's SSH terminal setting must not upload audio.
        val terminal = LocalTerminalProvider(context)
        // The terminal maps app-private storage. Android's Downloads provider may
        // rename an archive and does not grant creation of arbitrary sidecars.
        val work = File(context.filesDir, "voice_analysis").apply { check(isDirectory || mkdirs()) }
        val wav = File.createTempFile("measure-", ".wav", work)
        var stage = "准备本地录音"
        fun progress(value: String) { stage = value; onStage(value) }
        try {
            recording.copyTo(wav, overwrite = true)
            suspend fun run(command: String): String {
                val result = terminal.executeHiddenCommand(command, "voice-acoustics", 3_600_000L)
                check(result.isOk && result.exitCode == 0) {
                    "$stage 失败（${result.state}，退出码 ${result.exitCode}）" +
                        (result.error + " " + result.output).takeLast(600)
                }
                return result.output
            }
            fun quote(value: String) = "'" + value.replace("'", "'\"'\"'") + "'"
            val source = quote(wav.absolutePath)
            val script = File(work, "analyze.py")
            context.assets.open("voice_analysis/analyze.py").use { input ->
                script.outputStream().use { output -> input.copyTo(output) }
            }
            progress("发送中 · 检查本地分析依赖（首次可能安装）")
            run("mkdir -p ~/.operit/voice-analysis && " +
                "(test -x ~/.operit/voice-analysis/venv/bin/python || python3 -m venv ~/.operit/voice-analysis/venv) && " +
                "(test -f ~/.operit/voice-analysis/.deps-1.2.1-0.11.0 || (" +
                "~/.operit/voice-analysis/venv/bin/python -m pip install --disable-pip-version-check faster-whisper==1.2.1 librosa==0.11.0 && " +
                "touch ~/.operit/voice-analysis/.deps-1.2.1-0.11.0)) && " +
                "(test -f ~/.operit/voice-analysis/.opencc-0.1.7 || (" +
                "~/.operit/voice-analysis/venv/bin/python -m pip install --disable-pip-version-check opencc-python-reimplemented==0.1.7 && " +
                "touch ~/.operit/voice-analysis/.opencc-0.1.7))")
            val command = "OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=2 ~/.operit/voice-analysis/venv/bin/python " +
                quote(script.absolutePath) + " "
            progress("发送中 · 本地 Whisper small 词时间（只用已缓存模型）")
            run("HF_HUB_OFFLINE=1 " + command + "transcribe " + source)
            progress("发送中 · 本地音量与音高（每 0.1 秒）")
            run(command + "features " + source)
            progress("发送中 · 对齐词时间与停顿")
            // Read the atomic UTF-8 file, not a multi-kilobyte terminal line which
            // may split a Chinese character across reads or be logged by the shell.
            run(command + "align " + source + " > /dev/null")
            val result = File(wav.path + ".analysis.json")
            val summary = JSONObject(result.readText()).getString("context")
            val report = File(work, recording.name + ".analysis.json")
            check(result.renameTo(report)) { "无法保存本地声学报告" }
            return@withContext "\n【本地声学测量】Whisper 的词级边界是估计值，不保证逐字准确；词间间隔可能包含未识别声音，不等于静音。" +
                "音量为数字录音 dBFS（不是声压级），音高为有声帧平均 Hz。这里的词不作身份判断，也不替代原模型的声源判断和转写。\n" + summary
        } finally {
            listOf("", ".words.json", ".frames.json", ".analysis.json").forEach { suffix ->
                File(wav.path + suffix).delete()
                File(wav.path + suffix + ".tmp").delete()
            }
            withContext(kotlinx.coroutines.NonCancellable) { terminal.disconnect() }
        }
    }
}
