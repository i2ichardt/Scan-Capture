package com.example.mapping

import com.example.data.PoseData
import kotlin.math.max

data class DepthAgreementResult(
    val overlappingRays: Int,
    val disagreeingRays: Int,
    val medianAbsErrorMeters: Float,
) {
    val disagreementRatio: Float
        get() = if (overlappingRays > 0) disagreeingRays.toFloat() / overlappingRays.toFloat() else 0f
}

data class JumpEvaluation(
    val isJumpActive: Boolean,
    val newlyTriggered: Boolean,
    val recovered: Boolean,
    val shouldStartNewSegment: Boolean,
    val reason: String?,
)

/**
 * Detects ARCore tracking jumps even when ARCore still reports TrackingState.TRACKING:
 * 1. Kinematic sanity check: compares each pose against recent walking movement to catch
 *    impossible steps or speeds.
 * 2. Depth-vs-map agreement check: compares live depth rays against already-mapped surfaces
 *    and flags when they disagree by > 25 cm across most of the overlapping view.
 *
 * When flagged, recording pauses saving photos until the camera view agrees with the map again
 * (or times out into a new numbered segment).
 */
class TrackingJumpDetector(
    private val maxWalkSpeedMps: Float = 3.2f,
    private val maxSingleStepMeters: Float = 0.38f,
    private val maxSpeedSpikeMps: Float = 2.2f,
    private val maxAngularSpeedDegPs: Float = 260.0f,
    private val maxSingleTurnDeg: Float = 45.0f,
    private val depthDisagreeRatioTrigger: Float = 0.65f,
    private val depthDisagreeRatioRecover: Float = 0.35f,
    private val minOverlappingRaysTrigger: Int = 25,
    private val minOverlappingRaysRecover: Int = 15,
    private val unrecoverableTimeoutMs: Long = 8_000L,
) {
    private var prevPose: PoseData? = null
    private var prevTimestampNs: Long = 0L
    private var lastGoodPose: PoseData? = null

    private val recentSpeeds = FloatArray(8)
    private var speedCount = 0
    private var speedIndex = 0

    var isJumpFlagged: Boolean = false
        private set
    private var jumpFlaggedSinceMs: Long = 0L
    private var consecutiveCalmMatches: Int = 0
    private var lastReason: String? = null

    fun reset() {
        prevPose = null
        prevTimestampNs = 0L
        lastGoodPose = null
        speedCount = 0
        speedIndex = 0
        isJumpFlagged = false
        jumpFlaggedSinceMs = 0L
        consecutiveCalmMatches = 0
        lastReason = null
    }

    /**
     * Evaluates a new tracked pose against recent walking kinematics and optional
     * depth-vs-map agreement.
     */
    fun evaluate(
        pose: PoseData,
        timestampNs: Long,
        nowMs: Long,
        depthAgreement: DepthAgreementResult?,
        depthAvailable: Boolean,
    ): JumpEvaluation {
        var kinematicJump = false
        var isCalm = true
        var triggerReason: String? = null

        val last = prevPose
        if (last != null && prevTimestampNs > 0L && timestampNs > prevTimestampNs) {
            val dtSec = (timestampNs - prevTimestampNs) / 1_000_000_000.0f
            if (dtSec in 0.004f..1.5f) {
                val stepDist = PoseData.distanceMeters(last, pose)
                val turnDeg = PoseData.rotationAngleDegrees(last, pose)
                val speedMps = stepDist / dtSec
                val angularDegPs = turnDeg / dtSec
                val avgRecentSpeed = computeAverageSpeed()

                isCalm = speedMps < 1.8f && angularDegPs < 120f

                if ((dtSec <= 0.15f && stepDist > maxSingleStepMeters) ||
                    speedMps > maxWalkSpeedMps ||
                    (stepDist > 0.18f && speedMps > avgRecentSpeed + maxSpeedSpikeMps) ||
                    (dtSec <= 0.12f && turnDeg > maxSingleTurnDeg) ||
                    angularDegPs > maxAngularSpeedDegPs
                ) {
                    kinematicJump = true
                    triggerReason = "Sudden pose step (${String.format(java.util.Locale.US, "%.2f", stepDist)} m)"
                } else {
                    recordSpeed(speedMps)
                }
            }
        }
        prevPose = pose
        prevTimestampNs = timestampNs

        val depthMismatch = depthAgreement != null &&
            depthAgreement.overlappingRays >= minOverlappingRaysTrigger &&
            depthAgreement.disagreementRatio > depthDisagreeRatioTrigger

        if (depthMismatch && triggerReason == null) {
            triggerReason = "Depth disagrees with map (>25 cm)"
        }

        var newlyTriggered = false
        var recovered = false

        if (!isJumpFlagged) {
            if (kinematicJump || depthMismatch) {
                isJumpFlagged = true
                jumpFlaggedSinceMs = nowMs
                consecutiveCalmMatches = 0
                newlyTriggered = true
                lastReason = triggerReason
            } else {
                lastGoodPose = pose
            }
        } else {
            // Check recovery condition: live view must match the existing map again
            val matchedByDepth = depthAgreement != null &&
                depthAgreement.overlappingRays >= minOverlappingRaysRecover &&
                depthAgreement.disagreementRatio <= depthDisagreeRatioRecover &&
                isCalm &&
                !kinematicJump

            val matchedWithoutDepth = !depthAvailable &&
                isCalm &&
                !kinematicJump &&
                lastGoodPose != null &&
                PoseData.distanceMeters(lastGoodPose!!, pose) <= 0.45f

            if (matchedByDepth || matchedWithoutDepth) {
                consecutiveCalmMatches++
                if (consecutiveCalmMatches >= 2) {
                    isJumpFlagged = false
                    jumpFlaggedSinceMs = 0L
                    consecutiveCalmMatches = 0
                    recovered = true
                    lastReason = null
                    lastGoodPose = pose
                }
            } else if (kinematicJump || depthMismatch) {
                consecutiveCalmMatches = 0
            }
        }

        val timedOut = isJumpFlagged &&
            jumpFlaggedSinceMs > 0L &&
            (nowMs - jumpFlaggedSinceMs) >= unrecoverableTimeoutMs

        return JumpEvaluation(
            isJumpActive = isJumpFlagged,
            newlyTriggered = newlyTriggered,
            recovered = recovered,
            shouldStartNewSegment = timedOut,
            reason = lastReason,
        )
    }

    private fun recordSpeed(speed: Float) {
        recentSpeeds[speedIndex] = max(0f, speed)
        speedIndex = (speedIndex + 1) % recentSpeeds.size
        if (speedCount < recentSpeeds.size) speedCount++
    }

    private fun computeAverageSpeed(): Float {
        if (speedCount == 0) return 0.6f
        var sum = 0f
        for (i in 0 until speedCount) sum += recentSpeeds[i]
        return sum / speedCount
    }
}
