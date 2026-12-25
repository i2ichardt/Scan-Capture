package com.example.export

import com.example.data.PoseData
import com.example.data.ScanSettings
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class CameraIntrinsicsData(
    val width: Int,
    val height: Int,
    val flX: Float,
    val flY: Float,
    val cx: Float,
    val cy: Float,
) {
    /**
     * Ensures intrinsics match the actual saved image dimensions.
     */
    fun scaledTo(targetWidth: Int, targetHeight: Int): CameraIntrinsicsData {
        if (width == targetWidth && height == targetHeight) return this
        if (width <= 0 || height <= 0) {
            return CameraIntrinsicsData(targetWidth, targetHeight, flX, flY, cx, cy)
        }
        val sx = targetWidth.toFloat() / width.toFloat()
        val sy = targetHeight.toFloat() / height.toFloat()
        return CameraIntrinsicsData(
            width = targetWidth,
            height = targetHeight,
            flX = flX * sx,
            flY = flY * sy,
            cx = cx * sx,
            cy = cy * sy,
        )
    }
}

data class CapturedFrameRecord(
    val frameNumber: Int,
    val filePath: String, // e.g. "images/frame_000001.jpg"
    val timestampNs: Long,
    val intrinsics: CameraIntrinsicsData,
    val originalPose: PoseData,
    val finalPose: PoseData,
    val anchorId: Int?,
    val relativeToAnchorPose: PoseData?,
    val trackingState: String,
    val sharpness: Double,
    val exposureTimeNs: Long?,
    val iso: Int?,
    val hasDepth: Boolean = false,
    val poseJump: Boolean = false,
    val elapsedRealtimeNs: Long = 0L,
)

data class ClockPair(
    val arcoreTimestampNs: Long,
    val elapsedRealtimeNs: Long,
    val utcTime: String,
)

data class GpsRecord(
    val elapsedRealtimeNs: Long,
    val utcTime: String,
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double?,
    val horizontalAccuracyMeters: Float?,
    val verticalAccuracyMeters: Float?,
    val speedMps: Float?,
    val bearingDeg: Float?,
)

data class HeadingRecord(
    val eventTimestampNs: Long,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
    val headingAccuracyRad: Float?,
)

data class DepthFrameRecord(
    val frameNumber: Int,
    val depthFilePath: String,
    val confidenceFilePath: String,
    val depthTimestampNs: Long,
    val depthWidth: Int,
    val depthHeight: Int,
    val depthIntrinsics: CameraIntrinsicsData,
    val originalDepthPose: PoseData,
    val finalDepthPose: PoseData = originalDepthPose,
)

data class RemeterEventRecord(
    val timestampUtc: String,
    val frameNumber: Int,
    val reason: String,
)

data class PlyVertex(
    val x: Float,
    val y: Float,
    val z: Float,
    val r: Int,
    val g: Int,
    val b: Int,
)

object NerfstudioFormatters {

    const val FRAMES_CSV_HEADER =
        "frame_number,file_path,timestamp_ns," +
            "orig_tx,orig_ty,orig_tz,orig_qx,orig_qy,orig_qz,orig_qw," +
            "final_tx,final_ty,final_tz,final_qx,final_qy,final_qz,final_qw," +
            "tracking_state,sharpness,exposure_time_ns,iso,has_depth,pose_jump,elapsed_realtime_ns"

    const val DEPTH_INFO_CSV_HEADER =
        "frame_number,depth_file,confidence_file,depth_timestamp_ns," +
            "depth_width,depth_height,fl_x,fl_y,cx,cy," +
            "pose_tx,pose_ty,pose_tz,pose_qx,pose_qy,pose_qz,pose_qw," +
            "orig_pose_tx,orig_pose_ty,orig_pose_tz,orig_pose_qx,orig_pose_qy,orig_pose_qz,orig_pose_qw"

    const val GPS_CSV_HEADER =
        "elapsed_realtime_ns,utc_time,latitude,longitude,altitude_m," +
            "horizontal_accuracy_m,vertical_accuracy_m,speed_mps,bearing_deg"

