package com.ygsandbox.secureclient.presentation

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerDisplayPolicyTest {
    @Test
    fun physicalPortraitHonorsNaturalDisplayOrientation() {
        assertEquals(PhysicalOrientation.Unknown, PlayerDisplayPolicy.physicalOrientation(-1, naturalLandscape = false))
        assertEquals(PhysicalOrientation.Portrait, PlayerDisplayPolicy.physicalOrientation(0, naturalLandscape = false))
        assertEquals(PhysicalOrientation.Portrait, PlayerDisplayPolicy.physicalOrientation(180, naturalLandscape = false))
        assertEquals(PhysicalOrientation.Landscape, PlayerDisplayPolicy.physicalOrientation(90, naturalLandscape = false))
        assertEquals(PhysicalOrientation.Portrait, PlayerDisplayPolicy.physicalOrientation(90, naturalLandscape = true))
        assertEquals(PhysicalOrientation.Portrait, PlayerDisplayPolicy.physicalOrientation(270, naturalLandscape = true))
        assertEquals(PhysicalOrientation.Landscape, PlayerDisplayPolicy.physicalOrientation(0, naturalLandscape = true))
        assertEquals(PhysicalOrientation.Unknown, PlayerDisplayPolicy.physicalOrientation(45, naturalLandscape = false))
        assertEquals(PhysicalOrientation.Unknown, PlayerDisplayPolicy.physicalOrientation(360, naturalLandscape = true))
    }

    @Test
    fun rotationRecoveryWaitsForPortraitThenAnotherLandscapeTurn() {
        fun next(seen: Boolean, physical: PhysicalOrientation, available: Boolean = true) =
            PlayerDisplayPolicy.rotationRecovery(seen, physical, available)
        assertEquals(RotationRecovery.AwaitPortrait, next(false, PhysicalOrientation.Landscape))
        assertEquals(RotationRecovery.AwaitPortrait, next(false, PhysicalOrientation.Unknown))
        assertEquals(RotationRecovery.AwaitLandscape, next(false, PhysicalOrientation.Portrait))
        assertEquals(RotationRecovery.AwaitLandscape, next(true, PhysicalOrientation.Portrait))
        assertEquals(RotationRecovery.AwaitLandscape, next(true, PhysicalOrientation.Unknown))
        assertEquals(RotationRecovery.Restore, next(true, PhysicalOrientation.Landscape))
        assertEquals(RotationRecovery.Restore, next(false, PhysicalOrientation.Unknown, available = false))
    }
    @Test
    fun autoCropOnlyWhenMostOfTheVideoRemainsVisible() {
        val video = 16.0 / 9
        assertEquals(VideoScale.Crop, PlayerDisplayPolicy.scale(PlayerFrameMode.AutoCrop, video, 2000, 1080))
        assertEquals(VideoScale.Crop, PlayerDisplayPolicy.scale(PlayerFrameMode.AutoCrop, video, 1920, 1120))
        assertEquals(VideoScale.Fit, PlayerDisplayPolicy.scale(PlayerFrameMode.AutoCrop, video, 2400, 1080))
        assertEquals(VideoScale.Fit, PlayerDisplayPolicy.scale(PlayerFrameMode.AutoCrop, video, 1080, 1920))
    }

    @Test
    fun unknownVideoOrViewportSizeStartsInFit() {
        for (aspect in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(VideoScale.Fit, PlayerDisplayPolicy.scale(PlayerFrameMode.AutoCrop, aspect, 1920, 1080))
        }
        assertEquals(VideoScale.Fit, PlayerDisplayPolicy.scale(PlayerFrameMode.AutoCrop, 16.0 / 9, 0, 1080))
    }

    @Test
    fun explicitFillChoicesRemainDistinctInPortrait() {
        val video = 16.0 / 9
        assertEquals(VideoScale.Fit, PlayerDisplayPolicy.scale(PlayerFrameMode.Fit, video, 1080, 1920))
        assertEquals(VideoScale.Crop, PlayerDisplayPolicy.scale(PlayerFrameMode.Crop, video, 1080, 1920))
        assertEquals(VideoScale.Stretch, PlayerDisplayPolicy.scale(PlayerFrameMode.Stretch, video, 1080, 1920))
    }

    @Test
    fun onlyActiveOrBufferingPlaybackKeepsTheScreenOn() {
        assertTrue(PlayerDisplayPolicy.keepScreenOn(Player.STATE_READY, true, false, false))
        assertTrue(PlayerDisplayPolicy.keepScreenOn(Player.STATE_BUFFERING, true, false, false))
        assertFalse(PlayerDisplayPolicy.keepScreenOn(Player.STATE_READY, false, false, false))
        assertFalse(PlayerDisplayPolicy.keepScreenOn(Player.STATE_BUFFERING, false, false, false))
        assertFalse(PlayerDisplayPolicy.keepScreenOn(Player.STATE_ENDED, true, false, false))
        assertFalse(PlayerDisplayPolicy.keepScreenOn(Player.STATE_IDLE, true, false, false))
        assertFalse(PlayerDisplayPolicy.keepScreenOn(Player.STATE_READY, true, true, false))
        assertFalse(PlayerDisplayPolicy.keepScreenOn(Player.STATE_READY, true, false, true))
    }

    @Test
    fun brightnessGestureKeepsItsStartSideAndClampsSafely() {
        assertTrue(PlayerDisplayPolicy.brightnessSide(0f, 400))
        assertTrue(PlayerDisplayPolicy.brightnessSide(199f, 400))
        assertFalse(PlayerDisplayPolicy.brightnessSide(200f, 400))
        assertFalse(PlayerDisplayPolicy.brightnessSide(0f, 0))
        assertFalse(PlayerDisplayPolicy.brightnessSide(Float.NaN, 400))
        assertEquals(0.75f, PlayerDisplayPolicy.brightnessAfterDrag(0.5f, 100f, 400)!!, 0.001f)
        assertEquals(0.25f, PlayerDisplayPolicy.brightnessAfterDrag(0.5f, -100f, 400)!!, 0.001f)
        assertEquals(1f, PlayerDisplayPolicy.brightnessAfterDrag(0.5f, 500f, 400)!!, 0.001f)
        assertEquals(0.02f, PlayerDisplayPolicy.brightnessAfterDrag(0.5f, -500f, 400)!!, 0.001f)
        assertNull(PlayerDisplayPolicy.brightnessAfterDrag(Float.NaN, 0f, 400))
        assertNull(PlayerDisplayPolicy.brightnessAfterDrag(0.5f, 10f, 0))
    }

    @Test
    fun heldSpeedDragUsesMenuStepsAndClamps() {
        assertEquals(1.25f, PlayerDisplayPolicy.speedAfterHoldDrag(1f, 24f, 24f)!!, 0.001f)
        assertEquals(0.75f, PlayerDisplayPolicy.speedAfterHoldDrag(1f, -24f, 24f)!!, 0.001f)
        assertEquals(2.25f, PlayerDisplayPolicy.speedAfterHoldDrag(2f, 24f, 24f)!!, 0.001f)
        assertEquals(3f, PlayerDisplayPolicy.speedAfterHoldDrag(2f, 96f, 24f)!!, 0.001f)
        assertEquals(8f, PlayerDisplayPolicy.speedAfterHoldDrag(1f, 10_000f, 24f)!!, 0.001f)
        assertEquals(4f, PlayerDisplayPolicy.speedAfterHoldDrag(1f, 168f, 14f)!!, 0.001f)
        assertEquals(8f, PlayerDisplayPolicy.speedAfterHoldDrag(1f, 176f, 11f)!!, 0.001f)
        assertEquals(0.75f, PlayerDisplayPolicy.speedAfterHoldDrag(1f, -10_000f, 24f)!!, 0.001f)
        assertNull(PlayerDisplayPolicy.speedAfterHoldDrag(1f, Float.NaN, 24f))
        assertNull(PlayerDisplayPolicy.speedAfterHoldDrag(1f, 1f, 0f))
    }

    @Test
    fun temporarySpeedRemainsFasterAtRaisedNormalSpeeds() {
        assertEquals(2f, PlayerDisplayPolicy.temporarySpeed(0.75f), 0.001f)
        assertEquals(2f, PlayerDisplayPolicy.temporarySpeed(1f), 0.001f)
        assertEquals(2.5f, PlayerDisplayPolicy.temporarySpeed(1.25f), 0.001f)
        assertEquals(3f, PlayerDisplayPolicy.temporarySpeed(1.5f), 0.001f)
        assertEquals(4f, PlayerDisplayPolicy.temporarySpeed(2f), 0.001f)
        assertEquals(5f, PlayerDisplayPolicy.temporarySpeed(2.5f), 0.001f)
        assertEquals(6f, PlayerDisplayPolicy.temporarySpeed(3f), 0.001f)
        assertEquals(8f, PlayerDisplayPolicy.temporarySpeed(4f), 0.001f)
        assertEquals(8f, PlayerDisplayPolicy.temporarySpeed(7f), 0.001f)
        assertEquals(8f, PlayerDisplayPolicy.temporarySpeed(8f), 0.001f)
    }

    @Test
    fun leftHoldPreservesTheCurrentSpeedWhileRightHoldBoosts() {
        assertTrue(PlayerDisplayPolicy.speedAdjustmentSide(99f, 300))
        assertFalse(PlayerDisplayPolicy.speedAdjustmentSide(100f, 300))
        assertFalse(PlayerDisplayPolicy.speedAdjustmentSide(Float.NaN, 300))
        assertFalse(PlayerDisplayPolicy.speedAdjustmentSide(0f, 0))
        assertEquals(1f, PlayerDisplayPolicy.speedAtHoldStart(1f, left = true), 0.001f)
        assertEquals(2.5f, PlayerDisplayPolicy.speedAtHoldStart(2.5f, left = true), 0.001f)
        assertEquals(2f, PlayerDisplayPolicy.speedAtHoldStart(1f, left = false), 0.001f)
        assertEquals(8f, PlayerDisplayPolicy.speedAtHoldStart(4f, left = false), 0.001f)
    }

    @Test
    fun consecutiveSeeksKeepTheOriginUntilTheHintHasExpired() {
        assertEquals(10_000L, PlayerDisplayPolicy.seekFeedbackOrigin(null, null, 10_000L))
        assertEquals(10_600L, PlayerDisplayPolicy.seekFeedbackOrigin(10_000L, 20_000L, 20_600L))
        assertEquals(16_000L, PlayerDisplayPolicy.seekFeedbackOrigin(10_000L, 20_000L, 26_000L))
        assertEquals(30_000L, PlayerDisplayPolicy.seekFeedbackOrigin(20_000L, 10_000L, 20_000L))
        assertEquals(26_000L, PlayerDisplayPolicy.seekFeedbackOrigin(null, null, 26_000L))
        // A second 10-second seek adds to the visible hint even if playback
        // advanced between gestures; a new hint after dismissal starts fresh.
        val visibleOrigin = PlayerDisplayPolicy.seekFeedbackOrigin(10_000L, 20_000L, 26_000L)
        assertEquals(20_000L, 36_000L - visibleOrigin)
        val dismissedOrigin = PlayerDisplayPolicy.seekFeedbackOrigin(null, null, 26_000L)
        assertEquals(10_000L, 36_000L - dismissedOrigin)
    }

    @Test
    fun backRestoresPortraitBeforeLeavingThePlayer() {
        assertTrue(PlayerDisplayPolicy.returnToPortrait(fullscreen = true, landscape = false, portraitRequested = false))
        assertTrue(PlayerDisplayPolicy.returnToPortrait(fullscreen = false, landscape = true, portraitRequested = false))
        assertFalse(PlayerDisplayPolicy.returnToPortrait(fullscreen = false, landscape = false, portraitRequested = false))
        assertFalse(PlayerDisplayPolicy.returnToPortrait(fullscreen = false, landscape = true, portraitRequested = true))
    }
}
