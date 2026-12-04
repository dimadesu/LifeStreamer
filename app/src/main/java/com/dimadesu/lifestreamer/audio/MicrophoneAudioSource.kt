package com.dimadesu.lifestreamer.audio

import android.Manifest
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.media.audiofx.AudioEffect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresPermission
import com.dimadesu.lifestreamer.rtmp.audio.AudioRecordEffect
import io.github.thibaultbee.streampack.core.elements.interfaces.Releasable
import io.github.thibaultbee.streampack.core.elements.interfaces.SuspendConfigurable
import io.github.thibaultbee.streampack.core.elements.interfaces.SuspendStreamable
import io.github.thibaultbee.streampack.core.elements.sources.audio.AudioSourceConfig
import io.github.thibaultbee.streampack.core.elements.sources.audio.IAudioFrameSourceInternal
import io.github.thibaultbee.streampack.core.elements.sources.audio.IAudioSourceInternal
import io.github.thibaultbee.streampack.core.elements.sources.audio.audiorecord.IAudioRecordSource
import io.github.thibaultbee.streampack.core.elements.utils.time.TimeUtils
import io.github.thibaultbee.streampack.core.utils.InternalStreamPackApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.util.UUID

/**
 * App-owned non-Bluetooth microphone audio source implementing StreamPack's [IAudioRecordSource]
 * contracts while exposing hardware routing inspection (`getRoutedDevice`) and defensive
 * non-Bluetooth steering (`ensureNonBluetoothRouting`).
 *
 * By default `preferredDevice` is left unset so Android's native USB/wired/built-in priority works
 * normally. If Android still routes this [AudioRecord] to a Bluetooth voice device while Bluetooth
 * mic policy is disabled (e.g. sticky BLE Audio or async SCO teardown), [ensureNonBluetoothRouting]
 * pins the best available non-Bluetooth input device and updates that pin on USB/wired hotplug.
 */