    const val HEADING_CSV_HEADER =
        "event_timestamp_ns,qx,qy,qz,qw,heading_accuracy_rad"

    fun frameBaseName(frameNumber: Int): String =
        String.format(Locale.US, "frame_%06d", frameNumber)

    /**
     * Generates Nerfstudio-compliant transforms.json using OPENCV camera model,
     * ply_file_path = "points.ply", distortion coefficients left at 0, and OpenGL
     * camera-to-world 4x4 matrices (from camera.getPose(), no axis conversion).
     */
    fun buildTransformsJson(
        frames: List<CapturedFrameRecord>,
        defaultIntrinsics: CameraIntrinsicsData,
        plyFilePath: String = "points.ply",
    ): String {
        val headerIntrinsics = frames.firstOrNull()?.intrinsics ?: defaultIntrinsics
        val root = JSONObject().apply {
            put("camera_model", "OPENCV")
            put("w", headerIntrinsics.width)
            put("h", headerIntrinsics.height)
            put("fl_x", headerIntrinsics.flX.toDouble())
            put("fl_y", headerIntrinsics.flY.toDouble())
            put("cx", headerIntrinsics.cx.toDouble())
            put("cy", headerIntrinsics.cy.toDouble())
            put("k1", 0.0)
            put("k2", 0.0)
            put("p1", 0.0)
            put("p2", 0.0)
            put("ply_file_path", plyFilePath)

            val framesArray = JSONArray()
            for (frame in frames) {
                val matrix = frame.finalPose.toRowMajorMatrix4x4()
                val matrixJson = JSONArray()
                for (row in matrix) {
                    val rowJson = JSONArray()
                    for (v in row) {
                        rowJson.put(v)
                    }
                    matrixJson.put(rowJson)
                }
                val frameObj = JSONObject().apply {
                    put("file_path", frame.filePath)
                    put("fl_x", frame.intrinsics.flX.toDouble())
                    put("fl_y", frame.intrinsics.flY.toDouble())
                    put("cx", frame.intrinsics.cx.toDouble())
                    put("cy", frame.intrinsics.cy.toDouble())
                    put("transform_matrix", matrixJson)
                }
                framesArray.put(frameObj)
            }
            put("frames", framesArray)
        }
        return root.toString(2)
    }

    fun formatFrameCsvRow(record: CapturedFrameRecord): String {
        val o = record.originalPose
        val f = record.finalPose
        val exp = record.exposureTimeNs?.toString() ?: ""
        val isoStr = record.iso?.toString() ?: ""
        val hasDepthInt = if (record.hasDepth) 1 else 0
        val poseJumpInt = if (record.poseJump) 1 else 0
        return String.format(
            Locale.US,
            "%d,%s,%d,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%s,%.3f,%s,%s,%d,%d,%d",
            record.frameNumber,
            record.filePath,
            record.timestampNs,
            o.tx, o.ty, o.tz, o.qx, o.qy, o.qz, o.qw,
            f.tx, f.ty, f.tz, f.qx, f.qy, f.qz, f.qw,
            record.trackingState,
            record.sharpness,
            exp,
            isoStr,
            hasDepthInt,
            poseJumpInt,
            record.elapsedRealtimeNs,
        )
    }

    fun buildFramesCsv(frames: List<CapturedFrameRecord>): String {
        val sb = StringBuilder(frames.size * 190 + 180)
        sb.append(FRAMES_CSV_HEADER).append('\n')
        for (frame in frames) {
            sb.append(formatFrameCsvRow(frame)).append('\n')
        }
        return sb.toString()
    }

    fun formatDepthInfoCsvRow(record: DepthFrameRecord): String {
        val intr = record.depthIntrinsics
        val p = record.finalDepthPose
        val orig = record.originalDepthPose
        return String.format(
            Locale.US,
            "%d,%s,%s,%d,%d,%d,%.4f,%.4f,%.4f,%.4f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f",
            record.frameNumber,
            record.depthFilePath,
            record.confidenceFilePath,
            record.depthTimestampNs,
            record.depthWidth,
            record.depthHeight,
            intr.flX, intr.flY, intr.cx, intr.cy,
            p.tx, p.ty, p.tz, p.qx, p.qy, p.qz, p.qw,
            orig.tx, orig.ty, orig.tz, orig.qx, orig.qy, orig.qz, orig.qw,
        )
    }

