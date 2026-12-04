package com.dimadesu.lifestreamer.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.dimadesu.lifestreamer.rtmp.audio.ExoPlayerAudioSource
import io.github.thibaultbee.streampack.core.elements.sources.IMediaProjectionSource
import io.github.thibaultbee.streampack.core.interfaces.IWithAudioSource
import io.github.thibaultbee.streampack.core.streamers.single.ISingleStreamer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages Bluetooth audio routing and SCO / LE Audio link negotiation
 * for streaming and audio passthrough without requiring Bluetooth runtime permissions.
 *
 * This class encapsulates all Bluetooth HFP/SCO/BLE orchestration logic including:
 * - Device detection and monitoring via AudioManager
 * - Communication device / SCO negotiation and state management
 * - Device connect/disconnect handling via AudioDeviceCallback & communication device listeners
 * - Audio source switching between built-in mic and Bluetooth
 *
 * @param context Application context
 * @param scope CoroutineScope for background operations
 */
class BluetoothAudioManager internal constructor(
    private val context: Context?,
    private val scope: CoroutineScope,
    private val scoOrchestrator: ScoController,
    private val delayFn: suspend (Long) -> Unit = ::delay,
    private val nowMsFn: () -> Long = System::currentTimeMillis,
    private val isPhoneCallActiveFn: (() -> Boolean)? = null,
    private val setAudioModeFn: ((Int) -> Unit)? = null,
    private val registerPlatformListeners: Boolean = true,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    constructor(
        context: Context,
        scope: CoroutineScope
    ) : this(
        context = context,
        scope = scope,
        scoOrchestrator = ScoOrchestrator(context)
    )

    private val scoMutex = Mutex()
    @Volatile private var scoSwitchJob: Job? = null
    @Volatile private var policyDisableJob: Job? = null
    @Volatile private var disconnectJob: Job? = null
    @Volatile private var reclaimRouteJob: Job? = null
    @Volatile private var usbVerifyJob: Job? = null
    private val listenerLock = Any()
    private var isCleanedUp = false
    private var scoDisconnectReceiver: BroadcastReceiver? = null
    private var commDeviceListener: Any? = null // AudioManager.OnCommunicationDeviceChangedListener on API 31+
    private var audioDeviceCallback: AudioDeviceCallback? = null
    @Volatile private var btDeviceMonitorJob: Job? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val isHandlingDisconnect = AtomicBoolean(false)
    @Volatile private var isReclaimingRoute = false
    @Volatile private var activeStreamer: ISingleStreamer? = null

    /**
     * Optional callback invoked after a preempted/dropped Bluetooth route is successfully
     * reclaimed (e.g. after USB camera hotplug) so auxiliary consumers like passthrough
     * monitoring can re-sync to Bluetooth.
     */
    @Volatile var onBtRouteReclaimed: (() -> Unit)? = null

    /**
     * SCO negotiation state exposed to UI
     */
    enum class ScoState { IDLE, TRYING, USING_BT, FAILED, DISCONNECTED, PREEMPTED }

    private val _scoStateFlow = MutableStateFlow(ScoState.IDLE)
    val scoStateFlow: StateFlow<ScoState> = _scoStateFlow.asStateFlow()

    /**
     * Apply Bluetooth mic policy at runtime.
     * When enabled: Saves preference and starts SCO orchestration if streaming/monitoring.
     * When disabled: Stops SCO orchestration and reverts to built-in mic.
     *
     * @param enabled Whether to enable Bluetooth mic preference
     * @param streamer Optional streamer instance for audio source switching
     * @param isStreaming Whether mic-based audio is currently active
     */
    fun applyPolicy(enabled: Boolean, streamer: ISingleStreamer?, isStreaming: Boolean, sysAudioTransition: Boolean = false) {
        if (streamer != null) activeStreamer = streamer
        BluetoothAudioConfig.setEnabled(enabled)

        if (!enabled) {
            // Cancel SCO orchestration and any previous teardown
            scoSwitchJob?.cancel()
            reclaimRouteJob?.cancel()
            usbVerifyJob?.cancel()
            policyDisableJob?.cancel()
            disconnectJob?.cancel()

            // Unregister SCO disconnect listeners BEFORE stopping SCO to prevent
            // duplicate recreateMicSource calls from disconnect callbacks/broadcasts
            unregisterScoDisconnectReceiver()
            unregisterBtDeviceCallback()

            // Switch to built-in mic BEFORE stopping SCO to prevent audio routing issues.
            // Tracked as policyDisableJob and serialized via scoMutex so a rapid OFF -> ON
            // toggle can cancel it cleanly and never be clobbered by stale teardown steps.
            if (streamer != null) {
                policyDisableJob = scope.launch(dispatcher) {
                    try {
                        scoMutex.withLock {
                            if (BluetoothAudioConfig.isEnabled()) return@withLock

                            val audioStreamer = streamer as? IWithAudioSource
                            val currentSource = audioStreamer?.audioInput?.sourceFlow?.value
                            val isMediaProjectionActive = currentSource is IMediaProjectionSource || currentSource is ExoPlayerAudioSource

                            if (isMediaProjectionActive) {
                                // Non-mic audio is active — just stop SCO/cleanup, don't touch the audio source
                                Log.i(TAG, "applyPolicy disable: Non-mic audio active, only stopping SCO")
                                BluetoothAudioConfig.setPreferredDevice(null)
                                stopScoAndResetAudioAndWait()
                                _scoStateFlow.tryEmit(ScoState.IDLE)
                                return@withLock
                            }

                            // Step 1: Unpin BT preferred device and switch audio source while still on SCO.
                            // Skip when SYS AUDIO is about to take over — setAudioSourceBasedOnVideoSource()
                            // will set MP concurrently, and Step 1's factory create() can race and override it.
                            if (sysAudioTransition) {
                                Log.i(TAG, "applyPolicy disable: Step 1 skipped - SYS AUDIO transition")
                            } else {
                                (currentSource as? BluetoothAudioSource)?.repinPreferredDevice(null)
                                Log.i(TAG, "applyPolicy disable: Step 1 - switch to built-in mic before SCO stop")
                                audioStreamer?.setAudioSource(ConditionalAudioSourceFactory())
                                delayFn(200)
                                if (BluetoothAudioConfig.isEnabled()) return@withLock
                            }

                            // Step 2: Reset audio mode, stop SCO, and wait for async platform teardown
                            Log.i(TAG, "applyPolicy disable: Step 2 - stop SCO and reset audio")
                            BluetoothAudioConfig.setPreferredDevice(null)
                            val scoCleared = stopScoAndResetAudioAndWait()
                            if (!scoCleared) {
                                Log.w(TAG, "applyPolicy disable: SCO/communication device still active after wait")
                            }
                            delayFn(200)
                            if (BluetoothAudioConfig.isEnabled()) return@withLock

                            // Step 3: Recreate audio source with fresh AudioRecord.
                            // Skip when SYS AUDIO is taking over — ViewModel sets MP via
                            // setAudioSourceBasedOnVideoSource() and any source switch here
                            // would race and override it.
                            // Also re-check at runtime in case SYS AUDIO / ExoPlayer activated during delays.
                            val nowSource = audioStreamer?.audioInput?.sourceFlow?.value
                            val isMediaProjectionNow = nowSource is IMediaProjectionSource || nowSource is ExoPlayerAudioSource
                            if (sysAudioTransition || isMediaProjectionNow) {
                                Log.i(TAG, "applyPolicy disable: Step 3 skipped - SYS AUDIO transition or non-mic source now active")
                            } else {
                                Log.i(TAG, "applyPolicy disable: Step 3 - recreate audio source")
                                audioStreamer?.setAudioSource(ConditionalAudioSourceFactory())
                                delayFn(150)
                                if (!BluetoothAudioConfig.isEnabled()) {
                                    ensureMicSourceNotRoutedToBluetooth(streamer)
                                }
                            }

                            if (!BluetoothAudioConfig.isEnabled()) {
                                _scoStateFlow.tryEmit(ScoState.IDLE)
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.w(TAG, "applyPolicy disable failed: ${t.message}")
                        if (!BluetoothAudioConfig.isEnabled()) {
                            _scoStateFlow.tryEmit(ScoState.IDLE)
                        }
                    }
                }
            } else {
                Log.w(TAG, "applyPolicy disable: No streamer available, just stopping SCO")
                policyDisableJob = scope.launch(dispatcher) {
                    try {
                        scoMutex.withLock {
                            if (BluetoothAudioConfig.isEnabled()) return@withLock
                            BluetoothAudioConfig.setPreferredDevice(null)
                            stopScoAndResetAudioAndWait()
                            _scoStateFlow.tryEmit(ScoState.IDLE)
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.w(TAG, "applyPolicy disable SCO stop failed: ${t.message}")
                        if (!BluetoothAudioConfig.isEnabled()) {
                            _scoStateFlow.tryEmit(ScoState.IDLE)
                        }
                    }
                }
            }
        } else {
            // Cancel any in-flight disable or disconnect teardown so it cannot clobber re-activation
            policyDisableJob?.cancel()
            disconnectJob?.cancel()

            // If streaming/mic active, attempt SCO orchestration immediately
            if (streamer != null && isStreaming) {
                scoSwitchJob?.cancel()
                scoSwitchJob = scope.launch(dispatcher) {
                    delayFn(200)
                    attemptScoNegotiationAndSwitch(streamer)
                }
            } else {
                // Not streaming/monitoring yet - just keep toggle ON
                // BT connection will be attempted when streaming/monitoring starts
                Log.i(TAG, "applyPolicy: BT toggle ON, deferring connection until streaming/monitoring starts")
                _scoStateFlow.tryEmit(ScoState.IDLE)
            }

            // Register device monitoring via AudioManager
            registerBtDeviceCallback()
        }
    }

    /**
     * Called when streaming starts. If BT toggle is ON, attempts to connect BT mic.
     *
     * @param streamer The streamer instance
     */
    fun onStreamingStarted(streamer: ISingleStreamer?) {
        if (!BluetoothAudioConfig.isEnabled()) {
            Log.i(TAG, "onStreamingStarted: BT toggle is OFF, skipping")
            return
        }

        if (streamer == null) {
            Log.w(TAG, "onStreamingStarted: streamer is null")
            return
        }
        activeStreamer = streamer

        Log.i(TAG, "onStreamingStarted: BT toggle is ON, attempting SCO negotiation")
        policyDisableJob?.cancel()
        scoSwitchJob?.cancel()
        scoSwitchJob = scope.launch(dispatcher) {
            delayFn(200)
            attemptScoNegotiationAndSwitch(streamer)
        }
    }

    /**
     * Attempt SCO negotiation and switch streamer's audio source to Bluetooth.
     * This is the main orchestration flow for streaming scenarios.
     */
    suspend fun attemptScoNegotiationAndSwitch(streamerInstance: ISingleStreamer?) {
        if (streamerInstance == null || !BluetoothAudioConfig.isEnabled()) {
            Log.i(TAG, "SCO orchestration skipped: streamer=$streamerInstance enabled=${BluetoothAudioConfig.isEnabled()}")
            return
        }
        activeStreamer = streamerInstance

        // Detect or use cached preferred input device
        var preferred = BluetoothAudioConfig.getPreferredDevice()
        if (preferred == null) {
            val btDevice = scoOrchestrator.detectBtInputDevice()
            if (btDevice != null) {
                BluetoothAudioConfig.setPreferredDevice(btDevice)
                preferred = btDevice
                Log.i(TAG, "SCO orchestration: detected BT input device id=${btDevice.id}")
            } else {
                Log.i(TAG, "SCO orchestration: no BT input device detected yet")
            }
        }

        scoMutex.withLock {
            if (!BluetoothAudioConfig.isEnabled()) return@withLock

            // Check if already using a non-mic or Bluetooth source
            val audioInput = (streamerInstance as? IWithAudioSource)?.audioInput
            val currentSource = audioInput?.sourceFlow?.value
            if (isNonMicAudioSource(currentSource)) {
                Log.i(TAG, "SCO orchestration skipped: non-mic audio source is active")
                return@withLock
            }

            _scoStateFlow.tryEmit(ScoState.TRYING)

            if (currentSource is BluetoothAudioSource) {
                if (scoOrchestrator.isScoActive()) {
                    Log.i(TAG, "SCO orchestration: audio source already Bluetooth and SCO active - verifying")
                    ensureBluetoothAudioSourceRouted(streamerInstance, preferred)
                    registerScoDisconnectReceiver(streamerInstance)
                    if (!verifyAndEmitUsingBt(1200)) {
                        stopScoAndResetAudioAndWait()
                        recreateMicSource(streamerInstance)
                        emitFailureAndResetToIdle()
                    }
                    return
                }
                Log.i(TAG, "SCO orchestration: audio source is Bluetooth but SCO is inactive - restarting SCO")
            }

            Log.i(TAG, "SCO orchestration: starting negotiation for device id=${preferred?.id ?: -1}")

            val connected = scoOrchestrator.startScoAndWait(4000)
            if (!connected) {
                Log.i(TAG, "SCO orchestration: SCO did not connect")
                stopScoAndResetAudioAndWait()
                recreateMicSource(streamerInstance)
                emitFailureAndResetToIdle()
                return
            }

            // Re-check policy and active audio source after SCO negotiation (e.g. switched to RTMP/SYS AUDIO)
            val latestSource = audioInput?.sourceFlow?.value
            if (!BluetoothAudioConfig.isEnabled() || isNonMicAudioSource(latestSource)) {
                Log.i(TAG, "SCO orchestration aborted after connect: policy disabled or non-mic audio source active")
                stopScoAndResetAudioAndWait()
                _scoStateFlow.tryEmit(ScoState.IDLE)
                return@withLock
            }

            // Refresh preferred input device after SCO/communication link is active
            if (preferred == null) {
                preferred = scoOrchestrator.detectBtInputDevice()
                if (preferred != null) {
                    BluetoothAudioConfig.setPreferredDevice(preferred)
                }
            }

            if (latestSource !is BluetoothAudioSource) {
                Log.i(TAG, "SCO orchestration: SCO connected - switching audio source to Bluetooth")

                // Switch to Bluetooth source
                try {
                    (streamerInstance as? IWithAudioSource)?.setAudioSource(
                        BluetoothAudioSourceFactory(preferred)
                    )
                    Log.i(TAG, "SCO orchestration: setAudioSource called for Bluetooth factory")
                } catch (t: Throwable) {
                    Log.w(TAG, "SCO orchestration: setAudioSource failed: ${t.message}")
                    stopScoAndResetAudioAndWait()
                    recreateMicSource(streamerInstance)
                    emitFailureAndResetToIdle()
                    return
                }
            } else {
                Log.i(TAG, "SCO orchestration: SCO reconnected for existing Bluetooth audio source - verifying AudioRecord routing")
                ensureBluetoothAudioSourceRouted(streamerInstance, preferred)
            }

            // Register disconnect monitoring and verify routing
            registerScoDisconnectReceiver(streamerInstance)
            if (!verifyAndEmitUsingBt(2000)) {
                stopScoAndResetAudioAndWait()
                recreateMicSource(streamerInstance)
                emitFailureAndResetToIdle()
            }
        }
    }

    /**
     * Start SCO for passthrough/monitoring use case.
     * Serialized via [scoMutex] so concurrent streaming activation and passthrough restart
     * never negotiate SCO or mutate [_scoStateFlow] simultaneously.
     * @return true if SCO was started successfully
     */
    suspend fun startScoForPassthrough(): Boolean {
        if (!BluetoothAudioConfig.isEnabled()) return false

        return scoMutex.withLock {
            if (!BluetoothAudioConfig.isEnabled()) return@withLock false

            _scoStateFlow.tryEmit(ScoState.TRYING)

            var btDevice = scoOrchestrator.detectBtInputDevice()
            if (btDevice == null && !scoOrchestrator.isHeadsetConnected()) {
                Log.i(TAG, "Passthrough SCO: no BT input/communication device detected")
                emitFailureAndResetToIdle()
                return@withLock false
            }

            val connected = if (scoOrchestrator.isScoActive()) {
                Log.i(TAG, "Passthrough SCO: SCO already active, skipping duplicate negotiation")
                true
            } else {
                scoOrchestrator.startScoAndWait(4000)
            }
            if (!connected) {
                Log.i(TAG, "Passthrough SCO: SCO did not connect")
                stopScoAndResetAudioAndWait()
                emitFailureAndResetToIdle()
                return@withLock false
            }

            if (btDevice == null) {
                btDevice = scoOrchestrator.detectBtInputDevice()
            }
            BluetoothAudioConfig.setPreferredDevice(btDevice)

            // Verify routing before marking passthrough SCO active
            registerScoDisconnectReceiver(activeStreamer)
            if (!verifyAndEmitUsingBt(2000)) {
                stopScoAndResetAudioAndWait()
                emitFailureAndResetToIdle()
                return@withLock false
            }

            Log.i(TAG, "Passthrough SCO: connected and verified successfully")
            true
        }
    }

    /**
     * Recreate the active [BluetoothAudioSource] (e.g. after the user changes
     * `audioSourceType` in the audio drawer) while keeping SCO intact and
     * re-attaching routing-change monitoring to the replacement source.
     *
     * @return true if an active [BluetoothAudioSource] was recreated, false otherwise
     */
    suspend fun recreateBluetoothAudioSourceIfActive(streamerInstance: ISingleStreamer?): Boolean {
        if (!BluetoothAudioConfig.isEnabled() || streamerInstance == null) return false

        return scoMutex.withLock {
            if (!BluetoothAudioConfig.isEnabled()) return@withLock false

            val audioStreamer = streamerInstance as? IWithAudioSource ?: return@withLock false
            val currentSource = audioStreamer.audioInput.sourceFlow.value
            if (isNonMicAudioSource(currentSource) || currentSource !is BluetoothAudioSource) {
                return@withLock false
            }

            try {
                audioStreamer.setAudioSource(
                    BluetoothAudioSourceFactory(
                        BluetoothAudioConfig.getPreferredDevice(),
                        forceRecreate = true
                    )
                )
                attachSourceRoutingMonitor(streamerInstance)
                Log.i(TAG, "Recreated active BluetoothAudioSource with updated audio source settings")
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to recreate active BluetoothAudioSource: ${t.message}")
                false
            }
        }
    }

    /**
     * Check whether Bluetooth SCO / communication routing is currently active.
     */
    fun isScoActive(): Boolean = scoOrchestrator.isScoActive()

    /**
     * Ensure Bluetooth SCO / communication routing is cleared and audio mode is NORMAL
     * when Bluetooth mic policy is disabled. Serialized via [scoMutex] so it never races
     * with a concurrent BT re-enable or negotiation.
     */
    suspend fun ensureScoStopped() {
        scoMutex.withLock {
            if (!BluetoothAudioConfig.isEnabled()) {
                stopScoAndResetAudioAndWait()
            }
        }
    }

    /**
     * Tear down the Bluetooth communication device / SCO link if neither streaming,
     * VU-meter preview capture, nor audio passthrough monitoring is actively using the BT mic,
     * while keeping the user's BT mic preference enabled for the next stream or resume.
     *
     * Serialized via [scoMutex] so idle teardown never runs concurrently with SCO negotiation
     * or passthrough activation.
     */
    suspend fun releaseScoIfIdle(streamer: ISingleStreamer?, isPassthroughRunning: Boolean, isReconnecting: Boolean = false) {
        if (!BluetoothAudioConfig.isEnabled()) return
        if (isReconnecting || isPassthroughRunning) {
            Log.d(TAG, "releaseScoIfIdle: keeping SCO active (passthrough=$isPassthroughRunning, reconnecting=$isReconnecting)")
            return
        }

        fun isStreamOrCaptureUsingMicNow(): Boolean {
            val audioInput = (streamer as? IWithAudioSource)?.audioInput ?: return false
            val currentSource = audioInput.sourceFlow.value
            return currentSource != null &&
                !isNonMicAudioSource(currentSource) &&
                (audioInput.isStreamingFlow.value || audioInput.isCapturingFlow.value)
        }

        if (isStreamOrCaptureUsingMicNow()) {
            Log.d(TAG, "releaseScoIfIdle: keeping SCO active (streamOrCaptureUsingMic=true)")
            return
        }

        scoSwitchJob?.cancel()
        policyDisableJob?.cancel()
        reclaimRouteJob?.cancel()
        usbVerifyJob?.cancel()

        scoMutex.withLock {
            if (!BluetoothAudioConfig.isEnabled()) return@withLock
            if (isStreamOrCaptureUsingMicNow()) {
                Log.d(TAG, "releaseScoIfIdle: stream/capture became active while waiting for scoMutex - keeping SCO")
                return@withLock
            }

            // Unregister disconnect listeners BEFORE stopping SCO so our own idle teardown
            // is not treated as an unexpected headset disconnect (which would flip the user toggle off).
            unregisterScoDisconnectReceiver()

            val hadScoActive = scoOrchestrator.isScoActive()
            stopScoAndResetAudioAndWait()
            if (hadScoActive) {
                Log.i(TAG, "releaseScoIfIdle: no active stream/capture/passthrough using BT - stopped SCO/communication route")
            }
            _scoStateFlow.tryEmit(ScoState.IDLE)
        }
    }

    /**
     * Verify actual platform routing before emitting USING_BT state.
     * Uses ScoOrchestrator.isScoActive() which handles API-level differences.
     *
     * @param timeoutMs Maximum time to wait for verification
     * @param pollMs Polling interval
     * @return true if verification succeeded and USING_BT emitted, false otherwise
     */
    private suspend fun verifyAndEmitUsingBt(timeoutMs: Long = 2000, pollMs: Long = 250): Boolean {
        val deadline = nowMsFn() + timeoutMs
        var attempt = 0

        while (nowMsFn() < deadline) {
            attempt++
            val isScoActive = try { scoOrchestrator.isScoActive() } catch (_: Throwable) { false }

            Log.d(TAG, "verifyAndEmitUsingBt: attempt=$attempt isScoActive=$isScoActive")

            if (isScoActive) {
                _scoStateFlow.tryEmit(ScoState.USING_BT)
                Log.i(TAG, "verifyAndEmitUsingBt: confirmed active SCO/communication routing - emitted USING_BT")
                return true
            }
            delayFn(pollMs)
        }

        Log.i(TAG, "verifyAndEmitUsingBt: failed to confirm SCO routing after ${timeoutMs}ms")
        return false
    }

    /**
     * Register receiver, communication device listener, and AudioRecord routing monitor to detect
     * SCO / communication route loss during streaming or passthrough monitoring.
     */
    @Suppress("DEPRECATION")
    private fun registerScoDisconnectReceiver(streamerInstance: ISingleStreamer?) {
        synchronized(listenerLock) {
            if (!BluetoothAudioConfig.isEnabled() || isCleanedUp) return
            if (streamerInstance != null) activeStreamer = streamerInstance
            attachSourceRoutingMonitor(activeStreamer ?: streamerInstance)
            if (!registerPlatformListeners) return
            val ctx = context ?: return

            if (scoDisconnectReceiver == null) {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (isInitialStickyBroadcast) return
                        intent?.let { i ->
                            if (i.action == AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) {
                                val state = i.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                                val prevState = i.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_PREVIOUS_STATE, -1)
                                // Ignore initial sticky DISCONNECTED broadcast if SCO wasn't previously connected
                                if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED &&
                                    prevState == AudioManager.SCO_AUDIO_STATE_CONNECTED &&
                                    BluetoothAudioConfig.isEnabled() &&
                                    _scoStateFlow.value == ScoState.USING_BT
                                ) {
                                    Log.i(TAG, "SCO disconnect broadcast detected - checking if BT headset is still available to reclaim")
                                    onBtRouteLost(
                                        streamerInstance = activeStreamer ?: streamerInstance,
                                        preemptedByNonBt = false,
                                        reason = "ACTION_SCO_AUDIO_STATE_UPDATED DISCONNECTED"
                                    )
                                }
                            }
                        }
                    }
                }

                val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                ContextCompat.registerReceiver(ctx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
                scoDisconnectReceiver = receiver
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && commDeviceListener == null) {
                try {
                    val audioManager = getAudioManager()
                    if (audioManager != null) {
                        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                            if (!BluetoothAudioConfig.isEnabled()) return@OnCommunicationDeviceChangedListener
                            val isBt = device != null && ScoOrchestrator.isBluetoothVoiceDeviceType(device.type)
                            if (!isBt && _scoStateFlow.value == ScoState.USING_BT) {
                                val reason = if (device != null) {
                                    "communicationDevice changed to ${device.productName} (type=${device.type})"
                                } else {
                                    "communicationDevice cleared (null)"
                                }
                                Log.i(TAG, "BT route interrupted ($reason) - checking if BT headset is still available to reclaim")
                                onBtRouteLost(
                                    streamerInstance = activeStreamer ?: streamerInstance,
                                    preemptedByNonBt = device != null,
                                    reason = reason
                                )
                            }
                        }
                        audioManager.addOnCommunicationDeviceChangedListener(ctx.mainExecutor, listener)
                        commDeviceListener = listener
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to register OnCommunicationDeviceChangedListener: ${t.message}")
                }
            }
        }
    }

    /**
     * Attach routing-change monitoring to the active [BluetoothAudioSource] so silent
     * AudioRecord reroutes (e.g. USB hotplug without an immediate communication-device event)
     * are detected and recovered.
     */
    private fun attachSourceRoutingMonitor(streamerInstance: ISingleStreamer?) {
        val currentSource = (streamerInstance as? IWithAudioSource)?.audioInput?.sourceFlow?.value
        val btSource = currentSource as? BluetoothAudioSource ?: return
        btSource.onNonBtRoutingDetected = { routed ->
            if (BluetoothAudioConfig.isEnabled() && _scoStateFlow.value == ScoState.USING_BT) {
                val reason = "AudioRecord routedDevice changed to ${routed?.productName} (type=${routed?.type})"
                Log.i(TAG, "BT AudioRecord rerouted ($reason) - attempting recovery")
                onBtRouteLost(
                    streamerInstance = activeStreamer ?: streamerInstance,
                    preemptedByNonBt = routed != null,
                    reason = reason
                )
            }
        }
    }

    /**
     * Unified, debounced handler for all Bluetooth route interruptions (SCO disconnect broadcast,
     * communication device change/clear, USB hotplug, or AudioRecord reroute).
     *
     * Treats the enabled BT toggle as a pinned audio input selection:
     * - Immediately yields to active phone calls (MODE_IN_CALL / MODE_RINGTONE).
     * - Immediately disconnects if the BT headset is no longer physically connected.
     * - Otherwise retries reclaiming the BT communication/SCO link with settle delays to outlast
     *   USB camera/UAC hotplug enumeration, and re-pins or recreates [BluetoothAudioSource] if
     *   Android moved AudioRecord off Bluetooth.
     * - Falls back cleanly to [handleScoDisconnect] if recovery fails after bounded retries.
     */
    internal fun onBtRouteLost(
        streamerInstance: ISingleStreamer?,
        preemptedByNonBt: Boolean,
        reason: String
    ) {
        if (!BluetoothAudioConfig.isEnabled() || isHandlingDisconnect.get()) return
        if (isReclaimingRoute) {
            Log.d(TAG, "onBtRouteLost ($reason): reclaim already in progress, skipping duplicate trigger")
            return
        }
        val targetStreamer = streamerInstance ?: activeStreamer

        // Debounce rapid hotplug bursts (e.g. USB detach/attach + SCO broadcast + commDevice null)
        reclaimRouteJob?.cancel()
        val job = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            val retryDelaysMs = longArrayOf(300L, 600L, 1000L)
            var sawNonBtPreemption = preemptedByNonBt

            for ((attemptIndex, settleDelayMs) in retryDelaysMs.withIndex()) {
                delayFn(settleDelayMs)
                if (!BluetoothAudioConfig.isEnabled() || isHandlingDisconnect.get()) return@launch

                val audioManager = getAudioManager()
                if (isPhoneCallActive(audioManager)) {
                    Log.i(TAG, "onBtRouteLost ($reason): active phone call detected - yielding BT route")
                    handleScoDisconnect(targetStreamer, preempted = true)
                    return@launch
                }

                if (!scoOrchestrator.isHeadsetConnected()) {
                    Log.i(TAG, "onBtRouteLost ($reason): BT headset no longer connected - handling disconnect")
                    handleScoDisconnect(targetStreamer, preempted = false)
                    return@launch
                }

                // Keep isReclaimingRoute = true across the confirmation settle window and subsequent
                // retries so duplicate route-loss events cannot cancel and reset the 3-attempt bound.
                isReclaimingRoute = true
                val reclaimed = scoMutex.withLock {
                    if (!BluetoothAudioConfig.isEnabled() || isHandlingDisconnect.get()) return@withLock false

                    val commDeviceNow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        try { audioManager?.communicationDevice } catch (_: Throwable) { null }
                    } else {
                        null
                    }
                    if (commDeviceNow != null && !ScoOrchestrator.isBluetoothVoiceDeviceType(commDeviceNow.type)) {
                        sawNonBtPreemption = true
                    }

                    val scoActive = if (scoOrchestrator.isScoActive()) {
                        true
                    } else {
                        Log.i(
                            TAG,
                            "onBtRouteLost ($reason): attempt ${attemptIndex + 1}/${retryDelaysMs.size} - reclaiming SCO/communication device"
                        )
                        scoOrchestrator.startScoAndWait(2500)
                    }

                    if (!scoActive) {
                        Log.w(TAG, "onBtRouteLost: attempt ${attemptIndex + 1} failed to activate SCO")
                        return@withLock false
                    }

                    val freshBtInput = scoOrchestrator.detectBtInputDevice() ?: BluetoothAudioConfig.getPreferredDevice()
                    if (freshBtInput != null) {
                        BluetoothAudioConfig.setPreferredDevice(freshBtInput)
                    }

                    ensureBluetoothAudioSourceRouted(targetStreamer, freshBtInput)
                    true
                }

                if (reclaimed) {
                    // Confirmation settle window: ensures Android / headset keeps the reclaimed route
                    delayFn(350)
                    if (!BluetoothAudioConfig.isEnabled() || isHandlingDisconnect.get()) return@launch
                    val stillActive = scoOrchestrator.isScoActive()
                    val btSource = (targetStreamer as? IWithAudioSource)?.audioInput?.sourceFlow?.value as? BluetoothAudioSource
                    val recordRoutedOk = btSource == null ||
                        !btSource.isStreamingFlow.value ||
                        btSource.isRoutedToBluetooth()

                    if (stillActive && recordRoutedOk) {
                        Log.i(TAG, "onBtRouteLost ($reason): successfully reclaimed BT route on attempt ${attemptIndex + 1}")
                        _scoStateFlow.tryEmit(ScoState.USING_BT)
                        onBtRouteReclaimed?.invoke()
                        return@launch
                    } else {
                        Log.w(
                            TAG,
                            "onBtRouteLost: attempt ${attemptIndex + 1} did not stick (stillActive=$stillActive, recordRoutedOk=$recordRoutedOk)"
                        )
                    }
                }
            }

            if (!BluetoothAudioConfig.isEnabled() || isHandlingDisconnect.get()) return@launch
            val headsetStillConnected = scoOrchestrator.isHeadsetConnected()
            val preempted = headsetStillConnected || sawNonBtPreemption
            Log.i(
                TAG,
                "onBtRouteLost ($reason): could not reclaim BT route after ${retryDelaysMs.size} attempts (preempted=$preempted) - reverting"
            )
            handleScoDisconnect(targetStreamer, preempted = preempted)
        }
        reclaimRouteJob = job
        job.invokeOnCompletion {
            if (reclaimRouteJob === job) {
                isReclaimingRoute = false
            }
        }
        job.start()
    }

    /**
     * After reclaiming the SCO/communication link, verify that the active [BluetoothAudioSource]
     * is actually routed to Bluetooth. First tries seamless re-pinning via [AudioRecord.setPreferredDevice],
     * falling back to recreating [BluetoothAudioSource] if Android left the AudioRecord on USB/built-in mic.
     */
    private suspend fun ensureBluetoothAudioSourceRouted(
        streamerInstance: ISingleStreamer?,
        freshBtInput: AudioDeviceInfo?
    ) {
        val audioStreamer = streamerInstance as? IWithAudioSource ?: return
        val currentSource = audioStreamer.audioInput.sourceFlow.value
        val btSource = currentSource as? BluetoothAudioSource ?: return
        if (!btSource.isStreamingFlow.value) return

        if (btSource.isRoutedToBluetooth()) {
            Log.d(TAG, "ensureBluetoothAudioSourceRouted: AudioRecord already routed to Bluetooth")
            return
        }

        if (freshBtInput != null) {
            btSource.repinPreferredDevice(freshBtInput)
            delayFn(200)
            if (btSource.isRoutedToBluetooth()) {
                Log.i(TAG, "ensureBluetoothAudioSourceRouted: seamlessly re-pinned AudioRecord to Bluetooth")
                return
            }
        }

        val routedNow = btSource.getRoutedDevice()
        Log.i(
            TAG,
            "ensureBluetoothAudioSourceRouted: AudioRecord still routed to ${routedNow?.productName} (type=${routedNow?.type}) - recreating BluetoothAudioSource"
        )
        try {
            audioStreamer.setAudioSource(BluetoothAudioSourceFactory(freshBtInput, forceRecreate = true))
            attachSourceRoutingMonitor(streamerInstance)
        } catch (t: Throwable) {
            Log.w(TAG, "ensureBluetoothAudioSourceRouted: failed to recreate BluetoothAudioSource: ${t.message}")
        }
    }

    private fun isPhoneCallActive(audioManager: AudioManager?): Boolean {
        isPhoneCallActiveFn?.let { return it() }
        val mode = try { audioManager?.mode } catch (_: Throwable) { null }
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
    }

    private fun isNonMicAudioSource(source: Any?): Boolean {
        return source is IMediaProjectionSource || source is ExoPlayerAudioSource
    }

    private fun isUsbAudioDeviceType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY
    }

    /**
     * Schedule a post-settle verification when a USB audio peripheral is attached while BT mic is active,
     * catching devices that silently reroute without firing OnCommunicationDeviceChangedListener.
     */
    private fun scheduleUsbHotplugRouteCheck() {
        if (!BluetoothAudioConfig.isEnabled() || isHandlingDisconnect.get()) return
        if (_scoStateFlow.value != ScoState.USING_BT) return
        if (reclaimRouteJob?.isActive == true) return

        usbVerifyJob?.cancel()
        usbVerifyJob = scope.launch(dispatcher) {
            delayFn(400)
            if (!BluetoothAudioConfig.isEnabled() || isHandlingDisconnect.get()) return@launch
            if (_scoStateFlow.value != ScoState.USING_BT) return@launch
            if (reclaimRouteJob?.isActive == true) return@launch

            val scoActive = scoOrchestrator.isScoActive()
            val btSource = (activeStreamer as? IWithAudioSource)?.audioInput?.sourceFlow?.value as? BluetoothAudioSource
            val recordNeedsReclaim = btSource != null &&
                btSource.isStreamingFlow.value &&
                !btSource.isRoutedToBluetooth()

            if (!scoActive || recordNeedsReclaim) {
                Log.i(
                    TAG,
                    "USB hotplug post-settle check detected BT route loss (scoActive=$scoActive, recordNeedsReclaim=$recordNeedsReclaim)"
                )
                onBtRouteLost(
                    streamerInstance = activeStreamer,
                    preemptedByNonBt = true,
                    reason = "USB audio device added"
                )
            }
        }
    }

    /**
     * Handle SCO disconnection or route preemption by disabling BT policy, unregistering listeners,
     * and reverting to the default/wired microphone source. Self-contained so background streams
     * (when UI is unbound) also clear [BluetoothAudioConfig] and do not re-trigger SCO negotiation.
     */
    private fun handleScoDisconnect(streamerInstance: ISingleStreamer?, preempted: Boolean = false) {
        if (!isHandlingDisconnect.compareAndSet(false, true)) return
        clearPolicyAndCallbacks()
        _scoStateFlow.tryEmit(if (preempted) ScoState.PREEMPTED else ScoState.DISCONNECTED)
        val targetStreamer = streamerInstance ?: activeStreamer
        disconnectJob?.cancel()
        val job = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            try {
                scoMutex.withLock {
                    if (BluetoothAudioConfig.isEnabled()) return@withLock
                    stopScoAndResetAudioAndWait()
                    delayFn(250)
                    if (BluetoothAudioConfig.isEnabled()) return@withLock
                    recreateMicSource(targetStreamer)
                    delayFn(150)
                    if (!BluetoothAudioConfig.isEnabled()) {
                        ensureMicSourceNotRoutedToBluetooth(targetStreamer)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to revert to mic on SCO disconnect: ${t.message}")
            } finally {
                if (!BluetoothAudioConfig.isEnabled()) {
                    _scoStateFlow.tryEmit(ScoState.IDLE)
                }
            }
        }
        disconnectJob = job
        job.invokeOnCompletion {
            if (disconnectJob === job) {
                isHandlingDisconnect.set(false)
            }
        }
        job.start()
    }

    /**
     * Register AudioDeviceCallback to monitor Bluetooth audio device connect/disconnect events
     * without requiring BLUETOOTH_CONNECT permission.
     */
    private fun registerBtDeviceCallback() {
        synchronized(listenerLock) {
            if (!registerPlatformListeners || !BluetoothAudioConfig.isEnabled() || isCleanedUp) return
            if (audioDeviceCallback != null) return

            val audioManager = getAudioManager()
            if (audioManager != null) {
                val callback = object : AudioDeviceCallback() {
                    override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                        val hadUsbAdded = addedDevices?.any { d ->
                            try {
                                isUsbAudioDeviceType(d.type)
                            } catch (_: Throwable) {
                                false
                            }
                        } ?: false
                        if (hadUsbAdded) {
                            Log.d(TAG, "AudioDeviceCallback: USB audio device added - scheduling BT route check")
                            scheduleUsbHotplugRouteCheck()
                        }
                    }

                    override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                        val hadBtRemoved = removedDevices?.any { d ->
                            try {
                                ScoOrchestrator.isBluetoothVoiceDeviceType(d.type)
                            } catch (_: Throwable) {
                                false
                            }
                        } ?: false
                        if (hadBtRemoved) {
                            Log.d(TAG, "AudioDeviceCallback: BT voice device removed")
                            handleDeviceDisconnect()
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

            // Start polling monitor as fallback
            startDeviceMonitor()
        }
    }

    /**
     * Handle Bluetooth device disconnection.
     */
    internal fun handleDeviceDisconnect() {
        scope.launch(dispatcher) {
            try {
                if (!BluetoothAudioConfig.isEnabled() || isHandlingDisconnect.get()) return@launch

                val btDevice = scoOrchestrator.detectBtInputDevice()
                val headsetConnected = btDevice != null || scoOrchestrator.isHeadsetConnected()

                Log.d(TAG, "BT device disconnect check: btDevice=${btDevice?.id ?: -1}, headsetConnected=$headsetConnected")

                if (!headsetConnected && BluetoothAudioConfig.isEnabled() && !isHandlingDisconnect.get()) {
                    Log.i(TAG, "BT device disconnected and no BT input remains - reverting policy")
                    revertPolicy()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "BT device disconnect handling failed: ${t.message}")
            }
        }
    }

    /**
     * Start background job to poll for device presence (fallback for missed callbacks).
     */
    private fun startDeviceMonitor() {
        btDeviceMonitorJob?.cancel()
        btDeviceMonitorJob = scope.launch(dispatcher) {
            var consecutiveMisses = 0
            while (true) {
                try {
                    if (!BluetoothAudioConfig.isEnabled() || isHandlingDisconnect.get()) break

                    val headsetConnected = scoOrchestrator.isHeadsetConnected()

                    if (headsetConnected) {
                        consecutiveMisses = 0
                    } else {
                        consecutiveMisses++
                        Log.d(TAG, "BT monitor: no device found (misses=$consecutiveMisses)")
                    }

                    if (consecutiveMisses >= 2 && BluetoothAudioConfig.isEnabled() && !isHandlingDisconnect.get()) {
                        Log.i(TAG, "BT monitor: device missing for multiple checks - reverting policy")
                        revertPolicy()
                        break
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "BT monitor error: ${t.message}")
                }
                delayFn(2000)
            }
        }
    }

    /**
     * Unregister AudioDeviceCallback and stop device monitor job.
     */
    private fun unregisterBtDeviceCallback() {
        synchronized(listenerLock) {
            try {
                val audioManager = getAudioManager()
                audioDeviceCallback?.let { audioManager?.unregisterAudioDeviceCallback(it) }
            } catch (_: Throwable) {}
            audioDeviceCallback = null

            btDeviceMonitorJob?.cancel()
            btDeviceMonitorJob = null
        }
    }

    /**
     * Unregister SCO disconnect receiver and communication device listener.
     */
    private fun unregisterScoDisconnectReceiver() {
        synchronized(listenerLock) {
            reclaimRouteJob?.cancel()
            reclaimRouteJob = null
            isReclaimingRoute = false
            usbVerifyJob?.cancel()
            usbVerifyJob = null

            val btSource = (activeStreamer as? IWithAudioSource)?.audioInput?.sourceFlow?.value as? BluetoothAudioSource
            btSource?.onNonBtRoutingDetected = null

            try {
                scoDisconnectReceiver?.let { context?.unregisterReceiver(it) }
            } catch (_: Throwable) {}
            scoDisconnectReceiver = null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val listener = commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener
                    if (listener != null) {
                        getAudioManager()?.removeOnCommunicationDeviceChangedListener(listener)
                    }
                } catch (_: Throwable) {}
                commDeviceListener = null
            }
        }
    }

    /**
     * Cleanup all Bluetooth resources and callbacks.
     */
    fun cleanup() {
        synchronized(listenerLock) {
            isCleanedUp = true
        }
        scoSwitchJob?.cancel()
        policyDisableJob?.cancel()
        disconnectJob?.cancel()
        reclaimRouteJob?.cancel()
        usbVerifyJob?.cancel()
        onBtRouteReclaimed = null
        unregisterScoDisconnectReceiver()
        activeStreamer = null
        unregisterBtDeviceCallback()
        stopScoAndResetAudio()
    }

    /**
     * Disable Bluetooth mic policy and unregister active callbacks/jobs.
     */
    private fun clearPolicyAndCallbacks() {
        BluetoothAudioConfig.setEnabled(false)
        BluetoothAudioConfig.setPreferredDevice(null)
        scoSwitchJob?.cancel()
        policyDisableJob?.cancel()
        reclaimRouteJob?.cancel()
        usbVerifyJob?.cancel()
        unregisterScoDisconnectReceiver()
        unregisterBtDeviceCallback()
    }

    /**
     * Clear policy, emit [ScoState.FAILED], and return to [ScoState.IDLE] after a short window
     * so re-binding observers do not replay stale failure toasts.
     */
    private fun emitFailureAndResetToIdle() {
        clearPolicyAndCallbacks()
        _scoStateFlow.tryEmit(ScoState.FAILED)
        scope.launch(dispatcher) {
            delayFn(350)
            if (!BluetoothAudioConfig.isEnabled() && _scoStateFlow.value == ScoState.FAILED) {
                _scoStateFlow.tryEmit(ScoState.IDLE)
            }
        }
    }

    /**
     * Revert Bluetooth policy when monitored device disappears: stop SCO, restore audio mode,
     * revert any active BluetoothAudioSource on the streamer, and emit [ScoState.DISCONNECTED].
     */
    private fun revertPolicy() {
        handleScoDisconnect(activeStreamer, preempted = false)
    }

    /**
     * Reset audio mode to normal before stopping SCO/communication routing.
     * Setting MODE_NORMAL first prevents Android's AudioDeviceBroker from re-selecting
     * a connected Bluetooth communication headset as the default route when clearing
     * the communication device override.
     */
    private fun stopScoAndResetAudio() {
        setAudioMode(AudioManager.MODE_NORMAL)
        Log.d(TAG, "Audio mode set to NORMAL")

        scoOrchestrator.stopScoQuietly()
        Log.d(TAG, "stopScoQuietly called via ScoOrchestrator")
    }

    /**
     * Reset audio mode, stop SCO / communication device routing, and wait until the platform
     * finishes tearing down the Bluetooth voice route (or [timeoutMs] elapses) before creating
     * a non-Bluetooth AudioRecord.
     */
    private suspend fun stopScoAndResetAudioAndWait(
        timeoutMs: Long = 2000L,
        pollMs: Long = 100L
    ): Boolean {
        stopScoAndResetAudio()
        val startMs = nowMsFn()
        val deadline = startMs + timeoutMs
        val retryAtMs = startMs + (timeoutMs / 2)
        var retried = false

        while (true) {
            val active = try {
                scoOrchestrator.isScoActive()
            } catch (_: Throwable) {
                false
            }
            if (!active) {
                return true
            }
            val now = nowMsFn()
            if (now >= deadline) {
                return false
            }
            if (!retried && now >= retryAtMs) {
                retried = true
                Log.i(TAG, "stopScoAndResetAudioAndWait: SCO still active after ${now - startMs}ms - nudging teardown")
                stopScoAndResetAudio()
            }
            delayFn(pollMs)
        }
    }

    /**
     * Defensive check after switching back to a non-Bluetooth [MicrophoneAudioSource]:
     * if Android still left its AudioRecord routed to a Bluetooth voice device, explicitly
     * steer it to the best non-Bluetooth input device.
     */
    private suspend fun ensureMicSourceNotRoutedToBluetooth(streamerInstance: ISingleStreamer?) {
        val micSource = (streamerInstance as? IWithAudioSource)?.audioInput?.sourceFlow?.value as? MicrophoneAudioSource
            ?: return
        if (!micSource.isStreamingFlow.value) return
        if (micSource.isRoutedToBluetooth()) {
            val nonBtOk = micSource.ensureNonBluetoothRouting()
            Log.i(TAG, "ensureMicSourceNotRoutedToBluetooth: steered off BT, nonBtOk=$nonBtOk")
            delayFn(200)
        }
    }

    /**
     * Set AudioManager mode.
     */
    private fun setAudioMode(mode: Int) {
        setAudioModeFn?.let {
            it(mode)
            return
        }
        try {
            getAudioManager()?.mode = mode
        } catch (_: Throwable) {}
    }

    /**
     * Get AudioManager instance.
     */
    private fun getAudioManager(): AudioManager? {
        return try {
            context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Recreate microphone audio source to ensure clean session.
     * Suspend function so callers holding [scoMutex] await completion before releasing the lock.
     */
    private suspend fun recreateMicSource(streamerInstance: ISingleStreamer?) {
        if (streamerInstance == null) return
        try {
            Log.i(TAG, "Recreating mic source to ensure clean audio session")
            val audioInput = (streamerInstance as? IWithAudioSource)?.audioInput
            // Don't overwrite uninitialized, MediaProjection, or ExoPlayer audio source
            val currentSource = audioInput?.sourceFlow?.value
            if (currentSource == null || currentSource is IMediaProjectionSource || currentSource is ExoPlayerAudioSource) {
                Log.i(TAG, "Recreate mic source: skipped - non-mic or uninitialized audio source is active")
                return
            }
            (streamerInstance as? IWithAudioSource)?.setAudioSource(
                ConditionalAudioSourceFactory()
            )
            Log.i(TAG, "Recreate mic source: USB-aware auto-detect")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Recreate mic source failed: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "BluetoothAudioManager"
    }
}