@OptIn(InternalStreamPackApi::class)
class MicrophoneAudioSource(
    private val context: Context,
    val audioSourceType: Int = MediaRecorder.AudioSource.CAMCORDER
) :
    IAudioSourceInternal,
    IAudioFrameSourceInternal,
    IAudioRecordSource,
    SuspendStreamable,
    SuspendConfigurable<AudioSourceConfig>,
    Releasable {

    companion object {
        private const val TAG = "MicrophoneAudioSource"
        private const val MAX_TRANSIENT_READ_ERRORS = 25
        private const val SILENCE_FRAME_SLEEP_MS = 20L

        private fun isNonBtExternalInputType(type: Int): Boolean {
            return type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                type == AudioDeviceInfo.TYPE_LINE_DIGITAL
        }
    }

    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var pinnedToAvoidBt = false
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var _bufferSize: Int = 0
    override val minBufferSize: Int
        get() = _bufferSize

    private val _isStreamingFlow = MutableStateFlow(false)
    override val isStreamingFlow = _isStreamingFlow.asStateFlow()

    private val audioTimestamp = AudioTimestamp()
    private var consecutiveReadErrors: Int = 0
    private var processor: EffectProcessor? = null
    private val pendingAudioEffects = mutableListOf<UUID>()

    /**
     * Returns the actual hardware input device Android has routed this AudioRecord to.
     */
    fun getRoutedDevice(): AudioDeviceInfo? {
        return try {
            audioRecord?.routedDevice
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Returns the audio session ID of the underlying [AudioRecord], if initialized.
     */
    fun getAudioSessionId(): Int? {
        return try {
            audioRecord?.audioSessionId
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Returns true when this AudioRecord is currently routed to a Bluetooth voice input device.
     */
    fun isRoutedToBluetooth(): Boolean {
        val routed = getRoutedDevice() ?: return false
        return try {
            ScoOrchestrator.isBluetoothVoiceDeviceType(routed.type)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * If Bluetooth mic policy is disabled and Android still routed this AudioRecord to a
     * Bluetooth voice device, explicitly pin the best available non-Bluetooth input device
     * (USB > wired > built-in mic).
     *
     * @return true if routing is now non-Bluetooth (or BT policy is enabled), false if still BT
     */
    fun ensureNonBluetoothRouting(): Boolean {
        if (BluetoothAudioConfig.isEnabled()) return true
        val record = audioRecord ?: return true
        val routed = getRoutedDevice() ?: return true
        val isBt = try {
            ScoOrchestrator.isBluetoothVoiceDeviceType(routed.type)
        } catch (_: Throwable) {
            false
        }
        if (!isBt) return true

        val audioManager = try {
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        } catch (_: Throwable) {
            null
        } ?: return false

        val nonBtDevice = ScoOrchestrator.findPreferredNonBtInputDevice(audioManager)
        if (nonBtDevice != null) {
            val success = try {
                record.setPreferredDevice(nonBtDevice)
            } catch (t: Throwable) {
                Log.w(TAG, "ensureNonBluetoothRouting: setPreferredDevice failed: ${t.message}")
                false
            }
            if (success) {
                pinnedToAvoidBt = true
            }
            Log.i(
                TAG,
                "ensureNonBluetoothRouting: AudioRecord was stuck on BT ${routed.productName} " +
                    "(type=${routed.type}); steered to ${nonBtDevice.productName} (type=${nonBtDevice.type}, success=$success)"
            )
        } else {
            Log.w(TAG, "ensureNonBluetoothRouting: AudioRecord routed to BT ${routed.productName}, no non-BT input found")
        }
        return !isRoutedToBluetooth()
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override suspend fun configure(config: AudioSourceConfig) {
        audioRecord?.let {
            if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("Audio source is already running")
            } else {
                release()
            }
        }

        _bufferSize = AudioRecord.getMinBufferSize(
            config.sampleRate,
            config.channelConfig,
            config.byteFormat
        ).also { if (it <= 0) throw IllegalArgumentException("Invalid buffer size: $it") }

        pinnedToAvoidBt = false
        val recordBufferSize = _bufferSize * 2

        val audioFormat = AudioFormat.Builder()
            .setEncoding(config.byteFormat)
            .setSampleRate(config.sampleRate)
            .setChannelMask(config.channelConfig)
            .build()

        Log.i(TAG, "Creating AudioRecord with audioSourceType=$audioSourceType, bufferSize=$recordBufferSize")

        val record = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(recordBufferSize)
            .setAudioSource(audioSourceType)
            .build()

        val previousEffects = processor?.getAll() ?: emptyList()
        processor?.clear()
        processor = EffectProcessor(record.audioSessionId).apply {
            (previousEffects + pendingAudioEffects).forEach { effectType ->
                try {
                    add(effectType)
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to add effect $effectType: ${t.message}")
                }
            }
            pendingAudioEffects.clear()
        }

        val listener = AudioRouting.OnRoutingChangedListener { router ->
            val routed = try { router?.routedDevice } catch (_: Throwable) { null }
            val isBt = routed != null && try {
                ScoOrchestrator.isBluetoothVoiceDeviceType(routed.type)
            } catch (_: Throwable) {
                false
            }
            Log.i(
                TAG,
                "AudioRecord routing changed: device=${routed?.productName} (type=${routed?.type}, isBt=$isBt)"
            )
            if (isBt && _isStreamingFlow.value && !BluetoothAudioConfig.isEnabled()) {
                ensureNonBluetoothRouting()
            }
        }
        try {
            record.addOnRoutingChangedListener(listener, mainHandler)
            routingListener = listener
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to add OnRoutingChangedListener: ${t.message}")
        }

        registerNonBtHotplugCallback()

        audioRecord = record

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            release()
            throw IllegalArgumentException("Failed to initialize AudioRecord with config: $config")
        }
    }

    private fun registerNonBtHotplugCallback() {
        if (audioDeviceCallback != null) return
        val audioManager = try {
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        } catch (_: Throwable) {
            null
        } ?: return

        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                handleExternalNonBtDeviceChange(addedDevices)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                handleExternalNonBtDeviceChange(removedDevices)
            }

            private fun handleExternalNonBtDeviceChange(devices: Array<out AudioDeviceInfo>?) {
                if (!pinnedToAvoidBt || BluetoothAudioConfig.isEnabled()) return
                val hasRelevantInput = devices?.any { d ->
                    try {
                        d.isSource && isNonBtExternalInputType(d.type)
                    } catch (_: Throwable) {
                        false
                    }
                } ?: false
                if (!hasRelevantInput) return

                val ar = audioRecord ?: return
                val nextNonBt = ScoOrchestrator.findPreferredNonBtInputDevice(audioManager) ?: return
                try {
                    val success = ar.setPreferredDevice(nextNonBt)
                    Log.i(
                        TAG,
                        "Non-BT hotplug while BT-avoidance pinned: updated preferred device to ${nextNonBt.productName} (type=${nextNonBt.type}, success=$success)"
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to update preferred non-BT device on hotplug: ${t.message}")
                }
            }
        }

        try {
            audioManager.registerAudioDeviceCallback(callback, mainHandler)
            audioDeviceCallback = callback
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register AudioDeviceCallback: ${t.message}")
        }
    }

    override suspend fun startStream() {
        val ar = requireNotNull(audioRecord) { "Audio source is not configured" }
        if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) return

        consecutiveReadErrors = 0
        processor?.setEnabled(true)
        ar.startRecording()
        _isStreamingFlow.tryEmit(true)

        getRoutedDevice()?.let { routed ->
            Log.i(TAG, "startStream: initial routedDevice=${routed.productName} (type=${routed.type})")
        }
        if (!BluetoothAudioConfig.isEnabled()) {
            ensureNonBluetoothRouting()
        }
    }

    override suspend fun stopStream() {
        val ar = audioRecord ?: return
        if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) return
        ar.stop()
        processor?.setEnabled(false)
        _isStreamingFlow.tryEmit(false)
    }

    override fun release() {
        _isStreamingFlow.tryEmit(false)
        pinnedToAvoidBt = false

        try {
            routingListener?.let { audioRecord?.removeOnRoutingChangedListener(it) }
        } catch (_: Throwable) {}
        routingListener = null

        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            audioDeviceCallback?.let { audioManager?.unregisterAudioDeviceCallback(it) }
        } catch (_: Throwable) {}
        audioDeviceCallback = null

        processor?.clear()
        processor = null

        audioRecord?.release()
        audioRecord = null
        consecutiveReadErrors = 0
    }

    private fun getTimestampInUs(record: AudioRecord): Long {
        var timestamp = -1L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (record.getTimestamp(audioTimestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                timestamp = audioTimestamp.nanoTime / 1000L
            }
        }
        if (timestamp < 0) {
            timestamp = TimeUtils.currentTime()
        }
        return timestamp
    }

    override fun fillAudioFrame(buffer: ByteBuffer): Long {
        val ar = requireNotNull(audioRecord) { "Audio source is not initialized" }
        if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            throw IllegalStateException("Audio source is not recording")
        }

        val length = ar.read(buffer, buffer.remaining())
        if (length > 0) {
            consecutiveReadErrors = 0
            return getTimestampInUs(ar)
        }

        consecutiveReadErrors++
        if (consecutiveReadErrors <= MAX_TRANSIENT_READ_ERRORS) {
            if (consecutiveReadErrors == 1) {
                Log.w(TAG, "Transient AudioRecord read returned $length - emitting silence during recovery window")
            }
            val startPos = buffer.position()
            val limit = buffer.limit()
            for (i in startPos until limit) {
                buffer.put(i, 0)
            }
            try {
                Thread.sleep(SILENCE_FRAME_SLEEP_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return TimeUtils.currentTime()
        }

        throw IllegalArgumentException("AudioRecord read error: $length (after $consecutiveReadErrors consecutive failures)")
    }

    override fun addEffect(effectType: UUID): Boolean {
        require(AudioRecordEffect.isValidUUID(effectType)) { "Unsupported effect type: $effectType" }
        require(AudioRecordEffect.isEffectAvailable(effectType)) { "Effect $effectType is not available" }

        val proc = processor
        return if (proc == null) {
            pendingAudioEffects.add(effectType)
            false
        } else {
            try {
                proc.add(effectType)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to add effect $effectType: ${t.message}")
                false
            }
        }
    }

    override fun removeEffect(effectType: UUID) {
        val proc = processor
        if (proc == null) {
            pendingAudioEffects.remove(effectType)
        } else {
            proc.remove(effectType)
        }
    }

    private class EffectProcessor(private val audioSessionId: Int) {
        private val audioEffects: MutableSet<AudioEffect> = mutableSetOf()

        init {
            require(audioSessionId >= 0) { "Invalid audio session ID: $audioSessionId" }
        }

        fun getAll(): List<UUID> = audioEffects.map { it.descriptor.type }

        fun add(effectType: UUID): Boolean {
            require(AudioRecordEffect.isValidUUID(effectType)) { "Unsupported effect type: $effectType" }

            val previousEffect = audioEffects.firstOrNull { it.descriptor.type == effectType }
            if (previousEffect != null) {
                return false
            }

            val factory = AudioRecordEffect.Factory.getFactoryForEffectType(effectType)
            factory.build(audioSessionId).let {
                audioEffects.add(it)
                return true
            }
        }

        fun setEnabled(enabled: Boolean) {
            audioEffects.forEach { it.enabled = enabled }
        }

        fun remove(effectType: UUID) {
            require(AudioRecordEffect.isValidUUID(effectType)) { "Unknown effect type: $effectType" }

            val effect = audioEffects.firstOrNull { it.descriptor.type == effectType }
            if (effect != null) {
                effect.release()
                audioEffects.remove(effect)
            }
        }

        fun clear() {
            audioEffects.forEach { it.release() }
            audioEffects.clear()
        }
    }
}
