package com.ai.assistance.operit.ui.features.settings.screens

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

internal enum class SurpriseEdit { New, Draft, Add, Reply }

private val deliveryOptions = linkedMapOf("now" to "立即寄出", "timed" to "定时拆", "secret" to "秘密投递", "self" to "给自己")
private val eggOptions = linkedMapOf("wake" to "醒来", "chapter" to "读到章节", "milestone" to "达成约定")

private data class LetterForm(
    val kind: String,
    val title: String = "",
    val body: String = "",
    val media: String = "",
    val paper: String = "cream",
    val signature: String = "",
    val delivery: String = "now",
    val privateCapsule: Boolean = false,
    val delayAnswers: Boolean = false,
    val time: LocalDateTime = LocalDateTime.now().plusDays(1).truncatedTo(ChronoUnit.MINUTES),
    val trigger: String = "wake",
    val key: String = "",
) {
    val timed get() = when (kind) {
        "letter" -> delivery != "now"
        "capsule" -> true
        "question" -> delayAnswers
        else -> false
    }
    val self get() = (kind == "letter" && delivery == "self") || (kind == "capsule" && privateCapsule)

    fun submit(mode: SurpriseEdit, item: JSONObject?, draft: Boolean, send: (String, JSONObject) -> Unit) {
        val fields = JSONObject().put("body", body).put("media", media)
        if (mode == SurpriseEdit.Add) {
            send("contribute", fields.put("id", requireNotNull(item).getString("id")))
            return
        }
        fields.put("title", title).put("stationery", paper).put("signature", signature)
        if (mode == SurpriseEdit.Reply) fields.put("reply_to", requireNotNull(item).getString("id"))
        if (mode == SurpriseEdit.Draft) {
            fields.put("id", requireNotNull(item).getString("id"))
            if (draft) {
                send("edit", fields)
                return
            }
        }
        fields.put("kind", if (draft) "draft" else kind)
        // A draft stores the writing only. Switching modes must not carry a previous deadline or trigger.
        if (!draft) {
            if (timed) fields.put("at", time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
            if (self) fields.put("self", true).put("reply_to", "")
            if (kind == "letter" && delivery == "secret") fields.put("secret", true)
            if (kind == "egg") {
                fields.put("trigger", trigger)
                if (trigger != "wake") fields.put("key", key.trim())
            }
        }
        send(if (mode == SurpriseEdit.Draft) "send" else "create", fields)
    }
}

private fun initialForm(mode: SurpriseEdit, item: JSONObject?) = when (mode) {
    SurpriseEdit.Draft -> with(requireNotNull(item)) {
        LetterForm("draft", getString("title"), getString("body"), optString("media"), getString("stationery"), getString("signature"))
    }
    SurpriseEdit.Add -> LetterForm(requireNotNull(item).getString("kind"))
    SurpriseEdit.New, SurpriseEdit.Reply -> LetterForm("letter")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SurpriseChoices(options: Map<String, String>, selected: String, enabled: Boolean = true, pick: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (value, label) ->
            FilterChip(selected = selected == value, onClick = { pick(value) }, enabled = enabled, label = { Text(label) })
        }
    }
}

