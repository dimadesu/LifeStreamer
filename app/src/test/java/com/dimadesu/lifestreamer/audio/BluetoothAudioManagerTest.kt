package com.dimadesu.lifestreamer.audio

import android.media.AudioDeviceInfo
import android.media.AudioManager
import io.github.thibaultbee.streampack.core.elements.sources.IMediaProjectionSource
import io.github.thibaultbee.streampack.core.elements.sources.audio.IAudioSource
import io.github.thibaultbee.streampack.core.interfaces.IWithAudioSource
import io.github.thibaultbee.streampack.core.pipelines.inputs.IAudioInput
import io.github.thibaultbee.streampack.core.streamers.single.ISingleStreamer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

class BluetoothAudioManagerTest {

    private class FakeScoController : ScoController {
        var headsetConnected: Boolean = true
        var scoActive: Boolean = false
        var startResults: ArrayDeque<Boolean> = ArrayDeque()
        var startScoHook: (suspend (Long) -> Unit)? = null
        var stopScoHook: (() -> Unit)? = null

        val startCalls = AtomicInteger(0)
        val stopCalls = AtomicInteger(0)
        val concurrentStarts = AtomicInteger(0)
        val maxConcurrentStarts = AtomicInteger(0)

        override fun detectBtInputDevice(): AudioDeviceInfo? = null

        override fun isHeadsetConnected(): Boolean = headsetConnected

        override fun isScoActive(): Boolean = scoActive

        override suspend fun startScoAndWait(timeoutMs: Long): Boolean {
            val active = concurrentStarts.incrementAndGet()
            maxConcurrentStarts.accumulateAndGet(active, ::maxOf)
            try {
                startCalls.incrementAndGet()
                startScoHook?.invoke(timeoutMs)
                val success = if (startResults.isNotEmpty()) startResults.removeFirst() else true
                if (success) {
                    scoActive = true
                }
                return success
            } finally {
                concurrentStarts.decrementAndGet()
            }
        }

        override fun stopScoQuietly() {
            stopCalls.incrementAndGet()
            val hook = stopScoHook
            if (hook != null) {
                hook.invoke()
            } else {
                scoActive = false
            }
        }
    }

    private data class FakeStreamerHarness(
        val streamer: ISingleStreamer,
        val setAudioSourceFactories: MutableList<IAudioSource.Factory>,
        val sourceFlow: MutableStateFlow<IAudioSource?>
    )

    private fun createFakeStreamer(
        initialSource: IAudioSource? = null,
        isStreaming: Boolean = true,
        isCapturing: Boolean = true,
        onSetAudioSource: ((IAudioSource.Factory) -> Unit)? = null
    ): FakeStreamerHarness {
        val sourceFlow = MutableStateFlow(initialSource)
        val isStreamingFlow = MutableStateFlow(isStreaming)
        val isCapturingFlow = MutableStateFlow(isCapturing)
        val recordedFactories = mutableListOf<IAudioSource.Factory>()

        val audioInput = Proxy.newProxyInstance(
            IAudioInput::class.java.classLoader,
            arrayOf(IAudioInput::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getSourceFlow" -> sourceFlow
                "isStreamingFlow", "getIsStreamingFlow" -> isStreamingFlow
                "isCapturingFlow", "getIsCapturingFlow" -> isCapturingFlow
                else -> null
            }
        } as IAudioInput

        val streamer = Proxy.newProxyInstance(
            ISingleStreamer::class.java.classLoader,
            arrayOf(ISingleStreamer::class.java, IWithAudioSource::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getAudioInput" -> audioInput
                "setAudioSource" -> {
                    val factory = args?.firstOrNull() as? IAudioSource.Factory
                    if (factory != null) {
                        recordedFactories.add(factory)
                        onSetAudioSource?.invoke(factory)
                    }
                    Unit
                }
                else -> null
            }
        } as ISingleStreamer

        return FakeStreamerHarness(streamer, recordedFactories, sourceFlow)
    }

    @Before
    fun setUp() {
        BluetoothAudioConfig.setEnabled(false)
        BluetoothAudioConfig.setPreferredDevice(null)
    }

