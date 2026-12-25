package com.example.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import com.example.data.SegmentDirs
import com.example.export.GpsRecord
import com.example.export.HeadingRecord
import com.example.export.NerfstudioFormatters
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.sqrt

enum class GpsAvailabilityState {
    NO_PERMISSION,
    UNAVAILABLE,
    PROVIDER_OFF,
    SEARCHING,
    FIX,
}

data class GpsUiStatus(
    val availability: GpsAvailabilityState = GpsAvailabilityState.NO_PERMISSION,
    val accuracyMeters: Float? = null,
    val pointCount: Int = 0,
    val headingSampleCount: Int = 0,
)

data class SegmentLocationSummary(
    val gpsPointCount: Int,
    val headingSampleCount: Int,
    val gpsPermissionGranted: Boolean,
)

/**
 * Records GPS (~1 Hz from Android LocationManager.GPS_PROVIDER) into gps.csv
 * and rotation-vector heading (~10 Hz from Sensor.TYPE_ROTATION_VECTOR, magnetic north)
 * into heading.csv. Completely offline and strictly separate from ARCore poses.
 */
class LocationHeadingLogger(
    private val context: Context,
) {
    private val locationManager: LocationManager? = runCatching {
        context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    }.getOrNull()
    private val sensorManager: SensorManager? = runCatching {
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }.getOrNull()
    private val rotationVectorSensor: Sensor? = runCatching {
        sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    }.getOrNull()

    private val _status = MutableStateFlow(GpsUiStatus())
    val status: StateFlow<GpsUiStatus> = _status.asStateFlow()

    private val lock = Any()
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private val diskExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ScanCapture-LocIO").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    @Volatile
    private var isLogging = false
    @Volatile
    private var isPaused = false
    @Volatile
    private var isDestroyed = false
    @Volatile
    private var activeSegmentDirs: SegmentDirs? = null

    private var gpsPointsInSegment = 0
    private var headingSamplesInSegment = 0
    private var lastHeadingTimestampNs = -1L
    private val pendingHeadingLines = mutableListOf<String>()

    private var gpsListenerRegistered = false
    private var sensorListenerRegistered = false

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            try {
                if (!isLogging || isPaused || isDestroyed) return
                val segDirs = activeSegmentDirs ?: return
                val rec = locationToGpsRecord(location)
                val line = NerfstudioFormatters.formatGpsCsvRow(rec)
                val newCount = synchronized(lock) {
                    if (!isLogging) return
                    gpsPointsInSegment++
                    gpsPointsInSegment
                }
                val acc = rec.horizontalAccuracyMeters
                _status.update {
                    it.copy(
                        availability = GpsAvailabilityState.FIX,
                        accuracyMeters = acc,
                        pointCount = newCount,
                    )
                }
                executeDiskWrite {
                    segDirs.segmentDir.appendLine(
                        fileName = "gps.csv",
                        mimeType = "text/csv",
                        headerIfNew = NerfstudioFormatters.GPS_CSV_HEADER,
                        line = line,
                    )
                }
            } catch (_: Throwable) {
                // Protect the app process from vendor LocationManager quirks
            }
        }

        override fun onProviderEnabled(provider: String) {
            try {
                if (provider == LocationManager.GPS_PROVIDER) {
                    refreshPermissionAndProviderStatus()
                }
            } catch (_: Throwable) {
            }
        }

        override fun onProviderDisabled(provider: String) {
            try {
                if (provider == LocationManager.GPS_PROVIDER) {
                    _status.update {
                        it.copy(
                            availability = GpsAvailabilityState.PROVIDER_OFF,
                            accuracyMeters = null,
                        )
                    }
                }
            } catch (_: Throwable) {
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            try {
                if (event == null || !isLogging || isPaused || isDestroyed) return
                val values = event.values ?: return
                if (values.size < 3) return
                val segDirs = activeSegmentDirs ?: return
                val ts = event.timestamp
                val batchToFlush: String?
                val newHeadingCount: Int
                synchronized(lock) {
                    if (!isLogging) return
                    if (lastHeadingTimestampNs > 0L && (ts - lastHeadingTimestampNs) < HEADING_MIN_INTERVAL_NS) {
                        return
                    }
                    lastHeadingTimestampNs = ts
                    val rec = extractHeadingRecord(ts, values)
                    pendingHeadingLines.add(NerfstudioFormatters.formatHeadingCsvRow(rec))
                    headingSamplesInSegment++
                    newHeadingCount = headingSamplesInSegment
                    batchToFlush = if (pendingHeadingLines.size >= HEADING_FLUSH_BATCH_SIZE) {
                        val joined = pendingHeadingLines.joinToString(separator = "\n")
                        pendingHeadingLines.clear()
                        joined
                    } else {
                        null
                    }
                }
                if (newHeadingCount % HEADING_FLUSH_BATCH_SIZE == 0) {
                    _status.update { it.copy(headingSampleCount = newHeadingCount) }
                }
                if (batchToFlush != null) {
                    executeDiskWrite {
                        segDirs.segmentDir.appendLine(
                            fileName = "heading.csv",
                            mimeType = "text/csv",
                            headerIfNew = NerfstudioFormatters.HEADING_CSV_HEADER,
                            line = batchToFlush,
                        )
                    }
                }
            } catch (_: Throwable) {
                // Protect the app process from sensor driver quirks
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    init {
        refreshPermissionAndProviderStatus()
    }

    fun hasPreciseLocationPermission(): Boolean {
        return try {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun refreshPermissionAndProviderStatus() {
        val state = computeAvailabilityState()
        _status.update { prev ->
            prev.copy(
                availability = if (state == GpsAvailabilityState.SEARCHING && prev.availability == GpsAvailabilityState.FIX) {
                    GpsAvailabilityState.FIX
                } else {
                    state
                },
                accuracyMeters = if (state == GpsAvailabilityState.FIX || state == GpsAvailabilityState.SEARCHING) {
                    prev.accuracyMeters
                } else {
                    null
                },
            )
        }
    }

    private fun computeAvailabilityState(): GpsAvailabilityState {
        if (!hasPreciseLocationPermission()) return GpsAvailabilityState.NO_PERMISSION
        val lm = locationManager ?: return GpsAvailabilityState.UNAVAILABLE
        return try {
            val allProviders = lm.allProviders ?: return GpsAvailabilityState.UNAVAILABLE
            if (!allProviders.contains(LocationManager.GPS_PROVIDER)) {
                GpsAvailabilityState.UNAVAILABLE
            } else if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                GpsAvailabilityState.PROVIDER_OFF
            } else {
                GpsAvailabilityState.SEARCHING
            }
        } catch (_: Throwable) {
            GpsAvailabilityState.UNAVAILABLE
        }
    }

    fun currentSegmentSummary(): SegmentLocationSummary = synchronized(lock) {
        SegmentLocationSummary(
            gpsPointCount = gpsPointsInSegment,
            headingSampleCount = headingSamplesInSegment,
            gpsPermissionGranted = hasPreciseLocationPermission(),
        )
    }

    @SuppressLint("MissingPermission")
    fun startSegment(segDirs: SegmentDirs) {
        if (isDestroyed) return
        // Flush any leftovers from a previous segment first
        stopSegment()

        val handler: Handler?
        synchronized(lock) {
            if (isDestroyed) return
            activeSegmentDirs = segDirs
            gpsPointsInSegment = 0
            headingSamplesInSegment = 0
            lastHeadingTimestampNs = -1L
            pendingHeadingLines.clear()
            isPaused = false
            isLogging = true
            handler = ensureHandlerThreadLocked()
        }

        val initialState = computeAvailabilityState()
        _status.value = GpsUiStatus(
            availability = initialState,
            accuracyMeters = null,
            pointCount = 0,
            headingSampleCount = 0,
        )

        // Start GPS updates (~1 Hz) if permitted and hardware provider exists
        if (hasPreciseLocationPermission() && locationManager != null && handler != null) {
            try {
                if (locationManager.allProviders?.contains(LocationManager.GPS_PROVIDER) == true) {
                    locationManager.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        GPS_MIN_TIME_MS,
                        GPS_MIN_DISTANCE_M,
                        locationListener,
                        handler.looper,
                    )
                    synchronized(lock) { gpsListenerRegistered = true }
                }
            } catch (_: SecurityException) {
                synchronized(lock) { gpsListenerRegistered = false }
                _status.update { it.copy(availability = GpsAvailabilityState.NO_PERMISSION) }
            } catch (_: Throwable) {
                synchronized(lock) { gpsListenerRegistered = false }
                _status.update { it.copy(availability = GpsAvailabilityState.UNAVAILABLE) }
            }
        }

        // Start magnetic-north rotation vector sensor (~10 Hz)
        if (sensorManager != null && rotationVectorSensor != null && handler != null) {
            try {
                sensorManager.registerListener(
                    sensorListener,
                    rotationVectorSensor,
                    HEADING_SAMPLING_PERIOD_US,
                    handler,
                )
                synchronized(lock) { sensorListenerRegistered = true }
            } catch (_: Throwable) {
                synchronized(lock) { sensorListenerRegistered = false }
            }
        }
    }

    fun pauseSegment() {
        isPaused = true
        flushPendingHeadingLines()
    }

    fun resumeSegment() {
        isPaused = false
        refreshPermissionAndProviderStatus()
    }

    /**
     * Stops GPS/sensor logging for the current segment, flushes any buffered heading rows,
     * and returns the exact counts saved.
     */
    fun stopSegment(): SegmentLocationSummary {
        val segDirs: SegmentDirs?
        val summary: SegmentLocationSummary
        val leftoverHeading: String?
        val shouldRemoveGps: Boolean
        val shouldRemoveSensor: Boolean

        synchronized(lock) {
            isLogging = false
            isPaused = false
            segDirs = activeSegmentDirs
            activeSegmentDirs = null
            leftoverHeading = if (pendingHeadingLines.isNotEmpty()) {
                val joined = pendingHeadingLines.joinToString(separator = "\n")
                pendingHeadingLines.clear()
                joined
            } else {
                null
            }
            shouldRemoveGps = gpsListenerRegistered
            gpsListenerRegistered = false
            shouldRemoveSensor = sensorListenerRegistered
            sensorListenerRegistered = false
            summary = SegmentLocationSummary(
                gpsPointCount = gpsPointsInSegment,
                headingSampleCount = headingSamplesInSegment,
                gpsPermissionGranted = hasPreciseLocationPermission(),
            )
        }

        if (shouldRemoveGps) {
            try {
                locationManager?.removeUpdates(locationListener)
            } catch (_: Throwable) {
            }
        }

        if (shouldRemoveSensor) {
            try {
                sensorManager?.unregisterListener(sensorListener)
            } catch (_: Throwable) {
            }
        }

        if (segDirs != null && leftoverHeading != null) {
            executeDiskWrite {
                segDirs.segmentDir.appendLine(
                    fileName = "heading.csv",
                    mimeType = "text/csv",
                    headerIfNew = NerfstudioFormatters.HEADING_CSV_HEADER,
                    line = leftoverHeading,
                )
            }
        }

        _status.update {
            it.copy(
                availability = computeAvailabilityState(),
                accuracyMeters = null,
                headingSampleCount = summary.headingSampleCount,
            )
        }
        return summary
    }

    fun destroy() {
        isDestroyed = true
        stopSegment()
        diskExecutor.shutdown()
        try {
            diskExecutor.awaitTermination(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val threadToStop = synchronized(lock) {
            val t = sensorThread
            sensorThread = null
            sensorHandler = null
            t
        }
        try {
            threadToStop?.quitSafely()
        } catch (_: Throwable) {
        }
    }

    private fun executeDiskWrite(task: () -> Unit) {
        if (isDestroyed || diskExecutor.isShutdown) return
        try {
            diskExecutor.execute {
                try {
                    task()
                } catch (_: Throwable) {
                }
            }
        } catch (_: RejectedExecutionException) {
        } catch (_: Throwable) {
        }
    }

    private fun flushPendingHeadingLines() {
        val segDirs: SegmentDirs?
        val batch: String?
        synchronized(lock) {
            segDirs = activeSegmentDirs
            batch = if (pendingHeadingLines.isNotEmpty()) {
                val joined = pendingHeadingLines.joinToString(separator = "\n")
                pendingHeadingLines.clear()
                joined
            } else {
                null
            }
        }
        if (segDirs != null && batch != null) {
            executeDiskWrite {
                segDirs.segmentDir.appendLine(
                    fileName = "heading.csv",
                    mimeType = "text/csv",
                    headerIfNew = NerfstudioFormatters.HEADING_CSV_HEADER,
                    line = batch,
                )
            }
        }
    }

    private fun ensureHandlerThreadLocked(): Handler? {
        return try {
            if (sensorThread == null || sensorThread?.isAlive != true) {
                val t = HandlerThread("ScanCapture-LocationSensors").apply { start() }
                sensorThread = t
                sensorHandler = Handler(t.looper)
            }
            sensorHandler
        } catch (_: Throwable) {
            sensorThread = null
            sensorHandler = null
            null
        }
    }

    companion object {
        private const val GPS_MIN_TIME_MS = 1_000L
        private const val GPS_MIN_DISTANCE_M = 0f
        private const val HEADING_SAMPLING_PERIOD_US = 100_000 // ~10 Hz
        private const val HEADING_MIN_INTERVAL_NS = 90_000_000L // ~10 Hz throttle
        private const val HEADING_FLUSH_BATCH_SIZE = 10

        fun formatUtcIsoMillis(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(epochMs))
        }

        fun locationToGpsRecord(location: Location): GpsRecord {
            val vAcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && location.hasVerticalAccuracy()) {
                location.verticalAccuracyMeters
            } else {
                null
            }
            return GpsRecord(
                elapsedRealtimeNs = location.elapsedRealtimeNanos,
                utcTime = formatUtcIsoMillis(location.time),
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeMeters = if (location.hasAltitude()) location.altitude else null,
                horizontalAccuracyMeters = if (location.hasAccuracy()) location.accuracy else null,
                verticalAccuracyMeters = vAcc,
                speedMps = if (location.hasSpeed()) location.speed else null,
                bearingDeg = if (location.hasBearing()) location.bearing else null,
            )
        }

        /**
         * Converts Android TYPE_ROTATION_VECTOR values [qx, qy, qz, (qw), (headingAccuracyRad)]
         * into a unit quaternion HeadingRecord. Reference frame is magnetic north.
         */
        fun extractHeadingRecord(eventTimestampNs: Long, values: FloatArray): HeadingRecord {
            val qx = values.getOrElse(0) { 0f }
            val qy = values.getOrElse(1) { 0f }
            val qz = values.getOrElse(2) { 0f }
            val qw = if (values.size >= 4) {
                values[3]
            } else {
                sqrt(max(0f, 1f - qx * qx - qy * qy - qz * qz))
            }
            val acc = if (values.size >= 5 && values[4].isFinite() && values[4] >= 0f) {
                values[4]
            } else {
                null
            }
            return HeadingRecord(
                eventTimestampNs = eventTimestampNs,
                qx = qx,
                qy = qy,
                qz = qz,
                qw = qw,
                headingAccuracyRad = acc,
            )
        }
    }
}
