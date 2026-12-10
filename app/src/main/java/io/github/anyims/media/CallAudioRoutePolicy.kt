package io.github.anyims.media

/**
 * Pure-JVM call audio route resolution and stream-rebuild policy for Android 14+ (API 34+)
 * software ImsService VoWiFi calls.
 *
 * Design principles:
 * - Android Telecom (`system_server`) remains the sole owner of `AudioManager.mode` and
 *   `AudioManager.setCommunicationDevice(...)`; AnyIMS observes Telecom's authoritative route
 *   and binds its `AudioTrack` (sink) and `AudioRecord` (paired source) accordingly.
 * - Supports modern `AudioManager.getCommunicationDevice()` routing (BT HFP/SCO, BT LE Audio,
 *   Hearing Aid, Wired/USB Headset, Speaker, Earpiece) as well as legacy HFP/SCO paths where
 *   Telecom opens SCO via `BluetoothHeadset.connectAudio()` without updating `communicationDevice`.
 * - Guards against transient SCO teardown races so switching away from Bluetooth (e.g., BT ->
 *   Earpiece or BT -> Speaker) clears Bluetooth preference immediately instead of bouncing back.
 */
object CallAudioRoutePolicy {

    // Mirrors of android.media.AudioDeviceInfo.TYPE_* constants for pure-JVM testability
    const val TYPE_BUILTIN_EARPIECE = 1
    const val TYPE_BUILTIN_SPEAKER = 2
    const val TYPE_WIRED_HEADSET = 3
    const val TYPE_WIRED_HEADPHONES = 4
    const val TYPE_BLUETOOTH_SCO = 7
    const val TYPE_BLUETOOTH_A2DP = 8
    const val TYPE_USB_DEVICE = 11
    const val TYPE_BUILTIN_MIC = 15
    const val TYPE_USB_HEADSET = 22
    const val TYPE_HEARING_AID = 23
    const val TYPE_BUILTIN_SPEAKER_SAFE = 24
    const val TYPE_BLE_HEADSET = 26
    const val TYPE_BLE_SPEAKER = 27

    // Mirrors of android.media.AudioManager.MODE_* constants
    const val MODE_NORMAL = 0
    const val MODE_RINGTONE = 1
    const val MODE_IN_CALL = 2
    const val MODE_IN_COMMUNICATION = 3

    // Mirrors of android.media.AudioManager.SCO_AUDIO_STATE_* constants + UNKNOWN sentinel
    const val SCO_AUDIO_STATE_UNKNOWN = -2
    const val SCO_AUDIO_STATE_ERROR = -1
    const val SCO_AUDIO_STATE_DISCONNECTED = 0
    const val SCO_AUDIO_STATE_CONNECTED = 1
    const val SCO_AUDIO_STATE_CONNECTING = 2

    enum class CallRouteCategory {
        BLUETOOTH_SCO,
        BLUETOOTH_LE_AUDIO,
        HEARING_AID,
        WIRED_HEADSET,
        USB_HEADSET,
        SPEAKER,
        EARPIECE,
        SYSTEM_DEFAULT
    }

    data class AudioDeviceDescriptor(
        val id: Int,
        val type: Int,
        val address: String = "",
        val isSink: Boolean = false,
        val isSource: Boolean = false,
        val productName: String = ""
    )

    data class RouteTrackerState(
        val lastCommunicationDeviceType: Int? = null,
        val suppressLegacyScoFallback: Boolean = false
    )

    data class SystemAudioState(
        val audioMode: Int,
        val communicationDevice: AudioDeviceDescriptor?,
        val isBluetoothScoOn: Boolean,
        val scoAudioState: Int = SCO_AUDIO_STATE_UNKNOWN,
        val isSpeakerphoneOn: Boolean,
        val outputDevices: List<AudioDeviceDescriptor>,
        val inputDevices: List<AudioDeviceDescriptor>,
        val suppressLegacyScoFallback: Boolean = false
    )

    data class ResolvedCallAudioRoute(
        val category: CallRouteCategory,
        val preferredOutputId: Int?,
        val preferredInputId: Int?,
        val reason: String
    )

    sealed class MismatchRebuildDecision {
        /** Queue a stream rebuild now; caller increments its per-route mismatch counter. */
        data object RebuildNow : MismatchRebuildDecision()

        /** Cooldown still active; caller must not increment counter and should re-verify after [retryDelayMs]. */
        data class DeferUntilCooldownExpires(val retryDelayMs: Long) : MismatchRebuildDecision()

