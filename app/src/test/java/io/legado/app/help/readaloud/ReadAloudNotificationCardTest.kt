package io.legado.app.help.readaloud

import io.legado.app.service.ReadAloudProgress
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

    /** 浅色/白色封面必须被压暗到能承载白色文字（旧通知的毛病就是白底白字看不清）。 */
    @Test
    fun lightCoverIsDarkenedForReadableWhiteText() {
        val colors = listOf(0xFFFFFFFF.toInt(), 0xFFF5F5F5.toInt(), 0xFFE0D8B0.toInt())
        colors.forEach { cover ->
            val card = readAloudNotificationCardColor(cover)
            assertTrue("浅色封面必须压暗：cover=${Integer.toHexString(cover)} card=${Integer.toHexString(card)}", luma(card) <= 60f)
            val bottom = readAloudNotificationCardBottomColor(card)
            assertTrue("渐变底部不得比顶部更亮", luma(bottom) <= luma(card))
        }
    }

    @Test
    fun darkCoverStaysDarkAndKeepsTone() {
        val card = readAloudNotificationCardColor(0xFF6B1E1E.toInt())
        assertTrue(luma(card) <= 60f)
        val r = (card ushr 16) and 0xFF
        val g = (card ushr 8) and 0xFF
        assertTrue("暗红封面应保留红色倾向", r > g)
    }

    @Test
    fun paragraphProgressMapsToParagraphIndex() {
        val span = readAloudNotificationProgressSpan(
            ReadAloudProgress(1, position = 5, total = 20, kind = ReadAloudProgress.Kind.PARAGRAPH)
        )
        assertEquals(ReadAloudNotificationProgress(max = 19, progress = 5), span)
    }

    @Test
    fun singleParagraphProgressIsFull() {
        val span = readAloudNotificationProgressSpan(
            ReadAloudProgress(1, position = 0, total = 1, kind = ReadAloudProgress.Kind.PARAGRAPH)
        )
        assertEquals(ReadAloudNotificationProgress(max = 1, progress = 1), span)
    }

    @Test
    fun timeProgressUsesMilliseconds() {
        val span = readAloudNotificationProgressSpan(
            ReadAloudProgress(1, position = 1200, total = 5000, kind = ReadAloudProgress.Kind.TIME)
        )
        assertEquals(ReadAloudNotificationProgress(max = 5000, progress = 1200), span)
    }

    @Test
    fun nullProgressReturnsNull() {
        assertNull(readAloudNotificationProgressSpan(null))
    }
}
