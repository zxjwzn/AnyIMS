package io.github.anyims.media

import io.github.anyims.media.CallAudioRoutePolicy.AudioDeviceDescriptor
import io.github.anyims.media.CallAudioRoutePolicy.CallRouteCategory
import io.github.anyims.media.CallAudioRoutePolicy.MODE_IN_CALL
import io.github.anyims.media.CallAudioRoutePolicy.MODE_IN_COMMUNICATION
import io.github.anyims.media.CallAudioRoutePolicy.MODE_NORMAL
import io.github.anyims.media.CallAudioRoutePolicy.MODE_RINGTONE
import io.github.anyims.media.CallAudioRoutePolicy.MismatchRebuildDecision
import io.github.anyims.media.CallAudioRoutePolicy.ResolvedCallAudioRoute
import io.github.anyims.media.CallAudioRoutePolicy.RouteTrackerState
import io.github.anyims.media.CallAudioRoutePolicy.SCO_AUDIO_STATE_CONNECTED
import io.github.anyims.media.CallAudioRoutePolicy.SCO_AUDIO_STATE_CONNECTING
import io.github.anyims.media.CallAudioRoutePolicy.SCO_AUDIO_STATE_DISCONNECTED
import io.github.anyims.media.CallAudioRoutePolicy.SCO_AUDIO_STATE_ERROR
import io.github.anyims.media.CallAudioRoutePolicy.SCO_AUDIO_STATE_UNKNOWN
import io.github.anyims.media.CallAudioRoutePolicy.SystemAudioState
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_BLE_HEADSET
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_BLE_SPEAKER
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_BLUETOOTH_SCO
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_BUILTIN_EARPIECE
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_BUILTIN_MIC
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_BUILTIN_SPEAKER
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_BUILTIN_SPEAKER_SAFE
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_HEARING_AID
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_USB_DEVICE
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_USB_HEADSET
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_WIRED_HEADPHONES
import io.github.anyims.media.CallAudioRoutePolicy.TYPE_WIRED_HEADSET
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioRoutePolicyTest {

    private val earpieceOut = AudioDeviceDescriptor(id = 1, type = TYPE_BUILTIN_EARPIECE, isSink = true, productName = "Earpiece")
    private val speakerOut = AudioDeviceDescriptor(id = 2, type = TYPE_BUILTIN_SPEAKER, isSink = true, productName = "Speaker")
    private val speakerSafeOut = AudioDeviceDescriptor(id = 24, type = TYPE_BUILTIN_SPEAKER_SAFE, isSink = true, productName = "SpeakerSafe")
    private val builtinMicIn = AudioDeviceDescriptor(id = 15, type = TYPE_BUILTIN_MIC, isSource = true, productName = "BuiltInMic")

    private val bt1Out = AudioDeviceDescriptor(id = 101, type = TYPE_BLUETOOTH_SCO, address = "AA:BB:CC:11:22:33", isSink = true, productName = "Buds1")
    private val bt1In = AudioDeviceDescriptor(id = 201, type = TYPE_BLUETOOTH_SCO, address = "AA:BB:CC:11:22:33", isSource = true, productName = "Buds1")
    private val bt2Out = AudioDeviceDescriptor(id = 102, type = TYPE_BLUETOOTH_SCO, address = "DD:EE:FF:44:55:66", isSink = true, productName = "CarKit")
    private val bt2In = AudioDeviceDescriptor(id = 202, type = TYPE_BLUETOOTH_SCO, address = "dd:ee:ff:44:55:66", isSource = true, productName = "CarKit")

    private val bleOut = AudioDeviceDescriptor(id = 126, type = TYPE_BLE_HEADSET, address = "11:22:33:44:55:66", isSink = true, productName = "LEBuds")
    private val bleIn = AudioDeviceDescriptor(id = 226, type = TYPE_BLE_HEADSET, address = "11:22:33:44:55:66", isSource = true, productName = "LEBuds")
    private val bleSpeakerOut = AudioDeviceDescriptor(id = 127, type = TYPE_BLE_SPEAKER, address = "77:88:99:AA:BB:CC", isSink = true, productName = "LESpeaker")
    private val hearingAidOut = AudioDeviceDescriptor(id = 123, type = TYPE_HEARING_AID, address = "00:11:22:33:44:55", isSink = true, productName = "HearingAid")

    private val wiredHeadsetOut = AudioDeviceDescriptor(id = 103, type = TYPE_WIRED_HEADSET, isSink = true, productName = "WiredHS")
    private val wiredHeadsetIn = AudioDeviceDescriptor(id = 203, type = TYPE_WIRED_HEADSET, isSource = true, productName = "WiredHS")
    private val wiredHeadphonesOut = AudioDeviceDescriptor(id = 104, type = TYPE_WIRED_HEADPHONES, isSink = true, productName = "WiredHP")

    private val usbHeadsetOut = AudioDeviceDescriptor(id = 122, type = TYPE_USB_HEADSET, address = "card=1;device=0", isSink = true, productName = "UsbHeadset")
    private val usbHeadsetIn = AudioDeviceDescriptor(id = 222, type = TYPE_USB_HEADSET, address = "card=1;device=0", isSource = true, productName = "UsbHeadset")
    private val usbDeviceOut = AudioDeviceDescriptor(id = 111, type = TYPE_USB_DEVICE, address = "card=2;device=0", isSink = true, productName = "UsbDac")
    private val usbDeviceIn = AudioDeviceDescriptor(id = 211, type = TYPE_USB_DEVICE, address = "card=2;device=0", isSource = true, productName = "UsbDac")

    @Test
    fun bluetoothScoCommDeviceResolvesPairedSinkAndMic() {
        val resolved = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = bt1Out,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_CONNECTED,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In)
            )
        )
        assertEquals(CallRouteCategory.BLUETOOTH_SCO, resolved.category)
        assertEquals(bt1Out.id, resolved.preferredOutputId)
        assertEquals(bt1In.id, resolved.preferredInputId)
    }

    @Test
    fun multipleBluetoothHeadsetsPairMicByMacAddressCaseInsensitive() {
        val resolved = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = bt2Out,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_CONNECTED,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out, bt2Out),
                inputDevices = listOf(builtinMicIn, bt1In, bt2In)
            )
        )
        assertEquals(CallRouteCategory.BLUETOOTH_SCO, resolved.category)
        assertEquals(bt2Out.id, resolved.preferredOutputId)
        assertEquals(bt2In.id, resolved.preferredInputId)
    }

    @Test
    fun bleHeadsetAndBleSpeakerRoutesResolveAppropriately() {
        val bleHeadsetResolved = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = bleOut,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bleOut),
                inputDevices = listOf(builtinMicIn, bleIn)
            )
        )
        assertEquals(CallRouteCategory.BLUETOOTH_LE_AUDIO, bleHeadsetResolved.category)
        assertEquals(bleOut.id, bleHeadsetResolved.preferredOutputId)
        assertEquals(bleIn.id, bleHeadsetResolved.preferredInputId)

        val bleSpeakerResolved = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = bleSpeakerOut,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bleSpeakerOut),
                inputDevices = listOf(builtinMicIn, bleIn)
            )
        )
        assertEquals(CallRouteCategory.BLUETOOTH_LE_AUDIO, bleSpeakerResolved.category)
        assertEquals(bleSpeakerOut.id, bleSpeakerResolved.preferredOutputId)
        assertNull(bleSpeakerResolved.preferredInputId)
    }

    @Test
    fun hearingAidResolvesSinkWithSystemMic() {
        val resolved = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = hearingAidOut,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, hearingAidOut),
                inputDevices = listOf(builtinMicIn)
            )
        )
        assertEquals(CallRouteCategory.HEARING_AID, resolved.category)
        assertEquals(hearingAidOut.id, resolved.preferredOutputId)
        assertNull(resolved.preferredInputId)
    }

    @Test
    fun wiredHeadsetPairsMicWhileWiredHeadphonesUseSystemMic() {
        val headset = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = wiredHeadsetOut,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, wiredHeadsetOut),
                inputDevices = listOf(builtinMicIn, wiredHeadsetIn)
            )
        )
        assertEquals(CallRouteCategory.WIRED_HEADSET, headset.category)
        assertEquals(wiredHeadsetOut.id, headset.preferredOutputId)
        assertEquals(wiredHeadsetIn.id, headset.preferredInputId)

        val headphones = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = wiredHeadphonesOut,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, wiredHeadphonesOut),
                inputDevices = listOf(builtinMicIn)
            )
        )
        assertEquals(CallRouteCategory.WIRED_HEADSET, headphones.category)
        assertEquals(wiredHeadphonesOut.id, headphones.preferredOutputId)
        assertNull(headphones.preferredInputId)
    }

    @Test
    fun usbHeadsetAndUsbDevicePairInputByAddressOrType() {
        val usbHs = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = usbHeadsetOut,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, usbHeadsetOut),
                inputDevices = listOf(builtinMicIn, usbDeviceIn, usbHeadsetIn)
            )
        )
        assertEquals(CallRouteCategory.USB_HEADSET, usbHs.category)
        assertEquals(usbHeadsetOut.id, usbHs.preferredOutputId)
        assertEquals(usbHeadsetIn.id, usbHs.preferredInputId)

        val usbDev = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = usbDeviceOut,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, usbDeviceOut),
                inputDevices = listOf(builtinMicIn, usbHeadsetIn, usbDeviceIn)
            )
        )
        assertEquals(CallRouteCategory.USB_HEADSET, usbDev.category)
        assertEquals(usbDeviceOut.id, usbDev.preferredOutputId)
        assertEquals(usbDeviceIn.id, usbDev.preferredInputId)
    }

    @Test
    fun speakerAndSpeakerSafeClearBluetoothInputPreference() {
        val speaker = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = speakerOut,
                isBluetoothScoOn = true,
                isSpeakerphoneOn = true,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In)
            )
        )
        assertEquals(CallRouteCategory.SPEAKER, speaker.category)
        assertEquals(speakerOut.id, speaker.preferredOutputId)
        assertNull(speaker.preferredInputId)

        val speakerSafe = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = speakerSafeOut,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = true,
                outputDevices = listOf(earpieceOut, speakerSafeOut),
                inputDevices = listOf(builtinMicIn)
            )
        )
        assertEquals(CallRouteCategory.SPEAKER, speakerSafe.category)
        assertEquals(speakerSafeOut.id, speakerSafe.preferredOutputId)
        assertNull(speakerSafe.preferredInputId)

        val legacySpeaker = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = null,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = true,
                outputDevices = listOf(earpieceOut, speakerOut),
                inputDevices = listOf(builtinMicIn)
            )
        )
        assertEquals(CallRouteCategory.SPEAKER, legacySpeaker.category)
        assertEquals(speakerOut.id, legacySpeaker.preferredOutputId)
        assertNull(legacySpeaker.preferredInputId)
    }

    @Test
    fun earpieceAndSystemDefaultWhenNoBluetoothActive() {
        val earpiece = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = earpieceOut,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In)
            )
        )
        assertEquals(CallRouteCategory.EARPIECE, earpiece.category)
        assertEquals(earpieceOut.id, earpiece.preferredOutputId)
        assertNull(earpiece.preferredInputId)

        val systemDefault = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = null,
                isBluetoothScoOn = false,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In)
            )
        )
        assertEquals(CallRouteCategory.SYSTEM_DEFAULT, systemDefault.category)
        assertNull(systemDefault.preferredOutputId)
        assertNull(systemDefault.preferredInputId)
    }

    @Test
    fun legacyAndroid14ScoFallbackWorksWhenCommDeviceIsNullOrDefaultEarpiece() {
        val overDefaultEarpiece = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = earpieceOut,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_CONNECTED,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In)
            )
        )
        assertEquals(CallRouteCategory.BLUETOOTH_SCO, overDefaultEarpiece.category)
        assertEquals(bt1Out.id, overDefaultEarpiece.preferredOutputId)
        assertEquals(bt1In.id, overDefaultEarpiece.preferredInputId)

        val overNullComm = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = null,
                isBluetoothScoOn = false,
                scoAudioState = SCO_AUDIO_STATE_CONNECTED,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In)
            )
        )
        assertEquals(CallRouteCategory.BLUETOOTH_SCO, overNullComm.category)
        assertEquals(bt1Out.id, overNullComm.preferredOutputId)
        assertEquals(bt1In.id, overNullComm.preferredInputId)
    }

    @Test
    fun switchingFromExplicitBluetoothToEarpieceSuppressesTransientScoBounceBack() {
        // Step 1: Active on Bluetooth SCO via Telecom communicationDevice
        var tracker = CallAudioRoutePolicy.advanceTrackerState(
            prev = RouteTrackerState(),
            currentCommDeviceType = TYPE_BLUETOOTH_SCO,
            isBluetoothScoOn = true,
            scoAudioState = SCO_AUDIO_STATE_CONNECTED
        )
        assertFalse(tracker.suppressLegacyScoFallback)

        // Step 2: User taps Earpiece in Dialer UI; commDevice flips to EARPIECE immediately while
        // Bluetooth SCO teardown still lags (isBluetoothScoOn == true, scoAudioState == CONNECTED).
        tracker = CallAudioRoutePolicy.advanceTrackerState(
            prev = tracker,
            currentCommDeviceType = TYPE_BUILTIN_EARPIECE,
            isBluetoothScoOn = true,
            scoAudioState = SCO_AUDIO_STATE_CONNECTED
        )
        assertTrue(tracker.suppressLegacyScoFallback)

        val resolvedDuringTeardown = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = earpieceOut,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_CONNECTED,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In),
                suppressLegacyScoFallback = tracker.suppressLegacyScoFallback
            )
        )
        assertEquals(CallRouteCategory.EARPIECE, resolvedDuringTeardown.category)
        assertEquals(earpieceOut.id, resolvedDuringTeardown.preferredOutputId)
        assertNull(resolvedDuringTeardown.preferredInputId)

        // Step 3: SCO teardown completes -> suppression automatically resets
        tracker = CallAudioRoutePolicy.advanceTrackerState(
            prev = tracker,
            currentCommDeviceType = TYPE_BUILTIN_EARPIECE,
            isBluetoothScoOn = false,
            scoAudioState = SCO_AUDIO_STATE_DISCONNECTED
        )
        assertFalse(tracker.suppressLegacyScoFallback)

        // Step 4: User switches back to Bluetooth -> works cleanly via both modern and legacy paths
        tracker = CallAudioRoutePolicy.advanceTrackerState(
            prev = tracker,
            currentCommDeviceType = TYPE_BLUETOOTH_SCO,
            isBluetoothScoOn = true,
            scoAudioState = SCO_AUDIO_STATE_CONNECTED
        )
        assertFalse(tracker.suppressLegacyScoFallback)
        val backToBt = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = bt1Out,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_CONNECTED,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In),
                suppressLegacyScoFallback = tracker.suppressLegacyScoFallback
            )
        )
        assertEquals(CallRouteCategory.BLUETOOTH_SCO, backToBt.category)
        assertEquals(bt1Out.id, backToBt.preferredOutputId)
        assertEquals(bt1In.id, backToBt.preferredInputId)
    }

    @Test
    fun switchingFromExplicitBluetoothToNullSuppressesTransientScoBounceBack() {
        var tracker = CallAudioRoutePolicy.advanceTrackerState(
            prev = RouteTrackerState(),
            currentCommDeviceType = TYPE_BLUETOOTH_SCO,
            isBluetoothScoOn = true,
            scoAudioState = SCO_AUDIO_STATE_CONNECTED
        )
        tracker = CallAudioRoutePolicy.advanceTrackerState(
            prev = tracker,
            currentCommDeviceType = null,
            isBluetoothScoOn = true,
            scoAudioState = SCO_AUDIO_STATE_UNKNOWN
        )
        assertTrue(tracker.suppressLegacyScoFallback)

        val resolved = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = null,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_UNKNOWN,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In),
                suppressLegacyScoFallback = tracker.suppressLegacyScoFallback
            )
        )
        assertEquals(CallRouteCategory.SYSTEM_DEFAULT, resolved.category)
        assertNull(resolved.preferredOutputId)
        assertNull(resolved.preferredInputId)
    }

    @Test
    fun switchingBluetoothToSpeakerThenEarpieceDuringScoTeardownKeepsSuppression() {
        var tracker = CallAudioRoutePolicy.advanceTrackerState(
            prev = RouteTrackerState(),
            currentCommDeviceType = TYPE_BLUETOOTH_SCO,
            isBluetoothScoOn = true,
            scoAudioState = SCO_AUDIO_STATE_CONNECTED
        )
        // BT -> Speaker while SCO is still tearing down
        tracker = CallAudioRoutePolicy.advanceTrackerState(
            prev = tracker,
            currentCommDeviceType = TYPE_BUILTIN_SPEAKER,
            isBluetoothScoOn = true,
            scoAudioState = SCO_AUDIO_STATE_CONNECTING
        )
        assertTrue(tracker.suppressLegacyScoFallback)

        // Speaker -> Earpiece while SCO flag STILL hasn't dropped
        tracker = CallAudioRoutePolicy.advanceTrackerState(
            prev = tracker,
            currentCommDeviceType = TYPE_BUILTIN_EARPIECE,
            isBluetoothScoOn = true,
            scoAudioState = SCO_AUDIO_STATE_CONNECTED
        )
        assertTrue(tracker.suppressLegacyScoFallback)

        val resolved = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = earpieceOut,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_CONNECTED,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In),
                suppressLegacyScoFallback = tracker.suppressLegacyScoFallback
            )
        )
        assertEquals(CallRouteCategory.EARPIECE, resolved.category)
        assertEquals(earpieceOut.id, resolved.preferredOutputId)
        assertNull(resolved.preferredInputId)
    }

    @Test
    fun scoAudioStateDisconnectedOrErrorImmediatelyBlocksLegacyScoFallback() {
        val disconnected = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = earpieceOut,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_DISCONNECTED,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In)
            )
        )
        assertEquals(CallRouteCategory.EARPIECE, disconnected.category)
        assertEquals(earpieceOut.id, disconnected.preferredOutputId)
        assertNull(disconnected.preferredInputId)

        val error = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = null,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_ERROR,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut, bt1Out),
                inputDevices = listOf(builtinMicIn, bt1In)
            )
        )
        assertEquals(CallRouteCategory.SYSTEM_DEFAULT, error.category)
        assertNull(error.preferredOutputId)
    }

    @Test
    fun midCallBluetoothDisconnectFallsBackCleanlyWithoutStaleDeviceId() {
        val resolvedEarpiece = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = earpieceOut,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_CONNECTED,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut), // BT device already removed
                inputDevices = listOf(builtinMicIn)
            )
        )
        assertEquals(CallRouteCategory.EARPIECE, resolvedEarpiece.category)
        assertEquals(earpieceOut.id, resolvedEarpiece.preferredOutputId)
        assertNull(resolvedEarpiece.preferredInputId)

        val resolvedNull = CallAudioRoutePolicy.resolve(
            SystemAudioState(
                audioMode = MODE_IN_COMMUNICATION,
                communicationDevice = null,
                isBluetoothScoOn = true,
                scoAudioState = SCO_AUDIO_STATE_CONNECTED,
                isSpeakerphoneOn = false,
                outputDevices = listOf(earpieceOut, speakerOut),
                inputDevices = listOf(builtinMicIn)
            )
        )
        assertEquals(CallRouteCategory.SYSTEM_DEFAULT, resolvedNull.category)
        assertNull(resolvedNull.preferredOutputId)
        assertNull(resolvedNull.preferredInputId)
    }

    @Test
    fun fullMidCallRouteSwitchSequence() {
        var tracker = RouteTrackerState()

        fun step(
            comm: AudioDeviceDescriptor?,
            scoOn: Boolean,
            scoState: Int,
            spkOn: Boolean,
            outs: List<AudioDeviceDescriptor>,
            ins: List<AudioDeviceDescriptor>
        ): ResolvedCallAudioRoute {
            tracker = CallAudioRoutePolicy.advanceTrackerState(tracker, comm?.type, scoOn, scoState)
            return CallAudioRoutePolicy.resolve(
                SystemAudioState(
                    audioMode = MODE_IN_COMMUNICATION,
                    communicationDevice = comm,
                    isBluetoothScoOn = scoOn,
                    scoAudioState = scoState,
                    isSpeakerphoneOn = spkOn,
                    outputDevices = outs,
                    inputDevices = ins,
                    suppressLegacyScoFallback = tracker.suppressLegacyScoFallback
                )
            )
        }

        val allOuts = listOf(earpieceOut, speakerOut, bt1Out, wiredHeadsetOut, bleOut)
        val allIns = listOf(builtinMicIn, bt1In, wiredHeadsetIn, bleIn)

        // 1. Start on Bluetooth HFP/SCO
        val s1 = step(bt1Out, true, SCO_AUDIO_STATE_CONNECTED, false, allOuts, allIns)
        assertEquals(CallRouteCategory.BLUETOOTH_SCO, s1.category)
        assertEquals(bt1Out.id, s1.preferredOutputId)
        assertEquals(bt1In.id, s1.preferredInputId)

        // 2. Switch to Speaker
        val s2 = step(speakerOut, false, SCO_AUDIO_STATE_DISCONNECTED, true, allOuts, allIns)
        assertEquals(CallRouteCategory.SPEAKER, s2.category)
        assertEquals(speakerOut.id, s2.preferredOutputId)
        assertNull(s2.preferredInputId)

        // 3. Switch to Earpiece
        val s3 = step(earpieceOut, false, SCO_AUDIO_STATE_DISCONNECTED, false, allOuts, allIns)
        assertEquals(CallRouteCategory.EARPIECE, s3.category)
        assertEquals(earpieceOut.id, s3.preferredOutputId)
        assertNull(s3.preferredInputId)

        // 4. Plug in Wired Headset
        val s4 = step(wiredHeadsetOut, false, SCO_AUDIO_STATE_DISCONNECTED, false, allOuts, allIns)
        assertEquals(CallRouteCategory.WIRED_HEADSET, s4.category)
        assertEquals(wiredHeadsetOut.id, s4.preferredOutputId)
        assertEquals(wiredHeadsetIn.id, s4.preferredInputId)

        // 5. Switch to LE Audio headset
        val s5 = step(bleOut, false, SCO_AUDIO_STATE_DISCONNECTED, false, allOuts, allIns)
        assertEquals(CallRouteCategory.BLUETOOTH_LE_AUDIO, s5.category)
        assertEquals(bleOut.id, s5.preferredOutputId)
        assertEquals(bleIn.id, s5.preferredInputId)

        // 6. LE Audio disconnects -> falls back to Earpiece
        val s6 = step(
            earpieceOut, false, SCO_AUDIO_STATE_DISCONNECTED, false,
            listOf(earpieceOut, speakerOut), listOf(builtinMicIn)
        )
        assertEquals(CallRouteCategory.EARPIECE, s6.category)
        assertEquals(earpieceOut.id, s6.preferredOutputId)
        assertNull(s6.preferredInputId)
    }

    @Test
    fun shouldRebuildOutputTrackTriggersOnModeTransitionAndMismatchedDevice() {
        val btTarget = ResolvedCallAudioRoute(CallRouteCategory.BLUETOOTH_SCO, bt1Out.id, bt1In.id, "bt1")
        val bt2Target = ResolvedCallAudioRoute(CallRouteCategory.BLUETOOTH_SCO, bt2Out.id, bt2In.id, "bt2")
        val spkTarget = ResolvedCallAudioRoute(CallRouteCategory.SPEAKER, speakerOut.id, null, "spk")
        val defaultTarget = ResolvedCallAudioRoute(CallRouteCategory.SYSTEM_DEFAULT, null, null, "default")

        // Mode transition from NORMAL / RINGTONE / IN_CALL into IN_COMMUNICATION always rebuilds
        assertTrue(CallAudioRoutePolicy.shouldRebuildOutputTrack(MODE_NORMAL, MODE_IN_COMMUNICATION, btTarget, TYPE_BLUETOOTH_SCO, bt1Out.id))
        assertTrue(CallAudioRoutePolicy.shouldRebuildOutputTrack(MODE_RINGTONE, MODE_IN_COMMUNICATION, defaultTarget, TYPE_BUILTIN_EARPIECE, earpieceOut.id))
        assertTrue(CallAudioRoutePolicy.shouldRebuildOutputTrack(MODE_IN_CALL, MODE_IN_COMMUNICATION, spkTarget, TYPE_BUILTIN_SPEAKER, speakerOut.id))

        // Track stuck on Speaker when target is Bluetooth SCO -> rebuild
        assertTrue(CallAudioRoutePolicy.shouldRebuildOutputTrack(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, btTarget, TYPE_BUILTIN_SPEAKER, speakerOut.id))

        // Track already routed to matching Bluetooth SCO device -> no rebuild
        assertFalse(CallAudioRoutePolicy.shouldRebuildOutputTrack(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, btTarget, TYPE_BLUETOOTH_SCO, bt1Out.id))

        // Multi-headset switch (same type, different device ID) -> rebuild
        assertTrue(CallAudioRoutePolicy.shouldRebuildOutputTrack(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, bt2Target, TYPE_BLUETOOTH_SCO, bt1Out.id))

        // Speaker vs SpeakerSafe share SPEAKER category -> no rebuild
        assertFalse(CallAudioRoutePolicy.shouldRebuildOutputTrack(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, spkTarget, TYPE_BUILTIN_SPEAKER_SAFE, speakerSafeOut.id))

        // System default or unknown actual routed device -> no spurious rebuild
        assertFalse(CallAudioRoutePolicy.shouldRebuildOutputTrack(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, defaultTarget, TYPE_BUILTIN_SPEAKER, speakerOut.id))
        assertFalse(CallAudioRoutePolicy.shouldRebuildOutputTrack(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, btTarget, null, null))
    }

    @Test
    fun shouldRebuildInputRecordTriggersOnModeTransitionWrongMicAndStaleBtMic() {
        val btTarget = ResolvedCallAudioRoute(CallRouteCategory.BLUETOOTH_SCO, bt1Out.id, bt1In.id, "bt1")
        val btNoInputDescriptorTarget = ResolvedCallAudioRoute(CallRouteCategory.BLUETOOTH_SCO, bt1Out.id, null, "bt1-no-in")
        val spkTarget = ResolvedCallAudioRoute(CallRouteCategory.SPEAKER, speakerOut.id, null, "spk")

        // Entering MODE_IN_COMMUNICATION rebuilds capture
        assertTrue(CallAudioRoutePolicy.shouldRebuildInputRecord(MODE_NORMAL, MODE_IN_COMMUNICATION, btTarget, TYPE_BLUETOOTH_SCO, bt1In.id))

        // Expected BT mic, still routed to built-in mic -> rebuild
        assertTrue(CallAudioRoutePolicy.shouldRebuildInputRecord(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, btTarget, TYPE_BUILTIN_MIC, builtinMicIn.id))

        // Expected BT mic, routed to matching BT mic -> no rebuild
        assertFalse(CallAudioRoutePolicy.shouldRebuildInputRecord(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, btTarget, TYPE_BLUETOOTH_SCO, bt1In.id))

        // Switched to Speaker (no explicit input pref), still stuck on BT SCO or BLE mic -> rebuild
        assertTrue(CallAudioRoutePolicy.shouldRebuildInputRecord(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, spkTarget, TYPE_BLUETOOTH_SCO, bt1In.id))
        assertTrue(CallAudioRoutePolicy.shouldRebuildInputRecord(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, spkTarget, TYPE_BLE_HEADSET, bleIn.id))

        // Switched to Speaker, routed to built-in mic -> no rebuild
        assertFalse(CallAudioRoutePolicy.shouldRebuildInputRecord(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, spkTarget, TYPE_BUILTIN_MIC, builtinMicIn.id))

        // BT SCO target without exposed source descriptor: already on BT SCO mic -> do NOT spuriously rebuild
        assertFalse(CallAudioRoutePolicy.shouldRebuildInputRecord(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, btNoInputDescriptorTarget, TYPE_BLUETOOTH_SCO, bt1In.id))

        // BT SCO target without exposed source descriptor: stuck on BLE headset mic -> rebuild
        assertTrue(CallAudioRoutePolicy.shouldRebuildInputRecord(MODE_IN_COMMUNICATION, MODE_IN_COMMUNICATION, btNoInputDescriptorTarget, TYPE_BLE_HEADSET, bleIn.id))
    }

    @Test
    fun decideMismatchRebuildHandlesCooldownDeferralRebuildNowAndCap() {
        // Still inside cooldown (100ms < 300ms): must defer without burning budget, retry = (300 - 100) + 50 = 250ms
        assertEquals(
            MismatchRebuildDecision.DeferUntilCooldownExpires(250L),
            CallAudioRoutePolicy.decideMismatchRebuild(
                mismatchRebuildCount = 0,
                maxRebuildsPerRoute = 2,
                elapsedSinceLastRebuildMs = 100L,
                cooldownMs = 300L,
                retryMarginMs = 50L
            )
        )

        // Cooldown expired at exact boundary (300ms == 300ms) and after settle delay (450ms >= 300ms): rebuild immediately
        assertEquals(
            MismatchRebuildDecision.RebuildNow,
            CallAudioRoutePolicy.decideMismatchRebuild(
                mismatchRebuildCount = 0,
                maxRebuildsPerRoute = 2,
                elapsedSinceLastRebuildMs = 300L,
                cooldownMs = 300L
            )
        )
        assertEquals(
            MismatchRebuildDecision.RebuildNow,
            CallAudioRoutePolicy.decideMismatchRebuild(
                mismatchRebuildCount = 1,
                maxRebuildsPerRoute = 2,
                elapsedSinceLastRebuildMs = 450L,
                cooldownMs = 300L
            )
        )

        // Cap reached: stop rebuilding even if cooldown is active or expired
        assertEquals(
            MismatchRebuildDecision.CapReached,
            CallAudioRoutePolicy.decideMismatchRebuild(
                mismatchRebuildCount = 2,
                maxRebuildsPerRoute = 2,
                elapsedSinceLastRebuildMs = 50L,
                cooldownMs = 300L
            )
        )
        assertEquals(
            MismatchRebuildDecision.CapReached,
            CallAudioRoutePolicy.decideMismatchRebuild(
                mismatchRebuildCount = 2,
                maxRebuildsPerRoute = 2,
                elapsedSinceLastRebuildMs = 5000L,
                cooldownMs = 300L
            )
        )
    }

    @Test
    fun deviceTypeNameAndAudioModeNameCoverAllKnownConstants() {
        assertEquals("EARPIECE(1)", CallAudioRoutePolicy.deviceTypeName(TYPE_BUILTIN_EARPIECE))
        assertEquals("SPEAKER(2)", CallAudioRoutePolicy.deviceTypeName(TYPE_BUILTIN_SPEAKER))
        assertEquals("BLUETOOTH_SCO(7)", CallAudioRoutePolicy.deviceTypeName(TYPE_BLUETOOTH_SCO))
        assertEquals("BLE_HEADSET(26)", CallAudioRoutePolicy.deviceTypeName(TYPE_BLE_HEADSET))
        assertEquals("BLE_SPEAKER(27)", CallAudioRoutePolicy.deviceTypeName(TYPE_BLE_SPEAKER))
        assertEquals("HEARING_AID(23)", CallAudioRoutePolicy.deviceTypeName(TYPE_HEARING_AID))
        assertEquals("TYPE(999)", CallAudioRoutePolicy.deviceTypeName(999))

        assertEquals("MODE_NORMAL(0)", CallAudioRoutePolicy.audioModeName(MODE_NORMAL))
        assertEquals("MODE_RINGTONE(1)", CallAudioRoutePolicy.audioModeName(MODE_RINGTONE))
        assertEquals("MODE_IN_CALL(2)", CallAudioRoutePolicy.audioModeName(MODE_IN_CALL))
        assertEquals("MODE_IN_COMMUNICATION(3)", CallAudioRoutePolicy.audioModeName(MODE_IN_COMMUNICATION))
        assertEquals("MODE(42)", CallAudioRoutePolicy.audioModeName(42))
    }
}