        /** Per-route mismatch rebuild cap reached; stop rebuilding until resolved route changes. */
        data object CapReached : MismatchRebuildDecision()
    }

    /**
     * Pure-JVM cooldown & cap gate for mismatch-triggered `AudioTrack` / `AudioRecord` rebuilds.
     * Ensures cooldown throttling never silently drops a pending mismatch or burns the retry budget.
     */
    fun decideMismatchRebuild(
        mismatchRebuildCount: Int,
        maxRebuildsPerRoute: Int,
        elapsedSinceLastRebuildMs: Long,
        cooldownMs: Long,
        retryMarginMs: Long = 50L
    ): MismatchRebuildDecision {
        if (mismatchRebuildCount >= maxRebuildsPerRoute) {
            return MismatchRebuildDecision.CapReached
        }
        val clampedElapsed = elapsedSinceLastRebuildMs.coerceAtLeast(0L)
        if (clampedElapsed < cooldownMs) {
            val remaining = (cooldownMs - clampedElapsed).coerceAtLeast(1L)
            return MismatchRebuildDecision.DeferUntilCooldownExpires(remaining + retryMarginMs.coerceAtLeast(0L))
        }
        return MismatchRebuildDecision.RebuildNow
    }

    fun isBluetoothCommunicationType(deviceType: Int?): Boolean = when (deviceType) {
        TYPE_BLUETOOTH_SCO,
        TYPE_BLE_HEADSET,
        TYPE_BLE_SPEAKER -> true
        else -> false
    }

    fun categoryForOutputType(deviceType: Int): CallRouteCategory = when (deviceType) {
        TYPE_BLUETOOTH_SCO -> CallRouteCategory.BLUETOOTH_SCO
        TYPE_BLE_HEADSET,
        TYPE_BLE_SPEAKER -> CallRouteCategory.BLUETOOTH_LE_AUDIO
        TYPE_HEARING_AID -> CallRouteCategory.HEARING_AID
        TYPE_WIRED_HEADSET,
        TYPE_WIRED_HEADPHONES -> CallRouteCategory.WIRED_HEADSET
        TYPE_USB_HEADSET,
        TYPE_USB_DEVICE -> CallRouteCategory.USB_HEADSET
        TYPE_BUILTIN_SPEAKER,
        TYPE_BUILTIN_SPEAKER_SAFE -> CallRouteCategory.SPEAKER
        TYPE_BUILTIN_EARPIECE -> CallRouteCategory.EARPIECE
        else -> CallRouteCategory.SYSTEM_DEFAULT
    }

    /**
     * Tracks transitions of Telecom's `AudioManager.communicationDevice` so that an explicit
     * switch away from Bluetooth (e.g., `TYPE_BLUETOOTH_SCO -> TYPE_BUILTIN_EARPIECE` or `null`)
     * is never overridden by a still-tearing-down `isBluetoothScoOn == true` flag.
     */
    fun advanceTrackerState(
        prev: RouteTrackerState,
        currentCommDeviceType: Int?,
        isBluetoothScoOn: Boolean,
        scoAudioState: Int
    ): RouteTrackerState {
        if (isBluetoothCommunicationType(currentCommDeviceType)) {
            return RouteTrackerState(
                lastCommunicationDeviceType = currentCommDeviceType,
                suppressLegacyScoFallback = false
            )
        }

        val scoStillActiveOrTearingDown =
            scoAudioState != SCO_AUDIO_STATE_DISCONNECTED &&
                scoAudioState != SCO_AUDIO_STATE_ERROR &&
                (isBluetoothScoOn ||
                    scoAudioState == SCO_AUDIO_STATE_CONNECTED ||
                    scoAudioState == SCO_AUDIO_STATE_CONNECTING)

        val switchedAwayFromExplicitBt =
            isBluetoothCommunicationType(prev.lastCommunicationDeviceType) &&
                !isBluetoothCommunicationType(currentCommDeviceType)

        val nextSuppress = when {
            switchedAwayFromExplicitBt -> scoStillActiveOrTearingDown
            prev.suppressLegacyScoFallback -> scoStillActiveOrTearingDown
            else -> false
        }

        return RouteTrackerState(
            lastCommunicationDeviceType = currentCommDeviceType,
            suppressLegacyScoFallback = nextSuppress
        )
    }

