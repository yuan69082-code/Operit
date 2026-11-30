package com.ai.assistance.operit.ui.features.chat.components.part

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.core.companion.CompanionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/** Only translates already-visible model output. Never writes a chat message or memory. */
@Composable
internal fun ThoughtTranslationControl(original: String, message: String): String {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val surrounding = remember(message) {
        message.replace(Regex("<(think|thinking)(?:\\s[^>]*)?>[\\s\\S]*?</\\1>"), "")
            .replace(Regex("<(tool|tool_result)(?:\\s[^>]*)?>[\\s\\S]*?</\\1>"), "").take(3000)
    }
    val key = remember(original, surrounding) {
        "thought-translation:" + MessageDigest.getInstance("SHA-256")
            .digest((com.ai.assistance.operit.util.LocaleUtils.getCurrentLanguage(context) + "\n" + original + "\n" + surrounding).toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
    var translated by remember(key) { mutableStateOf("") }
    var showTranslation by remember(key) { mutableStateOf(false) }
    var busy by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf("") }
    LaunchedEffect(key) {
        try { translated = withContext(Dispatchers.IO) { CompanionStore(context).read(key).optString("translation") } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "已保存的译文读取失败，可重新翻译。" }
    }
    Row {
        TextButton(enabled = !busy, onClick = {
            if (translated.isNotBlank()) showTranslation = !showTranslation
            else {
                busy = true
                scope.launch {
                    try {
                        error = ""
                        val result = withContext(Dispatchers.IO) {
                            EnhancedAIService.getInstance(context).translateText(original, surroundingContext = surrounding)
                                .also { text ->
                                    check(text.isNotBlank()) { "模型未返回译文，请重试" }
                                    CompanionStore(context).update(key) { it.put("translation", text) }
                                }
                        }
                        translated = result
                        showTranslation = true
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failure.message ?: "翻译失败，请检查翻译模型配置" }
                    finally { busy = false }
                }
            }
        }) { Text(if (busy) "模型翻译中…" else if (showTranslation) "查看原文" else if (translated.isNotBlank()) "查看译文" else "用模型翻译") }
    }
    Text("使用设置中的翻译模型，按需调用并计费；译文仅供查看。", style = MaterialTheme.typography.labelSmall)
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    return if (showTranslation && translated.isNotBlank()) translated else original
}
