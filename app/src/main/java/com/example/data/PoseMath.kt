package com.example.data

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Pure Kotlin representation of an ARCore camera-to-world Pose in OpenGL coordinates
 * (+X right, +Y up, camera looks down -Z, units in meters).
 * Quaternion uses ARCore's (qx, qy, qz, qw) ordering.
 */
data class PoseData(
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
) {
    /**
     * Converts this pose to a 4x4 row-major camera-to-world matrix in meters.
     * Matches OpenGL / Nerfstudio convention directly without axis conversion.
     */
    fun toRowMajorMatrix4x4(): Array<DoubleArray> {
        val norm = sqrt(
            qx.toDouble() * qx + qy.toDouble() * qy + qz.toDouble() * qz + qw.toDouble() * qw
        )
        val invNorm = if (norm > 1e-12) 1.0 / norm else 1.0
        val x = qx.toDouble() * invNorm
        val y = qy.toDouble() * invNorm
        val z = qz.toDouble() * invNorm
        val w = qw.toDouble() * invNorm

        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val xw = x * w
        val yw = y * w
        val zw = z * w

        return arrayOf(
            doubleArrayOf(1.0 - 2.0 * (yy + zz), 2.0 * (xy - zw), 2.0 * (xz + yw), tx.toDouble()),
            doubleArrayOf(2.0 * (xy + zw), 1.0 - 2.0 * (xx + zz), 2.0 * (yz - xw), ty.toDouble()),
            doubleArrayOf(2.0 * (xz - yw), 2.0 * (yz + xw), 1.0 - 2.0 * (xx + yy), tz.toDouble()),
            doubleArrayOf(0.0, 0.0, 0.0, 1.0),
        )
    }

    /**
     * Inverse rigid transform: T^-1 = [R^T, -R^T * t].
     */
    fun inverse(): PoseData {
        val norm = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
        val invNorm = if (norm > 1e-7f) 1f / norm else 1f
        val iqx = -qx * invNorm
        val iqy = -qy * invNorm
        val iqz = -qz * invNorm
        val iqw = qw * invNorm

        val (rtx, rty, rtz) = rotateVector(iqx, iqy, iqz, iqw, -tx, -ty, -tz)
        return PoseData(rtx, rty, rtz, iqx, iqy, iqz, iqw)
    }

    /**
     * Composes this transform with [other]: result = this * other.
     */
    fun compose(other: PoseData): PoseData {
        val (rx, ry, rz) = rotateVector(qx, qy, qz, qw, other.tx, other.ty, other.tz)
        val ntx = rx + tx
        val nty = ry + ty
        val ntz = rz + tz

        val nqx = qw * other.qx + qx * other.qw + qy * other.qz - qz * other.qy
        val nqy = qw * other.qy - qx * other.qz + qy * other.qw + qz * other.qx
        val nqz = qw * other.qz + qx * other.qy - qy * other.qx + qz * other.qw
        val nqw = qw * other.qw - qx * other.qx - qy * other.qy - qz * other.qz

        val norm = sqrt(nqx * nqx + nqy * nqy + nqz * nqz + nqw * nqw)
        val invNorm = if (norm > 1e-7f) 1f / norm else 1f
        return PoseData(ntx, nty, ntz, nqx * invNorm, nqy * invNorm, nqz * invNorm, nqw * invNorm)
    }

    /**
     * Transforms a 3D point from local camera coordinates into world coordinates.
     */
    fun transformPoint(px: Float, py: Float, pz: Float, out: FloatArray) {
        // Same math as rotateVector(), inlined so the per-depth-pixel loops allocate nothing.
        val ax = 2f * (qy * pz - qz * py)
        val ay = 2f * (qz * px - qx * pz)
        val az = 2f * (qx * py - qy * px)
        out[0] = px + qw * ax + (qy * az - qz * ay) + tx
        out[1] = py + qw * ay + (qz * ax - qx * az) + ty
        out[2] = pz + qw * az + (qx * ay - qy * ax) + tz
    }

    /**
     * Returns camera forward direction (-Z in OpenGL camera space) in world coordinates.
     */
    fun forwardVector(): Triple<Float, Float, Float> {
        return rotateVector(qx, qy, qz, qw, 0f, 0f, -1f)
    }

    fun isFinite(): Boolean {
        return tx.isFinite() && ty.isFinite() && tz.isFinite() &&
            qx.isFinite() && qy.isFinite() && qz.isFinite() && qw.isFinite()
    }

    companion object {
        val IDENTITY = PoseData(0f, 0f, 0f, 0f, 0f, 0f, 1f)

        fun fromArCorePose(pose: com.google.ar.core.Pose): PoseData {
            return PoseData(
                tx = pose.tx(),
                ty = pose.ty(),
                tz = pose.tz(),
                qx = pose.qx(),
                qy = pose.qy(),
                qz = pose.qz(),
                qw = pose.qw(),
            )
        }

        fun distanceMeters(a: PoseData, b: PoseData): Float {
            val dx = a.tx - b.tx
            val dy = a.ty - b.ty
            val dz = a.tz - b.tz
            return sqrt(dx * dx + dy * dy + dz * dz)
        }

        fun rotationAngleDegrees(a: PoseData, b: PoseData): Float {
            val dot = abs(
                a.qx.toDouble() * b.qx +
                    a.qy.toDouble() * b.qy +
                    a.qz.toDouble() * b.qz +
                    a.qw.toDouble() * b.qw
            ).coerceIn(0.0, 1.0)
            val rad = 2.0 * acos(dot)
            return Math.toDegrees(rad).toFloat()
        }

        fun rotateVector(
            qx: Float,
            qy: Float,
            qz: Float,
            qw: Float,
            vx: Float,
            vy: Float,
            vz: Float,
        ): Triple<Float, Float, Float> {
            // v' = v + 2 * cross(q.xyz, cross(q.xyz, v) + q.w * v)
            val tx = 2f * (qy * vz - qz * vy)
            val ty = 2f * (qz * vx - qx * vz)
            val tz = 2f * (qx * vy - qy * vx)
            val rx = vx + qw * tx + (qy * tz - qz * ty)
            val ry = vy + qw * ty + (qz * tx - qx * tz)
            val rz = vz + qw * tz + (qx * ty - qy * tx)
            return Triple(rx, ry, rz)
        }

        /**
         * Validates that a 4x4 transform matrix is finite, has bottom row [0, 0, 0, 1],
         * has an orthonormal rotation upper-left 3x3, and determinant +1.
         */
        fun validateTransformMatrix(matrix: Array<DoubleArray>): String? {
            if (matrix.size != 4 || matrix.any { it.size != 4 }) {
                return "Matrix is not 4x4"
            }
            for (r in 0..3) {
                for (c in 0..3) {
                    if (!matrix[r][c].isFinite()) {
                        return "Matrix contains non-finite value at [$r][$c]"
                    }
                }
            }
            if (abs(matrix[3][0]) > 1e-4 ||
                abs(matrix[3][1]) > 1e-4 ||
                abs(matrix[3][2]) > 1e-4 ||
                abs(matrix[3][3] - 1.0) > 1e-4
            ) {
                return "Bottom row is not [0, 0, 0, 1]"
            }
            // Check R^T * R == I
            for (i in 0..2) {
                for (j in 0..2) {
                    val dot = matrix[0][i] * matrix[0][j] +
                        matrix[1][i] * matrix[1][j] +
                        matrix[2][i] * matrix[2][j]
                    val expected = if (i == j) 1.0 else 0.0
                    if (abs(dot - expected) > 1e-2) {
                        return "Rotation block is not orthonormal (err=${abs(dot - expected)})"
                    }
                }
            }
            // Determinant of 3x3 rotation must be +1 (right-handed, no reflection)
            val det = matrix[0][0] * (matrix[1][1] * matrix[2][2] - matrix[1][2] * matrix[2][1]) -
                matrix[0][1] * (matrix[1][0] * matrix[2][2] - matrix[1][2] * matrix[2][0]) +
                matrix[0][2] * (matrix[1][0] * matrix[2][1] - matrix[1][1] * matrix[2][0])
            if (abs(det - 1.0) > 1e-2) {
                return "Rotation determinant is $det (expected +1.0)"
            }
            return null
        }

        /**
         * Interpolates between two camera-to-world poses: linear on translation,
         * shortest-arc spherical linear interpolation (SLERP) on orientation.
         */
        fun interpolate(a: PoseData, b: PoseData, tRaw: Float): PoseData {
            val t = tRaw.coerceIn(0f, 1f)
            if (t <= 1e-6f) return a
            if (t >= 1f - 1e-6f) return b

            val tx = a.tx + (b.tx - a.tx) * t
            val ty = a.ty + (b.ty - a.ty) * t
            val tz = a.tz + (b.tz - a.tz) * t

            var bx = b.qx
            var by = b.qy
            var bz = b.qz
            var bw = b.qw
            var dot = a.qx * bx + a.qy * by + a.qz * bz + a.qw * bw
            if (dot < 0f) {
                dot = -dot
                bx = -bx
                by = -by
                bz = -bz
                bw = -bw
            }

            val qx: Float
            val qy: Float
            val qz: Float
            val qw: Float
            if (dot > 0.9995f) {
                qx = a.qx + (bx - a.qx) * t
                qy = a.qy + (by - a.qy) * t
                qz = a.qz + (bz - a.qz) * t
                qw = a.qw + (bw - a.qw) * t
            } else {
                val theta0 = acos(dot.toDouble().coerceIn(-1.0, 1.0))
                val sinTheta0 = kotlin.math.sin(theta0)
                val theta = theta0 * t
                val s0 = (kotlin.math.sin(theta0 - theta) / sinTheta0).toFloat()
                val s1 = (kotlin.math.sin(theta) / sinTheta0).toFloat()
                qx = s0 * a.qx + s1 * bx
                qy = s0 * a.qy + s1 * by
                qz = s0 * a.qz + s1 * bz
                qw = s0 * a.qw + s1 * bw
            }

            val norm = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
            val invNorm = if (norm > 1e-7f) 1f / norm else 1f
            return PoseData(tx, ty, tz, qx * invNorm, qy * invNorm, qz * invNorm, qw * invNorm)
        }
    }
}

