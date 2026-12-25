package com.example.capture

import android.os.Build
import com.example.BuildConfig
import com.example.data.ScanSettings
import com.example.data.SegmentDirs
import com.example.export.CameraIntrinsicsData
import com.example.export.CapturedFrameRecord
import com.example.export.ClockPair
import com.example.export.DepthFrameRecord
import com.example.export.GrayscalePngEncoder
import com.example.export.NerfstudioFormatters
import com.example.export.PlyVertex
import com.example.export.PointCloudRebuilder
import com.example.export.RemeterEventRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

sealed interface WriterCommand {
    data class SaveFrame(
        val segmentDirs: SegmentDirs,
        val frameRecord: CapturedFrameRecord,
        val nv21Bytes: ByteArray,
        val imageWidth: Int,
        val imageHeight: Int,
        val depthRecord: DepthFrameRecord?,
        val depthMm: ShortArray?,
        val confidenceBytes: ByteArray?,
        /** All frames of the segment so far; only needed (and non-empty) on flush frames. */
        val currentSegmentFramesSnapshot: List<CapturedFrameRecord>,
        val depthModeName: String,
        val settings: ScanSettings,
        val createdIsoUtc: String,
        val totalDepthSavedSoFar: Int,
        /** Number of photos in the segment including this one. */
        val segmentFrameCount: Int = currentSegmentFramesSnapshot.size,
        val cameraMode: String = "STANDARD_ARCORE",
        val exposureLocked: Boolean = false,
        val remeterEvents: List<RemeterEventRecord> = emptyList(),
        val gpsPointCount: Int = 0,
        val headingSampleCount: Int = 0,
        val gpsPermissionGranted: Boolean = false,
        val segmentStartClocks: ClockPair? = null,
        val segmentEndClocks: ClockPair? = null,
    ) : WriterCommand

    data class FinalizeSegment(
        val segmentDirs: SegmentDirs,
        val finalFrames: List<CapturedFrameRecord>,
        val depthRecords: List<DepthFrameRecord>,
        val defaultIntrinsics: CameraIntrinsicsData,
        val plyVertices: List<PlyVertex>,
        val depthModeName: String,
        val settings: ScanSettings,
        val createdIsoUtc: String,
        val imageWidth: Int,
        val imageHeight: Int,
        val completion: CompletableDeferred<Boolean>,
        val onProgress: ((progress: Float, label: String) -> Unit)? = null,
        val cameraMode: String = "STANDARD_ARCORE",
        val exposureLocked: Boolean = false,
        val remeterEvents: List<RemeterEventRecord> = emptyList(),
        val gpsPointCount: Int = 0,
        val headingSampleCount: Int = 0,
        val gpsPermissionGranted: Boolean = false,
        val segmentStartClocks: ClockPair? = null,
        val segmentEndClocks: ClockPair? = null,
    ) : WriterCommand
}

/**
 * Background IO pipeline with a strictly bounded queue so the ARCore/OpenGL live view
 * stays smooth while photos, 16-bit depth PNGs, 8-bit confidence PNGs, CSVs,
 * transforms.json, metadata.json, and points.ply are written incrementally to disk.
 */