    fun resolve(state: SystemAudioState): ResolvedCallAudioRoute {
        val comm = state.communicationDevice
        if (comm != null) {
            return when (comm.type) {
                TYPE_BLE_HEADSET -> {
                    val out = findMatchingSink(comm, state.outputDevices)
                    val inp = findMatchingInput(TYPE_BLE_HEADSET, out?.address ?: comm.address, state.inputDevices)
                    ResolvedCallAudioRoute(
                        category = CallRouteCategory.BLUETOOTH_LE_AUDIO,
                        preferredOutputId = out?.id,
                        preferredInputId = inp?.id,
                        reason = "commDevice=BLE_HEADSET"
                    )
                }

                TYPE_BLE_SPEAKER -> {
                    val out = findMatchingSink(comm, state.outputDevices)
                    ResolvedCallAudioRoute(
                        category = CallRouteCategory.BLUETOOTH_LE_AUDIO,
                        preferredOutputId = out?.id,
                        preferredInputId = null,
                        reason = "commDevice=BLE_SPEAKER"
                    )
                }

                TYPE_BLUETOOTH_SCO -> {
                    val out = findMatchingSink(comm, state.outputDevices)
                    val inp = findMatchingInput(TYPE_BLUETOOTH_SCO, out?.address ?: comm.address, state.inputDevices)
                    ResolvedCallAudioRoute(
                        category = CallRouteCategory.BLUETOOTH_SCO,
                        preferredOutputId = out?.id,
                        preferredInputId = inp?.id,
                        reason = "commDevice=BLUETOOTH_SCO"
                    )
                }

                TYPE_HEARING_AID -> {
                    val out = findMatchingSink(comm, state.outputDevices)
                    ResolvedCallAudioRoute(
                        category = CallRouteCategory.HEARING_AID,
                        preferredOutputId = out?.id,
                        preferredInputId = null,
                        reason = "commDevice=HEARING_AID"
                    )
                }

                TYPE_WIRED_HEADSET -> {
                    val out = findMatchingSink(comm, state.outputDevices)
                    val inp = findMatchingInput(TYPE_WIRED_HEADSET, out?.address ?: comm.address, state.inputDevices)
                    ResolvedCallAudioRoute(
                        category = CallRouteCategory.WIRED_HEADSET,
                        preferredOutputId = out?.id,
                        preferredInputId = inp?.id,
                        reason = "commDevice=WIRED_HEADSET"
                    )
                }

                TYPE_WIRED_HEADPHONES -> {
                    val out = findMatchingSink(comm, state.outputDevices)
                    ResolvedCallAudioRoute(
                        category = CallRouteCategory.WIRED_HEADSET,
                        preferredOutputId = out?.id,
                        preferredInputId = null,
                        reason = "commDevice=WIRED_HEADPHONES"
                    )
                }

                TYPE_USB_HEADSET,
                TYPE_USB_DEVICE -> {
                    val out = findMatchingSink(comm, state.outputDevices)
                    val inp = findMatchingInput(comm.type, out?.address ?: comm.address, state.inputDevices)
                    ResolvedCallAudioRoute(
                        category = CallRouteCategory.USB_HEADSET,
                        preferredOutputId = out?.id,
                        preferredInputId = inp?.id,
                        reason = "commDevice=${deviceTypeName(comm.type)}"
                    )
                }

                TYPE_BUILTIN_SPEAKER,
                TYPE_BUILTIN_SPEAKER_SAFE -> {
                    val out = findMatchingSink(comm, state.outputDevices)
                    ResolvedCallAudioRoute(
                        category = CallRouteCategory.SPEAKER,
                        preferredOutputId = out?.id,
                        preferredInputId = null,
                        reason = "commDevice=${deviceTypeName(comm.type)}"
                    )
                }

                TYPE_BUILTIN_EARPIECE -> {
                    // On Android 14 / legacy Telecom (CallAudioRouteStateMachine), HFP SCO may be
                    // opened via BluetoothHeadset.connectAudio() while getCommunicationDevice()
                    // still returns defaultCommunicationDevice() = TYPE_BUILTIN_EARPIECE.
                    if (shouldUseLegacyScoFallback(state)) {
                        val scoOut = state.outputDevices.firstOrNull { it.isSink && it.type == TYPE_BLUETOOTH_SCO }
                        if (scoOut != null) {
                            val scoIn = findMatchingInput(TYPE_BLUETOOTH_SCO, scoOut.address, state.inputDevices)
                            return ResolvedCallAudioRoute(
                                category = CallRouteCategory.BLUETOOTH_SCO,
                                preferredOutputId = scoOut.id,
                                preferredInputId = scoIn?.id,
                                reason = "legacyScoOverDefaultEarpiece"
                            )
                        }
                    }
                    val out = findMatchingSink(comm, state.outputDevices)
                    ResolvedCallAudioRoute(
                        category = CallRouteCategory.EARPIECE,
                        preferredOutputId = out?.id,
                        preferredInputId = null,
                        reason = "commDevice=EARPIECE"
                    )
                }

                else -> {
                    val out = findMatchingSink(comm, state.outputDevices)
                    ResolvedCallAudioRoute(
                        category = CallRouteCategory.SYSTEM_DEFAULT,
                        preferredOutputId = out?.id,
                        preferredInputId = null,
                        reason = "commDevice=${deviceTypeName(comm.type)}"
                    )
                }
            }
        }

        // communicationDevice == null: inspect legacy SCO / speakerphone signals before falling back
        if (shouldUseLegacyScoFallback(state)) {
            val scoOut = state.outputDevices.firstOrNull { it.isSink && it.type == TYPE_BLUETOOTH_SCO }
            if (scoOut != null) {
                val scoIn = findMatchingInput(TYPE_BLUETOOTH_SCO, scoOut.address, state.inputDevices)
                return ResolvedCallAudioRoute(
                    category = CallRouteCategory.BLUETOOTH_SCO,
                    preferredOutputId = scoOut.id,
                    preferredInputId = scoIn?.id,
                    reason = "legacyScoActive(commNull)"
                )
            }
        }

        if (state.isSpeakerphoneOn) {
            val spkOut = state.outputDevices.firstOrNull {
                it.isSink && (it.type == TYPE_BUILTIN_SPEAKER || it.type == TYPE_BUILTIN_SPEAKER_SAFE)
            }
            if (spkOut != null) {
                return ResolvedCallAudioRoute(
                    category = CallRouteCategory.SPEAKER,
                    preferredOutputId = spkOut.id,
                    preferredInputId = null,
                    reason = "legacySpeakerOn(commNull)"
                )
            }
        }

        return ResolvedCallAudioRoute(
            category = CallRouteCategory.SYSTEM_DEFAULT,
            preferredOutputId = null,
            preferredInputId = null,
            reason = "systemDefault(commNull)"
        )
    }

