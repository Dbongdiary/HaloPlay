package com.shilapi.xcertplay

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Pure unit tests for motorcycle rider features: crash impact, thermal guard, and handlebar keys. */
class HaloBikerControllerTest {
    @Before fun setUp() {
        HaloBikerState.reset()
        BikerKeyMapper.resetForTest()
    }

    @Test fun thermalGuardClassifiesNormalWarmAndHotThresholds() {
        assertEquals("normal", HaloBikerState.classifyThermal(35.0f))
        assertEquals("normal", HaloBikerState.classifyThermal(41.9f))
        assertEquals("warm", HaloBikerState.classifyThermal(42.0f))
        assertEquals("warm", HaloBikerState.classifyThermal(45.9f))
        assertEquals("hot", HaloBikerState.classifyThermal(46.0f))
        assertEquals("hot", HaloBikerState.classifyThermal(52.5f))
    }

    @Test fun crashImpactDetectorRequiresHighGImpactFollowedByStationaryWindow() {
        val detector = CrashImpactDetector(impactThresholdG = 4.5f, stationaryWindowMs = 5_000L)
        // Normal riding (~1g) never triggers
        assertFalse(detector.onAcceleration(0f, 9.81f, 0f, 1_000L))
        assertFalse(detector.onAcceleration(0f, 9.81f, 0f, 7_000L))

        // Impact spike (~5.5g) arms detector without immediately alerting
        assertFalse(detector.onAcceleration(54f, 0f, 0f, 10_000L))
        // Still stationary at 1s and 4s -> not yet
        assertFalse(detector.onAcceleration(0f, 9.81f, 0f, 11_000L))
        assertFalse(detector.onAcceleration(0f, 9.81f, 0f, 14_000L))
        // Stationary for full 5s window -> triggers crash alert
        assertTrue(detector.onAcceleration(0f, 9.81f, 0f, 16_000L))
    }

    @Test fun crashImpactDetectorResetsIfRiderKeepsMovingAfterBump() {
        val detector = CrashImpactDetector(impactThresholdG = 4.5f, stationaryWindowMs = 5_000L)
        assertFalse(detector.onAcceleration(50f, 0f, 0f, 1_000L))
        assertFalse(detector.onAcceleration(0f, 9.81f, 0f, 2_000L))
        // Significant movement (2.2g) breaks stationary window
        assertFalse(detector.onAcceleration(0f, 21.5f, 0f, 5_000L))
        assertFalse(detector.onAcceleration(0f, 9.81f, 0f, 8_000L))
    }

    @Test fun handlebarAndIntercomProfilesMapExpectedActions() {
        assertEquals(BikerKeyMapper.Action.NEXT_TRACK, BikerKeyMapper.mapKey("wonderwheel", KeyEvent.KEYCODE_DPAD_RIGHT, false, 100L))
        assertEquals(BikerKeyMapper.Action.PREV_TRACK, BikerKeyMapper.mapKey("wonderwheel", KeyEvent.KEYCODE_DPAD_LEFT, false, 200L))
        assertEquals(BikerKeyMapper.Action.VOLUME_UP, BikerKeyMapper.mapKey("wonderwheel", KeyEvent.KEYCODE_DPAD_UP, false, 300L))
        assertEquals(BikerKeyMapper.Action.PLAY_PAUSE, BikerKeyMapper.mapKey("wonderwheel", KeyEvent.KEYCODE_DPAD_CENTER, false, 400L))
        assertEquals(BikerKeyMapper.Action.TOGGLE_DAY_NIGHT, BikerKeyMapper.mapKey("wonderwheel", KeyEvent.KEYCODE_F1, false, 500L))

        assertEquals(BikerKeyMapper.Action.SIRI, BikerKeyMapper.mapKey("intercom", KeyEvent.KEYCODE_HEADSETHOOK, false, 600L))
        assertEquals(BikerKeyMapper.Action.NEXT_TRACK, BikerKeyMapper.mapKey("intercom", KeyEvent.KEYCODE_MEDIA_NEXT, false, 700L))
        assertEquals(BikerKeyMapper.Action.TOGGLE_DAY_NIGHT, BikerKeyMapper.mapKey("media_remote", KeyEvent.KEYCODE_CAMERA, false, 800L))
        assertEquals(BikerKeyMapper.Action.NONE, BikerKeyMapper.mapKey("off", KeyEvent.KEYCODE_DPAD_RIGHT, false, 900L))
    }

    @Test fun doublePressVolumeDownUnlocksRainLock() {
        assertEquals(BikerKeyMapper.Action.NONE, BikerKeyMapper.mapKey("off", KeyEvent.KEYCODE_VOLUME_DOWN, true, 1_000L))
        assertEquals(BikerKeyMapper.Action.UNLOCK_RAIN_LOCK, BikerKeyMapper.mapKey("off", KeyEvent.KEYCODE_VOLUME_DOWN, true, 1_350L))
    }

    @Test fun leanAngleTracksPeakLeftAndRightAndSpeedConvertsToMph() {
        HaloBikerState.updateLean(-24)
        HaloBikerState.updateLean(31)
        HaloBikerState.updateLean(5)
        assertEquals(24, HaloBikerState.maxLeanLeftDeg)
        assertEquals(31, HaloBikerState.maxLeanRightDeg)
        HaloBikerState.updateSpeed(27.78f, null, null) // ~100 km/h
        assertEquals(100, HaloBikerState.speedDisplay("kmh"))
        assertEquals(62, HaloBikerState.speedDisplay("mph"))
    }
}
