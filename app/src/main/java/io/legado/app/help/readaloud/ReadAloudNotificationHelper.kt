package io.legado.app.help.readaloud

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect

/**
 * 听书系统媒体通知的封面处理与 TTS 进度估算（纯函数可 JVM 单测）。
 *
 * 系统媒体卡片会用封面位图生成整卡背景；浅色封面的白字会看不清，
 * 故先把封面亮度压到阈值以内再交给系统（缩略图/背景都会随之变暗一点）。
 */
private const val MAX_ARTWORK_LUMA = 72f
private const val MAX_ARTWORK_DIMENSION = 320

internal const val READ_ALOUD_TTS_BASE_CHARS_PER_MINUTE = 120f

internal fun readAloudArtworkLumaScale(coverRgb: Int): Float {
    val r = (coverRgb ushr 16) and 0xFF
    val g = (coverRgb ushr 8) and 0xFF
    val b = coverRgb and 0xFF
    val luma = 0.299f * r + 0.587f * g + 0.114f * b
    return if (luma > MAX_ARTWORK_LUMA) MAX_ARTWORK_LUMA / luma else 1f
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
            val alpha = (pixel ushr 24) and 0xFF
            if (alpha < 0x40) continue
            r += (pixel ushr 16) and 0xFF
            g += (pixel ushr 8) and 0xFF
            b += pixel and 0xFF
            count++
        }
    }
    if (count == 0L) return null
    return (0xFF shl 24) or
        (((r / count).toInt().coerceIn(0, 255)) shl 16) or
        (((g / count).toInt().coerceIn(0, 255)) shl 8) or
        ((b / count).toInt().coerceIn(0, 255))
}

/** 生成交给系统媒体通知的封面：限尺寸 + 压暗到可读亮度。 */
internal fun readAloudNotificationArtwork(cover: Bitmap): Bitmap {
    val average = readAloudNotificationAverageColor(cover) ?: 0xFF808080.toInt()
    val scale = readAloudArtworkLumaScale(average)
    val maxSide = maxOf(cover.width, cover.height)
    val factor = if (maxSide > MAX_ARTWORK_DIMENSION) {
        MAX_ARTWORK_DIMENSION.toFloat() / maxSide
    } else {
        1f
    }
    val width = (cover.width * factor).toInt().coerceAtLeast(1)
    val height = (cover.height * factor).toInt().coerceAtLeast(1)
    val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(output)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    if (scale < 0.999f) {
        val matrix = ColorMatrix().apply { setScale(scale, scale, scale, 1f) }
        paint.colorFilter = ColorMatrixColorFilter(matrix)
    }
    canvas.drawBitmap(cover, null, Rect(0, 0, width, height), paint)
    return output
}

internal data class ReadAloudProgressTimeline(
    val durationMs: Long,
    val positionMs: Long,
)

/**
 * TTS 段落进度 → 系统媒体进度条时间轴。
 * 系统进度条只能显示 mm:ss，故按朗读单元字符数比例估算章节总时长与当前位置；
 * 进度条比例仍等价于「当前段 / 总段数」的字符加权位置，足够判断本章大致进度。
 */
internal fun readAloudTtsProgressTimeline(
    units: List<String>,
    index: Int,
    charsPerMinute: Float,
): ReadAloudProgressTimeline? {
    if (units.isEmpty()) return null
    val weights = units.map { it.length.coerceAtLeast(1) }
    val totalWeight = weights.sum().coerceAtLeast(1)
    val safeIndex = index.coerceIn(0, units.lastIndex)
    val priorWeight = weights.take(safeIndex).sum()
    val cpm = charsPerMinute.coerceAtLeast(1f)
    val durationMs = (totalWeight / cpm * 60_000f).toLong().coerceAtLeast(1_000L)
    val positionMs = (priorWeight.toLong() * durationMs / totalWeight).coerceIn(0L, durationMs)
    return ReadAloudProgressTimeline(durationMs, positionMs)
}

/** 系统媒体进度条拖动时间 → TTS 朗读单元下标（按字符数比例反查）。 */
internal fun readAloudTtsSeekIndex(
    units: List<String>,
    positionMs: Long,
    durationMs: Long,
): Int {
    if (units.isEmpty()) return 0
    val weights = units.map { it.length.coerceAtLeast(1) }
    val totalWeight = weights.sum().coerceAtLeast(1)
    val fraction = if (durationMs > 0) {
        (positionMs.toDouble() / durationMs).coerceIn(0.0, 1.0)
    } else {
        0.0
    }
    val target = fraction * totalWeight
    var cumulative = 0L
    for (i in weights.indices) {
        cumulative += weights[i]
        if (target < cumulative) return i
    }
    return units.lastIndex
}
