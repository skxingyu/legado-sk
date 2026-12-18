package io.legado.app.help.readaloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudNotificationCardTest {

    private fun luma(color: Int): Float {
        val r = (color ushr 16) and 0xFF
        val g = (color ushr 8) and 0xFF
        val b = color and 0xFF
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    /** 浅色/白色封面必须压暗到能承载白色文字（旧系统媒体卡片白底白字看不清）。 */
    @Test
    fun lightCoverArtworkIsDarkened() {
        listOf(0xFFFFFFFF.toInt(), 0xFFF5F5F5.toInt(), 0xFFE0D8B0.toInt()).forEach { coverRgb ->
            val scale = readAloudArtworkLumaScale(coverRgb)
            assertTrue(
                "浅色封面必须压暗：cover=${Integer.toHexString(coverRgb)} scale=$scale",
                luma(coverRgb) * scale <= 61f,
            )
        }
    }

    @Test
    fun darkCoverArtworkKeepsOriginalBrightness() {
        val dark = 0xFF402020.toInt()
        assertEquals(1f, readAloudArtworkLumaScale(dark))
        assertTrue(luma(dark) * readAloudArtworkLumaScale(dark) < 61f)
    }

    @Test
    fun ttsTimelineUsesCharacterProportions() {
        val units = listOf("aaaa", "bbbb", "cc")
        val timeline = readAloudTtsProgressTimeline(units, index = 1, charsPerMinute = 120f)
        // 10 字 / 120字每分钟 = 5 秒；第 2 段前已读 4 字 = 40%
        assertEquals(5_000L, timeline!!.durationMs)
        assertEquals(2_000L, timeline.positionMs)
    }

    @Test
    fun ttsTimelineFirstUnitStartsAtZero() {
        val timeline = readAloudTtsProgressTimeline(listOf("abc", "def"), index = 0, charsPerMinute = 120f)
        assertEquals(0L, timeline!!.positionMs)
        assertTrue(timeline.durationMs >= 1_000L)
    }

    @Test
    fun ttsTimelineEmptyUnitsReturnsNull() {
        assertNull(readAloudTtsProgressTimeline(emptyList(), index = 0, charsPerMinute = 120f))
    }

    @Test
    fun ttsSeekMapsTimeBackToUnitByCharacterRatio() {
        val units = listOf("aaaa", "bbbb", "cc")
        assertEquals(0, readAloudTtsSeekIndex(units, positionMs = 0L, durationMs = 5_000L))
        assertEquals(1, readAloudTtsSeekIndex(units, positionMs = 2_000L, durationMs = 5_000L))
        assertEquals(2, readAloudTtsSeekIndex(units, positionMs = 4_000L, durationMs = 5_000L))
        assertEquals(2, readAloudTtsSeekIndex(units, positionMs = 5_000L, durationMs = 5_000L))
    }

    @Test
    fun ttsSeekClampsOutOfRangeTime() {
        val units = listOf("a", "b", "c")
        assertEquals(0, readAloudTtsSeekIndex(units, positionMs = -50L, durationMs = 3_000L))
        assertEquals(2, readAloudTtsSeekIndex(units, positionMs = 9_999L, durationMs = 3_000L))
    }
}
