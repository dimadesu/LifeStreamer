package com.dimadesu.lifestreamer.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Audio configuration for passthrough
 * @param sampleRate Sample rate in Hz (typically 44100 or 48000)
 * @param channelConfig Audio channel configuration (CHANNEL_IN_MONO or CHANNEL_IN_STEREO)
 * @param audioFormat Audio format (typically ENCODING_PCM_16BIT)
 * @param audioSourceType MediaRecorder.AudioSource constant (CAMCORDER or VOICE_COMMUNICATION)
 */
data class AudioPassthroughConfig(
    val sampleRate: Int = 44100,
    val channelConfig: Int = AudioFormat.CHANNEL_IN_STEREO,
    val audioFormat: Int = AudioFormat.ENCODING_PCM_16BIT,
    val audioSourceType: Int = MediaRecorder.AudioSource.CAMCORDER
)

/**
 * Minimal audio passthrough manager that captures audio from microphone
 * and plays it through speakers/headphones with low latency.
 * Supports Bluetooth device preference for routing.
 */
class AudioPassthroughManager(
    private val context: Context,
    private var config: AudioPassthroughConfig = AudioPassthroughConfig()
) {
    @Volatile private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var passthroughThread: Thread? = null
    @Volatile
    private var isRunning = false
    @Volatile private var preferredDevice: AudioDeviceInfo? = null
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * Set preferred audio device for recording (e.g., Bluetooth device).
     * Must be called before start().
     */
    fun setPreferredDevice(device: AudioDeviceInfo?) {
        Log.i(TAG, "setPreferredDevice called with: ${device?.productName ?: "null (built-in mic)"}")
        preferredDevice = device
    }

    /**
     * Returns true if the active passthrough AudioRecord is currently routed to a Bluetooth voice input.
     */
    fun isRoutedToBluetooth(): Boolean {
        val routed = try { audioRecord?.routedDevice } catch (_: Throwable) { null } ?: return false
        return try {
            ScoOrchestrator.isBluetoothVoiceDeviceType(routed.type)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Re-pin the live passthrough AudioRecord to [device] without restarting passthrough.
     */
    fun repinPreferredDevice(device: AudioDeviceInfo?): Boolean {
        preferredDevice = device
        val ar = audioRecord ?: return false
        return try {
            val success = ar.setPreferredDevice(device)
            Log.i(TAG, "repinPreferredDevice: device=${device?.productName} (id=${device?.id}), success=$success")
            success
        } catch (e: Throwable) {
            Log.w(TAG, "repinPreferredDevice failed: ${e.message}")
            false
        }
    }

    fun start() {
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Cannot start audio passthrough without RECORD_AUDIO permission")
            return
        }

        synchronized(this) {
            if (isRunning) {
                Log.w(TAG, "Audio passthrough already running")
                return
            }
            // Prevent residual thread from previous UI/service lifecycle
            if (passthroughThread != null && passthroughThread!!.isAlive) {
                Log.w(TAG, "Existing passthrough thread still alive - attempting to interrupt and join")
                try {
                    passthroughThread?.interrupt()
                    passthroughThread?.join(200)
                } catch (_: InterruptedException) {}
                passthroughThread = null
            }
            isRunning = true
        }

        try {
            // Audio configuration - from provided config
            val sampleRate = config.sampleRate
            val channelConfig = config.channelConfig
            val audioFormat = config.audioFormat
            
            // Capture current device preference at start (for consistent use throughout)
            val currentDevice = preferredDevice
            Log.i(TAG, "start() called - currentDevice: ${currentDevice?.productName ?: "null (built-in mic)"}")
            
            // Calculate buffer size
            val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            val bufferSize = minBufferSize * 2 // Use double for safety
            
            // Create AudioRecord (input from microphone)
            val audioFormatObj = AudioFormat.Builder()
                .setEncoding(audioFormat)
                .setSampleRate(sampleRate)
                .setChannelMask(channelConfig)
                .build()

            // Use configured audio source type for all cases
            // BT routing is handled via setPreferredDevice and setCommunicationDevice
            val audioSource = config.audioSourceType
            Log.i(TAG, "Using audio source: $audioSource (from settings), BT device: ${currentDevice?.productName ?: "none"}")

            val record = AudioRecord.Builder()
                .setAudioFormat(audioFormatObj)
                .setBufferSizeInBytes(bufferSize)
                .setAudioSource(audioSource)
                .build()

            // Set preferred device on AudioRecord instance
            // For BT: set BT device. Otherwise: let system choose (will use USB if connected, else built-in)
            try {
                if (currentDevice != null) {
                    val success = record.setPreferredDevice(currentDevice)
                    Log.i(TAG, "Set preferred device on AudioRecord: ${currentDevice.productName}, success=$success")
                } else {
                    // Don't set preferred device - let system routing decide
                    // This allows USB audio to be used when connected
                    Log.i(TAG, "No preferred device set - using system default audio routing")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to set preferred device: ${e.javaClass.simpleName}: ${e.message}")
            }

            audioRecord = record

            val listener = AudioRouting.OnRoutingChangedListener { router ->
                val ar = router as? AudioRecord ?: audioRecord ?: return@OnRoutingChangedListener
                steerOffBluetoothIfDisabled(ar)
            }
            try {
                record.addOnRoutingChangedListener(listener, mainHandler)
                routingListener = listener
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to add passthrough OnRoutingChangedListener: ${t.message}")
            }
            
            // Create AudioTrack (output to speakers/headphones)
            // This will apply similar audio processing and effects to what goes to stream,
            // giving a better preview of what viewers will actually hear.
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            
            // Convert input channel config to output channel mask
            val outputChannelMask = when (channelConfig) {
                AudioFormat.CHANNEL_IN_MONO -> AudioFormat.CHANNEL_OUT_MONO
                AudioFormat.CHANNEL_IN_STEREO -> AudioFormat.CHANNEL_OUT_STEREO
                else -> AudioFormat.CHANNEL_OUT_STEREO // Default to stereo
            }
            
            val audioTrackBuilder = AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(audioFormat)
                        .setSampleRate(sampleRate)
                        .setChannelMask(outputChannelMask)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioTrackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            audioTrack = audioTrackBuilder.build()
            
            // Communication device / SCO routing and AudioManager.mode are owned centrally by
            // BluetoothAudioManager / ScoOrchestrator; passthrough only manages AudioRecord
            // preferred-device pinning and AudioTrack playback.
            
            // Start recording and playback
            audioRecord?.startRecording()
            audioRecord?.let { steerOffBluetoothIfDisabled(it) }
            audioTrack?.play()
            
            isRunning = true
            
            // Start passthrough thread
            passthroughThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buffer = ByteArray(bufferSize)

                try {
                    while (isRunning && !Thread.currentThread().isInterrupted) {
                        val bytesRead = audioRecord?.read(buffer, 0, buffer.size) ?: 0
                        if (bytesRead > 0) {
                            audioTrack?.write(buffer, 0, bytesRead)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Passthrough thread exception: ${e.message}")
                } finally {
                    Log.i(TAG, "Passthrough thread exiting")
                }
            }, "AudioPassthroughThread")

            passthroughThread?.start()
            Log.i(TAG, "Audio passthrough started successfully (thread=${passthroughThread?.name})")
            
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start audio passthrough: ${e.message}", e)
            stop()
        }
    }

    fun stop() {
        synchronized(this) {
            if (!isRunning && (passthroughThread == null || passthroughThread?.isAlive == false)) {
                Log.d(TAG, "stop() called but passthrough already stopped")
                return
            }
            isRunning = false
            try {
                passthroughThread?.interrupt()
            } catch (_: Exception) {}
        }

        // Try to join the thread with multiple short attempts to ensure termination
        try {
            var attempts = 0
            while (passthroughThread != null && passthroughThread?.isAlive == true && attempts < 10) {
                try {
                    passthroughThread?.join(100)
                } catch (_: InterruptedException) {
                    Log.w(TAG, "Interrupted while joining passthrough thread (attempt=$attempts)")
                }
                if (passthroughThread?.isAlive == true) {
                    try { passthroughThread?.interrupt() } catch (_: Exception) {}
                }
                attempts++
            }
            if (passthroughThread?.isAlive == true) {
                Log.w(TAG, "Passthrough thread still alive after attempts; it may be stuck")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error while joining passthrough thread: ${t.message}")
        }
        passthroughThread = null
        
        try {
            routingListener?.let { audioRecord?.removeOnRoutingChangedListener(it) }
        } catch (_: Throwable) {}
        routingListener = null

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping AudioRecord: ${e.message}")
        }
        audioRecord = null
        
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping AudioTrack: ${e.message}")
        }
        audioTrack = null

        // Note: Do NOT call audioManager.clearCommunicationDevice() here.
        // clearCommunicationDevice() is process-wide and would drop the Bluetooth mic route for an
        // active live stream when the user turns off audio monitoring or changes sample rate/channels.
        // Communication device / SCO teardown is managed centrally by BluetoothAudioManager.

        Log.i(TAG, "Audio passthrough stopped")
    }

    /**
     * Update audio configuration.
     * If currently running, automatically restarts with the new configuration.
     */
    fun setConfig(newConfig: AudioPassthroughConfig) {
        val wasRunning = isRunning
        
        if (wasRunning) {
            Log.i(TAG, "Passthrough is running - restarting with new config")
            stop()
        }
        
        config = newConfig
        Log.i(TAG, "Audio config updated: sampleRate=${config.sampleRate}, channels=${if (config.channelConfig == AudioFormat.CHANNEL_IN_STEREO) "STEREO" else "MONO"}")
        
        if (wasRunning) {
            start()
        }
    }

    private fun steerOffBluetoothIfDisabled(record: AudioRecord) {
        if (preferredDevice != null || BluetoothAudioConfig.isEnabled()) return
        val routed = try { record.routedDevice } catch (_: Throwable) { null } ?: return
        val isBt = try {
            ScoOrchestrator.isBluetoothVoiceDeviceType(routed.type)
        } catch (_: Throwable) {
            false
        }
        if (!isBt) return

        val audioManager = try {
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        } catch (_: Throwable) {
            null
        } ?: return

        val nonBtDevice = ScoOrchestrator.findPreferredNonBtInputDevice(audioManager) ?: return
        try {
            val success = record.setPreferredDevice(nonBtDevice)
            Log.i(
                TAG,
                "steerOffBluetoothIfDisabled: passthrough routed to BT ${routed.productName} (type=${routed.type}); " +
                    "steered to ${nonBtDevice.productName} (type=${nonBtDevice.type}, success=$success)"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "steerOffBluetoothIfDisabled: setPreferredDevice failed: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "AudioPassthroughManager"
    }
}
