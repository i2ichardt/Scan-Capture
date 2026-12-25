package com.example.capture

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.example.data.ScanStorageManager

data class DeviceHealthSnapshot(
    val freeStorageBytes: Long,
    val isLowStorage: Boolean,
    val isCriticalStorage: Boolean,
    val isPhoneTooHot: Boolean,
    val batteryTempCelsius: Float?,
)

class SystemHealthMonitor(
    private val context: Context,
    private val storageManager: ScanStorageManager,
) {
    fun sample(): DeviceHealthSnapshot {
        val freeBytes = storageManager.getAvailableStorageBytes()
        val isLow = freeBytes < LOW_STORAGE_THRESHOLD_BYTES
        val isCritical = freeBytes < CRITICAL_STORAGE_THRESHOLD_BYTES

        var tooHot = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(PowerManager::class.java)
            if (pm != null && pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                tooHot = true
            }
        }

        val batteryIntent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val tempC = if (tempTenths != null && tempTenths != Int.MIN_VALUE) {
            tempTenths / 10f
        } else {
            null
        }
        if (tempC != null && tempC >= 45.0f) {
            tooHot = true
        }

        return DeviceHealthSnapshot(
            freeStorageBytes = freeBytes,
            isLowStorage = isLow,
            isCriticalStorage = isCritical,
            isPhoneTooHot = tooHot,
            batteryTempCelsius = tempC,
        )
    }

    companion object {
        const val LOW_STORAGE_THRESHOLD_BYTES = 500L * 1024L * 1024L      // 500 MB
        const val CRITICAL_STORAGE_THRESHOLD_BYTES = 150L * 1024L * 1024L // 150 MB
    }
}
