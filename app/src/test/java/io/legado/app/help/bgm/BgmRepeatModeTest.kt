package io.legado.app.help.bgm

import org.junit.Assert.assertEquals
import org.junit.Test

/** 循环方式与偏好值必须一一对应，写错会让「单曲循环」静默变成列表循环 */
class BgmRepeatModeTest {

    @Test
    fun preferenceValuesMapToModes() {
        assertEquals(BgmRepeatMode.LIST, BgmRepeatMode.fromPreference("0"))
        assertEquals(BgmRepeatMode.ONE, BgmRepeatMode.fromPreference("1"))
        assertEquals(BgmRepeatMode.SHUFFLE, BgmRepeatMode.fromPreference("2"))
    }

    @Test
    fun unknownValueFallsBackToList() {
        assertEquals(BgmRepeatMode.LIST, BgmRepeatMode.fromPreference(null))
        assertEquals(BgmRepeatMode.LIST, BgmRepeatMode.fromPreference("9"))
    }
}
