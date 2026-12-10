package io.github.anyims.media

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import io.github.anyims.ike.IkeCrypto
import io.github.anyims.tunnel.EspTunnel
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin real-time RTP audio engine for Android ImsService VoWiFi calls.
 *
 * Crucial integration rules vs standalone VoIP apps:
 * - Does NOT call `AudioManager.setMode(...)` or `AudioManager.setCommunicationDevice(...)`,
 *   because Android Telecom (`system_server`) owns `MODE_IN_COMMUNICATION` and Dialer UI route
 *   selection via `MmTelFeature.setCallAudioHandler(AUDIO_HANDLER_ANDROID)`. Calling those APIs
 *   from AnyIMS would steal `mAudioModeOwner` from Telecom and break Dialer route buttons.
 * - Actively observes Telecom's authoritative communication route (`OnCommunicationDeviceChangedListener`,
 *   `OnModeChangedListener`, `AudioDeviceCallback`, `ACTION_SCO_AUDIO_STATE_UPDATED`) and binds
 *   both `AudioTrack` (sink) and `AudioRecord` (paired source) via `setPreferredDevice(...)`.
 * - Uses `AudioTrack.PERFORMANCE_MODE_NONE` (not `PERFORMANCE_MODE_LOW_LATENCY` / `FAST`) with
 *   `USAGE_VOICE_COMMUNICATION` so `AudioPolicyManager` selects `voip_rx`/communication outputs
 *   compatible with Bluetooth HFP/SCO, LE Audio, Hearing Aids, wired/USB headsets, earpiece, and speaker.
 * - Recovers seamlessly from `ERROR_DEAD_OBJECT` and mode/route mismatches during mid-call switches.
 */
