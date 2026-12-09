package com.ygsandbox.secureclient.presentation

import androidx.media3.common.Player
import kotlin.math.roundToInt

internal enum class PlayerFrameMode { Fit, AutoCrop, Crop, Stretch }
internal enum class VideoScale { Fit, Crop, Stretch }

internal object PlayerDisplayPolicy {
    val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.25f, 2.5f, 2.75f, 3f, 3.25f, 3.5f, 3.75f, 4f, 5f, 6f, 7f, 8f)
    // A ratio-only crop never removes more than 10% of the source frame.
    private const val MIN_RETAINED_FRACTION = 0.90

    fun scale(
        mode: PlayerFrameMode,
        videoAspectRatio: Double,
        viewportWidth: Int,
        viewportHeight: Int,
    ): VideoScale = when (mode) {
        PlayerFrameMode.Fit -> VideoScale.Fit
        PlayerFrameMode.Crop -> VideoScale.Crop
        PlayerFrameMode.Stretch -> VideoScale.Stretch
        PlayerFrameMode.AutoCrop -> {
            if (!videoAspectRatio.isFinite() || videoAspectRatio <= 0 ||
                viewportWidth <= 0 || viewportHeight <= 0
            ) {
                VideoScale.Fit
            } else {
                val viewportAspectRatio = viewportWidth.toDouble() / viewportHeight
                val retained = minOf(videoAspectRatio, viewportAspectRatio) /
                    maxOf(videoAspectRatio, viewportAspectRatio)
                if (retained >= MIN_RETAINED_FRACTION) VideoScale.Crop else VideoScale.Fit
            }
        }
    }

    // Side is fixed at gesture start; crossing the midpoint does not change the target.
    fun brightnessSide(startX: Float, width: Int): Boolean =
        width > 0 && startX.isFinite() && startX >= 0f && startX < width / 2f

    fun speedAdjustmentSide(startX: Float, width: Int): Boolean =
        width > 0 && startX.isFinite() && startX >= 0f && startX < width / 3f

    fun brightnessAfterDrag(start: Float, upwardDistance: Float, height: Int): Float? {
        if (!start.isFinite() || start !in 0f..1f || !upwardDistance.isFinite() || height <= 0) return null
        return (start + upwardDistance / height).coerceIn(0.02f, 1f)
    }

    fun temporarySpeed(current: Float): Float = when {
        !current.isFinite() || current <= 0f -> 2f
        else -> (current * 2f).coerceIn(2f, 8f)
    }

    // The left side is reserved for persistent adjustment; only a right hold boosts immediately.
    fun speedAtHoldStart(current: Float, left: Boolean): Float =
        if (left) current else temporarySpeed(current)

    // Preserve the displayed delta, excluding playback elapsed between gestures.
    // The caller clears the previous hint when its display timeout expires.
    fun seekFeedbackOrigin(previousStart: Long?, previousTarget: Long?, current: Long): Long =
        if (previousStart != null && previousTarget != null) current - (previousTarget - previousStart) else current

    // A hold-drag selects from the same speeds offered by the playback menu.
    fun speedAfterHoldDrag(start: Float, upwardDistance: Float, stepDistance: Float): Float? {
        if (!start.isFinite() || !upwardDistance.isFinite() || !stepDistance.isFinite() || stepDistance <= 0f || speeds.isEmpty()) return null
        val startIndex = speeds.indices.minByOrNull { kotlin.math.abs(speeds[it] - start) } ?: return null
        val steps = (upwardDistance / stepDistance).coerceIn(-speeds.size.toFloat(), speeds.size.toFloat()).roundToInt()
        return speeds[(startIndex + steps).coerceIn(0, speeds.lastIndex)]
    }

    // During a short buffer, keep the display on if playback will resume on
    // its own. A pause, ended stream, error or suppression must release it.
    fun keepScreenOn(state: Int, playWhenReady: Boolean, suppressed: Boolean, failed: Boolean): Boolean =
        playWhenReady && !suppressed && !failed && (state == Player.STATE_READY || state == Player.STATE_BUFFERING)

    // Some system window modes ignore a portrait request. Consume Back once in
    // that landscape state so the user can still exit on the next press.
    fun returnToPortrait(fullscreen: Boolean, landscape: Boolean, portraitRequested: Boolean): Boolean =
        fullscreen || (landscape && !portraitRequested)

    // Leave a dead zone between orientations so sensor jitter cannot complete
    // both steps of the recovery while the device is near a diagonal.
    fun physicalOrientation(angle: Int, naturalLandscape: Boolean): PhysicalOrientation {
        if (angle !in 0..359) return PhysicalOrientation.Unknown
        val naturalAxis = angle <= 30 || angle >= 330 || angle in 150..210
        val perpendicularAxis = angle in 60..120 || angle in 240..300
        return when {
            naturalAxis -> if (naturalLandscape) PhysicalOrientation.Landscape else PhysicalOrientation.Portrait
            perpendicularAxis -> if (naturalLandscape) PhysicalOrientation.Portrait else PhysicalOrientation.Landscape
            else -> PhysicalOrientation.Unknown
        }
    }

    fun rotationRecovery(portraitSeen: Boolean, physical: PhysicalOrientation, sensorAvailable: Boolean): RotationRecovery =
        when {
            !sensorAvailable -> RotationRecovery.Restore
            physical == PhysicalOrientation.Portrait -> RotationRecovery.AwaitLandscape
            portraitSeen && physical == PhysicalOrientation.Landscape -> RotationRecovery.Restore
            portraitSeen -> RotationRecovery.AwaitLandscape
            else -> RotationRecovery.AwaitPortrait
        }
}

internal enum class PhysicalOrientation { Portrait, Landscape, Unknown }
internal enum class RotationRecovery { AwaitPortrait, AwaitLandscape, Restore }