    /**
     * Returns `true` when the live `AudioTrack` should be recreated so AudioPolicyManager can
     * re-select a compatible output mixPort / HAL module (e.g., transitioning out of MODE_IN_CALL
     * or MODE_NORMAL into MODE_IN_COMMUNICATION, or escaping a track stuck on speaker when
     * Bluetooth SCO / LE Audio is active).
     */
    fun shouldRebuildOutputTrack(
        openedInMode: Int,
        currentMode: Int,
        target: ResolvedCallAudioRoute,
        actualRoutedOutputType: Int?,
        actualRoutedOutputId: Int?
    ): Boolean {
        if (openedInMode != MODE_IN_COMMUNICATION && currentMode == MODE_IN_COMMUNICATION) {
            return true
        }
        if (target.category == CallRouteCategory.SYSTEM_DEFAULT) {
            return false
        }
        if (actualRoutedOutputType == null) {
            return false
        }
        if (categoryForOutputType(actualRoutedOutputType) != target.category) {
            return true
        }
        if (target.preferredOutputId != null &&
            actualRoutedOutputId != null &&
            target.preferredOutputId != actualRoutedOutputId &&
            (target.category == CallRouteCategory.BLUETOOTH_SCO ||
                target.category == CallRouteCategory.BLUETOOTH_LE_AUDIO ||
                target.category == CallRouteCategory.HEARING_AID ||
                target.category == CallRouteCategory.USB_HEADSET)
        ) {
            return true
        }
        return false
    }

    /**
     * Returns `true` when the live `AudioRecord` should be recreated to re-bind capture to the
     * active route's microphone (e.g., entering MODE_IN_COMMUNICATION, failing to capture from a
     * BT SCO / BLE headset mic, or staying stuck on a BT mic after switching to speaker/earpiece).
     */
    fun shouldRebuildInputRecord(
        openedInMode: Int,
        currentMode: Int,
        target: ResolvedCallAudioRoute,
        actualRoutedInputType: Int?,
        actualRoutedInputId: Int?
    ): Boolean {
        if (openedInMode != MODE_IN_COMMUNICATION && currentMode == MODE_IN_COMMUNICATION) {
            return true
        }
        val expectedInputId = target.preferredInputId
        if (expectedInputId != null) {
            if (actualRoutedInputId != null && actualRoutedInputId != expectedInputId) {
                return true
            }
            return false
        }
        // Target has no explicit preferred input (speaker, earpiece, wired headphones, hearing aid,
        // system default, or BT without an exposed source descriptor): rebuild only if the recorder
        // is stuck on a Bluetooth mic that does not match the target category.
        if (actualRoutedInputType == TYPE_BLUETOOTH_SCO && target.category != CallRouteCategory.BLUETOOTH_SCO) {
            return true
        }
        if (actualRoutedInputType == TYPE_BLE_HEADSET && target.category != CallRouteCategory.BLUETOOTH_LE_AUDIO) {
            return true
        }
        return false
    }