/**
 * Short chronological ring buffer of camera poses keyed by ARCore frame timestamp (ns)
 * so raw depth frames (which arrive 30–134 ms behind RGB frames on the same clock)
 * get their exact interpolated pose at depth_timestamp_ns.
 */
class PoseHistoryBuffer(private val maxEntries: Int = 90) {
    private val timestamps = LongArray(maxEntries)
    private val poses = arrayOfNulls<PoseData>(maxEntries)
    private var count = 0
    private var head = 0 // index of oldest entry

    @Synchronized
    fun clear() {
        count = 0
        head = 0
    }

    @Synchronized
    fun record(timestampNs: Long, pose: PoseData) {
        if (count > 0) {
            val lastIdx = (head + count - 1) % maxEntries
            if (timestampNs <= timestamps[lastIdx]) {
                // Overwrite same/out-of-order timestamp safely
                poses[lastIdx] = pose
                return
            }
        }
        if (count < maxEntries) {
            val idx = (head + count) % maxEntries
            timestamps[idx] = timestampNs
            poses[idx] = pose
            count++
        } else {
            timestamps[head] = timestampNs
            poses[head] = pose
            head = (head + 1) % maxEntries
        }
    }

    @Synchronized
    fun interpolateAt(targetTimestampNs: Long, fallbackPose: PoseData): PoseData {
        if (count == 0) return fallbackPose
        val firstIdx = head
        val lastIdx = (head + count - 1) % maxEntries
        if (targetTimestampNs <= timestamps[firstIdx]) {
            return poses[firstIdx] ?: fallbackPose
        }
        if (targetTimestampNs >= timestamps[lastIdx]) {
            return poses[lastIdx] ?: fallbackPose
        }

        // Find bracketing entries [prev, curr]
        var prevTs = timestamps[firstIdx]
        var prevPose = poses[firstIdx] ?: fallbackPose
        for (i in 1 until count) {
            val idx = (head + i) % maxEntries
            val currTs = timestamps[idx]
            val currPose = poses[idx] ?: fallbackPose
            if (targetTimestampNs <= currTs) {
                val span = (currTs - prevTs).toDouble()
                val frac = if (span > 0.0) ((targetTimestampNs - prevTs).toDouble() / span).toFloat() else 0f
                return PoseData.interpolate(prevPose, currPose, frac)
            }
            prevTs = currTs
            prevPose = currPose
        }
        return fallbackPose
    }

