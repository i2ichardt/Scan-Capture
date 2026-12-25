package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "scan_capture_settings"
)

data class ScanSettings(
    val greenMinPhotos: Int = 5,
    val greenMinDirections: Int = 3,
    val greenMaxDistanceMeters: Float = 4.0f,
    val moveThresholdMeters: Float = 0.20f,
    val turnThresholdDegrees: Float = 8.0f,
    val minSharpnessThreshold: Double = 60.0,
    val minDepthConfidence: Int = 128,
    val maxDepthMeters: Float = 6.0f,
    val overlayMaxDistanceMeters: Float = 8.0f,
    val saveFolderUri: String? = null,
    val saveFolderLabel: String = "Documents/ScanCapture",
    val cameraCpuResolution: String = "Detecting…",
    val lockExposureSharedCamera: Boolean = true,
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val GREEN_MIN_PHOTOS = intPreferencesKey("green_min_photos")
        val GREEN_MIN_DIRECTIONS = intPreferencesKey("green_min_directions")
        val GREEN_MAX_DISTANCE = floatPreferencesKey("green_max_distance_m")
        val MOVE_THRESHOLD = floatPreferencesKey("move_threshold_m")
        val TURN_THRESHOLD = floatPreferencesKey("turn_threshold_deg")
        val MIN_SHARPNESS = doublePreferencesKey("min_sharpness")
        val MIN_DEPTH_CONF = intPreferencesKey("min_depth_confidence")
        val MAX_DEPTH = floatPreferencesKey("max_depth_m")
        val OVERLAY_MAX_DIST = floatPreferencesKey("overlay_max_distance_m")
        val SAVE_FOLDER_URI = stringPreferencesKey("save_folder_uri")
        val SAVE_FOLDER_LABEL = stringPreferencesKey("save_folder_label")
        val CAMERA_CPU_RES = stringPreferencesKey("camera_cpu_resolution")
        val LOCK_EXPOSURE_SHARED_CAMERA = booleanPreferencesKey("lock_exposure_shared_camera")
    }

    val settingsFlow: Flow<ScanSettings> = context.settingsDataStore.data.map { prefs ->
        ScanSettings(
            greenMinPhotos = prefs[Keys.GREEN_MIN_PHOTOS] ?: 5,
            greenMinDirections = prefs[Keys.GREEN_MIN_DIRECTIONS] ?: 3,
            greenMaxDistanceMeters = prefs[Keys.GREEN_MAX_DISTANCE] ?: 4.0f,
            moveThresholdMeters = prefs[Keys.MOVE_THRESHOLD] ?: 0.20f,
            turnThresholdDegrees = prefs[Keys.TURN_THRESHOLD] ?: 8.0f,
            minSharpnessThreshold = prefs[Keys.MIN_SHARPNESS] ?: 60.0,
            minDepthConfidence = prefs[Keys.MIN_DEPTH_CONF] ?: 128,
            maxDepthMeters = prefs[Keys.MAX_DEPTH] ?: 6.0f,
            overlayMaxDistanceMeters = (prefs[Keys.OVERLAY_MAX_DIST] ?: 8.0f).coerceIn(3.0f, 15.0f),
            saveFolderUri = prefs[Keys.SAVE_FOLDER_URI],
            saveFolderLabel = prefs[Keys.SAVE_FOLDER_LABEL] ?: "Documents/ScanCapture",
            cameraCpuResolution = prefs[Keys.CAMERA_CPU_RES] ?: "Detecting…",
            lockExposureSharedCamera = prefs[Keys.LOCK_EXPOSURE_SHARED_CAMERA] ?: true,
        )
    }

    suspend fun updateGreenThresholds(minPhotos: Int, minDirections: Int, maxDistanceMeters: Float) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.GREEN_MIN_PHOTOS] = minPhotos.coerceIn(1, 30)
            prefs[Keys.GREEN_MIN_DIRECTIONS] = minDirections.coerceIn(1, 12)
            prefs[Keys.GREEN_MAX_DISTANCE] = maxDistanceMeters.coerceIn(1.0f, 10.0f)
        }
    }

    suspend fun updateCaptureThresholds(
        moveMeters: Float,
        turnDegrees: Float,
        minSharpness: Double,
    ) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.MOVE_THRESHOLD] = moveMeters.coerceIn(0.05f, 1.0f)
            prefs[Keys.TURN_THRESHOLD] = turnDegrees.coerceIn(2.0f, 45.0f)
            prefs[Keys.MIN_SHARPNESS] = minSharpness.coerceIn(5.0, 500.0)
        }
    }

    suspend fun updateDepthSettings(minConfidence: Int, maxDepthMeters: Float) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.MIN_DEPTH_CONF] = minConfidence.coerceIn(0, 255)
            prefs[Keys.MAX_DEPTH] = maxDepthMeters.coerceIn(1.5f, 10.0f)
        }
    }

    suspend fun updateOverlayMaxDistance(maxDistanceMeters: Float) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.OVERLAY_MAX_DIST] = maxDistanceMeters.coerceIn(3.0f, 15.0f)
        }
    }

    suspend fun updateSaveFolder(uri: String?, label: String) {
        context.settingsDataStore.edit { prefs ->
            if (uri == null) {
                prefs.remove(Keys.SAVE_FOLDER_URI)
            } else {
                prefs[Keys.SAVE_FOLDER_URI] = uri
            }
            prefs[Keys.SAVE_FOLDER_LABEL] = label
        }
    }

    suspend fun updateCameraResolution(resolution: String) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.CAMERA_CPU_RES] = resolution
        }
    }

    suspend fun updateLockExposureSharedCamera(enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.LOCK_EXPOSURE_SHARED_CAMERA] = enabled
        }
    }
}
