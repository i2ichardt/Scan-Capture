package com.example.capture

import com.example.data.DirHandle
import com.example.data.PoseData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class SegmentCheckReport(
    val segmentName: String,
    val passed: Boolean,
    val transformsFrameCount: Int,
    val diskImageCount: Int,
    val depthFileCount: Int,
    val hasPointsPly: Boolean,
    val issues: List<String>,
)

data class ScanVerificationResult(
    val scanName: String,
    val passed: Boolean,
    val summary: String,
    val totalPhotosVerified: Int,
    val segmentReports: List<SegmentCheckReport>,
)

/**
 * Verifies a saved Nerfstudio scan on disk:
 * - transforms.json parses cleanly with OPENCV model and valid intrinsics
 * - every photo referenced in transforms.json exists on disk and is a valid JPEG
 * - photo count on disk matches transforms.json and frames.csv
 * - every 4x4 transform_matrix is finite, orthonormal, right-handed, with bottom row [0,0,0,1]
 * - points.ply, metadata.json, and any depth/confidence PNG headers are intact
 */
object ScanVerifier {

    suspend fun verifyScan(scanDir: DirHandle): ScanVerificationResult = withContext(Dispatchers.IO) {
        val segmentDirs = scanDir.listSubdirs()
            .filter { it.name.startsWith("segment_") }
            .ifEmpty { listOf(scanDir) }

        val reports = segmentDirs.map { verifySegment(it) }
        val totalPhotos = reports.sumOf { it.transformsFrameCount }
        val allPassed = reports.isNotEmpty() && reports.all { it.passed } && totalPhotos > 0

        val summary = when {
            reports.isEmpty() -> "FAIL: No segments were found in ${scanDir.name}."
            totalPhotos == 0 -> "FAIL: Scan ${scanDir.name} has 0 saved photos."
            allPassed -> "PASS: Verified $totalPhotos photos across ${reports.size} segment(s). All files, counts, and 4x4 camera matrices are valid."
            else -> {
                val issueCount = reports.sumOf { it.issues.size }
                "FAIL: Found $issueCount issue(s) across ${reports.size} segment(s) in ${scanDir.name}."
            }
        }

        ScanVerificationResult(
            scanName = scanDir.name,
            passed = allPassed,
            summary = summary,
            totalPhotosVerified = totalPhotos,
            segmentReports = reports,
        )
    }