class CaptureWriterPipeline(
    private val onPhotoWritten: (frameNumber: Int) -> Unit,
    private val onWriteError: (String) -> Unit,
) {
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ScanCapture-IO").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val dispatcher = ioExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // Finalizing a segment rebuilds the dense point cloud from every saved depth PNG and JPEG,
    // which can take a long time. When a segment is split off mid-scan, that must not block
    // the photo writer above: recording continues into the next segment, and a stalled writer
    // fills the 4-frame queue and drops photos ("No photo: storage queue").
    private val finalizeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ScanCapture-Finalize").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    // Bounded queue of 4 pending capture frames prevents memory blowup on high-res sensors
    private val frameQueue = Channel<WriterCommand.SaveFrame>(capacity = 4)
    private val controlQueue = Channel<WriterCommand.FinalizeSegment>(capacity = Channel.UNLIMITED)
    private val pendingCount = AtomicInteger(0)

    init {
        scope.launch {
            while (true) {
                // Prioritize draining frame writes before finalizing a segment
                val nextFrame = frameQueue.tryReceive().getOrNull()
                if (nextFrame != null) {
                    processSaveFrame(nextFrame)
                    continue
                }
                val finalizeCmd = controlQueue.tryReceive().getOrNull()
                if (finalizeCmd != null) {
                    // Drain any frames that arrived before finalize
                    while (true) {
                        val queued = frameQueue.tryReceive().getOrNull() ?: break
                        processSaveFrame(queued)
                    }
                    submitFinalize(finalizeCmd)
                    continue
                }
                // Suspend cleanly until either channel has work
                kotlinx.coroutines.selects.select<Unit> {
                    frameQueue.onReceive { cmd -> processSaveFrame(cmd) }
                    controlQueue.onReceive { cmd ->
                        while (true) {
                            val queued = frameQueue.tryReceive().getOrNull() ?: break
                            processSaveFrame(queued)
                        }
                        submitFinalize(cmd)
                    }
                }
            }
        }
    }

    fun getPendingQueueSize(): Int = pendingCount.get()

    /**
     * Non-blocking enqueue from the ARCore frame callback.
     * Returns false if the bounded queue is full (caller should drop frame and warn "Slow down").
     */
    fun tryEnqueueFrame(cmd: WriterCommand.SaveFrame): Boolean {
        val result = frameQueue.trySend(cmd)
        if (result.isSuccess) {
            pendingCount.incrementAndGet()
            return true
        }
        return false
    }

    /**
     * Waits for all queued writes in the segment to finish, then writes final anchor-corrected
     * transforms.json, frames.csv, depth_info.csv, points.ply, and metadata.json.
     */
    suspend fun finalizeSegment(cmd: WriterCommand.FinalizeSegment): Boolean {
        controlQueue.send(cmd)
        return cmd.completion.await()
    }

    /**
     * Called on the writer thread once every photo of the segment queued so far is on disk.
     * The heavy finalize work then runs on its own thread, in submission order.
     */
    private fun submitFinalize(cmd: WriterCommand.FinalizeSegment) {
        try {
            finalizeExecutor.execute { processFinalizeSegment(cmd) }
        } catch (_: Exception) {
            // Executor already shut down (app closing): never leave the caller waiting.
            cmd.completion.complete(false)
        }
    }

    private fun processSaveFrame(cmd: WriterCommand.SaveFrame) {
        try {
            val baseName = NerfstudioFormatters.frameBaseName(cmd.frameRecord.frameNumber)
            val jpegBytes = ImageProcessing.encodeNv21ToJpeg95(
                nv21 = cmd.nv21Bytes,
                width = cmd.imageWidth,
                height = cmd.imageHeight,
            )
            val okPhoto = cmd.segmentDirs.imagesDir.writeBytes(
                fileName = "$baseName.jpg",
                mimeType = "image/jpeg",
                bytes = jpegBytes,
            )
            if (!okPhoto) {
                onWriteError("Failed writing $baseName.jpg")
                return
            }

            // Write new Raw Depth (16-bit PNG, mm) & Confidence (8-bit PNG) if present on this frame
            if (cmd.depthRecord != null && cmd.depthMm != null && cmd.confidenceBytes != null) {
                val depthPng = GrayscalePngEncoder.encode16BitGrayscale(
                    width = cmd.depthRecord.depthWidth,
                    height = cmd.depthRecord.depthHeight,
                    depthMm = cmd.depthMm,
                )
                val confPng = GrayscalePngEncoder.encode8BitGrayscale(
                    width = cmd.depthRecord.depthWidth,
                    height = cmd.depthRecord.depthHeight,
                    values = cmd.confidenceBytes,
                )
                cmd.segmentDirs.depthDir.writeBytes(
                    fileName = "$baseName.png",
                    mimeType = "image/png",
                    bytes = depthPng,
                )
                cmd.segmentDirs.confidenceDir.writeBytes(
                    fileName = "$baseName.png",
                    mimeType = "image/png",
                    bytes = confPng,
                )
                cmd.segmentDirs.segmentDir.appendLine(
                    fileName = "depth_info.csv",
                    mimeType = "text/csv",
                    headerIfNew = NerfstudioFormatters.DEPTH_INFO_CSV_HEADER,
                    line = NerfstudioFormatters.formatDepthInfoCsvRow(cmd.depthRecord),
                )
            }

            // Crash-safe incremental append to frames.csv
            cmd.segmentDirs.segmentDir.appendLine(
                fileName = "frames.csv",
                mimeType = "text/csv",
                headerIfNew = NerfstudioFormatters.FRAMES_CSV_HEADER,
                line = NerfstudioFormatters.formatFrameCsvRow(cmd.frameRecord),
            )

            // Periodically flush transforms.json & metadata.json as we go so battery loss keeps the scan
            val count = cmd.segmentFrameCount
            if (cmd.currentSegmentFramesSnapshot.isNotEmpty() && shouldFlushTransforms(count)) {
                val transforms = NerfstudioFormatters.buildTransformsJson(
                    frames = cmd.currentSegmentFramesSnapshot,
                    defaultIntrinsics = cmd.frameRecord.intrinsics,
                )
                cmd.segmentDirs.segmentDir.writeText(
                    fileName = "transforms.json",
                    mimeType = "application/json",
                    content = transforms,
                )
                val meta = NerfstudioFormatters.buildMetadataJson(
                    phoneModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                    androidVersion = Build.VERSION.RELEASE ?: "Unknown",
                    androidSdkInt = Build.VERSION.SDK_INT,
                    appVersionName = BuildConfig.VERSION_NAME,
                    appVersionCode = BuildConfig.VERSION_CODE,
                    imageWidth = cmd.imageWidth,
                    imageHeight = cmd.imageHeight,
                    depthMode = cmd.depthModeName,
                    segmentIndex = cmd.segmentDirs.segmentIndex,
                    createdIsoUtc = cmd.createdIsoUtc,
                    settings = cmd.settings,
                    photoCount = count,
                    depthCount = cmd.totalDepthSavedSoFar,
                    anchorCorrected = false,
                    cameraMode = cmd.cameraMode,
                    exposureLocked = cmd.exposureLocked,
                    remeterEvents = cmd.remeterEvents,
                    gpsPointCount = cmd.gpsPointCount,
                    headingSampleCount = cmd.headingSampleCount,
                    gpsPermissionGranted = cmd.gpsPermissionGranted,
                    segmentStartClocks = cmd.segmentStartClocks,
                    segmentEndClocks = cmd.segmentEndClocks,
                )
                cmd.segmentDirs.segmentDir.writeText(
                    fileName = "metadata.json",
                    mimeType = "application/json",
                    content = meta,
                )
            }

            onPhotoWritten(cmd.frameRecord.frameNumber)
        } catch (e: Exception) {
            onWriteError(e.message ?: "Disk write error")
        } finally {
            pendingCount.decrementAndGet()
        }
    }

    private fun processFinalizeSegment(cmd: WriterCommand.FinalizeSegment) {
        val success = try {
            val segDir = cmd.segmentDirs.segmentDir
            cmd.onProgress?.invoke(0.02f, "Writing anchor-corrected poses…")
            // 1. Final anchor-corrected transforms.json
            val transformsJson = NerfstudioFormatters.buildTransformsJson(
                frames = cmd.finalFrames,
                defaultIntrinsics = cmd.defaultIntrinsics,
            )
            segDir.writeText("transforms.json", "application/json", transformsJson)

            // 2. Final frames.csv containing both original and final anchor-corrected poses
            val framesCsv = NerfstudioFormatters.buildFramesCsv(cmd.finalFrames)
            segDir.writeText("frames.csv", "text/csv", framesCsv)

            // 3. Final depth_info.csv (always written cleanly if depth records exist)
            if (cmd.depthRecords.isNotEmpty()) {
                val depthCsv = NerfstudioFormatters.buildDepthInfoCsv(cmd.depthRecords)
                segDir.writeText("depth_info.csv", "text/csv", depthCsv)
            }

            // 4. Rebuild dense 2.5 cm colored point cloud from saved depth PNGs + JPEGs using corrected poses
            val rebuildResult = PointCloudRebuilder.rebuildAndWritePly(
                segmentDirs = cmd.segmentDirs,
                depthRecords = cmd.depthRecords,
                minConfidence = cmd.settings.minDepthConfidence,
                fallbackVertices = cmd.plyVertices,
                onProgress = { p, label ->
                    // Map rebuild progress into 0.05..0.98
                    cmd.onProgress?.invoke(0.05f + p * 0.93f, label)
                },
            )

            // 5. Final metadata.json
            cmd.onProgress?.invoke(0.99f, "Writing metadata.json…")
            val metadataJson = NerfstudioFormatters.buildMetadataJson(
                phoneModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                androidVersion = Build.VERSION.RELEASE ?: "Unknown",
                androidSdkInt = Build.VERSION.SDK_INT,
                appVersionName = BuildConfig.VERSION_NAME,
                appVersionCode = BuildConfig.VERSION_CODE,
                imageWidth = cmd.imageWidth,
                imageHeight = cmd.imageHeight,
                depthMode = cmd.depthModeName,
                segmentIndex = cmd.segmentDirs.segmentIndex,
                createdIsoUtc = cmd.createdIsoUtc,
                settings = cmd.settings,
                photoCount = cmd.finalFrames.size,
                depthCount = cmd.depthRecords.size,
                anchorCorrected = true,
                cameraMode = cmd.cameraMode,
                exposureLocked = cmd.exposureLocked,
                pointCloudCount = rebuildResult.pointCount,
                pointCloudVoxelMeters = rebuildResult.voxelSizeMeters,
                remeterEvents = cmd.remeterEvents,
                gpsPointCount = cmd.gpsPointCount,
                headingSampleCount = cmd.headingSampleCount,
                gpsPermissionGranted = cmd.gpsPermissionGranted,
                segmentStartClocks = cmd.segmentStartClocks,
                segmentEndClocks = cmd.segmentEndClocks,
            )
            segDir.writeText("metadata.json", "application/json", metadataJson)
            cmd.onProgress?.invoke(1.0f, "Saved ${rebuildResult.pointCount} points")
            true
        } catch (e: Throwable) {
            // Includes OutOfMemoryError from a very large rebuild: report it instead of
            // leaving Stop waiting forever on the completion.
            onWriteError(e.message ?: "Failed finalizing segment")
            false
        }
        cmd.completion.complete(success)
    }

    fun close() {
        scope.cancel()
        ioExecutor.shutdown()
        finalizeExecutor.shutdown()
    }

    companion object {
        /**
         * Whether the in-progress transforms.json / metadata.json should be re-written after
         * photo number [frameCount]. Every photo is already appended to frames.csv (with its
         * pose), so these files are only a convenience snapshot for a scan that never reaches
         * Stop. Re-writing the whole, ever-growing file every 5 photos made long scans
         * progressively slower; back off to every 25 photos after the first 50.
         */
        fun shouldFlushTransforms(frameCount: Int): Boolean {
            return frameCount == 1 ||
                (frameCount <= 50 && frameCount % 5 == 0) ||
                frameCount % 25 == 0
        }

        fun nowIsoUtc(): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date())
        }
    }
}