class RtpAudioEngine(
    private val tunnel: EspTunnel,
    private val localRtpPort: Int,
    private val log: (String) -> Unit,
    appContext: Context? = null
) : Closeable {

    companion object {
        private const val ROUTE_SETTLE_VERIFY_DELAY_MS = 450L
        private const val REBUILD_COOLDOWN_MS = 300L
        private const val COOLDOWN_RETRY_MARGIN_MS = 50L
        private const val MAX_MISMATCH_REBUILDS_PER_ROUTE = 2
    }

    private val context: Context? = appContext?.applicationContext
    private val audioManager: AudioManager? =
        context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val held = AtomicBoolean(false)

    @Volatile private var remoteIp: InetAddress? = null
    @Volatile private var remotePort: Int = -1
    @Volatile private var codec: SdpCodec.CodecChoice? = null
    @Volatile private var onFirstRtpReceived: (() -> Unit)? = null
    private val firstRtpNotified = AtomicBoolean(false)

    private val jitterBuffer = RtpCodecUtils.RtpJitterBuffer()
    private val rtpSeq = AtomicInteger(IkeCrypto.random.nextInt(30000))
    private val rtpSsrc = IkeCrypto.random.nextInt()
    @Volatile private var rtpTimestamp: Long = IkeCrypto.random.nextInt(0x1FFFFFFF).toLong()
    private val sendLock = Any()

    private var txThread: Thread? = null
    private var rxThread: Thread? = null

    // Strict lock hierarchy: this -> routeStateLock -> {routeMonitorLock, trackLifecycleLock, recorderLifecycleLock}
    // (leaf locks never acquire each other, routeStateLock, or this; never held across blocking read()/write()).
    private val routeMonitorLock = Any()
    private val routeStateLock = Any()
    private val trackLifecycleLock = Any()
    private val recorderLifecycleLock = Any()
    private var routeThread: HandlerThread? = null
    private var routeHandler: Handler? = null
    private var commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var modeChangedListener: AudioManager.OnModeChangedListener? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var scoStateReceiver: BroadcastReceiver? = null
    private var verifyRoutingRunnable: Runnable? = null

    private var trackerState = CallAudioRoutePolicy.RouteTrackerState()
    private var lastObservedScoState: Int = CallAudioRoutePolicy.SCO_AUDIO_STATE_UNKNOWN
    private var lastLoggedRouteSummary: String = ""
    private var lastTrackMismatchRouteKey: String = ""
    private var trackMismatchRebuildCount: Int = 0
    private var lastRecordMismatchRouteKey: String = ""
    private var recordMismatchRebuildCount: Int = 0

    // Volatile snapshots shared between routeHandler and RX/TX audio threads
    @Volatile private var currentResolvedRoute = CallAudioRoutePolicy.ResolvedCallAudioRoute(
        category = CallAudioRoutePolicy.CallRouteCategory.SYSTEM_DEFAULT,
        preferredOutputId = null,
        preferredInputId = null,
        reason = "init"
    )
    @Volatile private var desiredOutputDevice: AudioDeviceInfo? = null
    @Volatile private var desiredInputDevice: AudioDeviceInfo? = null

    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var activeTrackOpenedMode: Int = CallAudioRoutePolicy.MODE_NORMAL
    @Volatile private var activeRecorder: AudioRecord? = null
    @Volatile private var activeRecorderOpenedMode: Int = CallAudioRoutePolicy.MODE_NORMAL

    private val trackRebuildRequested = AtomicBoolean(false)
    private val recorderRebuildRequested = AtomicBoolean(false)
    private val lastTrackRebuildMs = AtomicLong(0L)
    private val lastRecorderRebuildMs = AtomicLong(0L)

    private class TrackHolder(
        val track: AudioTrack,
        val routingListener: AudioRouting.OnRoutingChangedListener?
    )

    private class RecorderHolder(
        val recorder: AudioRecord,
        val aec: AcousticEchoCanceler?,
        val ns: NoiseSuppressor?,
        val routingListener: AudioRouting.OnRoutingChangedListener?
    )

    fun setMuted(mute: Boolean) {
        muted.set(mute)
    }

    fun isMuted(): Boolean = muted.get()

    fun setHeld(onHold: Boolean) {
        held.set(onHold)
        if (onHold) {
            jitterBuffer.clear()
        } else if (running.get()) {
            scheduleRouteRefresh("call-resumed")
        }
    }

    fun refreshAudioRoute(trigger: String = "external") {
        if (running.get()) {
            scheduleRouteRefresh(trigger)
        }
    }

    @Synchronized
    fun startOrUpdate(
        remoteMediaIp: InetAddress,
        remoteMediaPort: Int,
        chosenCodec: SdpCodec.CodecChoice,
        onFirstIncomingRtp: (() -> Unit)? = null
    ) {
        remoteIp = remoteMediaIp
        remotePort = remoteMediaPort
        if (onFirstIncomingRtp != null) onFirstRtpReceived = onFirstIncomingRtp

        if (running.get()) {
            if (codec == chosenCodec) {
                log("RTP updated target -> ${remoteMediaIp.hostAddress}:$remoteMediaPort (${chosenCodec.type.displayName})")
                scheduleRouteRefresh("sdp-update")
                return
            }
            close()
        }

        codec = chosenCodec
        firstRtpNotified.set(false)
        jitterBuffer.clear()
        trackRebuildRequested.set(false)
        recorderRebuildRequested.set(false)
        running.set(true)

        startAudioRouteMonitor()

        tunnel.registerMediaUdpPort(localRtpPort) { _, _, raw ->
            if (!running.get() || held.get()) return@registerMediaUdpPort
            val parsed = RtpCodecUtils.parseRtpPacket(raw, chosenCodec.payloadType) ?: return@registerMediaUdpPort
            if (firstRtpNotified.compareAndSet(false, true)) {
                onFirstRtpReceived?.invoke()
            }
            jitterBuffer.push(parsed)
        }

        log(
            "RTP engine started: local:$localRtpPort <-> ${remoteMediaIp.hostAddress}:$remoteMediaPort " +
                "(${chosenCodec.type.displayName}, PT=${chosenCodec.payloadType}, octetAlign=${chosenCodec.octetAlign}, " +
                "DTMF=${chosenCodec.dtmfPayloadType}, route=${currentResolvedRoute.category}/${currentResolvedRoute.reason})"
        )

        rxThread = Thread({ runRxLoop(chosenCodec) }, "AnyIMS-RtpRX").apply { isDaemon = true; start() }
        txThread = Thread({ runTxLoop(chosenCodec) }, "AnyIMS-RtpTX").apply { isDaemon = true; start() }
    }

    fun sendDtmf(digit: Char) {
        val c = codec ?: return
        val dtmfPt = c.dtmfPayloadType ?: return
        val eventCode = when (digit) {
            in '0'..'9' -> digit - '0'
            '*' -> 10
            '#' -> 11
            else -> return
        }
        val dstIp = remoteIp ?: return
        val dstPort = remotePort
        if (dstPort <= 0 || !running.get()) return

        Thread({
            try {
                val step = c.type.sampleRate / 50
                val ts = rtpTimestamp
                for (i in 1..6) {
                    if (!running.get()) break
                    val isEnd = i >= 4
                    val duration = minOf(i, 4) * step
                    val payload = byteArrayOf(
                        eventCode.toByte(),
                        ((if (isEnd) 0x80 else 0x00) or 10).toByte(),
                        ((duration ushr 8) and 0xFF).toByte(),
                        (duration and 0xFF).toByte()
                    )
                    sendRtpPacket(dstIp, dstPort, dtmfPt, marker = (i == 1), ts = ts, payload = payload)
                    Thread.sleep(20)
                }
            } catch (_: Throwable) {
            }
        }, "AnyIMS-DTMF").apply { isDaemon = true; start() }
    }

    // =========================================================================
    // Audio Route Observation & Synchronization (Telecom-owned mode/commDevice)
    // =========================================================================

    private fun startAudioRouteMonitor() {
        val am = audioManager ?: return
        val ctx = context ?: return

        synchronized(routeStateLock) {
            synchronized(routeMonitorLock) {
                if (routeThread != null) return

                trackerState = CallAudioRoutePolicy.RouteTrackerState()
                lastObservedScoState = CallAudioRoutePolicy.SCO_AUDIO_STATE_UNKNOWN
                lastLoggedRouteSummary = ""
                lastTrackMismatchRouteKey = ""
                trackMismatchRebuildCount = 0
                lastRecordMismatchRouteKey = ""
                recordMismatchRebuildCount = 0

                val thread = HandlerThread("AnyIMS-AudioRoute").apply {
                    isDaemon = true
                    start()
                }
                val handler = Handler(thread.looper)
                val executor = Executor { cmd -> handler.post(cmd) }
                routeThread = thread
                routeHandler = handler

                val commListener = AudioManager.OnCommunicationDeviceChangedListener { dev ->
                    if (!running.get()) return@OnCommunicationDeviceChangedListener
                    refreshAudioRouteLocked("commDeviceChanged(${formatDevice(dev)})")
                }
                val modeListener = AudioManager.OnModeChangedListener { newMode ->
                    if (!running.get()) return@OnModeChangedListener
                    refreshAudioRouteLocked("modeChanged(${CallAudioRoutePolicy.audioModeName(newMode)})")
                }
                val devCb = object : AudioDeviceCallback() {
                    override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                        if (!running.get()) return
                        if (addedDevices.any { isCallRelevantDeviceType(it.type) }) {
                            refreshAudioRouteLocked("devicesAdded(${addedDevices.size})")
                        }
                    }

                    override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                        if (!running.get()) return
                        if (removedDevices.any { isCallRelevantDeviceType(it.type) }) {
                            refreshAudioRouteLocked("devicesRemoved(${removedDevices.size})")
                        }
                    }
                }
                val scoReceiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, intent: Intent?) {
                        if (!running.get() || intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
                        val state = intent.getIntExtra(
                            AudioManager.EXTRA_SCO_AUDIO_STATE,
                            CallAudioRoutePolicy.SCO_AUDIO_STATE_UNKNOWN
                        )
                        synchronized(routeStateLock) {
                            lastObservedScoState = state
                        }
                        refreshAudioRouteLocked("scoState($state)")
                    }
                }

                try {
                    // ACTION_SCO_AUDIO_STATE_UPDATED is a protected sticky system broadcast sent by
                    // AudioService (SYSTEM_UID). RECEIVER_NOT_EXPORTED receives SYSTEM_UID broadcasts
                    // (including the sticky return Intent) on Android 14+ while blocking third-party spoofing.
                    val sticky = ctx.registerReceiver(
                        scoReceiver,
                        IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                        null,
                        handler,
                        Context.RECEIVER_NOT_EXPORTED
                    )
                    scoStateReceiver = scoReceiver
                    if (sticky != null) {
                        lastObservedScoState = sticky.getIntExtra(
                            AudioManager.EXTRA_SCO_AUDIO_STATE,
                            CallAudioRoutePolicy.SCO_AUDIO_STATE_UNKNOWN
                        )
                    }
                } catch (t: Throwable) {
                    log("WARN: registerReceiver(ACTION_SCO_AUDIO_STATE_UPDATED) failed: ${t.message}")
                }
                try {
                    am.addOnCommunicationDeviceChangedListener(executor, commListener)
                    commDeviceListener = commListener
                } catch (t: Throwable) {
                    log("WARN: addOnCommunicationDeviceChangedListener failed: ${t.message}")
                }
                try {
                    am.addOnModeChangedListener(executor, modeListener)
                    modeChangedListener = modeListener
                } catch (t: Throwable) {
                    log("WARN: addOnModeChangedListener failed: ${t.message}")
                }
                try {
                    am.registerAudioDeviceCallback(devCb, handler)
                    audioDeviceCallback = devCb
                } catch (t: Throwable) {
                    log("WARN: registerAudioDeviceCallback failed: ${t.message}")
                }
            }

            // Perform initial resolution synchronously under routeStateLock (outside routeMonitorLock)
            // before AudioTrack/AudioRecord open, so no async callback races with initial sticky SCO state.
            refreshAudioRouteLocked("init")
        }
    }

    private fun stopAudioRouteMonitor() {
        val am = audioManager
        val ctx = context
        val threadToQuit: HandlerThread?

        synchronized(routeMonitorLock) {
            verifyRoutingRunnable?.let { r -> routeHandler?.removeCallbacks(r) }
            verifyRoutingRunnable = null

            commDeviceListener?.let { l ->
                try { am?.removeOnCommunicationDeviceChangedListener(l) } catch (_: Throwable) {}
            }
            commDeviceListener = null

            modeChangedListener?.let { l ->
                try { am?.removeOnModeChangedListener(l) } catch (_: Throwable) {}
            }
            modeChangedListener = null

            audioDeviceCallback?.let { cb ->
                try { am?.unregisterAudioDeviceCallback(cb) } catch (_: Throwable) {}
            }
            audioDeviceCallback = null

            scoStateReceiver?.let { r ->
                try { ctx?.unregisterReceiver(r) } catch (_: Throwable) {}
            }
            scoStateReceiver = null

            routeHandler?.removeCallbacksAndMessages(null)
            routeHandler = null
            threadToQuit = routeThread
            routeThread = null
        }

        synchronized(routeStateLock) {
            desiredOutputDevice = null
            desiredInputDevice = null
        }
        try { threadToQuit?.quitSafely() } catch (_: Throwable) {}
    }

    private fun scheduleRouteRefresh(trigger: String) {
        val handler = synchronized(routeMonitorLock) { routeHandler } ?: return
        handler.post {
            if (running.get()) {
                refreshAudioRouteLocked(trigger)
            }
        }
    }

    private fun scheduleSettleVerify(trigger: String, delayMs: Long = ROUTE_SETTLE_VERIFY_DELAY_MS) {
        synchronized(routeMonitorLock) {
            val handler = routeHandler ?: return
            verifyRoutingRunnable?.let { handler.removeCallbacks(it) }
            val r = Runnable {
                if (running.get()) {
                    verifySettledRoutingLocked(trigger)
                }
            }
            verifyRoutingRunnable = r
            handler.postDelayed(r, delayMs)
        }
    }

    private data class ResolvedRouteTarget(
        val prevRoute: CallAudioRoutePolicy.ResolvedCallAudioRoute,
        val resolved: CallAudioRoutePolicy.ResolvedCallAudioRoute,
        val targetOut: AudioDeviceInfo?,
        val targetIn: AudioDeviceInfo?
    )

    private fun updateResolvedRouteStateLocked(snapshot: SystemAudioSnapshot): ResolvedRouteTarget {
        trackerState = CallAudioRoutePolicy.advanceTrackerState(
            prev = trackerState,
            currentCommDeviceType = snapshot.commDevice?.type,
            isBluetoothScoOn = snapshot.isBtScoOn,
            scoAudioState = lastObservedScoState
        )

        val policyState = CallAudioRoutePolicy.SystemAudioState(
            audioMode = snapshot.mode,
            communicationDevice = snapshot.commDevice?.toDescriptor(),
            isBluetoothScoOn = snapshot.isBtScoOn,
            scoAudioState = lastObservedScoState,
            isSpeakerphoneOn = snapshot.isSpeakerOn,
            outputDevices = snapshot.outputs.map { it.toDescriptor() },
            inputDevices = snapshot.inputs.map { it.toDescriptor() },
            suppressLegacyScoFallback = trackerState.suppressLegacyScoFallback
        )
        val resolved = CallAudioRoutePolicy.resolve(policyState)

        val targetOut: AudioDeviceInfo? = resolved.preferredOutputId?.let { id ->
            snapshot.outputs.firstOrNull { it.id == id }
                ?: snapshot.commDevice?.takeIf { it.id == id }
        }
        val targetIn: AudioDeviceInfo? = resolved.preferredInputId?.let { id ->
            snapshot.inputs.firstOrNull { it.id == id }
        }

        val prevRoute = currentResolvedRoute
        currentResolvedRoute = resolved
        desiredOutputDevice = targetOut
        desiredInputDevice = targetIn

        val trackRouteKey = "${resolved.category}:${resolved.preferredOutputId}"
        if (trackRouteKey != lastTrackMismatchRouteKey) {
            lastTrackMismatchRouteKey = trackRouteKey
            trackMismatchRebuildCount = 0
        }
        val recordRouteKey = "${resolved.category}:${resolved.preferredInputId}"
        if (recordRouteKey != lastRecordMismatchRouteKey) {
            lastRecordMismatchRouteKey = recordRouteKey
            recordMismatchRebuildCount = 0
        }

        return ResolvedRouteTarget(prevRoute, resolved, targetOut, targetIn)
    }

    private fun refreshAudioRouteLocked(trigger: String) = synchronized(routeStateLock) {
        val am = audioManager ?: return@synchronized
        val snapshot = readSystemAudioSnapshot(am) ?: return@synchronized
        val (prevRoute, resolved, targetOut, targetIn) = updateResolvedRouteStateLocked(snapshot)

        // Apply preferred devices & query routed state under per-stream lifecycle locks so
        // AudioTrack/AudioRecord cannot be concurrently stopped/released during calls.
        val hasTrack: Boolean
        val trackOpenedMode: Int
        val outApplied: Boolean
        val actualOut: AudioDeviceInfo?
        synchronized(trackLifecycleLock) {
            val track = activeTrack
            hasTrack = track != null
            trackOpenedMode = activeTrackOpenedMode
            outApplied = if (track != null) {
                try {
                    track.setPreferredDevice(targetOut)
                } catch (_: Throwable) {
                    false
                }
            } else {
                false
            }
            actualOut = safeRoutedDevice(track)
        }

        val hasRecorder: Boolean
        val recorderOpenedMode: Int
        val inApplied: Boolean
        val actualIn: AudioDeviceInfo?
        synchronized(recorderLifecycleLock) {
            val recorder = activeRecorder
            hasRecorder = recorder != null
            recorderOpenedMode = activeRecorderOpenedMode
            inApplied = if (recorder != null) {
                try {
                    recorder.setPreferredDevice(targetIn)
                } catch (_: Throwable) {
                    false
                }
            } else {
                false
            }
            actualIn = safeRoutedDevice(recorder)
        }

        // If streams were opened before Telecom entered MODE_IN_COMMUNICATION, rebuild immediately
        if (hasTrack &&
            trackOpenedMode != CallAudioRoutePolicy.MODE_IN_COMMUNICATION &&
            snapshot.mode == CallAudioRoutePolicy.MODE_IN_COMMUNICATION
        ) {
            requestTrackRebuild(reason = "entered-MODE_IN_COMMUNICATION")
        }
        if (hasRecorder &&
            recorderOpenedMode != CallAudioRoutePolicy.MODE_IN_COMMUNICATION &&
            snapshot.mode == CallAudioRoutePolicy.MODE_IN_COMMUNICATION
        ) {
            requestRecorderRebuild(reason = "entered-MODE_IN_COMMUNICATION")
        }

        val summary =
            "mode=${CallAudioRoutePolicy.audioModeName(snapshot.mode)} " +
                "comm=${formatDevice(snapshot.commDevice)} sco=${snapshot.isBtScoOn}/$lastObservedScoState " +
                "spk=${snapshot.isSpeakerOn} suppressSco=${trackerState.suppressLegacyScoFallback} -> " +
                "target=${resolved.category}(${resolved.reason}, out=${formatDevice(targetOut)}[set=$outApplied], " +
                "in=${formatDevice(targetIn)}[set=$inApplied]) | " +
                "routedOut=${formatDevice(actualOut)} routedIn=${formatDevice(actualIn)}"

        if (summary != lastLoggedRouteSummary || prevRoute != resolved || trigger == "init") {
            lastLoggedRouteSummary = summary
            log("AudioRoute[$trigger]: $summary")
        }

        // Schedule delayed verification so async BT SCO / BLE transitions settle before checking routedDevice
        scheduleSettleVerify(if (trigger == "init") "post-init" else trigger)
    }

    private fun verifySettledRoutingLocked(trigger: String) = synchronized(routeStateLock) {
        val am = audioManager ?: return@synchronized
        val snapshot = readSystemAudioSnapshot(am) ?: return@synchronized

        // Re-advance tracker state & resolve in case SCO finished tearing down during the settle window
        val (_, resolved, targetOut, targetIn) = updateResolvedRouteStateLocked(snapshot)

        val hasTrack: Boolean
        val trackOpenedMode: Int
        val actualOut: AudioDeviceInfo?
        synchronized(trackLifecycleLock) {
            val track = activeTrack
            hasTrack = track != null
            trackOpenedMode = activeTrackOpenedMode
            if (track != null) {
                try { track.setPreferredDevice(targetOut) } catch (_: Throwable) {}
            }
            actualOut = safeRoutedDevice(track)
        }

        val hasRecorder: Boolean
        val recorderOpenedMode: Int
        val actualIn: AudioDeviceInfo?
        synchronized(recorderLifecycleLock) {
            val recorder = activeRecorder
            hasRecorder = recorder != null
            recorderOpenedMode = activeRecorderOpenedMode
            if (recorder != null) {
                try { recorder.setPreferredDevice(targetIn) } catch (_: Throwable) {}
            }
            actualIn = safeRoutedDevice(recorder)
        }

        val needOutRebuild = hasTrack && CallAudioRoutePolicy.shouldRebuildOutputTrack(
            openedInMode = trackOpenedMode,
            currentMode = snapshot.mode,
            target = resolved,
            actualRoutedOutputType = actualOut?.type,
            actualRoutedOutputId = actualOut?.id
        )
        val needInRebuild = hasRecorder && CallAudioRoutePolicy.shouldRebuildInputRecord(
            openedInMode = recorderOpenedMode,
            currentMode = snapshot.mode,
            target = resolved,
            actualRoutedInputType = actualIn?.type,
            actualRoutedInputId = actualIn?.id
        )

        val nowMs = SystemClock.elapsedRealtime()
        var deferredRetryDelayMs: Long? = null

        if (needOutRebuild) {
            val elapsedMs = elapsedSince(lastTrackRebuildMs.get(), nowMs)
            when (
                val decision = CallAudioRoutePolicy.decideMismatchRebuild(
                    mismatchRebuildCount = trackMismatchRebuildCount,
                    maxRebuildsPerRoute = MAX_MISMATCH_REBUILDS_PER_ROUTE,
                    elapsedSinceLastRebuildMs = elapsedMs,
                    cooldownMs = REBUILD_COOLDOWN_MS,
                    retryMarginMs = COOLDOWN_RETRY_MARGIN_MS
                )
            ) {
                CallAudioRoutePolicy.MismatchRebuildDecision.RebuildNow -> {
                    if (requestTrackRebuild(reason = "verify-mismatch")) {
                        trackMismatchRebuildCount++
                        log(
                            "AudioRoute[verify/$trigger]: AudioTrack mismatch " +
                                "(target=${resolved.category}/${formatDevice(targetOut)}, actual=${formatDevice(actualOut)}, " +
                                "openedMode=${CallAudioRoutePolicy.audioModeName(trackOpenedMode)}, " +
                                "curMode=${CallAudioRoutePolicy.audioModeName(snapshot.mode)}) -> " +
                                "rebuilding AudioTrack (#$trackMismatchRebuildCount)"
                        )
                    }
                }
                is CallAudioRoutePolicy.MismatchRebuildDecision.DeferUntilCooldownExpires -> {
                    deferredRetryDelayMs = maxOf(deferredRetryDelayMs ?: 0L, decision.retryDelayMs)
                    log(
                        "AudioRoute[verify/$trigger]: AudioTrack mismatch during cooldown " +
                            "(elapsed=${elapsedMs}ms < ${REBUILD_COOLDOWN_MS}ms) -> retrying in ${decision.retryDelayMs}ms"
                    )
                }
                CallAudioRoutePolicy.MismatchRebuildDecision.CapReached -> {
                    log(
                        "AudioRoute[verify/$trigger]: AudioTrack mismatch cap reached " +
                            "(target=${resolved.category}, actual=${formatDevice(actualOut)})"
                    )
                }
            }
        }

        if (needInRebuild) {
            val elapsedMs = elapsedSince(lastRecorderRebuildMs.get(), nowMs)
            when (
                val decision = CallAudioRoutePolicy.decideMismatchRebuild(
                    mismatchRebuildCount = recordMismatchRebuildCount,
                    maxRebuildsPerRoute = MAX_MISMATCH_REBUILDS_PER_ROUTE,
                    elapsedSinceLastRebuildMs = elapsedMs,
                    cooldownMs = REBUILD_COOLDOWN_MS,
                    retryMarginMs = COOLDOWN_RETRY_MARGIN_MS
                )
            ) {
                CallAudioRoutePolicy.MismatchRebuildDecision.RebuildNow -> {
                    if (requestRecorderRebuild(reason = "verify-mismatch")) {
                        recordMismatchRebuildCount++
                        log(
                            "AudioRoute[verify/$trigger]: AudioRecord mismatch " +
                                "(target=${resolved.category}/${formatDevice(targetIn)}, actual=${formatDevice(actualIn)}, " +
                                "openedMode=${CallAudioRoutePolicy.audioModeName(recorderOpenedMode)}, " +
                                "curMode=${CallAudioRoutePolicy.audioModeName(snapshot.mode)}) -> " +
                                "rebuilding AudioRecord (#$recordMismatchRebuildCount)"
                        )
                    }
                }
                is CallAudioRoutePolicy.MismatchRebuildDecision.DeferUntilCooldownExpires -> {
                    deferredRetryDelayMs = maxOf(deferredRetryDelayMs ?: 0L, decision.retryDelayMs)
                    log(
                        "AudioRoute[verify/$trigger]: AudioRecord mismatch during cooldown " +
                            "(elapsed=${elapsedMs}ms < ${REBUILD_COOLDOWN_MS}ms) -> retrying in ${decision.retryDelayMs}ms"
                    )
                }
                CallAudioRoutePolicy.MismatchRebuildDecision.CapReached -> {
                    log(
                        "AudioRoute[verify/$trigger]: AudioRecord mismatch cap reached " +
                            "(target=${resolved.category}, actual=${formatDevice(actualIn)})"
                    )
                }
            }
        }

        if (deferredRetryDelayMs != null) {
            scheduleSettleVerify("cooldown-retry/$trigger", delayMs = deferredRetryDelayMs)
        }
    }

    private fun elapsedSince(lastStampMs: Long, nowMs: Long): Long {
        if (lastStampMs <= 0L) return Long.MAX_VALUE
        return (nowMs - lastStampMs).coerceAtLeast(0L)
    }

    private fun requestTrackRebuild(reason: String): Boolean {
        if (trackRebuildRequested.compareAndSet(false, true)) {
            log("AudioRoute: queued AudioTrack rebuild ($reason)")
            return true
        }
        return false
    }

    private fun requestRecorderRebuild(reason: String): Boolean {
        if (recorderRebuildRequested.compareAndSet(false, true)) {
            log("AudioRoute: queued AudioRecord rebuild ($reason)")
            return true
        }
        return false
    }

    private data class SystemAudioSnapshot(
        val mode: Int,
        val commDevice: AudioDeviceInfo?,
        val isBtScoOn: Boolean,
        val isSpeakerOn: Boolean,
        val outputs: List<AudioDeviceInfo>,
        val inputs: List<AudioDeviceInfo>
    )

    @Suppress("DEPRECATION")
    private fun readSystemAudioSnapshot(am: AudioManager): SystemAudioSnapshot? {
        return try {
            val mode = am.mode
            val commDev = try { am.communicationDevice } catch (_: Throwable) { null }
            val isBtScoOn = try { am.isBluetoothScoOn } catch (_: Throwable) { false }
            val isSpeakerOn = try { am.isSpeakerphoneOn } catch (_: Throwable) { false }
            val outputs = try { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() } catch (_: Throwable) { emptyList() }
            val inputs = try { am.getDevices(AudioManager.GET_DEVICES_INPUTS).toList() } catch (_: Throwable) { emptyList() }
            SystemAudioSnapshot(mode, commDev, isBtScoOn, isSpeakerOn, outputs, inputs)
        } catch (t: Throwable) {
            log("WARN: Failed querying AudioManager state: ${t.message}")
            null
        }
    }

    private fun currentAudioMode(): Int {
        return try {
            audioManager?.mode ?: CallAudioRoutePolicy.MODE_IN_COMMUNICATION
        } catch (_: Throwable) {
            CallAudioRoutePolicy.MODE_IN_COMMUNICATION
        }
    }

    private fun AudioDeviceInfo.toDescriptor(): CallAudioRoutePolicy.AudioDeviceDescriptor {
        val addr = try { address.orEmpty() } catch (_: Throwable) { "" }
        val name = try { productName?.toString().orEmpty() } catch (_: Throwable) { "" }
        return CallAudioRoutePolicy.AudioDeviceDescriptor(
            id = id,
            type = type,
            address = addr,
            isSink = isSink,
            isSource = isSource,
            productName = name
        )
    }

    private fun isCallRelevantDeviceType(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE -> true
        else -> false
    }

    private fun safeRoutedDevice(routing: AudioRouting?): AudioDeviceInfo? {
        if (routing == null) return null
        return try {
            routing.routedDevice
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatDevice(dev: AudioDeviceInfo?): String {
        if (dev == null) return "null"
        val name = try { dev.productName?.toString().orEmpty() } catch (_: Throwable) { "" }
        return "${CallAudioRoutePolicy.deviceTypeName(dev.type)}[id=${dev.id}${if (name.isNotBlank()) ",$name" else ""}]"
    }

    // =========================================================================
    // TX Capture Loop (AudioRecord -> MediaCodec/G.711 -> RTP)
    // =========================================================================

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(sampleRate: Int, frameBytes: Int): RecorderHolder? {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            log("ERROR: AudioRecord.getMinBufferSize returned $minBuf for rate=$sampleRate")
            return null
        }

        val openedMode = currentAudioMode()
        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf * 2, frameBytes * 8))
            .build()

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            try { recorder.release() } catch (_: Throwable) {}
            log("ERROR: AudioRecord failed to initialize (check RECORD_AUDIO permission)")
            return null
        }

        var routingListener: AudioRouting.OnRoutingChangedListener? = null
        val handler = synchronized(routeMonitorLock) { routeHandler }
        if (handler != null) {
            val l = AudioRouting.OnRoutingChangedListener { router ->
                if (!running.get()) return@OnRoutingChangedListener
                val isCurrent: Boolean
                val routed: AudioDeviceInfo?
                synchronized(recorderLifecycleLock) {
                    isCurrent = (activeRecorder === router)
                    routed = if (isCurrent) safeRoutedDevice(router) else null
                }
                if (!isCurrent) return@OnRoutingChangedListener
                log("AudioRecord routed -> ${formatDevice(routed)}")
                scheduleSettleVerify("record-routing-changed")
            }
            try {
                recorder.addOnRoutingChangedListener(l, handler)
                routingListener = l
            } catch (_: Throwable) {
            }
        }

        val sessionId = recorder.audioSessionId
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                val created = AcousticEchoCanceler.create(sessionId)
                aec = created
                created?.setEnabled(true)
            }
        } catch (_: Throwable) {
        }
        try {
            if (NoiseSuppressor.isAvailable()) {
                val created = NoiseSuppressor.create(sessionId)
                ns = created
                created?.setEnabled(true)
            }
        } catch (_: Throwable) {
        }
        val aecEnabled = try { aec?.enabled == true } catch (_: Throwable) { false }
        val nsEnabled = try { ns?.enabled == true } catch (_: Throwable) { false }

        // Atomically snapshot latest desiredInputDevice and publish activeRecorder under
        // routeStateLock -> recorderLifecycleLock so route updates cannot be lost or race with release().
        val latestIn: AudioDeviceInfo?
        val prefApplied: Boolean
        synchronized(routeStateLock) {
            latestIn = desiredInputDevice
            synchronized(recorderLifecycleLock) {
                prefApplied = try {
                    recorder.setPreferredDevice(latestIn)
                } catch (_: Throwable) {
                    false
                }
                activeRecorderOpenedMode = openedMode
                activeRecorder = recorder
                lastRecorderRebuildMs.set(SystemClock.elapsedRealtime())
            }
        }

        recorder.startRecording()
        val initialRouted = synchronized(recorderLifecycleLock) {
            if (activeRecorder === recorder) safeRoutedDevice(recorder) else null
        }
        log(
            "RTP TX AudioRecord opened (session=$sessionId, mode=${CallAudioRoutePolicy.audioModeName(openedMode)}, " +
                "prefIn=${formatDevice(latestIn)}[set=$prefApplied], routedIn=${formatDevice(initialRouted)}, " +
                "aec=$aecEnabled, ns=$nsEnabled)"
        )
        scheduleSettleVerify("record-opened")
        return RecorderHolder(recorder, aec, ns, routingListener)
    }

    private fun closeAudioRecord(holder: RecorderHolder?) {
        if (holder == null) return
        synchronized(recorderLifecycleLock) {
            if (activeRecorder === holder.recorder) {
                activeRecorder = null
            }
            holder.routingListener?.let { l ->
                try { holder.recorder.removeOnRoutingChangedListener(l) } catch (_: Throwable) {}
            }
            try { holder.recorder.setPreferredDevice(null) } catch (_: Throwable) {}
            try { holder.recorder.stop() } catch (_: Throwable) {}
            try { holder.aec?.release() } catch (_: Throwable) {}
            try { holder.ns?.release() } catch (_: Throwable) {}
            try { holder.recorder.release() } catch (_: Throwable) {}
        }
    }

    private fun runTxLoop(c: SdpCodec.CodecChoice) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        val sampleRate = c.type.sampleRate
        val frameSamples = sampleRate / 50
        val frameBytes = frameSamples * 2

        var recHolder: RecorderHolder? = null
        var encoder: MediaCodec? = null
        try {
            recHolder = openAudioRecord(sampleRate, frameBytes) ?: return

            if (c.type == SdpCodec.AudioCodecType.AMR_WB || c.type == SdpCodec.AudioCodecType.AMR_NB) {
                val mime = if (c.type == SdpCodec.AudioCodecType.AMR_WB) "audio/amr-wb" else "audio/3gpp"
                val bitrate = if (c.type == SdpCodec.AudioCodecType.AMR_WB) 12650 else 12200
                val fmt = MediaFormat.createAudioFormat(mime, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }
                encoder = MediaCodec.createEncoderByType(mime).apply {
                    configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }

            val pcmBuf = ByteArray(frameBytes)
            val silenceBuf = ByteArray(frameBytes)
            val info = MediaCodec.BufferInfo()
            var isFirstPacket = true
            var ptsUs = 0L
            var consecutiveReadErrors = 0

            while (running.get()) {
                if (recorderRebuildRequested.compareAndSet(true, false)) {
                    closeAudioRecord(recHolder)
                    recHolder = openAudioRecord(sampleRate, frameBytes)
                    if (recHolder == null) {
                        if (!running.get()) break
                        try { Thread.sleep(50) } catch (_: InterruptedException) { break }
                        recHolder = openAudioRecord(sampleRate, frameBytes) ?: break
                    }
                    consecutiveReadErrors = 0
                }

                if (recHolder == null) {
                    if (!running.get() || consecutiveReadErrors >= 5) break
                    try { Thread.sleep(50) } catch (_: InterruptedException) { break }
                    recHolder = openAudioRecord(sampleRate, frameBytes)
                    if (recHolder == null) {
                        consecutiveReadErrors++
                        continue
                    }
                    consecutiveReadErrors = 0
                }
                val currentRec = recHolder?.recorder ?: break
                val read = readFully(currentRec, pcmBuf)
                if (read < 0) {
                    if (!running.get()) break
                    if (read == AudioRecord.ERROR_DEAD_OBJECT || read == AudioRecord.ERROR_INVALID_OPERATION) {
                        consecutiveReadErrors++
                        log("WARN: AudioRecord read error=$read (#$consecutiveReadErrors) -> rebuilding AudioRecord")
                        closeAudioRecord(recHolder)
                        if (consecutiveReadErrors > 1) {
                            try { Thread.sleep(minOf(consecutiveReadErrors * 30L, 200L)) } catch (_: InterruptedException) { break }
                        }
                        recHolder = openAudioRecord(sampleRate, frameBytes)
                        if (recHolder == null && consecutiveReadErrors >= 5) {
                            log("ERROR: AudioRecord recovery failed repeatedly -> stopping TX loop")
                            break
                        }
                    }
                    continue
                }
                consecutiveReadErrors = 0
                if (read < frameBytes) continue
                if (held.get()) continue
                val inputPcm = if (muted.get()) silenceBuf else pcmBuf

                val dstIp = remoteIp ?: continue
                val dstPort = remotePort
                if (dstPort <= 0) continue

                when (c.type) {
                    SdpCodec.AudioCodecType.PCMU -> {
                        val encoded = RtpCodecUtils.encodePcmu(inputPcm)
                        val ts = rtpTimestamp
                        rtpTimestamp = (rtpTimestamp + frameSamples) and 0xFFFFFFFFL
                        sendRtpPacket(dstIp, dstPort, c.payloadType, isFirstPacket, ts, encoded)
                        isFirstPacket = false
                    }
                    SdpCodec.AudioCodecType.PCMA -> {
                        val encoded = RtpCodecUtils.encodePcma(inputPcm)
                        val ts = rtpTimestamp
                        rtpTimestamp = (rtpTimestamp + frameSamples) and 0xFFFFFFFFL
                        sendRtpPacket(dstIp, dstPort, c.payloadType, isFirstPacket, ts, encoded)
                        isFirstPacket = false
                    }
                    SdpCodec.AudioCodecType.AMR_WB, SdpCodec.AudioCodecType.AMR_NB -> {
                        val enc = encoder ?: continue
                        val inIdx = enc.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = enc.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(inputPcm)
                            enc.queueInputBuffer(inIdx, 0, inputPcm.size, ptsUs, 0)
                            ptsUs += 20_000L
                        }
                        var outIdx = enc.dequeueOutputBuffer(info, 10_000)
                        while (outIdx >= 0) {
                            val outBuf = enc.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                val frame = ByteArray(info.size)
                                outBuf.position(info.offset)
                                outBuf.get(frame)
                                val rtpPayload = RtpCodecUtils.packAmrFrameToRtp(
                                    frame,
                                    isWideband = (c.type == SdpCodec.AudioCodecType.AMR_WB),
                                    octetAlign = c.octetAlign
                                )
                                if (rtpPayload != null) {
                                    val ts = rtpTimestamp
                                    rtpTimestamp = (rtpTimestamp + frameSamples) and 0xFFFFFFFFL
                                    sendRtpPacket(dstIp, dstPort, c.payloadType, isFirstPacket, ts, rtpPayload)
                                    isFirstPacket = false
                                }
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                            outIdx = enc.dequeueOutputBuffer(info, 0)
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            if (running.get()) log("WARN: RTP TX loop error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            closeAudioRecord(recHolder)
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
        }
    }

    // =========================================================================
    // RX Playout Loop (RTP -> JitterBuffer -> MediaCodec/G.711 -> AudioTrack)
    // =========================================================================

    private fun openAudioTrack(sampleRate: Int, frameBytes: Int): TrackHolder? {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            log("ERROR: AudioTrack.getMinBufferSize returned $minBuf for rate=$sampleRate")
            return null
        }

        // PERFORMANCE_MODE_NONE (not LOW_LATENCY / AUDIO_OUTPUT_FLAG_FAST):
        // Lets AudioPolicyManager select voip_rx / communication mixPort compatible with
        // Bluetooth HFP/SCO (8/16 kHz), LE Audio, Hearing Aids, wired headsets, earpiece, and speaker.
        val openedMode = currentAudioMode()
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf * 2, frameBytes * 6))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            try { track.release() } catch (_: Throwable) {}
            log("ERROR: AudioTrack failed to initialize (rate=$sampleRate)")
            return null
        }

        var routingListener: AudioRouting.OnRoutingChangedListener? = null
        val handler = synchronized(routeMonitorLock) { routeHandler }
        if (handler != null) {
            val l = AudioRouting.OnRoutingChangedListener { router ->
                if (!running.get()) return@OnRoutingChangedListener
                val isCurrent: Boolean
                val routed: AudioDeviceInfo?
                synchronized(trackLifecycleLock) {
                    isCurrent = (activeTrack === router)
                    routed = if (isCurrent) safeRoutedDevice(router) else null
                }
                if (!isCurrent) return@OnRoutingChangedListener
                log("AudioTrack routed -> ${formatDevice(routed)}")
                scheduleSettleVerify("track-routing-changed")
            }
            try {
                track.addOnRoutingChangedListener(l, handler)
                routingListener = l
            } catch (_: Throwable) {
            }
        }

        // Atomically snapshot latest desiredOutputDevice and publish activeTrack under
        // routeStateLock -> trackLifecycleLock so route updates cannot be lost or race with release().
        val latestOut: AudioDeviceInfo?
        val prefApplied: Boolean
        synchronized(routeStateLock) {
            latestOut = desiredOutputDevice
            synchronized(trackLifecycleLock) {
                prefApplied = try {
                    track.setPreferredDevice(latestOut)
                } catch (_: Throwable) {
                    false
                }
                activeTrackOpenedMode = openedMode
                activeTrack = track
                lastTrackRebuildMs.set(SystemClock.elapsedRealtime())
            }
        }

        track.play()
        val initialRouted = synchronized(trackLifecycleLock) {
            if (activeTrack === track) safeRoutedDevice(track) else null
        }
        log(
            "RTP RX AudioTrack opened (rate=$sampleRate, mode=${CallAudioRoutePolicy.audioModeName(openedMode)}, " +
                "prefOut=${formatDevice(latestOut)}[set=$prefApplied], routedOut=${formatDevice(initialRouted)})"
        )
        scheduleSettleVerify("track-opened")
        return TrackHolder(track, routingListener)
    }

    private fun closeAudioTrack(holder: TrackHolder?) {
        if (holder == null) return
        synchronized(trackLifecycleLock) {
            if (activeTrack === holder.track) {
                activeTrack = null
            }
            holder.routingListener?.let { l ->
                try { holder.track.removeOnRoutingChangedListener(l) } catch (_: Throwable) {}
            }
            try { holder.track.setPreferredDevice(null) } catch (_: Throwable) {}
            try { holder.track.stop() } catch (_: Throwable) {}
            try { holder.track.release() } catch (_: Throwable) {}
        }
    }

    private fun runRxLoop(c: SdpCodec.CodecChoice) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        val sampleRate = c.type.sampleRate
        val frameSamples = sampleRate / 50
        val frameBytes = frameSamples * 2
        val silencePcm = ByteArray(frameBytes)
        var lastGoodPcm = ByteArray(frameBytes)

        var trackHolder: TrackHolder? = null
        var decoder: MediaCodec? = null
        try {
            trackHolder = openAudioTrack(sampleRate, frameBytes) ?: return

            if (c.type == SdpCodec.AudioCodecType.AMR_WB || c.type == SdpCodec.AudioCodecType.AMR_NB) {
                val mime = if (c.type == SdpCodec.AudioCodecType.AMR_WB) "audio/amr-wb" else "audio/3gpp"
                val fmt = MediaFormat.createAudioFormat(mime, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }
                decoder = MediaCodec.createDecoderByType(mime).apply {
                    configure(fmt, null, null, 0)
                    start()
                }
            }

            var consecutiveWriteErrors = 0

            fun rebuildTrack(reason: String): Boolean {
                closeAudioTrack(trackHolder)
                trackHolder = openAudioTrack(sampleRate, frameBytes)
                if (trackHolder == null && running.get()) {
                    try { Thread.sleep(50) } catch (_: InterruptedException) { return false }
                    trackHolder = openAudioTrack(sampleRate, frameBytes)
                }
                if (trackHolder == null) {
                    log("ERROR: AudioTrack rebuild failed ($reason)")
                    return false
                }
                return true
            }

            fun writePcm(pcm: ByteArray): Boolean {
                val current = trackHolder?.track ?: return false
                val written = current.write(pcm, 0, pcm.size)
                if (written >= 0) {
                    consecutiveWriteErrors = 0
                    return true
                }
                if (!running.get()) return false
                if (written == AudioTrack.ERROR_DEAD_OBJECT || written == AudioTrack.ERROR_INVALID_OPERATION) {
                    consecutiveWriteErrors++
                    log("WARN: AudioTrack write error=$written (#$consecutiveWriteErrors) -> rebuilding AudioTrack")
                    if (consecutiveWriteErrors > 1) {
                        try { Thread.sleep(minOf(consecutiveWriteErrors * 25L, 150L)) } catch (_: InterruptedException) { return false }
                    }
                    if (!rebuildTrack("write-error($written)")) {
                        return false
                    }
                    // Retry writing this frame on the fresh track once
                    val retryWritten = trackHolder?.track?.write(pcm, 0, pcm.size) ?: -1
                    if (retryWritten >= 0) {
                        consecutiveWriteErrors = 0
                    }
                    return true
                }
                return true
            }

            val info = MediaCodec.BufferInfo()
            var ptsUs = 0L
            var consecutiveMisses = 0
            val frameNs = 20_000_000L
            var nextTickNs = System.nanoTime()

            while (running.get()) {
                if (trackRebuildRequested.compareAndSet(true, false)) {
                    if (!rebuildTrack("route-change")) break
                    consecutiveWriteErrors = 0
                }

                val nowNs = System.nanoTime()
                val sleepNs = nextTickNs - nowNs
                if (sleepNs > 1_000_000L) {
                    try {
                        Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        break
                    }
                } else if (sleepNs < -100_000_000L) {
                    nextTickNs = nowNs
                }

                if (held.get()) {
                    nextTickNs = System.nanoTime() + 20_000_000L
                    continue
                }

                val poll = jitterBuffer.pollForPlayout(System.currentTimeMillis())
                if (poll.isPrimingOrIdle) {
                    nextTickNs = System.nanoTime() + 10_000_000L
                    continue
                }

                val pkt = poll.packet
                if (pkt == null) {
                    consecutiveMisses++
                    val ok = if (consecutiveMisses <= 3) {
                        RtpCodecUtils.attenuatePcmInPlace(lastGoodPcm)
                        writePcm(lastGoodPcm)
                    } else {
                        val writtenOk = writePcm(silencePcm)
                        if (consecutiveMisses == 8) jitterBuffer.enterIdleForReprime()
                        writtenOk
                    }
                    if (!ok) break
                    nextTickNs += frameNs
                    continue
                }

                consecutiveMisses = 0
                var playedFrames = 0

                when (c.type) {
                    SdpCodec.AudioCodecType.PCMU -> {
                        val pcm = RtpCodecUtils.decodePcmu(pkt.payload)
                        if (!writePcm(pcm)) break
                        if (pcm.size >= frameBytes) lastGoodPcm = pcm.copyOfRange(pcm.size - frameBytes, pcm.size)
                        playedFrames = maxOf(1, pcm.size / frameBytes)
                    }
                    SdpCodec.AudioCodecType.PCMA -> {
                        val pcm = RtpCodecUtils.decodePcma(pkt.payload)
                        if (!writePcm(pcm)) break
                        if (pcm.size >= frameBytes) lastGoodPcm = pcm.copyOfRange(pcm.size - frameBytes, pcm.size)
                        playedFrames = maxOf(1, pcm.size / frameBytes)
                    }
                    SdpCodec.AudioCodecType.AMR_WB, SdpCodec.AudioCodecType.AMR_NB -> {
                        val dec = decoder ?: continue
                        val frames = RtpCodecUtils.unpackRtpToAmrFrames(
                            pkt.payload,
                            isWideband = (c.type == SdpCodec.AudioCodecType.AMR_WB),
                            octetAlign = c.octetAlign
                        )
                        if (frames.isEmpty()) {
                            if (!writePcm(silencePcm)) break
                            playedFrames = 1
                        } else {
                            var writeFailed = false
                            for (frame in frames) {
                                val inIdx = dec.dequeueInputBuffer(5_000)
                                if (inIdx >= 0) {
                                    val inBuf = dec.getInputBuffer(inIdx)
                                    inBuf?.clear()
                                    inBuf?.put(frame)
                                    dec.queueInputBuffer(inIdx, 0, frame.size, ptsUs, 0)
                                    ptsUs += 20_000L
                                }
                                var outIdx = dec.dequeueOutputBuffer(info, 5_000)
                                while (outIdx >= 0) {
                                    val outBuf = dec.getOutputBuffer(outIdx)
                                    if (outBuf != null && info.size > 0) {
                                        val pcm = ByteArray(info.size)
                                        outBuf.position(info.offset)
                                        outBuf.get(pcm)
                                        if (!writePcm(pcm)) {
                                            writeFailed = true
                                        }
                                        if (pcm.size >= frameBytes) lastGoodPcm = pcm.copyOfRange(pcm.size - frameBytes, pcm.size)
                                        playedFrames += maxOf(1, pcm.size / frameBytes)
                                    }
                                    dec.releaseOutputBuffer(outIdx, false)
                                    outIdx = dec.dequeueOutputBuffer(info, 0)
                                }
                                if (writeFailed) break
                            }
                            if (writeFailed) break
                            if (playedFrames == 0) playedFrames = 1
                        }
                    }
                }
                nextTickNs += frameNs * playedFrames
            }
        } catch (e: Throwable) {
            if (running.get()) log("WARN: RTP RX loop error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            closeAudioTrack(trackHolder)
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
        }
    }

    private fun sendRtpPacket(dstIp: InetAddress, dstPort: Int, pt: Int, marker: Boolean, ts: Long, payload: ByteArray) {
        val seq = rtpSeq.incrementAndGet() and 0xFFFF
        val pkt = RtpCodecUtils.buildRtpPacket(pt, seq, ts, rtpSsrc, marker, payload)
        synchronized(sendLock) {
            tunnel.sendMediaUdp(dstIp, localRtpPort, dstPort, pkt)
        }
    }

    private fun readFully(recorder: AudioRecord, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size && running.get()) {
            val n = recorder.read(buf, total, buf.size - total)
            if (n < 0) return n
            if (n == 0) break
            total += n
        }
        return total
    }

    @Synchronized
    override fun close() {
        if (!running.compareAndSet(true, false)) return
        tunnel.unregisterMediaUdpPort(localRtpPort)
        log("RTP engine stopped (rx=${jitterBuffer.rxCount}, reordered=${jitterBuffer.reorderedCount}, plc=${jitterBuffer.plcCount}, overflow=${jitterBuffer.droppedOverflowCount})")
        stopAudioRouteMonitor()
        jitterBuffer.wakeUp()
        jitterBuffer.clear()
        txThread?.interrupt()
        rxThread?.interrupt()
        try { txThread?.join(300) } catch (_: Throwable) {}
        try { rxThread?.join(300) } catch (_: Throwable) {}
    }
}
