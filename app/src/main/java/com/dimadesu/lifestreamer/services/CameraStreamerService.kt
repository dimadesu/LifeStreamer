package com.dimadesu.lifestreamer.services

import android.annotation.SuppressLint
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.dimadesu.lifestreamer.R
import io.github.thibaultbee.streampack.core.streamers.single.ISingleStreamer
import io.github.thibaultbee.streampack.core.streamers.single.IVideoSingleStreamer
import io.github.thibaultbee.streampack.core.streamers.single.SingleStreamer
import io.github.thibaultbee.streampack.core.pipelines.AudioInputMode
import io.github.thibaultbee.streampack.services.StreamerService
import io.github.thibaultbee.streampack.services.utils.StreamerFactory
import android.content.pm.ServiceInfo
import android.os.Build
import android.view.Surface
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.dimadesu.lifestreamer.services.utils.NotificationUtils
import com.dimadesu.lifestreamer.ui.main.MainActivity
import com.dimadesu.lifestreamer.data.storage.DataStoreRepository
import com.dimadesu.lifestreamer.utils.dataStore
import com.dimadesu.lifestreamer.utils.StreamConfigurationHelper
import com.dimadesu.lifestreamer.utils.NetworkUtils
import com.dimadesu.lifestreamer.models.StreamStatus
import com.dimadesu.lifestreamer.srtla.SrtlaManager
import io.github.thibaultbee.streampack.core.elements.endpoints.MediaSinkType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.github.thibaultbee.streampack.core.interfaces.IWithAudioSource
import io.github.thibaultbee.streampack.core.interfaces.IWithVideoSource
import io.github.thibaultbee.streampack.core.elements.sources.IMediaProjectionSource
import com.dimadesu.lifestreamer.rtmp.audio.ExoPlayerAudioSource
import kotlinx.coroutines.*
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import io.github.thibaultbee.streampack.core.interfaces.IWithVideoRotation
import io.github.thibaultbee.streampack.core.streamers.orientation.IRotationProvider
import io.github.thibaultbee.streampack.core.streamers.orientation.SensorRotationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import com.dimadesu.lifestreamer.audio.BluetoothAudioSource
import io.github.thibaultbee.streampack.core.elements.endpoints.DualEndpoint
import io.github.thibaultbee.streampack.core.elements.endpoints.DualEndpointFactory
import io.github.thibaultbee.streampack.core.elements.endpoints.DynamicEndpointFactory
import io.github.thibaultbee.streampack.core.elements.endpoints.DynamicLocalEndpointFactory
import io.github.thibaultbee.streampack.core.elements.endpoints.isLocal
import io.github.thibaultbee.streampack.core.elements.endpoints.openSecond

/**
 * CameraStreamerService extending StreamerService for camera streaming
 */