@Composable
internal fun SurpriseEditor(
    role: String, mode: SurpriseEdit, item: JSONObject?, busy: Boolean, error: String,
    discardTemporary: (String) -> Unit, onDismiss: () -> Unit, send: (String, JSONObject) -> Unit,
) {
    val initial = remember { initialForm(mode, item) }
    var form by remember { mutableStateOf(initial) }
    var discard by remember { mutableStateOf(false) }
    val addition = mode == SurpriseEdit.Add
    val question = form.kind == "question"
    val draft = form.kind == "draft"
    val title = when (mode) {
        SurpriseEdit.New -> "准备惊喜"
        SurpriseEdit.Draft -> "继续写草稿"
        SurpriseEdit.Add -> if (question) "我的答案" else "再放一份"
        SurpriseEdit.Reply -> "写回信"
    }
    val action = when {
        addition -> if (question) "提交答案" else "放入胶囊"
        draft -> "保存草稿"
        form.self -> "封存给自己"
        question -> "发起盲答"
        form.kind == "egg" -> "藏好彩蛋"
        form.kind == "capsule" -> "邀请一起放"
        form.delivery == "now" -> "立即寄出"
        form.delivery == "secret" -> "秘密投递"
        else -> "定时寄出"
    }
    fun close() {
        if (form != initial) discard = true else onDismiss()
    }
    fun removeUnsavedMedia() {
        // A persisted draft owns its current attachment until its edit has actually succeeded.
        if (form.media.isNotBlank() && form.media != initial.media) discardTemporary(form.media)
    }
    SurpriseDialog(title, busy, ::close, footer = {
        SurpriseFeedback(busy, error)
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!addition && !draft) OutlinedButton(enabled = !busy, onClick = {
                form.submit(mode, item, true, send)
            }) { Text("存草稿") }
            Button(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                form.submit(mode, item, draft, send)
            }) { Text(action) }
        }
    }) {
        if (addition) {
            if (question) {
                Text(requireNotNull(item).getString("title"), style = MaterialTheme.typography.titleLarge)
                Text("只可以提交一次。写好后点「提交答案」，再回详情拆开看答案。")
            } else Text("这一份会和之前放进去的内容一起封存，放入后无法单独修改。")
        } else {
            if (mode != SurpriseEdit.Reply) {
                SurpriseChoices(surpriseKinds, form.kind, !busy) { form = form.copy(kind = it) }
            }
            Delivery(form, mode, !busy) { form = it }
            OutlinedTextField(
                form.title, { form = form.copy(title = it) }, enabled = !busy,
                modifier = Modifier.fillMaxWidth(), singleLine = true, isError = form.title.length > 240,
                label = { Text(if (question) "一起回答的问题（对方可见）" else "标题（可选）") },
            )
        }
        OutlinedTextField(
            form.body, { form = form.copy(body = it) }, enabled = !busy,
            modifier = Modifier.fillMaxWidth(), minLines = 5, maxLines = 12, isError = form.body.length > 12_000,
            label = { Text(if (question) "我的答案（必填）" else "想写的话") },
            placeholder = { Text(if (question) "写下你的答案，交卷后不能再改。" else "写点什么，或只放一份附件。") },
        )
        if (form.body.length > 11_000) Text("${form.body.length} / 12000", style = MaterialTheme.typography.bodySmall)
        SurpriseAttachment(role, form.media) {
            if (!busy && form.media != it) {
                removeUnsavedMedia()
                form = form.copy(media = it)
            }
        }
        if (!addition) {
            Stationery(form, !busy) { form = it }
            if (!draft) Text("还没写完可以先存草稿。只保存文字、附件、信纸和署名，寄出前再选玩法和时间。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (discard) AlertDialog(
        onDismissRequest = { discard = false }, title = { Text("放弃这次修改？") },
        text = { Text(if (mode == SurpriseEdit.Draft) "之前存过的草稿会保留。" else "这次还没保存的内容会丢失。") },
        confirmButton = { TextButton(onClick = { removeUnsavedMedia(); onDismiss() }) { Text("放弃修改") } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("继续写") } },
    )
}

