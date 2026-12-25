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
        val (rx, ry, rz) = rotateVector(qx, qy, qz, qw, px, py, pz)
        out[0] = rx + tx
        out[1] = ry + ty
        out[2] = rz + tz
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
    }
}
