package io.legado.app.data.entities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 高亮日夜双色的合并规则：夜间逐位覆盖、未设置位回落白天、白天/墨水屏走白天。
 * 回归锁对应 HighlightRule.effectiveStyleColors 与 TextChapterLayout.highlightNightMode。
 */
class HighlightStyleColorsTest {

    private val day = mapOf(3 to 0xFF112233.toInt(), 16 to 0xFF445566.toInt())
    private val night = mapOf(16 to 0xFF778899.toInt(), 3 to 0)

    @Test
    fun nightModeOverridesOnlyConfiguredBits() {
        val merged = effectiveHighlightStyleColors(day, night, isNightTheme = true)
        assertEquals(0xFF112233.toInt(), merged[3])
        assertEquals(0xFF778899.toInt(), merged[16])
    }

    @Test
    fun zeroInNightMeansFollowDay() {
        val merged = effectiveHighlightStyleColors(
            day = mapOf(3 to 1),
            night = mapOf(3 to 0),
            isNightTheme = true
        )
        assertEquals(1, merged[3])
    }

    @Test
    fun emptyNightFallsBackToDayVerbatim() {
        assertSame(day, effectiveHighlightStyleColors(day, emptyMap(), isNightTheme = true))
    }

    @Test
    fun dayAndInkScreenIgnoreNight() {
        assertSame(day, effectiveHighlightStyleColors(day, night, isNightTheme = false))
    }

    @Test
    fun emptyDayUsesNightWholesale() {
        val merged = effectiveHighlightStyleColors(emptyMap(), night, isNightTheme = true)
        assertEquals(night, merged)
    }
}