@Composable
private fun Delivery(form: LetterForm, mode: SurpriseEdit, enabled: Boolean, update: (LetterForm) -> Unit) {
    when (form.kind) {
        "letter" -> {
            val options = if (mode == SurpriseEdit.Reply) deliveryOptions - "self" else deliveryOptions
            SurpriseChoices(options, form.delivery, enabled) { update(form.copy(delivery = it)) }
            Text(when (form.delivery) {
                "timed" -> "对方先看到封好的信，到点才能拆开。"
                "secret" -> "到点前，连信封也不会让对方看见。"
                "self" -> "留给未来的自己。封好后，连自己也要等到约定时间才能看。"
                else -> "寄出后，对方就能在信箱里拆开。"
            })
        }
        "capsule" -> {
            SurpriseChoices(mapOf("both" to "一起放", "self" to "给自己"), if (form.privateCapsule) "self" else "both", enabled) {
                update(form.copy(privateCapsule = it == "self"))
            }
            Text(if (form.privateCapsule) "只有你能往里放。到点后再拆开看看过去留给自己的话。"
                else "先放入第一份内容。到点前你们都能再放，拆开前看不到对方写的内容。")
        }
        "question" -> {
            Text("对方先看到问题。各自写下答案后才能拆开，提交后不能修改。")
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("答完后还要等到约定时间", Modifier.weight(1f))
                Switch(checked = form.delayAnswers, onCheckedChange = { update(form.copy(delayAnswers = it)) }, enabled = enabled)
            }
        }
        "egg" -> {
            Text("什么时候让对方发现？", style = MaterialTheme.typography.titleSmall)
            SurpriseChoices(eggOptions, form.trigger, enabled) { update(form.copy(trigger = it, key = "")) }
            when (form.trigger) {
                "wake" -> Text("等这位助手下次实际醒来。藏彩蛋不会叫醒对方。")
                else -> {
                    val chapter = form.trigger == "chapter"
                    Text(if (chapter) "对方在书房读到标题完全相同的章节时，彩蛋就会出现。"
                        else "等对方标记完成同名约定。记得提前商量好约定名称。")
                    OutlinedTextField(form.key, { update(form.copy(key = it)) }, enabled = enabled, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), isError = form.key.length > 240,
                        label = { Text(if (chapter) "完整章节标题" else "约定名称") })
                }
            }
        }
        "draft" -> Text("先写给自己看。草稿不会寄出去，之后可以再改，或选上面的玩法转成惊喜。")
    }
    if (form.timed) DeliveryTime(form.time, enabled) { update(form.copy(time = it)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Stationery(form: LetterForm, enabled: Boolean, update: (LetterForm) -> Unit) {
    Text("信纸和落款", style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        surprisePaper.forEach { (value, choice) ->
            FilterChip(selected = value == form.paper, enabled = enabled, onClick = { update(form.copy(paper = value)) },
                leadingIcon = { Box(Modifier.size(16.dp).background(choice.second, CircleShape)) },
                label = { Text(choice.first) })
        }
    }
    OutlinedTextField(form.signature, { update(form.copy(signature = it)) }, enabled = enabled, singleLine = true,
        label = { Text("署名（可选）") }, modifier = Modifier.fillMaxWidth(), isError = form.signature.length > 120)
}

private val dayLabel = DateTimeFormatter.ofPattern("yyyy年M月d日")
private val hourLabel = DateTimeFormatter.ofPattern("HH:mm")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeliveryTime(time: LocalDateTime, enabled: Boolean, update: (LocalDateTime) -> Unit) {
    val context = LocalContext.current
    var picker by remember { mutableStateOf<String?>(null) }
    Text("可拆时间 · ${ZoneId.systemDefault().id}", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = enabled, onClick = { picker = "date" }) { Text(time.format(dayLabel)) }
        OutlinedButton(enabled = enabled, onClick = { picker = "time" }) { Text(time.format(hourLabel)) }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(enabled = enabled, onClick = { update(LocalDateTime.now().plusMinutes(10).truncatedTo(ChronoUnit.MINUTES)) }) { Text("十分钟后") }
        TextButton(enabled = enabled, onClick = { update(LocalDateTime.now().plusDays(1).truncatedTo(ChronoUnit.MINUTES)) }) { Text("明天此时") }
        TextButton(enabled = enabled, onClick = { update(LocalDateTime.now().plusYears(1).truncatedTo(ChronoUnit.MINUTES)) }) { Text("明年今天") }
    }
    if (picker != null) DisposableEffect(picker, context) {
        val dialog = if (picker == "date") {
            DatePickerDialog(context, { _, year, month, day ->
                update(LocalDateTime.of(LocalDate.of(year, month + 1, day), time.toLocalTime()))
            }, time.year, time.monthValue - 1, time.dayOfMonth).apply {
                datePicker.minDate = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }
        } else {
            TimePickerDialog(context, { _, hour, minute -> update(time.withHour(hour).withMinute(minute)) },
                time.hour, time.minute, true)
        }
        dialog.setOnDismissListener { picker = null }
        dialog.show()
        onDispose { dialog.dismiss() }
    }
}
