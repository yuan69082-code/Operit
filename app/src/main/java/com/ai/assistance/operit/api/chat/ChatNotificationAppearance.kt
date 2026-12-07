package com.ai.assistance.operit.api.chat

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.ai.assistance.operit.R

/** Theme only the content; Android retains its secure RemoteInput and notification controls. */
internal object ChatNotificationAppearance {
    fun apply(
        builder: NotificationCompat.Builder,
        context: Context,
        title: String,
        text: String,
        avatar: Bitmap?,
        open: PendingIntent,
        dismiss: PendingIntent?,
    ) {
        val roundAvatar = avatar?.let(::roundAvatar)
        fun card(layout: Int) = RemoteViews(context.packageName, layout).apply {
            setTextViewText(R.id.chat_notice_name, title)
            setTextViewText(R.id.chat_notice_text, text)
            setOnClickPendingIntent(R.id.chat_notice_card, open)
            if (roundAvatar != null) setImageViewBitmap(R.id.chat_notice_avatar, roundAvatar)
            setViewVisibility(R.id.chat_notice_close, if (dismiss == null) View.GONE else View.VISIBLE)
            if (dismiss != null) setOnClickPendingIntent(R.id.chat_notice_close, dismiss)
        }
        builder
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(card(R.layout.chat_notification_cream_compact))
            .setCustomBigContentView(card(R.layout.chat_notification_cream))
            // Heads-up content can be limited to 88dp. The expanded four-line card exceeds
            // that budget; use the same 48dp content as the collapsed notification instead.
            .setCustomHeadsUpContentView(card(R.layout.chat_notification_cream_compact))
    }

    private fun roundAvatar(source: Bitmap): Bitmap {
        val size = 96
        val result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val scale = size.toFloat() / minOf(source.width, source.height)
        val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply {
                setScale(scale, scale)
                postTranslate((size - source.width * scale) / 2f, (size - source.height * scale) / 2f)
            })
        }
        Canvas(result).drawCircle(size / 2f, size / 2f, size / 2f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader })
        return result
    }
}