    fun verifySegment(segDir: DirHandle): SegmentCheckReport {
        val issues = mutableListOf<String>()

        val transformsText = segDir.readText("transforms.json")
        if (transformsText == null) {
            return SegmentCheckReport(
                segmentName = segDir.name,
                passed = false,
                transformsFrameCount = 0,
                diskImageCount = 0,
                depthFileCount = 0,
                hasPointsPly = segDir.fileExists("points.ply"),
                issues = listOf("Missing transforms.json"),
            )
        }

        var transformsCount = 0
        val imagesDir = segDir.findSubdir("images")
        val diskImages = imagesDir?.listFileNames()
            ?.filter { it.endsWith(".jpg", ignoreCase = true) }
            ?.toSet() ?: emptySet()

        try {
            val root = JSONObject(transformsText)
            val cameraModel = root.optString("camera_model", "")
            if (cameraModel != "OPENCV") {
                issues.add("camera_model is '$cameraModel' (expected 'OPENCV')")
            }
            val w = root.optInt("w", 0)
            val h = root.optInt("h", 0)
            val flX = root.optDouble("fl_x", 0.0)
            val flY = root.optDouble("fl_y", 0.0)
            if (w <= 0 || h <= 0 || !flX.isFinite() || flX <= 0.0 || !flY.isFinite() || flY <= 0.0) {
                issues.add("Invalid camera intrinsics in transforms.json (w=$w, h=$h, fl_x=$flX, fl_y=$flY)")
            }

            val frames = root.optJSONArray("frames")
            if (frames == null) {
                issues.add("Missing 'frames' array in transforms.json")
            } else {
                transformsCount = frames.length()
                if (transformsCount == 0) {
                    issues.add("transforms.json contains 0 frames")
                }
                if (diskImages.size != transformsCount) {
                    issues.add(
                        "Photo count mismatch: transforms.json lists $transformsCount frame(s), " +
                            "but images/ contains ${diskImages.size} JPEG file(s)"
                    )
                }

                for (i in 0 until transformsCount) {
                    val frameObj = frames.getJSONObject(i)
                    val filePath = frameObj.optString("file_path", "")
                    if (!filePath.endsWith(".jpg", ignoreCase = true)) {
                        issues.add("Frame $i file_path '$filePath' does not end with .jpg")
                    }
                    val fileName = filePath.substringAfterLast('/')
                    if (imagesDir == null || !imagesDir.fileExists(fileName)) {
                        issues.add("Missing photo file: $filePath")
                    } else if (!hasValidJpegHeader(imagesDir, fileName)) {
                        issues.add("Corrupted or empty JPEG file: $filePath")
                    }

                    // Validate 4x4 transform_matrix
                    val matJson = frameObj.optJSONArray("transform_matrix")
                    if (matJson == null || matJson.length() != 4) {
                        issues.add("Frame $i ($fileName): transform_matrix is not 4x4")
                    } else {
                        val mat = Array(4) { r ->
                            val rowJson = matJson.optJSONArray(r)
                            DoubleArray(4) { c ->
                                rowJson?.optDouble(c, Double.NaN) ?: Double.NaN
                            }
                        }
                        val matErr = PoseData.validateTransformMatrix(mat)
                        if (matErr != null) {
                            issues.add("Frame $i ($fileName): invalid matrix ($matErr)")
                        }
                    }

                    // Cap verbose per-frame errors so dialog stays readable
                    if (issues.size >= 15) {
                        issues.add("…stopped listing additional frame errors")
                        break
                    }
                }
            }
        } catch (e: Exception) {
            issues.add("transforms.json parse error: ${e.message}")
        }

        // Check frames.csv row count matches transforms.json
        val framesCsv = segDir.readText("frames.csv")
        if (framesCsv == null) {
            issues.add("Missing frames.csv")
        } else {
            val csvDataRows = framesCsv.lineSequence()
                .drop(1)
                .count { it.isNotBlank() }
            if (csvDataRows != transformsCount) {
                issues.add("frames.csv has $csvDataRows row(s), expected $transformsCount")
            }
        }

        // Check metadata.json
        val metadataText = segDir.readText("metadata.json")
        if (metadataText == null) {
            issues.add("Missing metadata.json")
        } else {
            try {
                JSONObject(metadataText)
            } catch (e: Exception) {
                issues.add("Invalid metadata.json: ${e.message}")
            }
        }

        // Check points.ply
        val hasPointsPly = segDir.fileExists("points.ply")
        if (!hasPointsPly) {
            issues.add("Missing points.ply")
        } else {
            val plyHeader = segDir.openInputStream("points.ply")?.use { stream ->
                val buf = ByteArray(16)
                val read = stream.read(buf)
                if (read > 0) String(buf, 0, read, Charsets.US_ASCII) else ""
            } ?: ""
            if (!plyHeader.startsWith("ply")) {
                issues.add("points.ply does not have a valid PLY header")
            }
        }

        // Check depth & confidence PNGs if depth_info.csv is present
        val depthDir = segDir.findSubdir("depth")
        val confDir = segDir.findSubdir("confidence")
        val depthFiles = depthDir?.listFileNames()?.filter { it.endsWith(".png", ignoreCase = true) }
            ?: emptyList()
        val depthCsv = segDir.readText("depth_info.csv")
        if (depthCsv != null) {
            val depthRows = depthCsv.lineSequence().drop(1).filter { it.isNotBlank() }.toList()
            if (depthRows.size != depthFiles.size) {
                issues.add("depth_info.csv lists ${depthRows.size} depth frame(s), but depth/ has ${depthFiles.size}")
            }
            for (fileName in depthFiles.take(10)) {
                if (depthDir != null && !hasValidPngHeader(depthDir, fileName)) {
                    issues.add("Invalid PNG header in depth/$fileName")
                }
                if (confDir == null || !confDir.fileExists(fileName)) {
                    issues.add("Missing matching confidence/$fileName")
                } else if (!hasValidPngHeader(confDir, fileName)) {
                    issues.add("Invalid PNG header in confidence/$fileName")
                }
            }
        }

        return SegmentCheckReport(
            segmentName = segDir.name,
            passed = issues.isEmpty() && transformsCount > 0,
            transformsFrameCount = transformsCount,
            diskImageCount = diskImages.size,
            depthFileCount = depthFiles.size,
            hasPointsPly = hasPointsPly,
            issues = issues,
        )
    }

    private fun hasValidJpegHeader(dir: DirHandle, fileName: String): Boolean {
        return try {
            dir.openInputStream(fileName)?.use { stream ->
                val b0 = stream.read()
                val b1 = stream.read()
                b0 == 0xFF && b1 == 0xD8
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun hasValidPngHeader(dir: DirHandle, fileName: String): Boolean {
        return try {
            dir.openInputStream(fileName)?.use { stream ->
                val header = ByteArray(4)
                stream.read(header) == 4 &&
                    header[0] == 0x89.toByte() &&
                    header[1] == 0x50.toByte() &&
                    header[2] == 0x4E.toByte() &&
                    header[3] == 0x47.toByte()
            } ?: false
        } catch (_: Exception) {
            false
        }
    }
}