    @After
    fun tearDown() {
        BluetoothAudioConfig.setEnabled(false)
        BluetoothAudioConfig.setPreferredDevice(null)
    }

    @Test
    fun rapidOffThenOnToggle_cancelsInFlightDisableAndLeavesBtActive() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply { scoActive = true }
        val pauseDisableStep = CompletableDeferred<Unit>()
        val disableReachedDelay = CompletableDeferred<Unit>()
        var clockMs = 0L
        var pausedOnce = false

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms ->
                clockMs += ms
                if (!pausedOnce && ms == 200L && !BluetoothAudioConfig.isEnabled()) {
                    pausedOnce = true
                    disableReachedDelay.complete(Unit)
                    pauseDisableStep.await()
                }
            },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val harness = createFakeStreamer()
        BluetoothAudioConfig.setEnabled(true)

        // Start disable (pauses at Step 1's 200ms delay before stopScoAndResetAudio)
        manager.applyPolicy(enabled = false, streamer = harness.streamer, isStreaming = true)
        disableReachedDelay.await()
        assertEquals(0, fakeSco.stopCalls.get())

        // Rapidly toggle BT back ON before disable finishes
        manager.applyPolicy(enabled = true, streamer = harness.streamer, isStreaming = true)
        pauseDisableStep.complete(Unit)
        yield()

        assertTrue("BT policy should remain enabled after rapid OFF -> ON", BluetoothAudioConfig.isEnabled())
        assertEquals("Cancelled disable must not stop SCO after re-enable", 0, fakeSco.stopCalls.get())
        assertEquals(BluetoothAudioManager.ScoState.USING_BT, manager.scoStateFlow.value)

        scope.cancel()
    }

    @Test
    fun concurrentStreamAndPassthroughScoStart_serializeViaScoMutex() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController()
        val firstStartEntered = CompletableDeferred<Unit>()
        val releaseFirstStart = CompletableDeferred<Unit>()
        var clockMs = 0L

        fakeSco.startScoHook = {
            if (firstStartEntered.complete(Unit)) {
                releaseFirstStart.await()
            }
        }

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val harness = createFakeStreamer()
        BluetoothAudioConfig.setEnabled(true)

        val streamJob = async { manager.attemptScoNegotiationAndSwitch(harness.streamer) }
        firstStartEntered.await()

        val passthroughJob = async { manager.startScoForPassthrough() }
        yield()

        // While first negotiation holds scoMutex, passthrough must wait rather than entering startScoAndWait
        assertEquals(1, fakeSco.startCalls.get())
        assertEquals(1, fakeSco.maxConcurrentStarts.get())

        releaseFirstStart.complete(Unit)
        streamJob.await()
        val passthroughResult = passthroughJob.await()

        assertTrue(passthroughResult)
        assertEquals("No concurrent startScoAndWait calls allowed", 1, fakeSco.maxConcurrentStarts.get())
        assertEquals(
            "Second caller should see SCO already active and skip duplicate negotiation",
            1,
            fakeSco.startCalls.get()
        )
        assertEquals(BluetoothAudioManager.ScoState.USING_BT, manager.scoStateFlow.value)

        scope.cancel()
    }

    @Test
    fun onBtRouteLost_yieldsImmediatelyOnActivePhoneCallAndEmitsPreempted() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply { headsetConnected = true; scoActive = false }
        var clockMs = 0L
        val observedStates = mutableListOf<BluetoothAudioManager.ScoState>()

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { true },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val collector = launch(Dispatchers.Unconfined) {
            manager.scoStateFlow.collect { observedStates.add(it) }
        }

        BluetoothAudioConfig.setEnabled(true)
        manager.onBtRouteLost(streamerInstance = null, preemptedByNonBt = false, reason = "phone call")
        yield()

        assertFalse(BluetoothAudioConfig.isEnabled())
        assertEquals("Should not try to reclaim SCO during active phone call", 0, fakeSco.startCalls.get())
        assertTrue(
            "Expected PREEMPTED state to be emitted, got $observedStates",
            observedStates.contains(BluetoothAudioManager.ScoState.PREEMPTED)
        )
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        collector.cancel()
        scope.cancel()
    }

    @Test
    fun onBtRouteLost_emitsDisconnectedImmediatelyWhenHeadsetRemoved() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply { headsetConnected = false; scoActive = false }
        var clockMs = 0L
        val observedStates = mutableListOf<BluetoothAudioManager.ScoState>()

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val collector = launch(Dispatchers.Unconfined) {
            manager.scoStateFlow.collect { observedStates.add(it) }
        }

        BluetoothAudioConfig.setEnabled(true)
        manager.onBtRouteLost(streamerInstance = null, preemptedByNonBt = false, reason = "headset off")
        yield()

        assertFalse(BluetoothAudioConfig.isEnabled())
        assertEquals("Should not retry SCO when headset is physically gone", 0, fakeSco.startCalls.get())
        assertTrue(
            "Expected DISCONNECTED state to be emitted, got $observedStates",
            observedStates.contains(BluetoothAudioManager.ScoState.DISCONNECTED)
        )
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        collector.cancel()
        scope.cancel()
    }

    @Test
    fun onBtRouteLost_reclaimsRouteOnTransientLossAndInvokesCallback() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply {
            headsetConnected = true
            scoActive = false
            startResults = ArrayDeque(listOf(false, true))
        }
        var clockMs = 0L
        var reclaimedCallbacks = 0

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )
        manager.onBtRouteReclaimed = { reclaimedCallbacks++ }

        BluetoothAudioConfig.setEnabled(true)
        manager.onBtRouteLost(streamerInstance = null, preemptedByNonBt = true, reason = "USB hotplug")
        yield()

        assertTrue(BluetoothAudioConfig.isEnabled())
        assertEquals(2, fakeSco.startCalls.get())
        assertEquals(1, reclaimedCallbacks)
        assertEquals(BluetoothAudioManager.ScoState.USING_BT, manager.scoStateFlow.value)

        scope.cancel()
    }

    @Test
    fun onBtRouteLost_revertsToPreemptedAfterExhaustingRetries() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply {
            headsetConnected = true
            scoActive = false
            startResults = ArrayDeque(listOf(false, false, false))
        }
        var clockMs = 0L
        val observedStates = mutableListOf<BluetoothAudioManager.ScoState>()

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val collector = launch(Dispatchers.Unconfined) {
            manager.scoStateFlow.collect { observedStates.add(it) }
        }

        BluetoothAudioConfig.setEnabled(true)
        manager.onBtRouteLost(streamerInstance = null, preemptedByNonBt = true, reason = "USB hotplug")
        yield()

        assertEquals(3, fakeSco.startCalls.get())
        assertFalse(BluetoothAudioConfig.isEnabled())
        assertTrue(
            "Expected PREEMPTED after exhausting retries, got $observedStates",
            observedStates.contains(BluetoothAudioManager.ScoState.PREEMPTED)
        )
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        collector.cancel()
        scope.cancel()
    }

    @Test
    fun releaseScoIfIdle_stopsScoWhileKeepingPolicyEnabled_andPreservesWhenActive() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply { scoActive = true }
        val modesSet = mutableListOf<Int>()

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = {},
            isPhoneCallActiveFn = { false },
            setAudioModeFn = { modesSet.add(it) },
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        BluetoothAudioConfig.setEnabled(true)

        // Passthrough running -> must keep SCO active
        manager.releaseScoIfIdle(streamer = null, isPassthroughRunning = true, isReconnecting = false)
        assertTrue(fakeSco.scoActive)
        assertEquals(0, fakeSco.stopCalls.get())

        // Reconnecting -> must keep SCO active
        manager.releaseScoIfIdle(streamer = null, isPassthroughRunning = false, isReconnecting = true)
        assertTrue(fakeSco.scoActive)
        assertEquals(0, fakeSco.stopCalls.get())

        // Idle -> must stop SCO and reset mode, while preserving user's BT toggle ON
        manager.releaseScoIfIdle(streamer = null, isPassthroughRunning = false, isReconnecting = false)
        assertFalse(fakeSco.scoActive)
        assertEquals(1, fakeSco.stopCalls.get())
        assertTrue(modesSet.contains(AudioManager.MODE_NORMAL))
        assertTrue("User BT policy must stay enabled after idle release", BluetoothAudioConfig.isEnabled())
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        scope.cancel()
    }

    @Test
    fun applyPolicyDisable_withSysAudioTransition_skipsMicSourceSwitchButStopsSco() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply { scoActive = true }
        val modesSet = mutableListOf<Int>()

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = {},
            isPhoneCallActiveFn = { false },
            setAudioModeFn = { modesSet.add(it) },
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val harness = createFakeStreamer()
        BluetoothAudioConfig.setEnabled(true)

        manager.applyPolicy(
            enabled = false,
            streamer = harness.streamer,
            isStreaming = true,
            sysAudioTransition = true
        )
        yield()

        assertFalse(BluetoothAudioConfig.isEnabled())
        assertTrue(
            "SYS AUDIO transition must not call setAudioSource() and race with MediaProjection",
            harness.setAudioSourceFactories.isEmpty()
        )
        assertEquals(1, fakeSco.stopCalls.get())
        assertTrue(modesSet.contains(AudioManager.MODE_NORMAL))
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        scope.cancel()
    }

    @Test
    fun handleDeviceDisconnect_whenStreamingWithoutPassthrough_stopsScoResetsModeAndRecreatesMicSource() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply {
            headsetConnected = true
            scoActive = true
        }
        val modesSet = mutableListOf<Int>()
        val observedStates = mutableListOf<BluetoothAudioManager.ScoState>()
        var clockMs = 0L

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = { modesSet.add(it) },
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val dummyMicSource = Proxy.newProxyInstance(
            IAudioSource::class.java.classLoader,
            arrayOf(IAudioSource::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DummyMicSource"
                else -> null
            }
        } as IAudioSource
        val harness = createFakeStreamer(initialSource = dummyMicSource)

        val collector = launch(Dispatchers.Unconfined) {
            manager.scoStateFlow.collect { observedStates.add(it) }
        }

        // Establish active BT streaming session
        BluetoothAudioConfig.setEnabled(true)
        manager.attemptScoNegotiationAndSwitch(harness.streamer)
        assertEquals(BluetoothAudioManager.ScoState.USING_BT, manager.scoStateFlow.value)
        harness.setAudioSourceFactories.clear()
        modesSet.clear()

        // Headset is removed and AudioDeviceCallback fires before SCO disconnect broadcast
        fakeSco.headsetConnected = false
        manager.handleDeviceDisconnect()
        yield()

        assertFalse(BluetoothAudioConfig.isEnabled())
        assertEquals("SCO must be stopped when headset disappears", 1, fakeSco.stopCalls.get())
        assertTrue("AudioManager.mode must be reset to MODE_NORMAL", modesSet.contains(AudioManager.MODE_NORMAL))
        assertTrue(
            "Streamer must revert to ConditionalAudioSourceFactory",
            harness.setAudioSourceFactories.any { it is ConditionalAudioSourceFactory }
        )
        assertTrue(
            "Expected DISCONNECTED state to be emitted, got $observedStates",
            observedStates.contains(BluetoothAudioManager.ScoState.DISCONNECTED)
        )
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        collector.cancel()
        scope.cancel()
    }

    @Test
    fun startScoFailure_restoresNormalAudioModeForStreamAndPassthrough() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply {
            headsetConnected = true
            scoActive = false
            startResults = ArrayDeque(listOf(false, false))
        }
        val modesSet = mutableListOf<Int>()
        var clockMs = 0L

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = { modesSet.add(it) },
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val harness = createFakeStreamer()

        // 1) Streaming negotiation failure
        BluetoothAudioConfig.setEnabled(true)
        manager.attemptScoNegotiationAndSwitch(harness.streamer)
        yield()

        assertFalse(BluetoothAudioConfig.isEnabled())
        assertEquals(1, fakeSco.stopCalls.get())
        assertEquals(listOf(AudioManager.MODE_NORMAL), modesSet)

        // 2) Passthrough negotiation failure
        modesSet.clear()
        BluetoothAudioConfig.setEnabled(true)
        val passthroughOk = manager.startScoForPassthrough()
        yield()

        assertFalse(passthroughOk)
        assertFalse(BluetoothAudioConfig.isEnabled())
        assertEquals(2, fakeSco.stopCalls.get())
        assertEquals(listOf(AudioManager.MODE_NORMAL), modesSet)

        scope.cancel()
    }

    @Test
    fun cancellingDisconnectJobBeforeStart_doesNotLeaveIsHandlingDisconnectStuck() = runBlocking {
        val queuedTasks = ArrayDeque<Runnable>()
        val manualDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queuedTasks.addLast(block)
            }
        }
        fun drainQueue() {
            while (queuedTasks.isNotEmpty()) {
                queuedTasks.removeFirst().run()
            }
        }

        val scope = CoroutineScope(SupervisorJob() + manualDispatcher)
        val fakeSco = FakeScoController().apply {
            headsetConnected = false
            scoActive = false
        }
        var clockMs = 0L

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = manualDispatcher
        )

        val harness = createFakeStreamer()

        // Trigger disconnect via onBtRouteLost: first queued task runs onBtRouteLost -> handleScoDisconnect,
        // which sets isHandlingDisconnect = true and enqueues disconnectJob without running it yet.
        BluetoothAudioConfig.setEnabled(true)
        manager.onBtRouteLost(harness.streamer, preemptedByNonBt = false, reason = "headset off")
        assertTrue(queuedTasks.isNotEmpty())
        queuedTasks.removeFirst().run() // runs onBtRouteLost -> queues disconnectJob

        // Before disconnectJob executes, user rapidly re-enables BT mic (cancelling disconnectJob before start)
        fakeSco.headsetConnected = true
        manager.applyPolicy(enabled = true, streamer = harness.streamer, isStreaming = true)
        drainQueue()

        assertTrue(BluetoothAudioConfig.isEnabled())
        assertEquals(BluetoothAudioManager.ScoState.USING_BT, manager.scoStateFlow.value)

        // Now verify subsequent route loss is still handled (isHandlingDisconnect was NOT stuck true)
        fakeSco.headsetConnected = false
        fakeSco.scoActive = false
        manager.onBtRouteLost(harness.streamer, preemptedByNonBt = false, reason = "second disconnect")
        drainQueue()

        assertFalse("Subsequent disconnect must be processed", BluetoothAudioConfig.isEnabled())
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        scope.cancel()
    }

    @Test
    fun attemptScoNegotiation_abortsIfNonMicSourceActivatesDuringNegotiation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController()
        val modesSet = mutableListOf<Int>()
        var clockMs = 0L

        val mediaProjectionAudioSource = Proxy.newProxyInstance(
            IAudioSource::class.java.classLoader,
            arrayOf(IAudioSource::class.java, IMediaProjectionSource::class.java)
        ) { _, _, _ -> null } as IAudioSource

        val harness = createFakeStreamer()

        // Simulate switching to a non-mic audio source while startScoAndWait() is in flight
        fakeSco.startScoHook = {
            harness.sourceFlow.value = mediaProjectionAudioSource
        }

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = { modesSet.add(it) },
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        BluetoothAudioConfig.setEnabled(true)
        manager.attemptScoNegotiationAndSwitch(harness.streamer)

        assertTrue(
            "Must not overwrite non-mic source with BluetoothAudioSourceFactory",
            harness.setAudioSourceFactories.isEmpty()
        )
        assertEquals("SCO must be stopped when aborting for non-mic source", 1, fakeSco.stopCalls.get())
        assertTrue(modesSet.contains(AudioManager.MODE_NORMAL))
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        scope.cancel()
    }

    @Test
    fun releaseScoIfIdle_waitsForInFlightPassthroughScoNegotiationViaScoMutex() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController()
        val startEntered = CompletableDeferred<Unit>()
        val allowStartToFinish = CompletableDeferred<Unit>()
        var clockMs = 0L

        fakeSco.startScoHook = {
            startEntered.complete(Unit)
            allowStartToFinish.await()
        }

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        BluetoothAudioConfig.setEnabled(true)

        val passthroughJob = async { manager.startScoForPassthrough() }
        startEntered.await()

        // Concurrent idle release must wait on scoMutex rather than stopping SCO mid-negotiation
        val releaseJob = launch {
            manager.releaseScoIfIdle(streamer = null, isPassthroughRunning = false, isReconnecting = false)
        }
        yield()
        assertEquals("releaseScoIfIdle must not stop SCO while startScoForPassthrough holds scoMutex", 0, fakeSco.stopCalls.get())

        allowStartToFinish.complete(Unit)
        assertTrue(passthroughJob.await())
        releaseJob.join()
        assertEquals(1, fakeSco.stopCalls.get())

        scope.cancel()
    }

    @Test
    fun releaseScoIfIdle_preservesScoForActiveMicSource_andReleasesForNonMicSource() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply { scoActive = true }

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = {},
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val dummyMicSource = Proxy.newProxyInstance(
            IAudioSource::class.java.classLoader,
            arrayOf(IAudioSource::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DummyMicSource"
                else -> null
            }
        } as IAudioSource

        val mediaProjectionAudioSource = Proxy.newProxyInstance(
            IAudioSource::class.java.classLoader,
            arrayOf(IAudioSource::class.java, IMediaProjectionSource::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DummyMediaProjectionAudioSource"
                else -> null
            }
        } as IAudioSource

        val harness = createFakeStreamer(initialSource = dummyMicSource, isStreaming = true, isCapturing = false)
        BluetoothAudioConfig.setEnabled(true)

        // Active mic-based stream (before BluetoothAudioSource is swapped in) -> must keep SCO
        manager.releaseScoIfIdle(streamer = harness.streamer, isPassthroughRunning = false, isReconnecting = false)
        assertTrue(fakeSco.scoActive)
        assertEquals(0, fakeSco.stopCalls.get())

        // Non-mic (MediaProjection) source streaming -> must release SCO while keeping BT policy enabled
        harness.sourceFlow.value = mediaProjectionAudioSource
        manager.releaseScoIfIdle(streamer = harness.streamer, isPassthroughRunning = false, isReconnecting = false)
        assertFalse(fakeSco.scoActive)
        assertEquals(1, fakeSco.stopCalls.get())
        assertTrue(BluetoothAudioConfig.isEnabled())

        scope.cancel()
    }

    @Test
    fun onBtRouteLost_duplicateTriggerDuringConfirmationWindow_doesNotResetRetryBudget() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply {
            headsetConnected = true
            scoActive = false
            startResults = ArrayDeque(listOf(true, true, true, true, true))
        }
        var clockMs = 0L
        val observedStates = mutableListOf<BluetoothAudioManager.ScoState>()
        lateinit var manager: BluetoothAudioManager

        manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms ->
                clockMs += ms
                if (ms == 350L) {
                    // Simulate route dropping again during the 350ms confirmation window
                    // and firing a duplicate onBtRouteLost callback.
                    fakeSco.scoActive = false
                    manager.onBtRouteLost(
                        streamerInstance = null,
                        preemptedByNonBt = true,
                        reason = "duplicate drop during confirm"
                    )
                }
            },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val collector = launch(Dispatchers.Unconfined) {
            manager.scoStateFlow.collect { observedStates.add(it) }
        }

        BluetoothAudioConfig.setEnabled(true)
        manager.onBtRouteLost(streamerInstance = null, preemptedByNonBt = true, reason = "initial drop")
        yield()

        assertEquals("Retry loop must remain bounded to 3 attempts", 3, fakeSco.startCalls.get())
        assertFalse(BluetoothAudioConfig.isEnabled())
        assertTrue(
            "Expected PREEMPTED after exhausting 3 retries, got $observedStates",
            observedStates.contains(BluetoothAudioManager.ScoState.PREEMPTED)
        )
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        collector.cancel()
        scope.cancel()
    }

    @Test
    fun ensureScoStopped_serializesViaScoMutex_andSkipsStopWhenPolicyEnabled() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController()
        val startEntered = CompletableDeferred<Unit>()
        val allowStartToFinish = CompletableDeferred<Unit>()
        val modesSet = mutableListOf<Int>()
        var clockMs = 0L

        fakeSco.startScoHook = {
            startEntered.complete(Unit)
            allowStartToFinish.await()
        }

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = { modesSet.add(it) },
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val harness = createFakeStreamer()
        BluetoothAudioConfig.setEnabled(true)

        val negotiateJob = async { manager.attemptScoNegotiationAndSwitch(harness.streamer) }
        startEntered.await()

        // Concurrent ensureScoStopped must wait on scoMutex and NOT tear down SCO while policy is enabled
        val stopJob = launch { manager.ensureScoStopped() }
        yield()
        assertEquals(0, fakeSco.stopCalls.get())

        allowStartToFinish.complete(Unit)
        negotiateJob.await()
        stopJob.join()
        assertEquals("ensureScoStopped must not stop SCO while BT policy is enabled", 0, fakeSco.stopCalls.get())
        assertTrue(fakeSco.scoActive)

        // Once policy is disabled, ensureScoStopped stops SCO and restores MODE_NORMAL
        BluetoothAudioConfig.setEnabled(false)
        manager.ensureScoStopped()
        assertEquals(1, fakeSco.stopCalls.get())
        assertFalse(fakeSco.scoActive)
        assertEquals(listOf(AudioManager.MODE_NORMAL), modesSet)

        scope.cancel()
    }

    @Test
    fun recreateBluetoothAudioSourceIfActive_recreatesOnlyWhenEnabledAndBluetoothSourceActive() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeSco = FakeScoController().apply { scoActive = true }

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = {},
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val btSource = BluetoothAudioSource(
            context = android.content.ContextWrapper(null),
            preferredDevice = null
        )
        val dummyMicSource = Proxy.newProxyInstance(
            IAudioSource::class.java.classLoader,
            arrayOf(IAudioSource::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DummyMicSource"
                else -> null
            }
        } as IAudioSource

        val harness = createFakeStreamer(initialSource = btSource)

        // Disabled policy -> must not recreate
        BluetoothAudioConfig.setEnabled(false)
        assertFalse(manager.recreateBluetoothAudioSourceIfActive(harness.streamer))
        assertTrue(harness.setAudioSourceFactories.isEmpty())

        // Enabled policy with non-Bluetooth source -> must not recreate
        BluetoothAudioConfig.setEnabled(true)
        harness.sourceFlow.value = dummyMicSource
        assertFalse(manager.recreateBluetoothAudioSourceIfActive(harness.streamer))
        assertTrue(harness.setAudioSourceFactories.isEmpty())

        // Enabled policy with active BluetoothAudioSource -> must recreate with forceRecreate=true
        harness.sourceFlow.value = btSource
        assertTrue(manager.recreateBluetoothAudioSourceIfActive(harness.streamer))
        assertEquals(1, harness.setAudioSourceFactories.size)
        val factory = harness.setAudioSourceFactories.single()
        assertTrue(factory is BluetoothAudioSourceFactory)
        assertFalse("Factory must force recreation even when source is BluetoothAudioSource", factory.isSourceEquals(btSource))

        scope.cancel()
    }

    @Test
    fun applyPolicyDisable_waitsForAsyncScoTeardownBeforeFinalMicRecreation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val events = mutableListOf<String>()
        var clockMs = 0L
        var stopInitiatedAtMs: Long? = null

        val fakeSco = FakeScoController().apply {
            scoActive = true
            stopScoHook = {
                events.add("stopScoQuietly")
                if (stopInitiatedAtMs == null) {
                    stopInitiatedAtMs = clockMs
                }
                // Simulate async platform SCO teardown taking 600ms (longer than old 300ms delay)
            }
        }

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms ->
                clockMs += ms
                val stopAt = stopInitiatedAtMs
                if (stopAt != null && clockMs - stopAt >= 600L) {
                    fakeSco.scoActive = false
                }
            },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = { mode ->
                if (mode == AudioManager.MODE_NORMAL) {
                    events.add("modeNormal")
                }
            },
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val scoStatesAtSetSource = mutableListOf<Boolean>()
        val harness = createFakeStreamer(onSetAudioSource = {
            events.add("setAudioSource")
            scoStatesAtSetSource.add(fakeSco.scoActive)
        })

        BluetoothAudioConfig.setEnabled(true)
        manager.applyPolicy(enabled = false, streamer = harness.streamer, isStreaming = true)
        yield()

        assertFalse(BluetoothAudioConfig.isEnabled())
        assertFalse(fakeSco.scoActive)
        assertEquals(2, harness.setAudioSourceFactories.size)
        assertTrue(harness.setAudioSourceFactories.all { it is ConditionalAudioSourceFactory })
        assertEquals(
            "Step 1 runs while SCO active, Step 3 must wait until SCO is inactive",
            listOf(true, false),
            scoStatesAtSetSource
        )
        val modeIdx = events.indexOf("modeNormal")
        val stopIdx = events.indexOf("stopScoQuietly")
        assertTrue("MODE_NORMAL must be set before stopScoQuietly (events=$events)", modeIdx in 0 until stopIdx)
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        scope.cancel()
    }

    @Test
    fun applyPolicyDisable_nudgesStopScoAgainWhenScoStaysActivePastHalfTimeout() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var clockMs = 0L

        val fakeSco = FakeScoController().apply {
            scoActive = true
        }
        fakeSco.stopScoHook = {
            if (fakeSco.stopCalls.get() >= 2) {
                fakeSco.scoActive = false
            }
        }

        val manager = BluetoothAudioManager(
            context = null,
            scope = scope,
            scoOrchestrator = fakeSco,
            delayFn = { ms -> clockMs += ms },
            nowMsFn = { clockMs },
            isPhoneCallActiveFn = { false },
            setAudioModeFn = {},
            registerPlatformListeners = false,
            dispatcher = Dispatchers.Unconfined
        )

        val scoStatesAtSetSource = mutableListOf<Boolean>()
        val harness = createFakeStreamer(onSetAudioSource = {
            scoStatesAtSetSource.add(fakeSco.scoActive)
        })

        BluetoothAudioConfig.setEnabled(true)
        manager.applyPolicy(enabled = false, streamer = harness.streamer, isStreaming = true)
        yield()

        assertEquals("Expected initial stop + half-timeout nudge", 2, fakeSco.stopCalls.get())
        assertFalse(fakeSco.scoActive)
        assertEquals(listOf(true, false), scoStatesAtSetSource)
        assertEquals(BluetoothAudioManager.ScoState.IDLE, manager.scoStateFlow.value)

        scope.cancel()
    }

    @Test
    fun selectPreferredNonBtInput_excludesBtAndPrioritizesUsbThenWiredThenBuiltIn() {
        data class FakeInput(val id: String, val type: Int, val isSource: Boolean, val address: String? = null)

        val btSco = FakeInput("bt-sco", AudioDeviceInfo.TYPE_BLUETOOTH_SCO, true)
        val btLe = FakeInput("bt-le", AudioDeviceInfo.TYPE_BLE_HEADSET, true)
        val btSinkOnly = FakeInput("usb-sink", AudioDeviceInfo.TYPE_USB_DEVICE, false)
        val builtInTop = FakeInput("mic-top", AudioDeviceInfo.TYPE_BUILTIN_MIC, true, "top")
        val builtInBottom = FakeInput("mic-bottom", AudioDeviceInfo.TYPE_BUILTIN_MIC, true, "bottom")
        val wired = FakeInput("wired", AudioDeviceInfo.TYPE_WIRED_HEADSET, true)
        val usb1 = FakeInput("usb-1", AudioDeviceInfo.TYPE_USB_DEVICE, true)
        val usb2 = FakeInput("usb-2", AudioDeviceInfo.TYPE_USB_HEADSET, true)

        fun pick(list: List<FakeInput>): FakeInput? = ScoOrchestrator.selectPreferredNonBtInput(
            devices = list,
            typeOf = { it.type },
            isSourceOf = { it.isSource },
            addressOf = { it.address }
        )

        // Only BT inputs -> returns null
        assertEquals(null, pick(listOf(btSco, btLe, btSinkOnly)))

        // Built-in mics + BT -> skips BT and prefers bottom mic
        assertEquals(builtInBottom, pick(listOf(btSco, btLe, builtInTop, builtInBottom)))

        // Wired + built-in + BT -> prefers wired
        assertEquals(wired, pick(listOf(btLe, builtInBottom, wired)))

        // USB + wired + built-in + BT -> prefers last connected USB source
        assertEquals(usb2, pick(listOf(btSco, btLe, builtInBottom, wired, usb1, usb2, btSinkOnly)))
    }
}