    private fun shouldUseLegacyScoFallback(state: SystemAudioState): Boolean {
        if (state.suppressLegacyScoFallback) return false
        if (state.scoAudioState == SCO_AUDIO_STATE_DISCONNECTED ||
            state.scoAudioState == SCO_AUDIO_STATE_ERROR
        ) {
            return false
        }
        return state.scoAudioState == SCO_AUDIO_STATE_CONNECTED || state.isBluetoothScoOn
    }

    private fun findMatchingSink(
        target: AudioDeviceDescriptor,
        outputs: List<AudioDeviceDescriptor>
    ): AudioDeviceDescriptor? {
        outputs.firstOrNull { it.isSink && it.id == target.id }?.let { return it }
        if (target.address.isNotBlank()) {
            outputs.firstOrNull {
                it.isSink && it.type == target.type && it.address.equals(target.address, ignoreCase = true)
            }?.let { return it }
        }
        outputs.firstOrNull { it.isSink && it.type == target.type }?.let { return it }
        return if (target.isSink) target else null
    }

    private fun findMatchingInput(
        targetType: Int,
        targetAddress: String,
        inputs: List<AudioDeviceDescriptor>
    ): AudioDeviceDescriptor? {
        return when (targetType) {
            TYPE_BLUETOOTH_SCO,
            TYPE_BLE_HEADSET -> {
                if (targetAddress.isNotBlank()) {
                    inputs.firstOrNull {
                        it.isSource && it.type == targetType && it.address.equals(targetAddress, ignoreCase = true)
                    }?.let { return it }
                }
                inputs.firstOrNull { it.isSource && it.type == targetType }
            }

            TYPE_WIRED_HEADSET -> {
                inputs.firstOrNull { it.isSource && it.type == TYPE_WIRED_HEADSET }
            }

            TYPE_USB_HEADSET,
            TYPE_USB_DEVICE -> {
                if (targetAddress.isNotBlank()) {
                    inputs.firstOrNull {
                        it.isSource &&
                            (it.type == TYPE_USB_HEADSET || it.type == TYPE_USB_DEVICE) &&
                            it.address.equals(targetAddress, ignoreCase = true)
                    }?.let { return it }
                }
                inputs.firstOrNull { it.isSource && it.type == targetType }
                    ?: inputs.firstOrNull {
                        it.isSource && (it.type == TYPE_USB_HEADSET || it.type == TYPE_USB_DEVICE)
                    }
            }

            else -> null
        }
    }

    fun deviceTypeName(type: Int): String = when (type) {
        TYPE_BUILTIN_EARPIECE -> "EARPIECE(1)"
        TYPE_BUILTIN_SPEAKER -> "SPEAKER(2)"
        TYPE_WIRED_HEADSET -> "WIRED_HEADSET(3)"
        TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES(4)"
        TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO(7)"
        TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP(8)"
        TYPE_USB_DEVICE -> "USB_DEVICE(11)"
        TYPE_BUILTIN_MIC -> "BUILTIN_MIC(15)"
        TYPE_USB_HEADSET -> "USB_HEADSET(22)"
        TYPE_HEARING_AID -> "HEARING_AID(23)"
        TYPE_BUILTIN_SPEAKER_SAFE -> "SPEAKER_SAFE(24)"
        TYPE_BLE_HEADSET -> "BLE_HEADSET(26)"
        TYPE_BLE_SPEAKER -> "BLE_SPEAKER(27)"
        else -> "TYPE($type)"
    }

    fun audioModeName(mode: Int): String = when (mode) {
        MODE_NORMAL -> "MODE_NORMAL(0)"
        MODE_RINGTONE -> "MODE_RINGTONE(1)"
        MODE_IN_CALL -> "MODE_IN_CALL(2)"
        MODE_IN_COMMUNICATION -> "MODE_IN_COMMUNICATION(3)"
        else -> "MODE($mode)"
    }
}
