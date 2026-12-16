package io.legado.app.help.readaloud

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import io.legado.app.service.ReadAloudProgress

/**
 * 听书通知卡片的配色与进度换算（纯函数，便于 JVM 单测直接断言行为）。
 *
 * 背景由封面取主色后**压暗到固定阈值以内**，配合固定白色文字，
 * 保证任意封面（尤其浅色/白色封面）下文字对比度都不退化。
 */
private const val MAX_CARD_LUMA = 60f
private const val DARK_BASE_R = 24
private const val DARK_BASE_G = 20
private const val DARK_BASE_B = 18

internal fun readAloudNotificationCardColor(coverRgb: Int): Int {
    val r = (coverRgb ushr 16) and 0xFF
    val g = (coverRgb ushr 8) and 0xFF
    val b = coverRgb and 0xFF
    val luma = 0.299f * r + 0.587f * g + 0.114f * b
    val scale = if (luma > MAX_CARD_LUMA) MAX_CARD_LUMA / luma else 1f
    fun channel(c: Int, base: Int): Int =
        (c * scale * 0.78f + base * 0.22f).toInt().coerceIn(0, 255)
    return (0xFF shl 24) or
        (channel(r, DARK_BASE_R) shl 16) or
        (channel(g, DARK_BASE_G) shl 8) or
        channel(b, DARK_BASE_B)
}

internal fun readAloudNotificationCardBottomColor(topColor: Int): Int {
    val r = (topColor ushr 16) and 0xFF
    val g = (topColor ushr 8) and 0xFF
    val b = topColor and 0xFF
    return (0xFF shl 24) or
        (((r * 0.62f).toInt().coerceIn(0, 255)) shl 16) or
        (((g * 0.62f).toInt().coerceIn(0, 255)) shl 8) or
        ((b * 0.62f).toInt().coerceIn(0, 255))
}

internal data class ReadAloudNotificationProgress(
    val max: Int,
    val progress: Int,
)

/** 通知进度条范围：TTS 按段（max=总段数-1），书源音频按毫秒。无进度返回 null。 */
internal fun readAloudNotificationProgressSpan(
    progress: ReadAloudProgress?,
): ReadAloudNotificationProgress? {
    if (progress == null) return null
    return when (progress.kind) {
        ReadAloudProgress.Kind.PARAGRAPH -> {
            if (progress.total <= 1) {
                ReadAloudNotificationProgress(max = 1, progress = 1)
            } else {
                ReadAloudNotificationProgress(
                    max = progress.total - 1,
                    progress = progress.position.coerceIn(0, progress.total - 1),
                )
            }
        }
        ReadAloudProgress.Kind.TIME -> ReadAloudNotificationProgress(
            max = progress.total.coerceAtLeast(1),
            progress = progress.position.coerceIn(0, progress.total),
        )
    }
}

internal fun readAloudNotificationAverageColor(cover: Bitmap?): Int? {
    if (cover == null || cover.width <= 0 || cover.height <= 0) return null
    val steps = 24
    var r = 0L
    var g = 0L
    var b = 0L
    var count = 0L
    for (y in 0 until steps) {
        val py = ((y + 0.5f) * cover.height / steps).toInt().coerceIn(0, cover.height - 1)
        for (x in 0 until steps) {
            val px = ((x + 0.5f) * cover.width / steps).toInt().coerceIn(0, cover.width - 1)
            val pixel = cover.getPixel(px, py)
            if (Color.alpha(pixel) < 0x40) continue
            r += (pixel ushr 16) and 0xFF
            g += (pixel ushr 8) and 0xFF
            b += pixel and 0xFF
            count++
        }
    }
    if (count == 0L) return null
    return Color.rgb((r / count).toInt(), (g / count).toInt(), (b / count).toInt())
}

internal fun readAloudNotificationCardBackground(
    topColor: Int,
    bottomColor: Int,
    widthPx: Int,
    heightPx: Int,
    radiusPx: Float,
): Bitmap {
    val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, 0f, heightPx.toFloat(),
            topColor, bottomColor, Shader.TileMode.CLAMP
        )
    }
    val rect = RectF(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
    canvas.drawRoundRect(rect, radiusPx, radiusPx, paint)
    return bitmap
}

internal fun readAloudNotificationCoverThumbnail(
    cover: Bitmap,
    sizePx: Int,
    radiusPx: Float,
): Bitmap {
    val output = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(output)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val clip = Path().apply {
        addRoundRect(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), radiusPx, radiusPx, Path.Direction.CW)
    }
    canvas.clipPath(clip)
    val scale = maxOf(sizePx.toFloat() / cover.width, sizePx.toFloat() / cover.height)
    val srcW = (sizePx / scale).toInt().coerceAtLeast(1)
    val srcH = (sizePx / scale).toInt().coerceAtLeast(1)
    val src = Rect(
        (cover.width - srcW) / 2,
        (cover.height - srcH) / 2,
        (cover.width - srcW) / 2 + srcW,
        (cover.height - srcH) / 2 + srcH,
    )
    canvas.drawBitmap(cover, src, Rect(0, 0, sizePx, sizePx), paint)
    return output
}
