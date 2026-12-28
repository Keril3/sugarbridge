package com.sugarbridge.app.settings

import com.sugarbridge.app.glucose.GlucoseUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MinuteModeTest {

    @Test
    fun minuteModeSwitchesBackgroundSyncOffAndTellsAboutIt() {
        val on = AppSettings(backgroundMinutes = 30).minuteModeOn()
        assertTrue(on.liveEnabled)
        assertEquals(0, on.backgroundMinutes)
        assertEquals(30, on.backgroundBeforeLive)
        assertTrue(on.backgroundNotice)
    }

    @Test
    fun stoppingMinuteModeGivesBackgroundSyncBack() {
        val off = AppSettings(backgroundMinutes = 30).minuteModeOn().copy(backgroundNotice = false).minuteModeOff()
        assertFalse(off.liveEnabled)
        assertEquals(30, off.backgroundMinutes)
        assertEquals(0, off.backgroundBeforeLive)
        assertFalse(off.backgroundNotice)
    }

    @Test
    fun aChoiceMadeDuringMinuteModeStays() {
        // background sync turned on again by hand while minute mode runs: stopping minute mode keeps that choice
        val off = AppSettings(backgroundMinutes = 15).minuteModeOn().copy(backgroundMinutes = 60).minuteModeOff()
        assertEquals(60, off.backgroundMinutes)
    }

    @Test
    fun withoutBackgroundSyncThereIsNothingToSay() {
        val on = AppSettings(backgroundMinutes = 0).minuteModeOn()
        assertTrue(on.liveEnabled)
        assertFalse(on.backgroundNotice)
        assertEquals(0, on.minuteModeOff().backgroundMinutes)
    }

    @Test
    fun onlyItsOwnSettingsRestartMinuteMode() {
        val s = AppSettings(liveEnabled = true)
        // the look of the app, its log, the history: minute mode has nothing to do with them
        assertTrue(s.sameInMinuteMode(s.copy(font = AppFont.SERIF, textScale = 1.3f, lowVision = true, logDays = 7, developer = true, historyAutoAdd = true)))
        val others = listOf(
            s.copy(liveMinutes = 5), s.copy(liveShowValue = false), s.copy(liveKeepAwake = false), s.copy(livePinned = true),
            s.copy(liveStatusValue = false), s.copy(liveArrow = false), s.copy(statusArrowAbove = false), s.copy(statusNumberSize = 0),
            s.copy(statusArrowSize = 0), s.copy(unit = GlucoseUnit.MGDL), s.copy(lowMgDl = 80.0), s.copy(highMgDl = 160.0), s.copy(theme = ThemeMode.DARK),
        )
        others.forEach { assertFalse("$it", s.sameInMinuteMode(it)) }
    }

    @Test
    fun switchingTwiceChangesNothing() {
        val on = AppSettings(backgroundMinutes = 15).minuteModeOn()
        assertEquals(on, on.minuteModeOn())
        val off = on.minuteModeOff()
        assertEquals(off, off.minuteModeOff())
    }
}