    fun buildDepthInfoCsv(records: List<DepthFrameRecord>): String {
        val sb = StringBuilder(records.size * 220 + 200)
        sb.append(DEPTH_INFO_CSV_HEADER).append('\n')
        for (rec in records) {
            sb.append(formatDepthInfoCsvRow(rec)).append('\n')
        }
        return sb.toString()
    }

    fun formatGpsCsvRow(record: GpsRecord): String {
        val altStr = record.altitudeMeters?.let { String.format(Locale.US, "%.3f", it) } ?: ""
        val hAccStr = record.horizontalAccuracyMeters?.let { String.format(Locale.US, "%.3f", it) } ?: ""
        val vAccStr = record.verticalAccuracyMeters?.let { String.format(Locale.US, "%.3f", it) } ?: ""
        val speedStr = record.speedMps?.let { String.format(Locale.US, "%.3f", it) } ?: ""
        val bearingStr = record.bearingDeg?.let { String.format(Locale.US, "%.2f", it) } ?: ""
        return String.format(
            Locale.US,
            "%d,%s,%.8f,%.8f,%s,%s,%s,%s,%s",
            record.elapsedRealtimeNs,
            record.utcTime,
            record.latitude,
            record.longitude,
            altStr,
            hAccStr,
            vAccStr,
            speedStr,
            bearingStr,
        )
    }

    fun buildGpsCsv(records: List<GpsRecord>): String {
        val sb = StringBuilder(records.size * 110 + 140)
        sb.append(GPS_CSV_HEADER).append('\n')
        for (rec in records) {
            sb.append(formatGpsCsvRow(rec)).append('\n')
        }
        return sb.toString()
    }

    fun formatHeadingCsvRow(record: HeadingRecord): String {
        val accStr = record.headingAccuracyRad?.let { String.format(Locale.US, "%.5f", it) } ?: ""
        return String.format(
            Locale.US,
            "%d,%.6f,%.6f,%.6f,%.6f,%s",
            record.eventTimestampNs,
            record.qx,
            record.qy,
            record.qz,
            record.qw,
            accStr,
        )
    }

    fun buildHeadingCsv(records: List<HeadingRecord>): String {
        val sb = StringBuilder(records.size * 72 + 90)
        sb.append(HEADING_CSV_HEADER).append('\n')
        for (rec in records) {
            sb.append(formatHeadingCsvRow(rec)).append('\n')
        }
        return sb.toString()
    }

    /**
     * Generates an ASCII PLY colored point cloud in the exact same ARCore world
     * coordinate system as transforms.json.
     */
    fun buildPointsPly(vertices: List<PlyVertex>): String {
        val sb = StringBuilder(vertices.size * 44 + 256)
        sb.append("ply\n")
        sb.append("format ascii 1.0\n")
        sb.append("comment Generated by Scan Capture (OpenGL ARCore world coordinates, meters)\n")
        sb.append("element vertex ").append(vertices.size).append('\n')
        sb.append("property float x\n")
        sb.append("property float y\n")
        sb.append("property float z\n")
        sb.append("property uchar red\n")
        sb.append("property uchar green\n")
        sb.append("property uchar blue\n")
        sb.append("end_header\n")
        for (v in vertices) {
            sb.append(
                String.format(
                    Locale.US,
                    "%.4f %.4f %.4f %d %d %d\n",
                    v.x, v.y, v.z,
                    v.r.coerceIn(0, 255),
                    v.g.coerceIn(0, 255),
                    v.b.coerceIn(0, 255),
                )
            )
        }
        return sb.toString()
    }

