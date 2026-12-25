package com.dimadesu.lifestreamer.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Platform-independent contract for Bluetooth SCO / LE Audio link orchestration.
 * Implemented by [ScoOrchestrator] on Android and faked in JVM unit tests.
 */
interface ScoController {
    fun detectBtInputDevice(): AudioDeviceInfo?
    fun isHeadsetConnected(): Boolean
    fun isScoActive(): Boolean
    suspend fun startScoAndWait(timeoutMs: Long): Boolean
    fun stopScoQuietly()
}

/**
 * Helper class that centralizes SCO / LE Audio link orchestration
 * for Bluetooth HFP/BLE headset audio routing without requiring Bluetooth permissions.
 *
 * Uses AudioManager device queries and routing APIs (which only require MODIFY_AUDIO_SETTINGS):
 * - Detecting available Bluetooth communication input & sink devices
 * - Starting communication routing and waiting for connection (modern or legacy APIs)
 *
 * On Android 12+ (API 31+), uses setCommunicationDevice() with the Bluetooth sink device from
 * availableCommunicationDevices (as required by Android's AudioService).
 * On older versions, uses the deprecated startBluetoothSco()/stopBluetoothSco() APIs.
 */
class ScoOrchestrator(
    private val context: Context
) : ScoController {
    companion object {
        private const val TAG = "ScoOrchestrator"
        internal const val TYPE_USB_HEADSET = 22
        internal const val TYPE_BLE_HEADSET = 26

        /**
         * Returns true if the AudioDeviceInfo type represents a Bluetooth voice/mic headset
         * (classic Bluetooth SCO or Bluetooth LE Audio headset).
         */
        fun isBluetoothVoiceDeviceType(type: Int): Boolean {
            return type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                type == TYPE_BLE_HEADSET
        }

        /**
         * Generic selector for choosing the best non-Bluetooth input device, preserving
         * Android's natural priority (USB > wired headset/line-in > built-in mic).
         */
        internal fun <T> selectPreferredNonBtInput(
            devices: Iterable<T>,
            typeOf: (T) -> Int,
            isSourceOf: (T) -> Boolean,
            addressOf: (T) -> String?
        ): T? {
            val candidates = devices.filter { d ->
                isSourceOf(d) && !isBluetoothVoiceDeviceType(typeOf(d))
            }
            if (candidates.isEmpty()) return null

            // Priority 1: USB audio input (last connected wins)
            candidates.lastOrNull { d ->
                val t = typeOf(d)
                t == TYPE_USB_HEADSET ||
                    t == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    t == AudioDeviceInfo.TYPE_USB_ACCESSORY
            }?.let { return it }

            // Priority 2: Wired headset / line-in (last connected wins)
            candidates.lastOrNull { d ->
                val t = typeOf(d)
                t == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    t == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                    t == AudioDeviceInfo.TYPE_LINE_DIGITAL
            }?.let { return it }

            // Priority 3: Built-in mic (prefer primary/bottom mic when multiple exist)
            candidates.firstOrNull { d ->
                typeOf(d) == AudioDeviceInfo.TYPE_BUILTIN_MIC && addressOf(d) == "bottom"
            }?.let { return it }

            return candidates.firstOrNull { typeOf(it) == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                ?: candidates.first()
        }

        /**
         * Selects the best non-Bluetooth input [AudioDeviceInfo] from [devices].
         */
        internal fun selectPreferredNonBtInputDevice(devices: Iterable<AudioDeviceInfo>): AudioDeviceInfo? {
            return selectPreferredNonBtInput(
                devices = devices,
                typeOf = { it.type },
                isSourceOf = { try { it.isSource } catch (_: Throwable) { false } },
                addressOf = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        try { it.address } catch (_: Throwable) { null }
                    } else {
                        null
                    }
                }
            )
        }

        /**
         * Queries [audioManager] for the best non-Bluetooth input device (USB > wired > built-in mic).
         */
        fun findPreferredNonBtInputDevice(audioManager: AudioManager): AudioDeviceInfo? {
            val inputs = try {
                audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)?.toList() ?: emptyList()
            } catch (_: Throwable) {
                emptyList()
            }
            return selectPreferredNonBtInputDevice(inputs)
        }

        /**
         * Finds the Bluetooth sink device in availableCommunicationDevices matching [preferredInput]
         * (by productName + type when multiple headsets are connected), falling back to the first
         * available Bluetooth voice communication device.
         */
        @RequiresApi(Build.VERSION_CODES.S)
        fun findMatchingBtCommunicationDevice(
            audioManager: AudioManager,
            preferredInput: AudioDeviceInfo? = null
        ): AudioDeviceInfo? {
            val candidates = try {
                audioManager.availableCommunicationDevices.filter { d ->
                    try { isBluetoothVoiceDeviceType(d.type) } catch (_: Throwable) { false }
                }
            } catch (_: Throwable) {
                emptyList()
            }
            if (candidates.isEmpty()) return null
            if (preferredInput != null) {
                val targetName = try { preferredInput.productName?.toString() } catch (_: Throwable) { null }
                val targetType = try { preferredInput.type } catch (_: Throwable) { -1 }
                if (!targetName.isNullOrEmpty()) {
                    candidates.firstOrNull {
                        it.type == targetType && it.productName?.toString() == targetName
                    }?.let { return it }
                    candidates.firstOrNull {
                        it.productName?.toString() == targetName
                    }?.let { return it }
                }
            }
            return candidates.first()
        }
    }

    /**
     * Detect if a Bluetooth voice input device (SCO or BLE headset) is currently available.
     * Used for AudioRecord.setPreferredDevice() (which expects an input/source device).
     *
     * @return AudioDeviceInfo for Bluetooth input device, or null if none found
     */
    override fun detectBtInputDevice(): AudioDeviceInfo? {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                ?.firstOrNull { d ->
                    try {
                        d.isSource && isBluetoothVoiceDeviceType(d.type)
                    } catch (_: Throwable) {
                        false
                    }
                }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Detect an available Bluetooth communication sink (output) device on Android 12+.
     * AudioManager.setCommunicationDevice() requires a sink device from availableCommunicationDevices;
     * passing an input/source device throws IllegalArgumentException("device must have sink role").
     */
    @RequiresApi(Build.VERSION_CODES.S)
    fun detectBtCommunicationDevice(
        audioManager: AudioManager? = null,
        preferredInput: AudioDeviceInfo? = BluetoothAudioConfig.getPreferredDevice()
    ): AudioDeviceInfo? {
        return try {
            val am = audioManager
                ?: (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
                ?: return null
            findMatchingBtCommunicationDevice(am, preferredInput)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Check if a Bluetooth headset capable of voice input is currently connected,
     * using AudioManager APIs (no BLUETOOTH_CONNECT permission needed).
     */
    override fun isHeadsetConnected(): Boolean {
        if (detectBtInputDevice() != null) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && detectBtCommunicationDevice() != null) {
            return true
        }
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                ?.any { d ->
                    try {
                        d.isSink && isBluetoothVoiceDeviceType(d.type)
                    } catch (_: Throwable) {
                        false
                    }
                } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Check if Bluetooth SCO / communication routing is currently active.
     * On Android 12+, checks if a BT voice device is set as communication device (or legacy SCO is on).
     * On older versions, uses the deprecated isBluetoothScoOn property.
     *
     * @return true if Bluetooth voice routing is active, false otherwise
     */
    override fun isScoActive(): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            isScoActiveModern(audioManager) || isScoActiveLegacy(audioManager)
        } else {
            isScoActiveLegacy(audioManager)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun isScoActiveModern(audioManager: AudioManager): Boolean {
        return try {
            val commDevice = audioManager.communicationDevice
            commDevice != null && isBluetoothVoiceDeviceType(commDevice.type)
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun isScoActiveLegacy(audioManager: AudioManager): Boolean {
        return try {
            audioManager.isBluetoothScoOn
        } catch (_: Throwable) {
            false
        }
    }

    private enum class ModernScoResult {
        CONNECTED,
        REJECTED,
        TIMED_OUT
    }

    /**
     * Start Bluetooth SCO / communication routing and wait for it to become active.
     * On Android 12+, uses setCommunicationDevice() with the detected BT sink communication device.
     * On older versions, uses the deprecated startBluetoothSco() and polls isBluetoothScoOn.
     *
     * @param timeoutMs Maximum time to wait for SCO activation in milliseconds
     * @return true if Bluetooth voice routing became active within timeout, false otherwise
     */
    override suspend fun startScoAndWait(timeoutMs: Long): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Try modern API first; only fall back to legacy if the modern API rejected the
            // request (e.g. no communication sink device listed or setCommunicationDevice=false).
            val startMs = System.currentTimeMillis()
            when (startScoModern(audioManager, timeoutMs)) {
                ModernScoResult.CONNECTED -> true
                ModernScoResult.TIMED_OUT -> false
                ModernScoResult.REJECTED -> {
                    val remainingMs = (timeoutMs - (System.currentTimeMillis() - startMs)).coerceAtLeast(0L)
                    if (remainingMs <= 0L) {
                        Log.i(TAG, "startScoAndWait: modern API rejected and timeout budget exhausted")
                        false
                    } else {
                        Log.i(TAG, "startScoAndWait: modern API unavailable/rejected, falling back to legacy (${remainingMs}ms remaining)")
                        startScoLegacy(audioManager, remainingMs)
                    }
                }
            }
        } else {
            startScoLegacy(audioManager, timeoutMs)
        }
    }

    @Volatile
    private var usedLegacySco = false

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun startScoModern(audioManager: AudioManager, timeoutMs: Long): ModernScoResult {
        val btCommDevice = detectBtCommunicationDevice(audioManager)
        if (btCommDevice == null) {
            Log.w(TAG, "startScoModern: No BT communication sink device found")
            return ModernScoResult.REJECTED
        }

        // Set audio mode to communication BEFORE setting communication device
        // Some Samsung devices require this order
        if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
            try {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                Log.i(TAG, "startScoModern: set audio mode to MODE_IN_COMMUNICATION")
            } catch (e: Throwable) {
                Log.w(TAG, "startScoModern: failed to set audio mode: ${e.message}")
            }
        }

        if (audioManager.communicationDevice?.id == btCommDevice.id) {
            usedLegacySco = false
            Log.i(TAG, "startScoModern: communication device already active for ${btCommDevice.productName}")
            return ModernScoResult.CONNECTED
        }

        usedLegacySco = false
        val accepted = try {
            val result = audioManager.setCommunicationDevice(btCommDevice)
            Log.i(TAG, "startScoModern: setCommunicationDevice result=$result for device=${btCommDevice.productName}")
            result
        } catch (e: Throwable) {
            Log.e(TAG, "startScoModern: setCommunicationDevice failed: ${e.message}")
            false
        }

        if (!accepted) return ModernScoResult.REJECTED

        // Wait up to the caller's full timeout budget for the communication device to become active
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (System.currentTimeMillis() < deadline) {
                if (isScoActiveModern(audioManager)) {
                    return ModernScoResult.CONNECTED
                }
                delay(100)
            }
        } catch (e: CancellationException) {
            Log.i(TAG, "startScoModern: cancelled while waiting - clearing communication device")
            stopScoModern(audioManager)
            throw e
        }
        Log.w(TAG, "startScoModern: communicationDevice did not switch to BT within ${timeoutMs}ms")
        stopScoModern(audioManager)
        return ModernScoResult.TIMED_OUT
    }

    @Suppress("DEPRECATION")
    private suspend fun startScoLegacy(audioManager: AudioManager, timeoutMs: Long): Boolean {
        if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
            try {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                Log.i(TAG, "startScoLegacy: set audio mode to MODE_IN_COMMUNICATION")
            } catch (e: Throwable) {
                Log.w(TAG, "startScoLegacy: failed to set audio mode: ${e.message}")
            }
        }

        if (isScoActiveLegacy(audioManager)) {
            usedLegacySco = true
            Log.i(TAG, "startScoLegacy: SCO is already active, skipping duplicate startBluetoothSco()")
            return true
        }

        usedLegacySco = true
        try {
            audioManager.startBluetoothSco()
        } catch (_: Throwable) {}
        Log.i(TAG, "startScoLegacy: startBluetoothSco called")

        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (System.currentTimeMillis() < deadline) {
                try {
                    if (audioManager.isBluetoothScoOn) {
                        Log.i(TAG, "startScoLegacy: SCO is now on")
                        return true
                    }
                } catch (_: Throwable) {}
                delay(200)
            }
        } catch (e: CancellationException) {
            Log.i(TAG, "startScoLegacy: cancelled while waiting - stopping SCO")
            stopScoLegacy(audioManager)
            throw e
        }
        Log.w(TAG, "startScoLegacy: Timeout waiting for SCO")
        return false
    }

    /**
     * Stop Bluetooth SCO / communication routing without throwing exceptions.
     * On Android 12+, calls clearCommunicationDevice() and only stops legacy SCO if legacy
     * SCO was actually started (or remains active outside modern communication device routing).
     * On older versions, uses the deprecated stopBluetoothSco().
     * Safe to call even if SCO was never started.
     */
    override fun stopScoQuietly() {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                stopScoModern(audioManager)
                if (usedLegacySco || (!isScoActiveModern(audioManager) && isScoActiveLegacy(audioManager))) {
                    stopScoLegacy(audioManager)
                }
            } else {
                stopScoLegacy(audioManager)
            }
        } catch (_: Throwable) {}
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun stopScoModern(audioManager: AudioManager) {
        try {
            audioManager.clearCommunicationDevice()
            Log.i(TAG, "stopScoModern: clearCommunicationDevice called")
        } catch (e: Throwable) {
            Log.w(TAG, "stopScoModern: clearCommunicationDevice failed: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun stopScoLegacy(audioManager: AudioManager) {
        usedLegacySco = false
        try {
            audioManager.isBluetoothScoOn = false
        } catch (_: Throwable) {}
        try {
            audioManager.stopBluetoothSco()
            Log.i(TAG, "stopScoLegacy: stopBluetoothSco called")
        } catch (e: Throwable) {
            Log.w(TAG, "stopScoLegacy: stopBluetoothSco failed: ${e.message}")
        }
    }
}
