package com.example.mapping

import com.example.data.PoseData
import com.example.export.CapturedFrameRecord
import com.google.ar.core.Anchor
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState

data class AnchorAttachment(
    val anchorId: Int,
    val relativeToAnchorPose: PoseData,
)

/**
 * Attaches captured photos to nearby ARCore Anchors so that when ARCore refines its map
 * during a walk around a building or yard, final corrected camera poses are computed at Stop
 * while still preserving the original poses.
 */
// Thread-safety: photos are attached on the GL thread while Stop (main thread) and segment
// finalization (background thread) read and clear the anchors, so every method that touches
// the anchor list is synchronized.
class AnchorDriftManager(
    private val anchorSpacingMeters: Float = 2.0f,
    private val maxAnchorsPerSegment: Int = 60,
) {
    private data class TrackedAnchor(
        val id: Int,
        val anchor: Anchor,
        val initialPose: PoseData,
    )

    private val anchors = mutableListOf<TrackedAnchor>()
    private var nextAnchorId = 1

    /**
     * Attaches [originalCameraPose] to the nearest active ARCore anchor, or creates a new anchor
     * if the camera has moved more than [anchorSpacingMeters] from all existing anchors.
     */
    @Synchronized
    fun attachToNearestOrCreate(
        session: Session,
        rawArPose: Pose,
        originalCameraPose: PoseData,
    ): AnchorAttachment? {
        var nearest: TrackedAnchor? = null
        var bestDist = Float.POSITIVE_INFINITY

        for (entry in anchors) {
            if (entry.anchor.trackingState != TrackingState.TRACKING) continue
            val currentAnchorPose = PoseData.fromArCorePose(entry.anchor.pose)
            val dist = PoseData.distanceMeters(currentAnchorPose, originalCameraPose)
            if (dist < bestDist) {
                bestDist = dist
                nearest = entry
            }
        }

        val chosen = if (nearest != null && bestDist <= anchorSpacingMeters) {
            nearest
        } else if (anchors.size < maxAnchorsPerSegment) {
            try {
                val created = session.createAnchor(rawArPose)
                val entry = TrackedAnchor(
                    id = nextAnchorId++,
                    anchor = created,
                    initialPose = originalCameraPose,
                )
                anchors.add(entry)
                entry
            } catch (_: Exception) {
                nearest
            }
        } else {
            nearest
        }

        if (chosen == null) return null

        // Store camera pose relative to the anchor's pose at the moment of capture
        val anchorPoseAtCapture = if (chosen.anchor.trackingState == TrackingState.TRACKING) {
            PoseData.fromArCorePose(chosen.anchor.pose)
        } else {
            chosen.initialPose
        }
        val relativePose = anchorPoseAtCapture.inverse().compose(originalCameraPose)
        return AnchorAttachment(
            anchorId = chosen.id,
            relativeToAnchorPose = relativePose,
        )
    }

    /**
     * Recomputes final corrected camera poses for all frames in the segment using each
     * anchor's latest refined pose from ARCore. Original poses remain untouched.
     */
    @Synchronized
    fun computeCorrectedFrames(frames: List<CapturedFrameRecord>): List<CapturedFrameRecord> {
        val finalAnchorPoses = HashMap<Int, PoseData>(anchors.size)
        for (entry in anchors) {
            try {
                if (entry.anchor.trackingState == TrackingState.TRACKING) {
                    val pose = PoseData.fromArCorePose(entry.anchor.pose)
                    if (pose.isFinite()) {
                        finalAnchorPoses[entry.id] = pose
                    }
                }
            } catch (_: Exception) {
                // Anchor no longer usable (e.g. its session went away): keep original poses.
            }
        }
        return applyAnchorCorrections(frames, finalAnchorPoses)
    }

    @Synchronized
    fun detachAll() {
        for (entry in anchors) {
            try {
                entry.anchor.detach()
            } catch (_: Exception) {
                // Ignore if session already closed
            }
        }
        anchors.clear()
    }

    companion object {
        /**
         * Pure JVM helper for computing anchor-corrected camera poses (also used in unit tests).
         * Never invents corrections if the anchor did not actually move.
         */
        fun applyAnchorCorrections(
            frames: List<CapturedFrameRecord>,
            finalAnchorPosesById: Map<Int, PoseData>,
        ): List<CapturedFrameRecord> {
            return frames.map { rec ->
                val anchorId = rec.anchorId
                val rel = rec.relativeToAnchorPose
                val finalAnchor = if (anchorId != null) finalAnchorPosesById[anchorId] else null
                if (finalAnchor != null && rel != null) {
                    val corrected = finalAnchor.compose(rel)
                    if (corrected.isFinite()) {
                        val movedMeters = PoseData.distanceMeters(corrected, rec.originalPose)
                        val turnedDeg = PoseData.rotationAngleDegrees(corrected, rec.originalPose)
                        if (movedMeters > 1e-4f || turnedDeg > 1e-3f) {
                            rec.copy(finalPose = corrected)
                        } else {
                            // Anchor did not move: preserve exact original pose verbatim
                            rec.copy(finalPose = rec.originalPose)
                        }
                    } else {
                        rec
                    }
                } else {
                    rec
                }
            }
        }

        /**
         * Applies the exact same anchor drift correction used for each matching photo to its
         * interpolated depth pose. Leaves originalDepthPose untouched and never invents a shift
         * if the matching photo's anchor did not move.
         */
        fun applyCorrectionToDepthRecords(
            depthRecords: List<com.example.export.DepthFrameRecord>,
            correctedFrames: List<CapturedFrameRecord>,
        ): List<com.example.export.DepthFrameRecord> {
            if (depthRecords.isEmpty()) return emptyList()
            val frameByNumber = HashMap<Int, CapturedFrameRecord>(correctedFrames.size)
            for (f in correctedFrames) {
                frameByNumber[f.frameNumber] = f
            }
            return depthRecords.map { depthRec ->
                val matchingFrame = frameByNumber[depthRec.frameNumber]
                if (matchingFrame != null && matchingFrame.finalPose != matchingFrame.originalPose) {
                    val anchorDelta = matchingFrame.finalPose.compose(matchingFrame.originalPose.inverse())
                    val correctedDepth = anchorDelta.compose(depthRec.originalDepthPose)
                    if (correctedDepth.isFinite()) {
                        depthRec.copy(finalDepthPose = correctedDepth)
                    } else {
                        depthRec.copy(finalDepthPose = depthRec.originalDepthPose)
                    }
                } else {
                    depthRec.copy(finalDepthPose = depthRec.originalDepthPose)
                }
            }
        }
    }
}