    fun buildMetadataJson(
        phoneModel: String,
        androidVersion: String,
        androidSdkInt: Int,
        appVersionName: String,
        appVersionCode: Int,
        imageWidth: Int,
        imageHeight: Int,
        depthMode: String,
        segmentIndex: Int,
        createdIsoUtc: String,
        settings: ScanSettings,
        photoCount: Int,
        depthCount: Int,
        anchorCorrected: Boolean,
        cameraMode: String = "STANDARD_ARCORE",
        exposureLocked: Boolean = false,
        pointCloudCount: Int = 0,
        pointCloudVoxelMeters: Double = 0.10,
        remeterEvents: List<RemeterEventRecord> = emptyList(),
        headingReference: String = "magnetic_north",
        gpsPointCount: Int = 0,
        headingSampleCount: Int = 0,
        gpsPermissionGranted: Boolean = false,
        segmentStartClocks: ClockPair? = null,
        segmentEndClocks: ClockPair? = null,
    ): String {
        val settingsObj = JSONObject().apply {
            put("green_min_photos", settings.greenMinPhotos)
            put("green_min_directions", settings.greenMinDirections)
            put("green_max_distance_m", settings.greenMaxDistanceMeters.toDouble())
            put("move_threshold_m", settings.moveThresholdMeters.toDouble())
            put("turn_threshold_deg", settings.turnThresholdDegrees.toDouble())
            put("min_sharpness_threshold", settings.minSharpnessThreshold)
            put("min_depth_confidence", settings.minDepthConfidence)
            put("max_depth_m", settings.maxDepthMeters.toDouble())
            put("jpeg_quality", 95)
            put("live_voxel_size_m", 0.10)
            put("point_cloud_voxel_size_m", pointCloudVoxelMeters)
            put("direction_separation_deg", 10.0)
        }
        val remeterArray = JSONArray()
        for (ev in remeterEvents) {
            remeterArray.put(
                JSONObject().apply {
                    put("timestamp_utc", ev.timestampUtc)
                    put("frame_number", ev.frameNumber)
                    put("reason", ev.reason)
                }
            )
        }
        val root = JSONObject().apply {
            put("phone_model", phoneModel)
            put("android_version", androidVersion)
            put("android_sdk_int", androidSdkInt)
            put("app_version", appVersionName)
            put("app_version_code", appVersionCode)
            put("image_width", imageWidth)
            put("image_height", imageHeight)
            put("depth_mode", depthMode)
            put("camera_mode", cameraMode)
            put("exposure_locked", exposureLocked)
            put("segment_index", segmentIndex)
            put("created_utc", createdIsoUtc)
            put("photo_count", photoCount)
            put("depth_count", depthCount)
            put("point_cloud_points", pointCloudCount)
            put("anchor_drift_corrected", anchorCorrected)
            put("gps_permission_granted", gpsPermissionGranted)
            put("gps_point_count", gpsPointCount)
            put("heading_sample_count", headingSampleCount)
            put("heading_reference", headingReference)
            put(
                "heading_note",
                "Heading quaternion in heading.csv (from TYPE_ROTATION_VECTOR) is relative to magnetic north. GPS is logged separately and never modifies ARCore poses."
            )
            put(
                "clock_note",
                "ARCore timestamp_ns may use a different clock base than elapsed_realtime_ns. Match frames.csv to gps.csv using elapsed_realtime_ns and align segments using segment_start_clocks and segment_end_clocks."
            )
            if (segmentStartClocks != null) {
                put(
                    "segment_start_clocks",
                    JSONObject().apply {
                        put("arcore_timestamp_ns", segmentStartClocks.arcoreTimestampNs)
                        put("elapsed_realtime_ns", segmentStartClocks.elapsedRealtimeNs)
                        put("utc_time", segmentStartClocks.utcTime)
                    }
                )
            }
            if (segmentEndClocks != null) {
                put(
                    "segment_end_clocks",
                    JSONObject().apply {
                        put("arcore_timestamp_ns", segmentEndClocks.arcoreTimestampNs)
                        put("elapsed_realtime_ns", segmentEndClocks.elapsedRealtimeNs)
                        put("utc_time", segmentEndClocks.utcTime)
                    }
                )
            }
            put("remeter_events", remeterArray)
            put("settings", settingsObj)
        }
        return root.toString(2)
    }
}
