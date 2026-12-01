package dev.lacia.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mapping exists so that a recogniser writing Simplified characters can be compared with app
 * labels written in Traditional ones. The cases below are the ones that actually failed on a Hong
 * Kong phone.
 */
class HanTextTest {

    @Test
    fun `traditional app names become simplified`() {
        assertEquals("计算机", HanText.toSimplified("計算機"))
        assertEquals("设定", HanText.toSimplified("設定"))
        assertEquals("讯息", HanText.toSimplified("訊息"))
        assertEquals("档案", HanText.toSimplified("檔案"))
        assertEquals("日历", HanText.toSimplified("日曆"))
    }

    @Test
    fun `simplified and latin text are untouched`() {
        assertEquals("计算机", HanText.toSimplified("计算机"))
        assertEquals("Spotify 5 minutes", HanText.toSimplified("Spotify 5 minutes"))
        assertEquals("", HanText.toSimplified(""))
    }

    @Test
    fun `one character written either way counts as the same`() {
        assertTrue(HanText.same("計算機", "计算机"))
        assertTrue(HanText.same("Spotify", "spotify"))
        assertFalse(HanText.same("計算機", "設定"))
    }

    @Test
    fun `text without traditional characters is returned unchanged`() {
        val plain = "open spotify and play music"
        assertFalse(HanText.hasTraditional(plain))
        assertEquals(plain, HanText.toSimplified(plain))
    }
}