class CameraStreamerService : StreamerService<ISingleStreamer>(
    streamerFactory = object : StreamerFactory<ISingleStreamer> {
        override fun create(context: Context): ISingleStreamer {
            return SingleStreamer(
                context,
                audioInputMode = AudioInputMode.PUSH,
                endpointFactory = DualEndpointFactory(
                    mainEndpointFactory = DynamicLocalEndpointFactory(),
                    secondEndpointFactory = DynamicEndpointFactory()
                )
            )
        }
    },
    notificationId = 1001,
    channelId = "camera_streaming_channel", 
    channelNameResourceId = R.string.streaming_channel_name,
    channelDescriptionResourceId = R.string.streaming_channel_description,
    notificationIconResourceId = R.drawable.ic_baseline_linked_camera_24
) {
    companion object {
        const val TAG = "CameraStreamerService"
        const val ACTION_STOP_STREAM = "com.dimadesu.lifestreamer.action.STOP_STREAM"
        const val ACTION_START_STREAM = "com.dimadesu.lifestreamer.action.START_STREAM"
        const val ACTION_TOGGLE_MUTE = "com.dimadesu.lifestreamer.action.TOGGLE_MUTE"
        const val ACTION_EXIT_APP = "com.dimadesu.lifestreamer.action.EXIT_APP"
        const val ACTION_OPEN_FROM_NOTIFICATION = "com.dimadesu.lifestreamer.ACTION_OPEN_FROM_NOTIFICATION"

        /**
         * Convert rotation constant to readable string for logging
         */
        private fun rotationToString(rotation: Int): String {
            return when (rotation) {
                Surface.ROTATION_0 -> "ROTATION_0 (Portrait)"
                Surface.ROTATION_90 -> "ROTATION_90 (Landscape Left)"
                Surface.ROTATION_180 -> "ROTATION_180 (Portrait Upside Down)"
                Surface.ROTATION_270 -> "ROTATION_270 (Landscape Right)"
                else -> "UNKNOWN ($rotation)"
            }
        }
    }

    private val _serviceReady = MutableStateFlow(false)
    // DataStore repository for reading configured endpoint and regulator settings
    private val storageRepository by lazy { DataStoreRepository(this, this.dataStore) }
    private val streamConfigurationHelper by lazy { StreamConfigurationHelper(storageRepository) }
    
    // Current device rotation
    private var currentRotation: Int = Surface.ROTATION_0
    
    // Stream rotation locking: when streaming starts, lock to current rotation
    // and ignore sensor changes until streaming stops
    private var lockedStreamRotation: Int? = null
    
    // Save the initial streaming orientation to restore it during reconnection
    // This persists through disconnections and reconnections
    private var savedStreamingOrientation: Int? = null

    // Local rotation provider (we register our own to avoid calling StreamerService.onCreate)
    private var localRotationProvider: IRotationProvider? = null
    private var localRotationListener: IRotationProvider.Listener? = null

    // Cached stream orientation setting — updated from DataStore flow on each change
    @Volatile
    private var cachedStreamOrientation: com.dimadesu.lifestreamer.models.StreamOrientation =
        com.dimadesu.lifestreamer.models.StreamOrientation.AUTO
    
    // Audio passthrough manager for monitoring microphone input (lazy init after context available)
    private val audioPassthroughManager by lazy { 
        com.dimadesu.lifestreamer.audio.AudioPassthroughManager(applicationContext)
    }
    
    // Track passthrough lifecycle jobs to prevent concurrent start/stop/restart races
    @Volatile private var passthroughRestartJob: kotlinx.coroutines.Job? = null
    @Volatile private var passthroughStartJob: kotlinx.coroutines.Job? = null
    @Volatile private var passthroughStopJob: kotlinx.coroutines.Job? = null

    private fun isPassthroughActiveOrStarting(): Boolean =
        _isPassthroughRunning.value ||
            passthroughRestartJob?.isActive == true ||
            passthroughStartJob?.isActive == true
    
    // Wake lock to prevent audio silencing
    private lateinit var powerManager: PowerManager
    private var wakeLock: PowerManager.WakeLock? = null
    
    // Network wake lock to prevent network I/O throttling during background streaming
    // Especially important for SRT streaming
    private var networkWakeLock: PowerManager.WakeLock? = null
    
    // Create our own NotificationUtils instance for custom notifications
    private val customNotificationUtils: NotificationUtils by lazy {
        NotificationUtils(this, "camera_streaming_channel", 1001)
    }
    // Track streaming start time for uptime display
    private var streamingStartTime: Long? = null
    // Uptime flow (milliseconds since streamingStartTime) for UI consumption
    private val _uptimeFlow = MutableStateFlow<String?>(null)
    val uptimeFlow = _uptimeFlow.asStateFlow()

    // Coroutine scope for periodic notification updates
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    
    // Track if cleanup (close) is still running after stop
    // This prevents race conditions where start is called while previous stop is still cleaning up
    // Shared between UI (via ViewModel) and notification stops
    @Volatile
    var isCleanupInProgress = false
    
    private var statusUpdaterJob: Job? = null
    // Cache last notification state to avoid re-posting identical notifications
    private var lastNotificationKey: String? = null
    // Critical error flow for the UI to show dialogs (non-transient errors that trigger reconnection)
    // Use replay=0 because we'll handle notification-start timing differently
    private val _criticalErrors = kotlinx.coroutines.flow.MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 1)
    val criticalErrors = _criticalErrors.asSharedFlow()
    // Non-retryable configuration/recording warnings or errors for UI display without triggering reconnect
    private val _configurationErrors = kotlinx.coroutines.flow.MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 1)
    val configurationErrors = _configurationErrors.asSharedFlow()
    // True while local recording is already running and initial remote endpoint handshake is in progress
    private val _isConnectingRemote = MutableStateFlow(false)
    val isConnectingRemote = _isConnectingRemote.asStateFlow()
    // Current outgoing video bitrate in bits per second (nullable when unknown)
    private val _currentBitrateFlow = MutableStateFlow<Int?>(null)
    val currentBitrateFlow = _currentBitrateFlow.asStateFlow()
    // Encoder stats flow for UI display
    private val _encoderStatsFlow = MutableStateFlow<String?>(null)
    val encoderStatsFlow = _encoderStatsFlow.asStateFlow()
    // Current audio mute state exposed as a StateFlow for UI synchronization
    private val _isMutedFlow = MutableStateFlow(false)
    val isMutedFlow = _isMutedFlow.asStateFlow()
    // Whether audio passthrough (monitoring) is currently running on the service
    private val _isPassthroughRunning = MutableStateFlow(false)
    val isPassthroughRunning = _isPassthroughRunning.asStateFlow()
    // Bluetooth audio manager - handles all BT/SCO orchestration
    private val bluetoothAudioManager by lazy { 
        com.dimadesu.lifestreamer.audio.BluetoothAudioManager(this, serviceScope) 
    }
    // Service-wide streaming status for UI synchronization (shared enum)
    private val _serviceStreamStatus = MutableStateFlow(StreamStatus.NOT_STREAMING)
    val serviceStreamStatus = _serviceStreamStatus.asStateFlow()
    
    // Centralized reconnection state - shared between ViewModel and notification handlers
    private val _isReconnecting = MutableStateFlow(false)
    val isReconnecting = _isReconnecting.asStateFlow()
    
    // User manually stopped flag - prevents reconnection attempts
    // Shared between ViewModel and notification to stay in sync
    private val _userStoppedManually = MutableStateFlow(false)
    val userStoppedManually = _userStoppedManually.asStateFlow()
    
    // Reconnection status message for UI display
    private val _reconnectionStatusMessage = MutableStateFlow<String?>(null)
    val reconnectionStatusMessage = _reconnectionStatusMessage.asStateFlow()
    
    // Signal when user manually stops from notification (for ViewModel to cancel reconnection)
    private val _userStoppedFromNotification = MutableSharedFlow<Unit>(replay = 0)
    val userStoppedFromNotification = _userStoppedFromNotification.asSharedFlow()
    // Cached PendingIntents for notification actions to avoid recreating/cancelling them
    private lateinit var startPendingIntent: PendingIntent
    private lateinit var stopPendingIntent: PendingIntent
    private lateinit var mutePendingIntent: PendingIntent
    private lateinit var exitPendingIntent: PendingIntent
    private lateinit var openPendingIntent: PendingIntent
    
    // Audio permission checker for debugging
    /**
     * Override onCreate to use both camera and mediaProjection service types
     */
    @SuppressLint("MissingSuperCall")
    override fun onCreate() {
        // We intentionally avoid calling super.onCreate() here because the base
        // StreamerService starts a foreground service with the mediaProjection type
        // by default. We want to keep the change local to this app and ensure the
        // camera service only requests CAMERA|MICROPHONE types.

        // onCreate: perform lightweight initialization and promote service to foreground early

        // Reset BT config to ensure clean state on service start
        // This prevents stale config from affecting passthrough
        com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.setEnabled(false)
        com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.setPreferredDevice(null)
        Log.i(TAG, "Service onCreate: Reset BT config to default (disabled)")

        // Initialize power manager and other services
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager

        // Detect current device rotation
        detectCurrentRotation()

        // Ensure our app-level notification channel (silent) is created before
        // starting foreground notification. This prevents the system from using
        // an existing channel with sound.
        try {
            customNotificationUtils.createNotificationChannel(
                channelNameResourceId,
                channelDescriptionResourceId
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to create custom notification channel: ${t.message}")
        }

        // Prepare cached PendingIntents before building onCreateNotification()
        // for startForeground(); otherwise createDefaultNotification() hits
        // UninitializedPropertyAccessException on the lateinit PendingIntents.
        initNotificationPendingIntents()

        // Call startForeground as early as possible. Use a conservative try/catch
        // and fallbacks so we always call startForeground quickly after
        // startForegroundService() to avoid ANRs.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    1001,
                    onCreateNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                // For older versions, start foreground normally using Service API
                // (the three-arg ServiceCompat overload resolution can be ambiguous
                // with newer API shims). We're in a Service subclass so call directly.
                startForeground(1001, onCreateNotification())
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Primary startForeground failed, falling back to minimal notification", t)
            // Fallback: try a minimal startForeground() using a simple notification
            try {
                val minimal = NotificationCompat.Builder(this, channelId)
                    .setSmallIcon(notificationIconResourceId)
                    .setContentTitle(getString(R.string.service_notification_title))
                    .setContentText(getString(R.string.service_notification_text_created))
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setSound(null)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceCompat.startForeground(
                        this,
                        1001,
                        minimal,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                } else {
                    startForeground(1001, minimal)
                }
            } catch (fallbackError: Throwable) {
                Log.e(TAG, "Fallback startForeground failed", fallbackError)
            }
        }

        Log.i(TAG, "CameraStreamerService created and configured for background camera access")

        // Register rotation provider off the main thread to avoid blocking onCreate()
        serviceScope.launch(Dispatchers.Default) {
            try {
                val rotationProvider = SensorRotationProvider(this@CameraStreamerService)
                val listener = object : IRotationProvider.Listener {
                    override fun onOrientationChanged(rotation: Int) {
                        // If stream rotation is locked (during streaming), ignore sensor changes
                        if (lockedStreamRotation != null) {
                            Log.i(TAG, "SENSOR: Ignoring rotation change to ${rotationToString(rotation)} - LOCKED to ${rotationToString(lockedStreamRotation!!)}")
                            return
                        }
                        // If a fixed orientation is configured, sensor changes don't apply
                        if (cachedStreamOrientation.toSurfaceRotation() != null) {
                            Log.i(TAG, "SENSOR: Ignoring rotation change to ${rotationToString(rotation)} - fixed orientation setting active")
                            return
                        }
                        Log.i(TAG, "SENSOR: Rotation changed to ${rotationToString(rotation)} - NOT LOCKED, applying")
                        
                        // When not streaming, update rotation normally
                        try {
                            serviceScope.launch {
                                try {
                                    (streamer as? IWithVideoRotation)?.setTargetRotation(rotation)
                                    currentRotation = rotation
                                    Log.d(TAG, "Rotation updated to ${rotationToString(rotation)}")
                                } catch (_: Throwable) {}
                            }
                        } catch (_: Throwable) {}
                    }
                }
                rotationProvider.addListener(listener)
                localRotationProvider = rotationProvider
                localRotationListener = listener
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to register rotation provider: ${t.message}")
            }
        }

        // Start periodic notification updater to reflect runtime status
        startStatusUpdater()
        
        // Observe service status changes for immediate notification updates
        // (STARTING, CONNECTING, ERROR, STREAMING, NOT_STREAMING)
        serviceScope.launch {
            serviceStreamStatus.collect { _ ->
                notifyForCurrentState()
            }
        }
        
        // Observe bitrate regulator config changes and update regulator mid-stream in-place
        serviceScope.launch {
            combine(
                storageRepository.bitrateRegulatorConfigFlow,
                storageRepository.regulatorModeFlow
            ) { config, mode -> config to mode }
                .distinctUntilChanged()
                .drop(1) // Skip initial emission to avoid replacing on startup
                .collect { (config, mode) ->
                    // Only update if currently streaming with SRT or RTMP endpoint
                    if (_serviceStreamStatus.value == StreamStatus.STREAMING) {
                        try {
                            val sinkType = storageRepository.endpointTypeFlow.first().sinkType
                            if (sinkType == MediaSinkType.SRT || sinkType == MediaSinkType.RTMP) {
                                Log.i(TAG, "Bitrate regulator settings changed during stream - updating controller")
                                streamConfigurationHelper.updateBitrateRegulator(
                                    streamer = streamer as? IVideoSingleStreamer,
                                    sinkType = sinkType,
                                    config = config,
                                    mode = mode,
                                    tag = TAG
                                )
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to update bitrate regulator controller: ${e.message}")
                        }
                    }
                }
        }
        
        // Keep cachedStreamOrientation in sync with DataStore; apply fixed rotation immediately
        serviceScope.launch {
            storageRepository.streamOrientationFlow.collect { orientation ->
                cachedStreamOrientation = orientation
                Log.i(TAG, "Stream orientation setting updated: $orientation")
                val fixedRotation = orientation.toSurfaceRotation()
                if (fixedRotation != null && lockedStreamRotation == null) {
                    try {
                        (streamer as? IWithVideoRotation)?.setTargetRotation(fixedRotation)
                        currentRotation = fixedRotation
                        Log.i(TAG, "Applied fixed orientation to streamer: ${rotationToString(fixedRotation)}")
                    } catch (_: Throwable) {}
                }
            }
        }

        // Observe audio config changes and update passthrough if monitoring is active
        serviceScope.launch(Dispatchers.Default) {
            storageRepository.audioConfigFlow
                .distinctUntilChanged()
                .drop(1) // Skip initial emission to avoid updating on startup
                .collect { audioConfig ->
                    if (audioConfig != null) {
                        val audioSourceType = storageRepository.audioSourceTypeFlow.first()
                        val passthroughConfig = com.dimadesu.lifestreamer.audio.AudioPassthroughConfig(
                            sampleRate = audioConfig.sampleRate,
                            channelConfig = audioConfig.channelConfig,
                            audioFormat = audioConfig.byteFormat,
                            audioSourceType = audioSourceType
                        )
                        if (isPassthroughActiveOrStarting()) {
                            Log.i(TAG, "Audio config updated while passthrough active - restarting passthrough: ${audioConfig.sampleRate}Hz, ${if (audioConfig.channelConfig == android.media.AudioFormat.CHANNEL_IN_STEREO) "STEREO" else "MONO"}, source=$audioSourceType")
                            restartPassthrough(com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.isEnabled())
                        } else {
                            audioPassthroughManager.setConfig(passthroughConfig)
                            Log.i(TAG, "Audio passthrough config updated from settings: ${audioConfig.sampleRate}Hz, ${if (audioConfig.channelConfig == android.media.AudioFormat.CHANNEL_IN_STEREO) "STEREO" else "MONO"}, source=$audioSourceType")
                        }
                    }
                }
        }

        // Start Moblink early when configured and permitted so relays can pre-connect.
        serviceScope.launch {
            storageRepository.moblinkConfigFlow.collect(::syncMoblinkServer)
        }

        // Coordinate Bluetooth SCO / communication-device lifetime with actual audio usage
        // (live stream, VU-meter preview capture, and audio passthrough monitoring) so the
        // headset does not remain stuck in call mode when streaming stops or the source switches.
        serviceScope.launch(Dispatchers.Default) {
            val audioInput = (streamer as? IWithAudioSource)?.audioInput ?: return@launch
            combine(
                audioInput.isStreamingFlow,
                audioInput.isCapturingFlow,
                audioInput.sourceFlow,
                _isPassthroughRunning,
                _isReconnecting
            ) { isAudioStreaming, isAudioCapturing, source, isPassthrough, isReconnecting ->
                val isMicSource = source != null &&
                    source !is IMediaProjectionSource &&
                    source !is ExoPlayerAudioSource
                val isBtSource = source is BluetoothAudioSource
                Triple(
                    (isAudioStreaming || isAudioCapturing) && isMicSource,
                    (isAudioStreaming || isAudioCapturing) && isBtSource,
                    isPassthrough to isReconnecting
                )
            }
                .distinctUntilChanged()
                .drop(1)
                .collectLatest { (micActive, btActive, passthroughAndReconnecting) ->
                    val (isPassthrough, _) = passthroughAndReconnecting
                    if (!com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.isEnabled()) return@collectLatest
                    if (!btActive && micActive) {
                        // Mic-based streaming/capture became active (e.g. UI resumed or stream started
                        // while passthrough was already running) while BT policy is enabled
                        bluetoothAudioManager.onStreamingStarted(streamer)
                    } else if (!btActive && !isPassthrough) {
                        // Brief grace delay so quick transitions (e.g. applyAudioConfigSafely
                        // stopping & restarting capture, or passthrough toggle restarts) do not
                        // tear down and renegotiate SCO unnecessarily.
                        delay(400)
                        bluetoothAudioManager.releaseScoIfIdle(
                            streamer = streamer,
                            isPassthroughRunning = isPassthroughActiveOrStarting(),
                            isReconnecting = _isReconnecting.value
                        )
                    } else if (btActive && !bluetoothAudioManager.isScoActive()) {
                        // BluetoothAudioSource resumed capture/streaming after SCO was released while idle
                        bluetoothAudioManager.onStreamingStarted(streamer)
                    }
                }
        }

        // If Bluetooth SCO disconnects, is preempted, or fails unexpectedly while audio passthrough
        // monitoring is active, restart passthrough on the default/wired mic even when the UI is unbound.
        serviceScope.launch(Dispatchers.Default) {
            bluetoothAudioManager.scoStateFlow.collect { state ->
                val isUnexpectedDrop = state == com.dimadesu.lifestreamer.audio.BluetoothAudioManager.ScoState.DISCONNECTED ||
                    state == com.dimadesu.lifestreamer.audio.BluetoothAudioManager.ScoState.PREEMPTED ||
                    state == com.dimadesu.lifestreamer.audio.BluetoothAudioManager.ScoState.FAILED
                if (isUnexpectedDrop && _isPassthroughRunning.value && passthroughRestartJob?.isActive != true) {
                    Log.i(TAG, "SCO state=$state while passthrough active - restarting passthrough on non-BT mic")
                    restartPassthrough(enabled = false)
                }
            }
        }

        // If Bluetooth SCO was reclaimed after a transient USB hotplug interruption while passthrough
        // monitoring is active, verify passthrough is still routed to BT (re-pinning or restarting if needed).
        bluetoothAudioManager.onBtRouteReclaimed = {
            if (_isPassthroughRunning.value &&
                com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.isEnabled() &&
                passthroughRestartJob?.isActive != true
            ) {
                serviceScope.launch(Dispatchers.Default) {
                    if (!_isPassthroughRunning.value || !com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.isEnabled()) {
                        return@launch
                    }
                    if (!audioPassthroughManager.isRoutedToBluetooth()) {
                        val freshBtDevice = com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.getPreferredDevice()
                        if (freshBtDevice != null) {
                            audioPassthroughManager.repinPreferredDevice(freshBtDevice)
                            delay(200)
                        }
                        if (_isPassthroughRunning.value &&
                            com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.isEnabled() &&
                            !audioPassthroughManager.isRoutedToBluetooth() &&
                            passthroughRestartJob?.isActive != true
                        ) {
                            Log.i(TAG, "BT route reclaimed but passthrough AudioRecord still non-BT - restarting passthrough on BT")
                            restartPassthrough(enabled = true)
                        }
                    }
                }
            }
        }
    }

    private fun initNotificationPendingIntents() {
        // Use service intents instead of broadcasts - Samsung blocks broadcast receivers
        val startIntent = Intent(this@CameraStreamerService, CameraStreamerService::class.java).apply {
            action = ACTION_START_STREAM
        }
        startPendingIntent = PendingIntent.getService(this@CameraStreamerService, 0, startIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val stopIntent = Intent(this@CameraStreamerService, CameraStreamerService::class.java).apply {
            action = ACTION_STOP_STREAM
        }
        stopPendingIntent = PendingIntent.getService(this@CameraStreamerService, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val muteIntent = Intent(this@CameraStreamerService, CameraStreamerService::class.java).apply {
            action = ACTION_TOGGLE_MUTE
        }
        mutePendingIntent = PendingIntent.getService(this@CameraStreamerService, 2, muteIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val exitActivityIntent = Intent(this@CameraStreamerService, MainActivity::class.java).apply {
            setAction(ACTION_EXIT_APP)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        exitPendingIntent = PendingIntent.getActivity(
            this@CameraStreamerService,
            4,
            exitActivityIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val tapOpenIntent = Intent(this@CameraStreamerService, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
            setAction(ACTION_OPEN_FROM_NOTIFICATION)
        }
        openPendingIntent = PendingIntent.getActivity(this@CameraStreamerService, 3, tapOpenIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    override fun onDestroy() {
        // Stop periodic updater
        stopStatusUpdater()

        // Clean up local rotation provider if we registered one
        try {
            // Remove listener only if we have one registered
            localRotationListener?.let { listener ->
                localRotationProvider?.removeListener(listener)
            }
            localRotationProvider = null
            localRotationListener = null
        } catch (_: Exception) {}

        // Release wake locks if held
        try { releaseWakeLock() } catch (_: Exception) {}
        try { releaseNetworkWakeLock() } catch (_: Exception) {}

        // Stop embedded SRTLA proxy if running (automatically parks Moblink relays)
        try { if (SrtlaManager.isRunning) SrtlaManager.stop() } catch (_: Exception) {}

        // Stop Moblink server when the service is destroyed
        try { SrtlaManager.stopMoblink() } catch (_: Exception) {}

        // Ensure audio passthrough is stopped - Quit from notification may call
        // Activity.finishAndRemoveTask() which doesn't always guarantee the
        // service stopped state is fully cleaned up. Stop passthrough here
        // synchronously to avoid stray audio threads continuing to run.
        try {
            Log.i(TAG, "onDestroy: stopping audio passthrough to ensure cleanup")
            // Stop and wait for the passthrough to exit (stop() does join attempts)
            audioPassthroughManager.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "onDestroy: failed to stop audio passthrough cleanly: ${t.message}")
        }

        // Stop any active bitrate regulator controller before releasing the streamer
        try {
            (streamer as? IVideoSingleStreamer)?.bitrateRegulatorControllerFactory = null
        } catch (t: Throwable) {
            Log.w(TAG, "onDestroy: failed to detach bitrate regulator controller: ${t.message}")
        }

        // Cleanup Bluetooth audio manager resources
        try {
            bluetoothAudioManager.cleanup()
        } catch (_: Throwable) {}

        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Handle notification action intents here too
        intent?.action?.let { action ->
            when (action) {
                ACTION_START_STREAM -> {
                    Log.i(TAG, "Notification action: START_STREAM")
                    serviceScope.launch(Dispatchers.Default) {
                        // Check if we can start (cleanup not in progress)
                        if (!canStartStream()) {
                            Log.w(TAG, "Cannot start from notification - cleanup in progress or blocked")
                            return@launch
                        }
                        
                        // Clear manual stop flag since user is explicitly starting
                        clearUserStoppedManually()
                        
                        try {
                            startStreamFromConfiguredEndpoint()
                        } catch (e: Exception) {
                            Log.w(TAG, "Start from notification failed: ${e.message}")
                        }
                    }
                }
                ACTION_STOP_STREAM -> {
                    Log.i(TAG, "Notification action: STOP_STREAM")
                    // stop streaming but keep service alive
                    serviceScope.launch(Dispatchers.Default) {
                        // Mark that user manually stopped (prevents reconnection)
                        markUserStoppedManually()
                        
                        // Mark cleanup in progress to prevent start racing with close()
                        isCleanupInProgress = true
                        Log.i(TAG, "Notification STOP - Set isCleanupInProgress=true")
                        
                        try {
                            // Signal that user manually stopped from notification
                            // This allows ViewModel to cancel reconnection timer immediately
                            _userStoppedFromNotification.emit(Unit)

                            try {
                                (streamer as? IVideoSingleStreamer)?.bitrateRegulatorControllerFactory = null
                            } catch (e: Exception) {
                                Log.w(TAG, "Error detaching bitrate regulator on notification stop: ${e.message}")
                            }

                            streamer.stopStream()

                            // Stop embedded SRTLA proxy if it was running for this stream
                            val srtlaConfig = storageRepository.srtlaConfigFlow.first()
                            if (srtlaConfig != null && SrtlaManager.isRunning) {
                                SrtlaManager.stop()
                            }
                            
                            // Unlock stream rotation since streaming has stopped
                            unlockStreamRotation()
                            
                            // Close the endpoint to allow fresh connection on next start
                            try {
                                withTimeout(3000) {
                                    streamer.close()
                                }
                                Log.i(TAG, "Endpoint closed after stop from notification")
                            } catch (e: Exception) {
                                Log.w(TAG, "Error closing endpoint after notification stop: ${e.message}", e)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Stop from notification failed: ${e.message}")
                        } finally {
                            // Clear cleanup flag - it's now safe to start again
                            isCleanupInProgress = false
                            Log.i(TAG, "Notification STOP - Cleared isCleanupInProgress, cleanup complete")
                        }
                    }
                }
                ACTION_TOGGLE_MUTE -> {
                    Log.i(TAG, "Notification action: TOGGLE_MUTE")
                    // Toggle mute on streamer if available - run off the main thread
                    serviceScope.launch(Dispatchers.Default) {
                        try {
                            // Delegate mute toggle to the centralized service API to avoid races
                            val current = isCurrentlyMuted()
                            setMuted(!current)
                        } catch (e: Exception) {
                            Log.w(TAG, "Toggle mute failed: ${e.message}")
                        }
                    }
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    suspend fun reconcileLocalNetworkServices() {
        syncMoblinkServer(storageRepository.moblinkConfigFlow.first())
    }

    private fun syncMoblinkServer(config: DataStoreRepository.MoblinkConfig?) {
        if (config == null) {
            SrtlaManager.stopMoblink()
            return
        }
        if (!hasLocalNetworkPermission()) {
            SrtlaManager.stopMoblink()
            Log.w(TAG, "Moblink server not started: local network permission is missing")
            return
        }
        SrtlaManager.startMoblink(this, config.password, config.port)
    }

    private fun hasLocalNetworkPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
            ContextCompat.checkSelfPermission(
                this,
                NetworkUtils.ACCESS_LOCAL_NETWORK
            ) == PackageManager.PERMISSION_GRANTED

    override fun onStreamingStop() {
        // Don't automatically unlock stream rotation here - it will be unlocked explicitly
        // when the stream truly stops (not during reconnection cleanup)
        // This prevents rotation changes from being accepted during reconnection
        Log.i(TAG, "Streaming stopped - rotation lock maintained for potential reconnection")

        if (!_isReconnecting.value) {
            _isConnectingRemote.value = false
            // Release wake locks when streaming truly stops
            releaseWakeLock()
            releaseNetworkWakeLock()
            // clear start time
            streamingStartTime = null
            // Clear uptime so UI hides the uptime display immediately
            try { _uptimeFlow.tryEmit(null) } catch (_: Throwable) {}
        } else {
            Log.i(TAG, "Keeping wake locks and start time during reconnection")
        }
        
        // Override the base class behavior to NOT stop the service when streaming stops
        // This allows the service to remain running for quick restart of streaming
        Log.i(TAG, "Streaming stopped but service remains active for background operation")
        
        // Update notification to show stopped state
        onCloseNotification()?.let { notification ->
            customNotificationUtils.notify(notification)
        }
        // Clear bitrate flow so UI shows cleared state immediately
        try { _currentBitrateFlow.tryEmit(null) } catch (_: Throwable) {}
        // Clear encoder stats flow so UI shows cleared state immediately
        try { _encoderStatsFlow.tryEmit(null) } catch (_: Throwable) {}
        // Update service-side status (keep CONNECTING if reconnecting)
        try {
            if (_isReconnecting.value) {
                _serviceStreamStatus.tryEmit(StreamStatus.CONNECTING)
            } else {
                _serviceStreamStatus.tryEmit(StreamStatus.NOT_STREAMING)
            }
        } catch (_: Throwable) {}
        // Intentionally NOT calling stopSelf() here - let the service stay alive
    }
    
    /**
     * Explicitly unlock stream rotation when streaming truly stops (not during reconnection).
     * This should be called by the ViewModel when the stream is fully stopped.
     */
    fun unlockStreamRotation() {
        lockedStreamRotation = null
        savedStreamingOrientation = null
        Log.i(TAG, "Stream rotation explicitly unlocked - cleared saved orientation, will follow sensor again")
    }
    
    /**
     * Explicitly lock stream rotation to a specific rotation.
     * This should be called when the UI locks orientation to ensure stream matches UI.
     * @param rotation The rotation value (Surface.ROTATION_0, ROTATION_90, etc.)
     */
    fun lockStreamRotation(rotation: Int) {
        val wasLocked = lockedStreamRotation
        lockedStreamRotation = rotation
        savedStreamingOrientation = rotation  // Save for reconnection
        currentRotation = rotation
        Log.i(TAG, "lockStreamRotation: Setting lock from ${if (wasLocked != null) rotationToString(wasLocked) else "null"} to ${rotationToString(rotation)}, saved for reconnection")
    }
    
    /**
     * Get the saved streaming orientation for reconnection.
     * Returns null if no orientation has been saved.
     */
    fun getSavedStreamingOrientation(): Int? {
        return savedStreamingOrientation
    }

    /**
     * Start a coroutine that periodically updates the notification with streaming status
     */
    private fun startStatusUpdater() {
        statusUpdaterJob?.cancel()
        statusUpdaterJob = serviceScope.launch {
            while (isActive) {
                try {
                    val title = getString(R.string.service_notification_title)
                    // Prefer the streamer's immediate state when possible to avoid stale service status
                    val serviceStatus = getEffectiveServiceStatus()
                    // Compute the canonical status label once and reuse it for both
                    // the notification content and the small status label.
                    val statusLabel = when (serviceStatus) {
                        StreamStatus.STREAMING -> {
                            // We might want to compute uptime here in the future; keep the
                            // timestamp available if needed. For now the label is the same.
                            val uptimeMillis = System.currentTimeMillis() - (streamingStartTime ?: System.currentTimeMillis())
                            // Emit formatted uptime for UI
                            try { _uptimeFlow.emit(formatUptime(uptimeMillis)) } catch (_: Throwable) {}
                            getString(R.string.status_streaming)
                        }
                        StreamStatus.STARTING -> {
                            try { _uptimeFlow.emit(null) } catch (_: Throwable) {}
                            getString(R.string.status_starting)
                        }
                        StreamStatus.CONNECTING -> {
                            try { _uptimeFlow.emit(null) } catch (_: Throwable) {}
                            getString(R.string.status_connecting)
                        }
                        StreamStatus.ERROR -> {
                            try { _uptimeFlow.emit(null) } catch (_: Throwable) {}
                            getString(R.string.status_error)
                        }
                        else -> {
                            try { _uptimeFlow.emit(null) } catch (_: Throwable) {}
                            getString(R.string.status_not_streaming)
                        }
                    }

                    // Use the same label as the base content for notifications to avoid
                    // duplicated lookup and ensure canonical text across UI + notifications.
                    val content = statusLabel

                    // Build notification with actions using NotificationCompat.Builder directly
                    // Use explicit service intent for Start so the service is started if not running
                    // Use broadcast for Start action so the registered receiver handles it reliably
                    // Use cached PendingIntents to avoid recreating actions every loop
                    val startPending = startPendingIntent
                    val stopPending = stopPendingIntent
                    val mutePending = mutePendingIntent
                    val exitPending = exitPendingIntent
                    val openPending = openPendingIntent

                    // Determine mute/unmute state before building the notification key
                    val isMuted = isCurrentlyMuted()

                    // Only read/emit current encoder bitrate and stats when streaming; otherwise clear them
                    val isStreamingNow = serviceStatus == StreamStatus.STREAMING
                    val videoEncoderRef = (streamer as? io.github.thibaultbee.streampack.core.streamers.single.IVideoSingleStreamer)?.videoEncoder
                    val videoBitrate = if (isStreamingNow) {
                        videoEncoderRef?.bitrate
                    } else null
                    // Emit bitrate (or null when not streaming) to flow for UI consumers
                    try { _currentBitrateFlow.emit(videoBitrate) } catch (_: Throwable) {}
                    
                    // Emit encoder stats (or null when not streaming) to flow for UI consumers
                    val encoderStatsText = if (isStreamingNow) {
                        try {
                            val stats = videoEncoderRef?.getStats()
                            stats?.let { s -> "%.1f fps".format(java.util.Locale.US, s.outputFps) }
                        } catch (_: Throwable) { null }
                    } else null
                    try { _encoderStatsFlow.emit(encoderStatsText) } catch (_: Throwable) {}
                    val bitrateText = videoBitrate?.let { b ->
                        if (b >= 1_000_000) String.format(java.util.Locale.US, "%.2f Mbps", b / 1_000_000.0) else String.format(java.util.Locale.US, "%d kb/s", b / 1000)
                    } ?: ""

                    // Reuse the already computed statusLabel for the notification key
                    // Build notification and key using canonical helper so it's consistent
                    // Build notification; include uptime when streaming
                    val (notification, notificationKey) = buildNotificationForStatus(serviceStatus)


                    // Skip rebuilding the notification if nothing relevant changed.
                    if (notificationKey == lastNotificationKey) {
                        delay(2000)
                        continue
                    }

                    customNotificationUtils.notify(notification)
                    lastNotificationKey = notificationKey
                } catch (e: Exception) {
                    Log.w(TAG, "Status updater failed: ${e.message}")
                }
                // Use a short sleep between checks; notification updates are already
                // gated above to happen only when needed.
                delay(2000)
            }
        }
    }

    private fun stopStatusUpdater() {
        statusUpdaterJob?.cancel()
        statusUpdaterJob = null
    }

    // Post a notification that is appropriate for the current service status
    private suspend fun notifyForCurrentState() {
        try {
            val status = getEffectiveServiceStatus()
            val (notification, key) = buildNotificationForStatus(status)
            // Update cached key so the periodic updater won't overwrite immediately
            lastNotificationKey = key
            withContext(Dispatchers.Main) { customNotificationUtils.notify(notification) }
        } catch (e: Exception) {
            Log.w(TAG, "notifyForCurrentState failed: ${e.message}")
        }
    }

    // Build the notification and its key in the same way as the status updater
    private fun buildNotificationForStatus(status: StreamStatus): Pair<Notification, String> {
        val title = getString(R.string.service_notification_title)

        // Compute canonical status label
        val statusLabel = when (status) {
            StreamStatus.STREAMING -> getString(R.string.status_streaming)
            StreamStatus.STARTING -> getString(R.string.status_starting)
            StreamStatus.CONNECTING -> getString(R.string.status_connecting)
            StreamStatus.ERROR -> getString(R.string.status_error)
            else -> getString(R.string.status_not_streaming)
        }

        // When streaming, append uptime to the content (e.g., "Live • 00:01:23")
        val content = if (status == StreamStatus.STREAMING) {
            val uptimeMillis = System.currentTimeMillis() - (streamingStartTime ?: System.currentTimeMillis())
            val uptime = try { formatUptime(uptimeMillis) } catch (_: Throwable) { "" }
            if (uptime.isNotEmpty()) "$statusLabel • $uptime" else statusLabel
        } else statusLabel

        // Determine mute/unmute label and pending intents
        val muteLabel = currentMuteLabel()
        // Show Start button when not streaming and not in a transitional state
        val showStart = status == StreamStatus.NOT_STREAMING
        // Show Stop button when streaming or attempting to connect
        val showStop = status == StreamStatus.STREAMING || 
                      status == StreamStatus.CONNECTING || 
                      status == StreamStatus.STARTING

        // Only read bitrate and FPS when streaming
        val videoEncoderRef = if (status == StreamStatus.STREAMING) {
            (streamer as? io.github.thibaultbee.streampack.core.streamers.single.IVideoSingleStreamer)?.videoEncoder
        } else null
        val videoBitrate = videoEncoderRef?.bitrate
        val fpsText = try {
            videoEncoderRef?.getStats()?.let { s -> "%.1f fps".format(java.util.Locale.US, s.outputFps) }
        } catch (_: Throwable) { null }

        val bitrateText = videoBitrate?.let { b -> if (b >= 1_000_000) String.format(java.util.Locale.US, "%.2f Mbps", b / 1_000_000.0) else String.format(java.util.Locale.US, "%d kb/s", b / 1000) } ?: ""

        val contentWithBitrate = if (status == StreamStatus.STREAMING) {
            val vb = videoBitrate?.let { b -> if (b >= 1_000_000) String.format(java.util.Locale.US, "%.2f Mbps", b / 1_000_000.0) else String.format(java.util.Locale.US, "%d kb/s", b / 1000) } ?: ""
            // content already contains statusLabel when streaming (e.g., "Live • 00:01:23"),
            // so avoid appending the statusLabel again. Just add bitrate and FPS after whatever
            // content we've computed.
            val fpsAppend = fpsText?.let { " • $it" } ?: ""
            "$content • $vb$fpsAppend"
        } else content

        // Avoid duplicating the status label. Use contentWithBitrate directly as the
        // notification's content text; the small status label (statusLabel) is used by
        // the collapsed header where appropriate via NotificationUtils.
        val finalContentText = contentWithBitrate
        
        val notification = customNotificationUtils.createServiceNotification(
            title = title,
            content = finalContentText,
            iconResourceId = notificationIconResourceId,
            showStart = showStart,
            showStop = showStop,
            startPending = startPendingIntent,
            stopPending = stopPendingIntent,
            muteLabel = muteLabel,
            mutePending = mutePendingIntent,
            exitPending = exitPendingIntent,
            openPending = openPendingIntent
        )

        val key = listOf(status.name, isCurrentlyMuted(), content, bitrateText, fpsText ?: "", statusLabel).joinToString("|")
        return Pair(notification, key)
    }

    // Decide the effective status using streamer immediate state when available,
    // otherwise fall back to the service-level status. Default to NOT_STREAMING
    // if neither is available.
    private fun getEffectiveServiceStatus(): StreamStatus {
        return try {
            val svcStatus = _serviceStreamStatus.value
            val reconnecting = _isReconnecting.value
            val streamingNow = streamer.isStreamingFlow.value
            
            // If reconnecting or performing initial remote handshake while recording locally,
            // keep CONNECTING status until remote connects.
            if (reconnecting || _isConnectingRemote.value) {
                return StreamStatus.CONNECTING
            }
            
            // If we're actively streaming, return STREAMING
            if (streamingNow) return StreamStatus.STREAMING
            
            // If not streaming but service status is CONNECTING, STARTING, or ERROR,
            // respect the service status (e.g., during reconnection attempts)
            if (svcStatus == StreamStatus.CONNECTING || 
                svcStatus == StreamStatus.STARTING ||
                svcStatus == StreamStatus.ERROR) {
                return svcStatus
            }
            
            // Otherwise, not streaming and no special status
            return StreamStatus.NOT_STREAMING
        } catch (_: Throwable) {
            _serviceStreamStatus.value
        }
    }

    // Format uptime milliseconds to a human readable H:MM:SS or M:SS string
    private fun formatUptime(ms: Long): String {
        if (ms <= 0) return ""
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds) else String.format(java.util.Locale.US, "%d:%02d", minutes, seconds)
    }


    @RequiresApi(Build.VERSION_CODES.R)
    override fun onStreamingStart() {
        // record start time for uptime display
        streamingStartTime = System.currentTimeMillis()
        
        // Lock stream rotation to current orientation when streaming starts
        // If this is initial start, save the orientation for future reconnections
        // If reconnecting, restore the saved orientation
        Log.i(TAG, "onStreamingStart: lockedStreamRotation = ${if (lockedStreamRotation != null) rotationToString(lockedStreamRotation!!) else "null"}, savedStreamingOrientation = ${if (savedStreamingOrientation != null) rotationToString(savedStreamingOrientation!!) else "null"}")
        
        if (lockedStreamRotation == null) {
            // First time streaming - detect and save the orientation
            // If a fixed orientation is configured, use it; otherwise use the current sensor rotation
            val fixedRotation = cachedStreamOrientation.toSurfaceRotation()
            if (fixedRotation != null) {
                currentRotation = fixedRotation
                Log.i(TAG, "onStreamingStart: INITIAL START - Using fixed orientation setting ${rotationToString(fixedRotation)}")
            } else {
                detectCurrentRotation() // Updates currentRotation variable
            }
            lockedStreamRotation = currentRotation
            savedStreamingOrientation = currentRotation
            Log.i(TAG, "onStreamingStart: INITIAL START - Locked to ${rotationToString(currentRotation)}, saved for reconnection")
        } else if (savedStreamingOrientation != null) {
            // Reconnection - restore the saved orientation
            lockedStreamRotation = savedStreamingOrientation
            Log.i(TAG, "onStreamingStart: RECONNECTION - Restoring saved orientation ${rotationToString(savedStreamingOrientation!!)}")
        } else {
            // Lock exists but no saved orientation (shouldn't happen, but handle it)
            Log.i(TAG, "onStreamingStart: LOCK EXISTS - Maintaining ${rotationToString(lockedStreamRotation!!)} through reconnection")
        }
        
        // Acquire wake locks when streaming starts
        acquireWakeLock()
        acquireNetworkWakeLock()
        
        // Boost process priority for foreground service - use more conservative priority for stability
        try {
            // Use URGENT_AUDIO to prioritize audio capture when streaming in background.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            Log.i(TAG, "Process priority boosted to URGENT_AUDIO for stable background audio")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to boost process priority", e)
        }
        
        // Request system to keep service alive and update service-side status
        try {
            // Use the "open/streaming" notification when starting foreground so the
            // notification immediately reflects that streaming is in progress.
            // Fall back to the create notification if open notification is not provided.
            // Reinforce foreground with CAMERA and MICROPHONE types only.
            // Avoid MEDIA_PROJECTION here for the same reasons as above.
            startForeground(
                1001,
                onOpenNotification() ?: onCreateNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            Log.i(TAG, "Foreground service reinforced with all required service types")
            if (!_isReconnecting.value && !_isConnectingRemote.value) {
                try { _serviceStreamStatus.tryEmit(StreamStatus.STREAMING) } catch (_: Throwable) {}
            } else {
                Log.d(TAG, "onStreamingStart: keeping CONNECTING status while connecting/reconnecting remote")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to maintain foreground service state", e)
            try { _serviceStreamStatus.tryEmit(StreamStatus.ERROR) } catch (_: Throwable) {}
        }
        
        super.onStreamingStart()
    }

    /**
     * Detect the current device rotation using the window manager
     */
    private fun detectCurrentRotation() {
        try {
            // Using WindowManager explicitly is safer in a Service context because 
            // Context.display can throw UnsupportedOperationException if the service 
            // is not explicitly associated with a display.
            @Suppress("DEPRECATION")
            val windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            @Suppress("DEPRECATION")
            val rotation = windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
            
            currentRotation = rotation
            Log.i(TAG, "Detected device rotation: ${rotationToString(rotation)}")
            
        } catch (e: Exception) {
            Log.w(TAG, "Failed to detect device rotation, keeping current: ${rotationToString(currentRotation)}", e)
        }
    }

    /**
     * Acquire wake lock to prevent audio silencing and ensure stable background recording
     */
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock == null) {
            // Use PARTIAL_WAKE_LOCK for better compatibility across Android versions
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "StreamPack::StableBackgroundAudioRecording"
            ).apply {
                acquire() // No timeout - held until manually released
                Log.i(TAG, "Wake lock acquired for stable background audio recording")
            }
        }
    }

    /**
     * Release wake lock
     */
    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
                Log.i(TAG, "Wake lock released")
            }
            wakeLock = null
        }
    }
    
    /**
     * Create a standard notification with default settings.
     * Used by onCreateNotification() and other notification methods.
     * 
     * @param content The notification content text
     * @return Notification object
     */
    private fun createDefaultNotification(content: String): Notification {
        return customNotificationUtils.createServiceNotification(
            title = getString(R.string.service_notification_title),
            content = content,
            iconResourceId = notificationIconResourceId,
            showStart = true,
            showStop = false,
            startPending = startPendingIntent,
            stopPending = stopPendingIntent,
            muteLabel = currentMuteLabel(),
            mutePending = mutePendingIntent,
            exitPending = exitPendingIntent,
            openPending = openPendingIntent
        )
    }
    
    /**
     * Validates that both video and audio sources are configured for the streamer.
     * 
     * @return Pair of (isValid, errorMessage). If valid, errorMessage is null.
     */
    private fun validateSourcesConfigured(): Pair<Boolean, String?> {
        val currentStreamer = streamer
        val videoInput = (currentStreamer as? io.github.thibaultbee.streampack.core.interfaces.IWithVideoSource)?.videoInput
        val audioInput = (currentStreamer as? IWithAudioSource)?.audioInput
        
        val videoSource = videoInput?.sourceFlow?.value
        val audioSource = audioInput?.sourceFlow?.value
        
        return if (videoSource == null || audioSource == null) {
            val errorMsg = "video source=${videoSource != null}, audio source=${audioSource != null}"
            false to errorMsg
        } else {
            Log.d(TAG, "Sources validated - video: ${videoSource.javaClass.simpleName}, audio: ${audioSource.javaClass.simpleName}")
            true to null
        }
    }
    
    /**
     * Acquire network wake lock to prevent network throttling in background
     * Especially important for SRT streaming
     */
    @SuppressLint("WakelockTimeout")
    private fun acquireNetworkWakeLock() {
        if (networkWakeLock == null) {
            networkWakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "LifeStreamer::NetworkUpload"
            ).apply {
                acquire() // No timeout - held until manually released
                Log.i(TAG, "Network wake lock acquired for SRT/RTMP upload")
            }
        }
    }
    
    /**
     * Release network wake lock
     */
    private fun releaseNetworkWakeLock() {
        networkWakeLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
                Log.i(TAG, "Network wake lock released")
            }
            networkWakeLock = null
        }
    }

    /**
     * Handle foreground recovery - called when app returns to foreground
     * This helps restore audio recording that may have been silenced in background
     */
    fun handleForegroundRecovery() {
        // No-op. Audio focus logic removed; keep method for compatibility.
        Log.i(TAG, "handleForegroundRecovery() called - audio focus logic removed")
    }

    /**
     * Required implementation of abstract method
     */
    override suspend fun onExtra(extras: Bundle) {
        // Handle extras if needed
        _serviceReady.value = true
    }

    /**
     * Start streaming using the endpoint configured in DataStore.
     * Mirrors the logic from PreviewViewModel.startStream(): open with timeout and attach regulator if needed.
     */
    private suspend fun cleanupFailedOpen(
        currentStreamer: ISingleStreamer,
        remoteDualEndpoint: DualEndpoint?,
        emptyLocalUri: android.net.Uri?
    ) {
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                if (remoteDualEndpoint != null) remoteDualEndpoint.closeSecond() else currentStreamer.close()
            } catch (_: Throwable) {}
            if (emptyLocalUri?.scheme == "content") {
                try { contentResolver.delete(emptyLocalUri, null, null) } catch (_: Throwable) {}
            }
        }
    }

    private suspend fun startStreamFromConfiguredEndpoint() {
        try {
            // Lock stream rotation BEFORE starting to ensure consistent orientation
            val fixedRotation = cachedStreamOrientation.toSurfaceRotation()
            if (fixedRotation != null) {
                currentRotation = fixedRotation
                Log.i(TAG, "startStreamFromConfiguredEndpoint: Using fixed orientation setting ${rotationToString(fixedRotation)}")
            } else if (savedStreamingOrientation != null) {
                // If we are reconnecting and the setting is AUTO, we must resume in the exact
                // same orientation we started the stream in to avoid glitching the ingest server.
                currentRotation = savedStreamingOrientation!!
                Log.i(TAG, "startStreamFromConfiguredEndpoint: Reconnecting - Restoring saved orientation ${rotationToString(currentRotation)}")
            } else {
                detectCurrentRotation()
            }
            
            // Explicitly tell StreamPack's encoder pipeline about the rotation.
            // lockStreamRotation only updates internal tracking variables; without this
            // call the encoder may use a stale targetRotation (e.g. portrait from split-screen).
            try {
                (streamer as? IWithVideoRotation)?.setTargetRotation(currentRotation)
                Log.i(TAG, "startStreamFromConfiguredEndpoint: Applied target rotation ${rotationToString(currentRotation)} to streamer")
            } catch (t: Throwable) {
                Log.w(TAG, "startStreamFromConfiguredEndpoint: Failed to set target rotation: ${t.message}")
            }
            lockStreamRotation(currentRotation)
            Log.i(TAG, "startStreamFromConfiguredEndpoint: Pre-locked stream rotation to ${rotationToString(currentRotation)}")
            
            // Streamer is guaranteed to be available (lazy initialized)
            val currentStreamer = streamer

            // Check if sources are configured - wait for them to become available
            // Cast to IWithVideoSource and IWithAudioSource to access inputs
            val videoInput = (currentStreamer as? io.github.thibaultbee.streampack.core.interfaces.IWithVideoSource)?.videoInput
            val audioInput = (currentStreamer as? IWithAudioSource)?.audioInput
            
            // Wait up to 3 seconds for sources to be initialized by ViewModel
            val sourcesReady = withTimeoutOrNull(3000) {
                while (videoInput?.sourceFlow?.value == null || audioInput?.sourceFlow?.value == null) {
                    delay(200)
                }
                true
            } ?: false
            
            val hasVideoSource = videoInput?.sourceFlow?.value != null
            val hasAudioSource = audioInput?.sourceFlow?.value != null
            
            Log.i(TAG, "startStreamFromConfiguredEndpoint: Source check after waiting - Video: $hasVideoSource, Audio: $hasAudioSource")
            
            if (!hasVideoSource || !hasAudioSource) {
                // Sources still not available after waiting - this means ViewModel hasn't initialized them
                // This can happen if user clicks Start in notification before opening the app
                val errorMsg = "Sources not initialized - please start from app first"
                Log.w(TAG, errorMsg)
                customNotificationUtils.notify(onErrorNotification(Throwable(errorMsg)) ?: onCreateNotification())
                serviceScope.launch { _criticalErrors.emit(errorMsg) }
                return
            }

            // Pre-flight check: block start if simultaneous recording format is incompatible with encoders
            val compatibilityError = streamConfigurationHelper.validateLocalRecordingCompatibility()
            if (compatibilityError != null) {
                val errorMsg = "Cannot start: $compatibilityError"
                Log.e(TAG, "startStreamFromConfiguredEndpoint: $errorMsg")
                unlockStreamRotation()
                _serviceStreamStatus.tryEmit(StreamStatus.NOT_STREAMING)
                customNotificationUtils.notify(createDefaultNotification(errorMsg))
                serviceScope.launch { _configurationErrors.emit(errorMsg) }
                return
            }

            // Read configured endpoint descriptor
            val descriptor = try {
                storageRepository.createEndpointDescriptor()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read endpoint descriptor from storage: ${e.message}")
                customNotificationUtils.notify(onErrorNotification(Throwable("No endpoint configured")) ?: onCreateNotification())
                return
            }

            // Final validation: Ensure both sources are still configured right before starting stream
            val (sourcesValid, sourceError) = validateSourcesConfigured()
            if (!sourcesValid) {
                val errorMsg = "Cannot start stream: $sourceError"
                Log.e(TAG, "startStreamFromConfiguredEndpoint: $errorMsg")
                customNotificationUtils.notify(onErrorNotification(Throwable(errorMsg)) ?: onCreateNotification())
                serviceScope.launch { _criticalErrors.emit(errorMsg) }
                return
            }
            Log.i(TAG, "startStreamFromConfiguredEndpoint: Final source validation passed")

            Log.i(TAG, "startStreamFromConfiguredEndpoint: opening descriptor $descriptor")
            // Indicate start sequence
            try { _serviceStreamStatus.tryEmit(StreamStatus.STARTING) } catch (_: Throwable) {}

            // If SRTLA mode, start the embedded SRTLA proxy before opening the SRT connection.
            // SrtlaManager.start() is a suspend fun that returns once the listen port is bound.
            // Moblink tunnel activation is handled internally by SrtlaManager.
            val srtlaConfig = storageRepository.srtlaConfigFlow.first()
            if (srtlaConfig != null) {
                if (!hasLocalNetworkPermission()) {
                    val errorMsg = "Cannot start SRTLA: local network permission is required"
                    Log.w(TAG, errorMsg)
                    _serviceStreamStatus.tryEmit(StreamStatus.NOT_STREAMING)
                    customNotificationUtils.notify(onErrorNotification(Throwable(errorMsg)) ?: onCreateNotification())
                    serviceScope.launch { _configurationErrors.emit(errorMsg) }
                    return
                }
                Log.i(TAG, "SRTLA mode: starting embedded SRTLA proxy (${srtlaConfig.receiverHost}:${srtlaConfig.receiverPort})")
                SrtlaManager.start(this, srtlaConfig.receiverHost, srtlaConfig.receiverPort, srtlaConfig.listenPort)
            }

            val dualEndpoint = currentStreamer.endpoint as? DualEndpoint
            val isRemoteDualEndpoint = dualEndpoint != null && !descriptor.type.sinkType.isLocal
            val localRecordingConfig = if (isRemoteDualEndpoint) {
                storageRepository.localRecordingConfigFlow.first()
            } else null

            // Offline-first simultaneous recording: open & start local file immediately, then connect remote
            if (isRemoteDualEndpoint && localRecordingConfig != null) {
                acquireWakeLock()
                acquireNetworkWakeLock()
                setConnectingRemote(true)
                try { _serviceStreamStatus.tryEmit(StreamStatus.CONNECTING) } catch (_: Throwable) {}

                var openedLocalUri: android.net.Uri? = null
                var localOpened = false
                try {
                    val localDescriptor = storageRepository.createLocalRecordingDescriptor(localRecordingConfig)
                    openedLocalUri = localDescriptor.uri
                    withContext(Dispatchers.IO) {
                        currentStreamer.open(localDescriptor)
                    }
                    localOpened = true
                    Log.i(TAG, "startStreamFromConfiguredEndpoint: Local recording opened: ${localDescriptor.uri}")
                } catch (e: Exception) {
                    Log.e(TAG, "startStreamFromConfiguredEndpoint: Failed to open local recording: ${e.message}", e)
                    openedLocalUri?.let { uri ->
                        if (uri.scheme == "content") {
                            try { contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
                        }
                    }
                    serviceScope.launch {
                        _configurationErrors.emit("Could not start local recording: ${e.message}. Continuing live stream without recording.")
                    }
                }

                if (localOpened) {
                    val encodersReady = withTimeoutOrNull(5000) {
                        while ((currentStreamer as? io.github.thibaultbee.streampack.core.streamers.single.IVideoSingleStreamer)?.videoEncoder == null
                            || (currentStreamer as? io.github.thibaultbee.streampack.core.streamers.single.IAudioSingleStreamer)?.audioEncoder == null) {
                            delay(200)
                        }
                        true
                    } ?: false

                    if (!encodersReady) {
                        setConnectingRemote(false)
                        cleanupFailedOpen(currentStreamer, remoteDualEndpoint = null, emptyLocalUri = openedLocalUri)
                        val errorMsg = "Encoders not ready after local open"
                        Log.e(TAG, "startStreamFromConfiguredEndpoint: $errorMsg")
                        serviceScope.launch { _criticalErrors.emit(errorMsg) }
                        return
                    }

                    try {
                        withContext(Dispatchers.IO) {
                            currentStreamer.startStream()
                            streamConfigurationHelper.applyConfiguredVideoBitrate(
                                currentStreamer as? IVideoSingleStreamer,
                                TAG
                            )
                        }
                        Log.i(TAG, "startStreamFromConfiguredEndpoint: Local recording started immediately; connecting remote...")
                    } catch (e: Exception) {
                        setConnectingRemote(false)
                        Log.w(TAG, "Failed to start local recording pipeline: ${e.message}")
                        cleanupFailedOpen(currentStreamer, remoteDualEndpoint = null, emptyLocalUri = openedLocalUri)
                        serviceScope.launch { _criticalErrors.emit("Start failed: ${e.message}") }
                        return
                    }

                    try {
                        withTimeout(10000) {
                            withContext(Dispatchers.IO) {
                                dualEndpoint.openSecond(descriptor)
                            }
                        }
                        withContext(Dispatchers.IO) {
                            dualEndpoint.startStreamSecond()
                        }
                        (currentStreamer as? IVideoSingleStreamer)?.videoEncoder?.requestKeyFrame()
                        streamConfigurationHelper.applySafeInitialBitrate(
                            currentStreamer as? IVideoSingleStreamer,
                            TAG
                        )
                        streamConfigurationHelper.attachBitrateRegulator(
                            currentStreamer as? IVideoSingleStreamer,
                            descriptor.type.sinkType,
                            TAG
                        )
                        setConnectingRemote(false)
                        _serviceStreamStatus.tryEmit(StreamStatus.STREAMING)
                        Log.i(TAG, "startStreamFromConfiguredEndpoint: Simultaneous recording + remote stream active")
                    } catch (e: Exception) {
                        // Leave isConnectingRemote=true until ViewModel's handleDisconnection() sets isReconnecting=true
                        Log.w(TAG, "Remote connect failed while local recording is running: ${e.message}")
                        withContext(NonCancellable) {
                            try { dualEndpoint.closeSecond() } catch (_: Throwable) {}
                        }
                        serviceScope.launch { _criticalErrors.emit("Open failed: ${e.message}") }
                    }
                    return
                } else {
                    setConnectingRemote(false)
                }
            }

            try {
                // Keep device and network awake during initial connect and any retries
                acquireWakeLock()
                acquireNetworkWakeLock()

                // Indicate we're attempting to connect/open
                try { _serviceStreamStatus.tryEmit(StreamStatus.CONNECTING) } catch (_: Throwable) {}
                withTimeout(10000) { // 10s open timeout
                    if (isRemoteDualEndpoint) {
                        dualEndpoint.openSecond(descriptor)
                    } else {
                        currentStreamer.open(descriptor)
                    }
                }
                
                // Wait for encoders to be initialized after open
                // This prevents the race condition where video encoder isn't ready after rapid stop/start
                Log.d(TAG, "startStreamFromConfiguredEndpoint: Waiting for encoders to initialize...")
                val encodersReady = withTimeoutOrNull(5000) {
                    while ((currentStreamer as? io.github.thibaultbee.streampack.core.streamers.single.IVideoSingleStreamer)?.videoEncoder == null 
                           || (currentStreamer as? io.github.thibaultbee.streampack.core.streamers.single.IAudioSingleStreamer)?.audioEncoder == null) {
                        delay(200)
                    }
                    true
                } ?: false
                
                if (!encodersReady) {
                    val videoEncoderExists = (currentStreamer as? io.github.thibaultbee.streampack.core.streamers.single.IVideoSingleStreamer)?.videoEncoder != null
                    val audioEncoderExists = (currentStreamer as? io.github.thibaultbee.streampack.core.streamers.single.IAudioSingleStreamer)?.audioEncoder != null
                    val errorMsg = "Encoders not ready after open (video=$videoEncoderExists, audio=$audioEncoderExists)"
                    Log.e(TAG, "startStreamFromConfiguredEndpoint: $errorMsg")
                    cleanupFailedOpen(
                        currentStreamer,
                        remoteDualEndpoint = if (isRemoteDualEndpoint) dualEndpoint else null,
                        emptyLocalUri = if (!isRemoteDualEndpoint) descriptor.uri else null
                    )
                    customNotificationUtils.notify(onErrorNotification(Throwable(errorMsg)) ?: onCreateNotification())
                    serviceScope.launch { _criticalErrors.emit(errorMsg) }
                    return
                }
                val videoEncoderExists = (currentStreamer as? io.github.thibaultbee.streampack.core.streamers.single.IVideoSingleStreamer)?.videoEncoder != null
                val audioEncoderExists = (currentStreamer as? io.github.thibaultbee.streampack.core.streamers.single.IAudioSingleStreamer)?.audioEncoder != null
                Log.i(TAG, "startStreamFromConfiguredEndpoint: Encoders ready - video=$videoEncoderExists, audio=$audioEncoderExists")
                
            } catch (e: Exception) {
                Log.w(TAG, "Failed to open endpoint descriptor: ${e.message}")
                // Don't set ERROR status - keep CONNECTING so ViewModel can trigger reconnection
                // The ViewModel's critical errors observer will detect this and trigger handleDisconnection
                // Don't call notify(onCreateNotification()) here - let the status observer handle it
                // to avoid overwriting the CONNECTING notification
                // Emit critical error for ViewModel to observe and trigger reconnection
                serviceScope.launch { _criticalErrors.emit("Open failed: ${e.message}") }
                return
            }

            try {
                // We're ready to start streaming
                try { _serviceStreamStatus.tryEmit(StreamStatus.CONNECTING) } catch (_: Throwable) {}
                
                // Protect startStream() from cancellation to prevent camera configuration errors
                // withContext(NonCancellable) {
                    currentStreamer.startStream()
                // }
                
                // Reset video config bitrate to clear any modified bitrate from previous stream's regulator
                // We do this directly on the encoder AFTER startStream() so the codec is in a valid state
                // to receive parameter updates, avoiding StreamPack skipping identical configurations.
                streamConfigurationHelper.applySafeInitialBitrate(
                    currentStreamer as? io.github.thibaultbee.streampack.core.streamers.single.IVideoSingleStreamer,
                    TAG
                )
                
                // Don't set STREAMING immediately - let getEffectiveServiceStatus() 
                // derive it from isStreamingFlow.value to ensure accuracy
                Log.i(TAG, "startStream() called successfully, waiting for isStreamingFlow to confirm")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start stream after open: ${e.message}")
                cleanupFailedOpen(
                    currentStreamer,
                    remoteDualEndpoint = if (isRemoteDualEndpoint) dualEndpoint else null,
                    emptyLocalUri = if (!isRemoteDualEndpoint) descriptor.uri else null
                )
                // Don't set ERROR status - keep CONNECTING so ViewModel can trigger reconnection
                // The ViewModel's critical errors observer will detect this and trigger handleDisconnection
                // Don't call notify(onCreateNotification()) here - let the status observer handle it
                // to avoid overwriting the CONNECTING notification
                // Emit critical error for ViewModel to observe and trigger reconnection
                serviceScope.launch { _criticalErrors.emit("Start failed: ${e.message}") }
                return
            }

            // If SRT or RTMP sink, possibly attach bitrate regulator controller based on stored config
            try {
                streamConfigurationHelper.attachBitrateRegulator(
                    currentStreamer as? IVideoSingleStreamer,
                    descriptor.type.sinkType,
                    TAG
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to attach bitrate regulator: ${e.message}")
            }

            Log.i(TAG, "startStreamFromConfiguredEndpoint: stream started successfully")
            // Notify UI of success via notification / status flow; no dialog needed
            // Keep API surface unchanged for future use
        } catch (e: Exception) {
            Log.w(TAG, "startStreamFromConfiguredEndpoint error: ${e.message}")
        }
    }
    
    /**
     * Custom binder that provides access to both the streamer and the service
     */
    inner class CameraStreamerServiceBinder : Binder() {
        fun getService(): CameraStreamerService = this@CameraStreamerService
        val streamer: ISingleStreamer get() = this@CameraStreamerService.streamer
        // Expose critical error flow to bound clients so the UI can show dialogs
        fun criticalErrors() = this@CameraStreamerService.criticalErrors
        // Expose service status flow to bound clients for UI synchronization
        fun serviceStreamStatus() = this@CameraStreamerService.serviceStreamStatus
        // Expose isMuted flow so UI can reflect mute state changes performed externally
        fun isMutedFlow() = this@CameraStreamerService.isMutedFlow
        // Expose uptime flow so UI can display runtime while streaming
        fun uptimeFlow() = this@CameraStreamerService.uptimeFlow
        // Allow bound clients to set mute centrally in the service
        fun setMuted(isMuted: Boolean) {
            try { Log.d(TAG, "Binder.setMuted called: isMuted=$isMuted") } catch (_: Throwable) {}
            this@CameraStreamerService.setMuted(isMuted)
        }
        // Note: audio passthrough control is intentionally not exposed via Binder
        // to keep the service API surface minimal. Bound clients can call
        // `getService()` and control passthrough via the returned service instance
        // when they hold a direct reference.
        // Expose SCO state flow for UI (delegated to BluetoothAudioManager)
        fun scoStateFlow() = this@CameraStreamerService.bluetoothAudioManager.scoStateFlow
        // Allow bound clients to enable/disable Bluetooth mic policy at runtime
        fun setUseBluetoothMic(enabled: Boolean, skipPassthroughRestart: Boolean = false, forcePassthroughRestart: Boolean = false) {
            try { this@CameraStreamerService.applyBluetoothPolicy(enabled, skipPassthroughRestart, forcePassthroughRestart) } catch (_: Throwable) {}
        }

        fun refreshNotification() {
            try {
                val (notification, _) = buildNotificationForStatus(_serviceStreamStatus.value)
                customNotificationUtils.notify(notification)
            } catch (_: Throwable) {}
        }
    }

    private val customBinder = CameraStreamerServiceBinder()

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return customBinder
    }

    // Helper to read current mute state from the streamer audio source
    private fun isCurrentlyMuted(): Boolean {
        return try {
            (streamer as? IWithAudioSource)?.audioInput?.isMuted ?: false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Trigger Bluetooth mic activation if BT toggle is ON.
     * Called from ViewModel when streaming starts with a camera source.
     */
    fun triggerBluetoothMicActivation() {
        bluetoothAudioManager.onStreamingStarted(streamer)
    }

    /**
     * Recreate an active [BluetoothAudioSource] (e.g. when audio source type settings change
     * while Bluetooth mic is active) while preserving SCO and routing monitors.
     */
    suspend fun recreateBluetoothAudioSourceIfActive(): Boolean {
        return bluetoothAudioManager.recreateBluetoothAudioSourceIfActive(streamer)
    }

    /**
     * Restart audio passthrough if it is currently active or starting, preserving Bluetooth SCO state.
     */
    fun restartAudioPassthroughIfRunning() {
        if (isPassthroughActiveOrStarting()) {
            restartPassthrough(com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.isEnabled())
        }
    }

    /**
     * Apply Bluetooth mic policy at runtime.
     * Delegates to BluetoothAudioManager for all orchestration.
     * If audio passthrough is running, restarts it to switch audio source.
     * 
     * Note: BT mic only applies when using mic-based audio, not MediaProjection.
     * 
     * @param enabled true to enable Bluetooth mic, false to disable
     * @param skipPassthroughRestart true when SYS AUDIO is about to take over — avoids a
     *        passthrough restart race where the service would restart with built-in mic just
     *        before the ViewModel switches the stream source to MediaProjection.
     */
    fun applyBluetoothPolicy(enabled: Boolean, skipPassthroughRestart: Boolean = false, forcePassthroughRestart: Boolean = false) {
        val isStreaming = streamer.isStreamingFlow.value
        val passthroughWasRunning = isPassthroughActiveOrStarting()
        
        // Check if using mic-based audio (not MediaProjection/ExoPlayer) - BT mic only applies to mic-based audio
        val currentAudioSource = (streamer as? IWithAudioSource)?.audioInput?.sourceFlow?.value
        val isMediaProjectionAudio = currentAudioSource is IMediaProjectionSource || currentAudioSource is ExoPlayerAudioSource

        // Attempt SCO only when mic-based audio is actively streaming or capturing (VU meter),
        // so enabling BT while idle/backgrounded doesn't hold the headset in call mode prematurely.
        val audioInput = (streamer as? IWithAudioSource)?.audioInput
        val isAudioActive = isStreaming || audioInput?.isStreamingFlow?.value == true || audioInput?.isCapturingFlow?.value == true
        val effectiveIsStreaming = isAudioActive && !isMediaProjectionAudio
        bluetoothAudioManager.applyPolicy(enabled, streamer, effectiveIsStreaming, sysAudioTransition = skipPassthroughRestart)
        
        if (isStreaming && isMediaProjectionAudio && enabled) {
            Log.i(TAG, "applyBluetoothPolicy: BT toggle ON but using MediaProjection audio - BT mic won't be used for streaming")
        }
        
        // If passthrough is running, restart it to switch between BT and built-in mic.
        // Skip when SYS AUDIO is taking over — it will manage the passthrough itself.
        // Force restart when transitioning from SYS AUDIO to BT — passthrough was stopped
        // by SYS AUDIO so passthroughWasRunning is false, but monitoring should resume.
        if ((passthroughWasRunning || forcePassthroughRestart) && !skipPassthroughRestart) {
            restartPassthrough(enabled)
        }
    }

    private fun restartPassthrough(enabled: Boolean) {
        // Cancel any ongoing start/stop/restart to prevent race conditions
        passthroughStopJob?.cancel()
        passthroughStartJob?.cancel()
        passthroughRestartJob?.cancel()

        passthroughRestartJob = serviceScope.launch(Dispatchers.Default) {
            try {
                Log.i(TAG, "Restarting passthrough for BT state change (enabled=$enabled)")

                // Stop current passthrough - ensure complete cleanup
                audioPassthroughManager.stop()
                _isPassthroughRunning.tryEmit(false)
                Log.i(TAG, "Stopped passthrough, waiting for complete cleanup")

                // Longer wait to ensure AudioRecord is fully released (and policy/disconnect teardown starts)
                delay(500)

                // Start fresh with new BT config, or ensure SCO teardown has finished before opening non-BT AudioRecord
                val scoSuccess = if (enabled) {
                    bluetoothAudioManager.startScoForPassthrough()
                } else {
                    bluetoothAudioManager.ensureScoStopped()
                    false
                }

                // Give Android extra time to fully update audio routing after SCO
                if (scoSuccess) {
                    Log.i(TAG, "SCO established, waiting for audio routing to stabilize")
                    delay(500)
                }

                // Configure passthrough with audio settings
                val audioConfig = storageRepository.audioConfigFlow.first()
                val audioSourceType = storageRepository.audioSourceTypeFlow.first()

                if (audioConfig != null) {
                    val passthroughConfig = com.dimadesu.lifestreamer.audio.AudioPassthroughConfig(
                        sampleRate = audioConfig.sampleRate,
                        channelConfig = audioConfig.channelConfig,
                        audioFormat = audioConfig.byteFormat,
                        audioSourceType = audioSourceType
                    )
                    audioPassthroughManager.setConfig(passthroughConfig)
                    Log.i(TAG, "Passthrough config: ${audioConfig.sampleRate}Hz, source=$audioSourceType")
                }

                // Set preferred device for BT routing (or null for built-in mic)
                val preferredDevice = if (scoSuccess) {
                    com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.getPreferredDevice()
                } else {
                    null
                }
                audioPassthroughManager.setPreferredDevice(preferredDevice)
                Log.i(TAG, "Passthrough preferred device: ${preferredDevice?.productName ?: "built-in"}")

                audioPassthroughManager.start()
                _isPassthroughRunning.tryEmit(true)
                Log.i(TAG, "Audio passthrough restarted after BT state change (using ${if (scoSuccess) "BT mic" else "built-in mic"})")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to restart passthrough after BT state change: ${e.message}", e)
                _isPassthroughRunning.tryEmit(false)
            }
        }
    }

    /**
     * Set mute state centrally in the service. This updates the streamer audio
     * source (if available), emits the `isMuted` flow for observers, and
     * refreshes the notification to reflect the new label.
     */
    fun setMuted(isMuted: Boolean) {
        serviceScope.launch(Dispatchers.Default) {
            try {
                val audio = (streamer as? IWithAudioSource)?.audioInput
                if (audio != null) {
                    audio.isMuted = isMuted
                    try { _isMutedFlow.tryEmit(audio.isMuted) } catch (_: Throwable) {}
                } else {
                    // Still emit desired state so UI can update even if streamer not ready
                    try { _isMutedFlow.tryEmit(isMuted) } catch (_: Throwable) {}
                }

                // Rebuild and post canonical notification for the current effective status
                // notifyForCurrentState will compute the effective status and update lastNotificationKey
                notifyForCurrentState()
            } catch (e: Exception) {
                Log.w(TAG, "setMuted failed: ${e.message}")
            }
        }
    }

    /**
     * Start audio passthrough - monitors microphone input and plays through speakers.
     * Delegates Bluetooth/SCO handling to BluetoothAudioManager.
     * Only uses BT if explicitly enabled via BluetoothAudioConfig.
     */
    fun startAudioPassthrough() {
        passthroughStopJob?.cancel()
        passthroughRestartJob?.cancel()
        passthroughStartJob?.cancel()
        passthroughStartJob = serviceScope.launch(Dispatchers.Default) {
            try {
                // Only try SCO for passthrough if BT is explicitly enabled
                // Check config state to ensure we don't accidentally use BT when toggle is off
                val btEnabled = com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.isEnabled()
                Log.i(TAG, "Starting audio passthrough (BT config enabled: $btEnabled)")
                
                val scoSuccess = if (btEnabled) {
                    bluetoothAudioManager.startScoForPassthrough()
                } else {
                    // Ensure audio mode is NORMAL and communication device / SCO is cleared when not using BT.
                    bluetoothAudioManager.ensureScoStopped()
                    false
                }
                
                // Configure passthrough with audio settings
                val audioConfig = storageRepository.audioConfigFlow.first()
                val audioSourceType = storageRepository.audioSourceTypeFlow.first()
                
                if (audioConfig != null) {
                    val passthroughConfig = com.dimadesu.lifestreamer.audio.AudioPassthroughConfig(
                        sampleRate = audioConfig.sampleRate,
                        channelConfig = audioConfig.channelConfig,
                        audioFormat = audioConfig.byteFormat,
                        audioSourceType = audioSourceType
                    )
                    audioPassthroughManager.setConfig(passthroughConfig)
                    Log.i(TAG, "Audio passthrough config: ${audioConfig.sampleRate}Hz, ${if (audioConfig.channelConfig == android.media.AudioFormat.CHANNEL_IN_STEREO) "STEREO" else "MONO"}, source=$audioSourceType")
                }

                // Set preferred device for BT routing (or null for built-in mic)
                val preferredDevice = if (scoSuccess) {
                    com.dimadesu.lifestreamer.audio.BluetoothAudioConfig.getPreferredDevice()
                } else {
                    null
                }
                audioPassthroughManager.setPreferredDevice(preferredDevice)
                Log.i(TAG, "Passthrough using: ${preferredDevice?.productName ?: "built-in mic"}")
                
                audioPassthroughManager.start()
                _isPassthroughRunning.tryEmit(true)
                Log.i(TAG, "Audio passthrough started")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start audio passthrough: ${e.message}", e)
                _isPassthroughRunning.tryEmit(false)
            }
        }
    }

    /**
     * Stop audio passthrough.
     * Delegates Bluetooth/SCO cleanup to BluetoothAudioManager only if streaming is not using BT.
     */
    fun stopAudioPassthrough() {
        passthroughRestartJob?.cancel()
        passthroughStartJob?.cancel()
        passthroughStopJob?.cancel()
        passthroughStopJob = serviceScope.launch(Dispatchers.Default) {
            try {
                audioPassthroughManager.stop()
                _isPassthroughRunning.tryEmit(false)
                Log.i(TAG, "Audio passthrough stopped")
                
                // Keep SCO active only if the streamer is actively streaming or capturing (VU meter)
                // with a mic-based source, or if passthrough was restarted concurrently.
                bluetoothAudioManager.releaseScoIfIdle(
                    streamer = streamer,
                    isPassthroughRunning = isPassthroughActiveOrStarting(),
                    isReconnecting = _isReconnecting.value
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop audio passthrough: ${e.message}", e)
            }
        }
    }

    /**
     * Update the service stream status. This is typically called from the ViewModel
     * to keep the service's status in sync during reconnection attempts or other
     * state changes that the service might not detect on its own.
     */
    fun updateStreamStatus(status: StreamStatus) {
        try {
            _serviceStreamStatus.tryEmit(status)
            Log.d(TAG, "Service status updated to: $status")
            // Force notification update with new status
            serviceScope.launch {
                notifyForCurrentState()
            }
        } catch (e: Exception) {
            Log.w(TAG, "updateStreamStatus failed: ${e.message}")
        }
    }
    
    /**
     * Mark that user has manually stopped the stream.
     * This prevents automatic reconnection attempts.
     * Called from both UI (via ViewModel) and notification handlers.
     */
    fun markUserStoppedManually() {
        Log.i(TAG, "markUserStoppedManually() called")
        _userStoppedManually.value = true
        _isConnectingRemote.value = false
        // Also cancel any ongoing reconnection
        if (_isReconnecting.value) {
            Log.i(TAG, "Cancelling reconnection due to manual stop")
            _isReconnecting.value = false
            _reconnectionStatusMessage.value = null
            if (streamer.isStreamingFlow.value != true) {
                releaseWakeLock()
                releaseNetworkWakeLock()
            }
        }
    }
    
    /**
     * Clear the manual stop flag when user initiates a new stream start.
     * Called from both UI (via ViewModel) and notification handlers.
     */
    fun clearUserStoppedManually() {
        Log.i(TAG, "clearUserStoppedManually() called")
        _userStoppedManually.value = false
    }
    
    /**
     * Check if we can start streaming.
     * Returns false if cleanup is in progress or user recently stopped manually.
     */
    fun canStartStream(): Boolean {
        if (isCleanupInProgress) {
            Log.w(TAG, "Cannot start - cleanup in progress")
            return false
        }
        return true
    }
    
    /**
     * Begin a reconnection attempt.
     * Returns true if reconnection should proceed, false if it should be skipped.
     */
    fun beginReconnection(reason: String): Boolean {
        if (_userStoppedManually.value) {
            Log.i(TAG, "Skipping reconnection - user stopped manually")
            return false
        }
        if (_isReconnecting.value) {
            Log.d(TAG, "Already reconnecting, skipping duplicate")
            return false
        }
        if (isCleanupInProgress) {
            Log.w(TAG, "Skipping reconnection - cleanup in progress")
            return false
        }
        
        Log.i(TAG, "Beginning reconnection - reason: $reason")
        // Set reconnecting flag FIRST so that when status change triggers observers,
        // getEffectiveServiceStatus() will see reconnecting=true
        _isReconnecting.value = true
        _isConnectingRemote.value = false
        _reconnectionStatusMessage.value = "Could not connect. Reconnecting in 5 seconds"
        // Now set status - this triggers observers which will see reconnecting=true
        _serviceStreamStatus.value = StreamStatus.CONNECTING
        return true
    }

    fun setConnectingRemote(connecting: Boolean) {
        _isConnectingRemote.value = connecting
    }
    
    /**
     * Update reconnection status message for UI display.
     */
    fun setReconnectionMessage(message: String?) {
        _reconnectionStatusMessage.value = message
    }
    
    /**
     * Mark reconnection as complete (successful).
     */
    fun completeReconnection() {
        Log.i(TAG, "Reconnection completed successfully")
        if (streamingStartTime == null) {
            streamingStartTime = System.currentTimeMillis()
        }
        _isReconnecting.value = false
        _reconnectionStatusMessage.value = "Reconnected successfully!"
        _serviceStreamStatus.value = StreamStatus.STREAMING
        
        // Clear success message after 3 seconds
        serviceScope.launch {
            delay(3000)
            if (!_isReconnecting.value) {
                _reconnectionStatusMessage.value = null
            }
        }
    }
    
    /**
     * Cancel reconnection attempt.
     */
    fun cancelReconnection() {
        Log.i(TAG, "Reconnection cancelled")
        // Set flag FIRST before status to avoid intermediate state
        _isReconnecting.value = false
        _isConnectingRemote.value = false
        _reconnectionStatusMessage.value = null
        if (streamer.isStreamingFlow.value != true) {
            releaseWakeLock()
            releaseNetworkWakeLock()
        }
        // Now update status - this will trigger notification observer
        _serviceStreamStatus.value = StreamStatus.NOT_STREAMING
    }
    
    /**
     * Update the stream status. Called by ViewModel to keep Service and notification in sync.
     */
    fun setStreamStatus(status: StreamStatus) {
        Log.d(TAG, "setStreamStatus: $status (isReconnecting=${_isReconnecting.value})")
        _serviceStreamStatus.value = status
    }

    // Helper to compute the localized mute/unmute label based on current audio state
    private fun currentMuteLabel(): String {
        return if (isCurrentlyMuted()) getString(R.string.service_notification_action_unmute) else getString(R.string.service_notification_action_mute)
    }

    override fun onCreateNotification(): Notification {
        return createDefaultNotification(
            content = getString(R.string.service_notification_text_created)
        )
    }

    override fun onOpenNotification(): Notification? {
        return customNotificationUtils.createServiceNotification(
            title = getString(R.string.service_notification_title),
            content = getString(R.string.status_streaming),
            iconResourceId = notificationIconResourceId,
            showStart = false,
            showStop = true,
            startPending = startPendingIntent,
            stopPending = stopPendingIntent,
            muteLabel = currentMuteLabel(),
            mutePending = mutePendingIntent,
            exitPending = exitPendingIntent,
            openPending = openPendingIntent
        )
    }

    override fun onErrorNotification(t: Throwable): Notification? {
        // Use the canonical status string and append the throwable message for details
        val errorMessage = "${getString(R.string.status_error)}: ${t.message ?: "Unknown error"}"
        // Surface critical error to UI if someone is listening
        try {
            serviceScope.launch { _criticalErrors.emit(errorMessage) }
        } catch (_: Throwable) {}
        return customNotificationUtils.createServiceNotification(
            title = getString(R.string.service_notification_title),
            content = errorMessage,
            iconResourceId = notificationIconResourceId,
            showStart = true,
            showStop = false,
            startPending = startPendingIntent,
            stopPending = stopPendingIntent,
            muteLabel = currentMuteLabel(),
            mutePending = mutePendingIntent,
            exitPending = exitPendingIntent,
            openPending = openPendingIntent
        )
    }

    override fun onCloseNotification(): Notification? {
        // Don't show "Not streaming" if we're in reconnection mode
        if (_isReconnecting.value) {
            Log.d(TAG, "onCloseNotification: Suppressing notification during reconnection")
            return null
        }
        
        return customNotificationUtils.createServiceNotification(
            title = getString(R.string.service_notification_title),
            content = getString(R.string.status_not_streaming),
            iconResourceId = notificationIconResourceId,
            showStart = true,
            showStop = false,
            startPending = startPendingIntent,
            stopPending = stopPendingIntent,
            muteLabel = currentMuteLabel(),
            mutePending = mutePendingIntent,
            exitPending = exitPendingIntent,
            openPending = openPendingIntent
        )
    }
}