    /**
     * Interpolates a pose only if [targetTimestampNs] is cleanly bounded within recent history
     * without crossing a gap larger than [maxBracketGapNs] (e.g. pause, tracking loss, or hitch).
     * Returns null when no trustworthy pose exists so stale depth never stamps dots in mid-air.
     */
    @Synchronized
    fun tryInterpolateAt(
        targetTimestampNs: Long,
        maxBracketGapNs: Long = 200_000_000L,
        maxEdgeDeltaNs: Long = 120_000_000L,
    ): PoseData? {
        if (count == 0) return null
        val firstIdx = head
        val lastIdx = (head + count - 1) % maxEntries
        val firstTs = timestamps[firstIdx]
        val lastTs = timestamps[lastIdx]
        if (targetTimestampNs < firstTs) {
            return if (firstTs - targetTimestampNs <= maxEdgeDeltaNs) poses[firstIdx] else null
        }
        if (targetTimestampNs > lastTs) {
            return if (targetTimestampNs - lastTs <= maxEdgeDeltaNs) poses[lastIdx] else null
        }

        var prevTs = firstTs
        var prevPose = poses[firstIdx] ?: return null
        for (i in 1 until count) {
            val idx = (head + i) % maxEntries
            val currTs = timestamps[idx]
            val currPose = poses[idx] ?: continue
            if (targetTimestampNs <= currTs) {
                val spanNs = currTs - prevTs
                if (spanNs > maxBracketGapNs) return null
                val frac = if (spanNs > 0L) {
                    ((targetTimestampNs - prevTs).toDouble() / spanNs.toDouble()).toFloat()
                } else {
                    0f
                }
                return PoseData.interpolate(prevPose, currPose, frac)
            }
            prevTs = currTs
            prevPose = currPose
        }
        return poses[lastIdx]
    }
}

