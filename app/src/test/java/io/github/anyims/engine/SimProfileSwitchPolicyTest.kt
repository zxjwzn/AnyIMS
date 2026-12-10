package io.github.anyims.engine

import io.github.anyims.config.SimCardConfig
import io.github.anyims.config.SimCardIdentity
import io.github.anyims.config.SimCardProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimProfileSwitchPolicyTest {

    private val voxiIccid = "8944100040000001234"
    private val holaflyIccid = "8935333110000005678"
    private val cmccIccid = "8986002020000009012"
    private val threeUkIccid = "8944200040000003456"

    private val voxiKey = SimCardIdentity.buildCardKey(voxiIccid, null, 5)!!
    private val holaflyKey = SimCardIdentity.buildCardKey(holaflyIccid, null, 6)!!
    private val cmccKey = SimCardIdentity.buildCardKey(cmccIccid, null, 2)!!
    private val threeUkKey = SimCardIdentity.buildCardKey(threeUkIccid, null, 7)!!

    private val voxiConfig = SimCardConfig(
        enabled = true,
        disableCellularSearch = true,
        allowCrossSim = true,
        allowSameSimCellular = false,
        vpnBypassBindUnderlying = true,
        epdgHostOverride = "",
        apn = "ims",
        naiOverride = "",
        smscOverride = "+447785016005",
        mockLoopbackMode = false
    )

    private fun obs(
        slotId: Int,
        subId: Int,
        iccid: String,
        displayName: String,
        carrierName: String = "",
        mcc: String = "",
        mnc: String = "",
        isEmbedded: Boolean = false,
        allowSubIdFallback: Boolean = false
    ) = ObservedSubscription(
        slotId = slotId,
        subId = subId,
        iccId = iccid,
        displayName = displayName,
        carrierName = carrierName,
        mcc = mcc,
        mnc = mnc,
        isEmbedded = isEmbedded,
        allowSubIdFallback = allowSubIdFallback
    )

    @Test
    fun firstTimeUpgradeMigrationPreservesLegacySlotConfigWithoutDisruption() {
        val decision = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = obs(
                slotId = 0,
                subId = 5,
                iccid = voxiIccid,
                displayName = "VOXI英国卡",
                carrierName = "无服务",
                mcc = "234",
                mnc = "15"
            ),
            boundCardKey = null,
            existingProfiles = emptyMap(),
            currentSlotConfig = voxiConfig,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 10_000L
        )

        assertEquals(SlotSwitchActionType.MIGRATE_FROM_LEGACY_SLOT, decision.action)
        assertEquals(voxiKey, decision.targetCardKey)
        assertEquals(voxiKey, decision.newBoundCardKey)
        assertEquals(RuntimeApplyOrder.NONE, decision.applyOrder)
        assertFalse(decision.shouldApplyRuntime)
        assertNotNull(decision.updatedTargetProfile)
        assertEquals(voxiConfig, decision.updatedTargetProfile!!.config)
        assertEquals("VOXI英国卡", decision.updatedTargetProfile!!.displayName)
        // Transient placeholder carrier name "无服务" sanitized to ""
        assertEquals("", decision.updatedTargetProfile!!.carrierName)
        assertEquals("1234", decision.updatedTargetProfile!!.iccidTail)
        assertEquals(10_000L, decision.updatedTargetProfile!!.lastSeenAtMs)
    }

    @Test
    fun switchingFromVoxiToUnseenHolaflyAppliesSafeDefaultsAndPreservesVoxiProfile() {
        val existingVoxi = SimCardProfile(
            cardKey = voxiKey,
            customAlias = "英国主号",
            displayName = "VOXI英国卡",
            mcc = "234",
            mnc = "15",
            iccidTail = "1234",
            lastSlotId = 0,
            lastSubId = 5,
            lastSeenAtMs = 10_000L,
            config = voxiConfig
        )

        val decision = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = obs(
                slotId = 0,
                subId = 6,
                iccid = holaflyIccid,
                displayName = "Holafly Data",
                carrierName = "中国移动香港",
                mcc = "454",
                mnc = "12",
                isEmbedded = true
            ),
            boundCardKey = voxiKey,
            existingProfiles = mapOf(voxiKey to existingVoxi),
            currentSlotConfig = voxiConfig,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 20_000L
        )

        assertEquals(SlotSwitchActionType.APPLY_NEW_CARD_DEFAULTS, decision.action)
        assertEquals(voxiKey, decision.previousBoundCardKey)
        assertEquals(holaflyKey, decision.newBoundCardKey)
        assertEquals(RuntimeApplyOrder.DISABLE_VOWIFI_THEN_RESTORE_CELLULAR, decision.applyOrder)
        assertTrue(decision.shouldApplyRuntime)

        // Old VOXI config preserved intact under VOXI cardKey
        assertEquals(voxiConfig, decision.updatedPreviousProfile?.config)
        assertEquals("英国主号", decision.updatedPreviousProfile?.customAlias)

        // New Holafly gets SAFE DEFAULTS (VoWiFi OFF, cellular search ON)
        assertEquals(SimCardConfig.SAFE_DEFAULT, decision.targetSlotConfig)
        assertEquals(SimCardConfig.SAFE_DEFAULT, decision.updatedTargetProfile?.config)
        assertFalse(decision.targetSlotConfig!!.enabled)
        assertFalse(decision.targetSlotConfig!!.disableCellularSearch)
        assertTrue(decision.updatedTargetProfile!!.isEmbedded)
        assertEquals("5678", decision.updatedTargetProfile!!.iccidTail)
    }

    @Test
    fun switchingFromHolaflyBackToRememberedVoxiBlocksCellularBeforeEnablingVoWifi() {
        val existingVoxi = SimCardProfile(
            cardKey = voxiKey,
            displayName = "VOXI英国卡",
            mcc = "234",
            mnc = "15",
            iccidTail = "1234",
            lastSlotId = 0,
            lastSubId = 5,
            lastSeenAtMs = 10_000L,
            config = voxiConfig
        )
        val existingHolafly = SimCardProfile(
            cardKey = holaflyKey,
            displayName = "Holafly Data",
            mcc = "454",
            mnc = "12",
            iccidTail = "5678",
            lastSlotId = 0,
            lastSubId = 6,
            lastSeenAtMs = 20_000L,
            config = SimCardConfig.SAFE_DEFAULT
        )

        val decision = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = obs(
                slotId = 0,
                subId = 5,
                iccid = voxiIccid,
                displayName = "VOXI英国卡",
                carrierName = "只能拨打紧急求助电话",
                mcc = "234",
                mnc = "15"
            ),
            boundCardKey = holaflyKey,
            existingProfiles = mapOf(voxiKey to existingVoxi, holaflyKey to existingHolafly),
            currentSlotConfig = SimCardConfig.SAFE_DEFAULT,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 30_000L
        )

        assertEquals(SlotSwitchActionType.APPLY_REMEMBERED_CARD, decision.action)
        assertEquals(voxiKey, decision.newBoundCardKey)
        assertEquals(voxiConfig, decision.targetSlotConfig)
        // CRITICAL: Cellular search must be blocked BEFORE enabling VoWiFi (HSS MT routing fix)
        assertEquals(RuntimeApplyOrder.BLOCK_CELLULAR_THEN_ENABLE_VOWIFI, decision.applyOrder)
        assertTrue(decision.shouldApplyRuntime)
        assertEquals(30_000L, decision.updatedTargetProfile?.lastSeenAtMs)
    }

    @Test
    fun movingRememberedCardToDifferentPhysicalSlotRestoresRememberedConfig() {
        val existingVoxi = SimCardProfile(
            cardKey = voxiKey,
            displayName = "VOXI英国卡",
            lastSlotId = 0,
            lastSubId = 5,
            lastSeenAtMs = 10_000L,
            config = voxiConfig
        )
        val existingCmcc = SimCardProfile(
            cardKey = cmccKey,
            displayName = "中国移动",
            lastSlotId = 1,
            lastSubId = 2,
            lastSeenAtMs = 10_000L,
            config = SimCardConfig.SAFE_DEFAULT
        )

        val decision = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 1,
            observed = obs(slotId = 1, subId = 5, iccid = voxiIccid, displayName = "VOXI英国卡", mcc = "234", mnc = "15"),
            boundCardKey = cmccKey,
            existingProfiles = mapOf(voxiKey to existingVoxi, cmccKey to existingCmcc),
            currentSlotConfig = SimCardConfig.SAFE_DEFAULT,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 40_000L
        )

        assertEquals(SlotSwitchActionType.APPLY_REMEMBERED_CARD, decision.action)
        assertEquals(voxiKey, decision.newBoundCardKey)
        assertEquals(1, decision.updatedTargetProfile?.lastSlotId)
        assertEquals(voxiConfig, decision.targetSlotConfig)
        assertEquals(RuntimeApplyOrder.BLOCK_CELLULAR_THEN_ENABLE_VOWIFI, decision.applyOrder)
    }

    @Test
    fun switchingBetweenTwoVoWifiEnabledCardsStillTriggersApplyOrderForNewSubId() {
        val voxiProfile = SimCardProfile(cardKey = voxiKey, displayName = "VOXI", config = voxiConfig)
        val threeProfile = SimCardProfile(cardKey = threeUkKey, displayName = "Three UK", config = voxiConfig)

        val decision = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = obs(slotId = 0, subId = 7, iccid = threeUkIccid, displayName = "Three UK", mcc = "234", mnc = "20"),
            boundCardKey = voxiKey,
            existingProfiles = mapOf(voxiKey to voxiProfile, threeUkKey to threeProfile),
            currentSlotConfig = voxiConfig,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 50_000L
        )

        assertEquals(SlotSwitchActionType.APPLY_REMEMBERED_CARD, decision.action)
        assertEquals(RuntimeApplyOrder.BLOCK_CELLULAR_THEN_ENABLE_VOWIFI, decision.applyOrder)
    }

    @Test
    fun transientEmptyAndUnreadySlotsNeverOverwriteProfileOrBoundCardKey() {
        val existingVoxi = SimCardProfile(
            cardKey = voxiKey,
            displayName = "VOXI英国卡",
            carrierName = "vodafone UK",
            config = voxiConfig
        )

        // 1. Slot completely absent during eSIM switch (no active call -> suspend stale VoWiFi)
        val absentIdle = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = null,
            boundCardKey = voxiKey,
            existingProfiles = mapOf(voxiKey to existingVoxi),
            currentSlotConfig = voxiConfig,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 15_000L
        )
        assertEquals(SlotSwitchActionType.HOLD_TRANSIENT_EMPTY, absentIdle.action)
        assertEquals(voxiKey, absentIdle.newBoundCardKey)
        assertNull(absentIdle.updatedPreviousProfile)
        assertNull(absentIdle.updatedTargetProfile)
        assertNull(absentIdle.targetSlotConfig)
        assertEquals(RuntimeApplyOrder.NONE, absentIdle.applyOrder)
        assertTrue(absentIdle.shouldSuspendStaleVoWifi)

        // 2. Slot absent during active call -> do NOT suspend active call
        val absentInCall = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = null,
            boundCardKey = voxiKey,
            existingProfiles = mapOf(voxiKey to existingVoxi),
            currentSlotConfig = voxiConfig,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 1,
            nowMs = 15_500L
        )
        assertEquals(SlotSwitchActionType.HOLD_TRANSIENT_EMPTY, absentInCall.action)
        assertFalse(absentInCall.shouldSuspendStaleVoWifi)

        // 3. Slot READY but ICCID/IMSI not populated yet -> HOLD without suspending or fabricating subId key
        val unready = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = obs(
                slotId = 0,
                subId = 6,
                iccid = "",
                displayName = "",
                allowSubIdFallback = false
            ),
            boundCardKey = voxiKey,
            existingProfiles = mapOf(voxiKey to existingVoxi),
            currentSlotConfig = voxiConfig,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 16_000L
        )
        assertEquals(SlotSwitchActionType.HOLD_TRANSIENT_EMPTY, unready.action)
        assertEquals(voxiKey, unready.newBoundCardKey)
        assertFalse(unready.shouldSuspendStaleVoWifi)
    }

    @Test
    fun activeCallDefersDestructiveSwitchUntilCallEnds() {
        val existingVoxi = SimCardProfile(cardKey = voxiKey, displayName = "VOXI", config = voxiConfig)

        val duringCall = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = obs(slotId = 0, subId = 6, iccid = holaflyIccid, displayName = "Holafly"),
            boundCardKey = voxiKey,
            existingProfiles = mapOf(voxiKey to existingVoxi),
            currentSlotConfig = voxiConfig,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 1,
            nowMs = 20_000L
        )
        assertEquals(SlotSwitchActionType.DEFER_ACTIVE_CALL, duringCall.action)
        // Binding stays on VOXI until call ends and switch actually executes
        assertEquals(voxiKey, duringCall.newBoundCardKey)
        assertNull(duringCall.targetSlotConfig)
        assertEquals(RuntimeApplyOrder.NONE, duringCall.applyOrder)
        assertNotNull(duringCall.updatedTargetProfile)
        assertEquals(SimCardConfig.SAFE_DEFAULT, duringCall.updatedTargetProfile!!.config)

        // Once call ends (activeCallsOnSlot = 0), same observation executes switch immediately
        val afterCall = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = obs(slotId = 0, subId = 6, iccid = holaflyIccid, displayName = "Holafly"),
            boundCardKey = voxiKey,
            existingProfiles = mapOf(
                voxiKey to existingVoxi,
                holaflyKey to duringCall.updatedTargetProfile!!
            ),
            currentSlotConfig = voxiConfig,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 25_000L
        )
        assertEquals(SlotSwitchActionType.APPLY_REMEMBERED_CARD, afterCall.action)
        assertEquals(holaflyKey, afterCall.newBoundCardKey)
        assertEquals(RuntimeApplyOrder.DISABLE_VOWIFI_THEN_RESTORE_CELLULAR, afterCall.applyOrder)
    }

    @Test
    fun autoSwitchDisabledSyncsMetadataOnlyWithoutTouchingSlotConfig() {
        val existingVoxi = SimCardProfile(cardKey = voxiKey, displayName = "VOXI", config = voxiConfig)

        val decision = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = obs(slotId = 0, subId = 6, iccid = holaflyIccid, displayName = "Holafly", isEmbedded = true),
            boundCardKey = voxiKey,
            existingProfiles = mapOf(voxiKey to existingVoxi),
            currentSlotConfig = voxiConfig,
            autoSwitchEnabled = false,
            activeCallsOnSlot = 0,
            nowMs = 20_000L
        )

        assertEquals(SlotSwitchActionType.SYNC_METADATA_ONLY, decision.action)
        assertEquals(voxiKey, decision.newBoundCardKey)
        assertNull(decision.targetSlotConfig)
        assertEquals(RuntimeApplyOrder.NONE, decision.applyOrder)
        assertEquals(SimCardConfig.SAFE_DEFAULT, decision.updatedTargetProfile?.config)
        assertEquals("Holafly", decision.updatedTargetProfile?.displayName)
    }

    @Test
    fun sameCardKeepsCustomAliasAndValidCarrierNameAgainstTransientNoService() {
        val existingVoxi = SimCardProfile(
            cardKey = voxiKey,
            customAlias = "我的 VOXI",
            displayName = "VOXI英国卡",
            carrierName = "vodafone UK",
            mcc = "234",
            mnc = "15",
            iccidTail = "1234",
            lastSlotId = 0,
            lastSubId = 5,
            lastSeenAtMs = 10_000L,
            config = voxiConfig
        )

        val decision = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = obs(
                slotId = 0,
                subId = 5,
                iccid = voxiIccid,
                displayName = "VOXI英国卡",
                carrierName = "无服务",
                mcc = "234",
                mnc = "15"
            ),
            boundCardKey = voxiKey,
            existingProfiles = mapOf(voxiKey to existingVoxi),
            currentSlotConfig = voxiConfig,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 99_000L
        )

        assertEquals(SlotSwitchActionType.KEEP_CURRENT_CARD, decision.action)
        assertEquals(RuntimeApplyOrder.NONE, decision.applyOrder)
        assertEquals("我的 VOXI", decision.updatedTargetProfile?.customAlias)
        assertEquals("vodafone UK", decision.updatedTargetProfile?.carrierName)
        assertEquals(99_000L, decision.updatedTargetProfile?.lastSeenAtMs)
    }

    @Test
    fun inactivePreDiscoveryAddsDownloadedEsimsRespectsDismissedTombstonesAndPreservesExisting() {
        val existingVoxi = SimCardProfile(
            cardKey = voxiKey,
            customAlias = "VOXI",
            displayName = "VOXI英国卡",
            lastSlotId = 0,
            lastSeenAtMs = 50_000L,
            config = voxiConfig
        )
        val preConfiguredCmcc = SimCardProfile(
            cardKey = cmccKey,
            customAlias = "备用移动",
            displayName = "中国移动",
            lastSeenAtMs = 12_000L,
            config = SimCardConfig(enabled = false, allowSameSimCellular = true)
        )

        val observedInactive = listOf(
            // New inactive eSIM (Holafly) -> should be added with SAFE_DEFAULT and lastSeenAtMs = 0
            obs(
                slotId = -1,
                subId = 6,
                iccid = holaflyIccid,
                displayName = "Holafly",
                carrierName = "无服务",
                mcc = "454",
                mnc = "12",
                isEmbedded = true
            ),
            // Already remembered inactive SIM -> metadata refreshed, alias & config & lastSeenAtMs preserved
            obs(
                slotId = -1,
                subId = 2,
                iccid = cmccIccid,
                displayName = "中国移动",
                carrierName = "中国移动",
                mcc = "460",
                mnc = "02"
            ),
            // User-deleted historical SIM -> must NOT resurrect!
            obs(
                slotId = -1,
                subId = 7,
                iccid = threeUkIccid,
                displayName = "Three UK"
            ),
            // Blank ICCID inactive record -> skipped (never creates sub:99)
            obs(
                slotId = -1,
                subId = 99,
                iccid = "",
                displayName = "Broken",
                allowSubIdFallback = true
            )
        )

        val result = SimProfileSwitchPolicy.reconcileInactiveSubscriptions(
            observedInactive = observedInactive,
            existingProfiles = mapOf(voxiKey to existingVoxi, cmccKey to preConfiguredCmcc),
            activeCardKeys = setOf(voxiKey),
            dismissedCardKeys = setOf(threeUkKey),
            nowMs = 80_000L
        )

        assertEquals(setOf(voxiKey, cmccKey, holaflyKey), result.keys)
        // Holafly discovered cleanly
        val holafly = result[holaflyKey]!!
        assertEquals(SimCardConfig.SAFE_DEFAULT, holafly.config)
        assertEquals(0L, holafly.lastSeenAtMs)
        assertTrue(holafly.isEmbedded)
        assertEquals("", holafly.carrierName)
        assertEquals("5678", holafly.iccidTail)
        // Existing CMCC preserved
        val cmcc = result[cmccKey]!!
        assertEquals("备用移动", cmcc.customAlias)
        assertEquals(12_000L, cmcc.lastSeenAtMs)
        assertTrue(cmcc.config.allowSameSimCellular)
        assertEquals("460", cmcc.mcc)
    }

    @Test
    fun decideApplyOrderHandlesAllInPlaceActiveEditCombinations() {
        val offOff = SimCardConfig(enabled = false, disableCellularSearch = false)
        val onOff = SimCardConfig(enabled = true, disableCellularSearch = false)
        val offOn = SimCardConfig(enabled = false, disableCellularSearch = true)
        val onOn = SimCardConfig(enabled = true, disableCellularSearch = true)

        assertEquals(RuntimeApplyOrder.NONE, SimProfileSwitchPolicy.decideApplyOrder(offOff, offOff, isCardSwitch = false))
        assertEquals(
            RuntimeApplyOrder.NONE,
            SimProfileSwitchPolicy.decideApplyOrder(offOff, offOff.copy(epdgHostOverride = "epdg.test.example"), isCardSwitch = false)
        )
        assertEquals(
            RuntimeApplyOrder.VOWIFI_ONLY,
            SimProfileSwitchPolicy.decideApplyOrder(onOff, onOff.copy(epdgHostOverride = "epdg.test.example"), isCardSwitch = false)
        )
        assertEquals(RuntimeApplyOrder.BLOCK_CELLULAR_THEN_ENABLE_VOWIFI, SimProfileSwitchPolicy.decideApplyOrder(offOff, onOn))
        assertEquals(RuntimeApplyOrder.DISABLE_VOWIFI_THEN_RESTORE_CELLULAR, SimProfileSwitchPolicy.decideApplyOrder(onOn, offOff))
        assertEquals(RuntimeApplyOrder.DISABLE_VOWIFI_THEN_BLOCK_CELLULAR, SimProfileSwitchPolicy.decideApplyOrder(onOff, offOn))
        assertEquals(RuntimeApplyOrder.RESTORE_CELLULAR_THEN_ENABLE_VOWIFI, SimProfileSwitchPolicy.decideApplyOrder(offOn, onOff))
        assertEquals(RuntimeApplyOrder.CELLULAR_ONLY, SimProfileSwitchPolicy.decideApplyOrder(offOff, offOn))
        assertEquals(RuntimeApplyOrder.CELLULAR_ONLY, SimProfileSwitchPolicy.decideApplyOrder(onOn, onOff))
        assertEquals(RuntimeApplyOrder.VOWIFI_ONLY, SimProfileSwitchPolicy.decideApplyOrder(offOff, onOff))
    }

    @Test
    fun sanitizeCarrierNameStripsTransientPlaceholdersOnly() {
        assertEquals("", SimProfileSwitchPolicy.sanitizeCarrierName("无服务"))
        assertEquals("", SimProfileSwitchPolicy.sanitizeCarrierName("只能拨打紧急求助电话"))
        assertEquals("", SimProfileSwitchPolicy.sanitizeCarrierName("No Service"))
        assertEquals("", SimProfileSwitchPolicy.sanitizeCarrierName("WiFi Call"))
        assertEquals("vodafone UK", SimProfileSwitchPolicy.sanitizeCarrierName(" vodafone UK "))
        assertEquals("中国移动", SimProfileSwitchPolicy.sanitizeCarrierName("中国移动"))
    }

    @Test
    fun configMutationTargetNeverCorruptsNewCardOrHijacksBoundKeyOnMismatch() {
        // 1. Unbound slot -> schedule sync only, do not write
        assertEquals(
            ConfigMutationDecision(
                action = ConfigMutationTargetAction.SCHEDULE_SYNC_UNBOUND,
                targetCardKey = null,
                shouldScheduleSync = true
            ),
            SimProfileSwitchPolicy.decideConfigMutationTarget(
                boundCardKey = null,
                liveActiveCardKey = holaflyKey,
                autoSwitchEnabled = true,
                isDeferredForActiveCall = false
            )
        )

        // 2. Normal steady state (live matches bound, or live cache not yet populated) -> update bound
        assertEquals(
            ConfigMutationDecision(
                action = ConfigMutationTargetAction.UPDATE_BOUND_PROFILE,
                targetCardKey = voxiKey,
                shouldScheduleSync = false
            ),
            SimProfileSwitchPolicy.decideConfigMutationTarget(
                boundCardKey = voxiKey,
                liveActiveCardKey = voxiKey,
                autoSwitchEnabled = true,
                isDeferredForActiveCall = false
            )
        )
        assertEquals(
            ConfigMutationDecision(
                action = ConfigMutationTargetAction.UPDATE_BOUND_PROFILE,
                targetCardKey = voxiKey,
                shouldScheduleSync = false
            ),
            SimProfileSwitchPolicy.decideConfigMutationTarget(
                boundCardKey = voxiKey,
                liveActiveCardKey = null,
                autoSwitchEnabled = true,
                isDeferredForActiveCall = false
            )
        )

        // 3. DEFER_ACTIVE_CALL mismatch (live=Holafly, bound=VOXI): NEVER touch Holafly; only mirror to VOXI
        val deferredDecision = SimProfileSwitchPolicy.decideConfigMutationTarget(
            boundCardKey = voxiKey,
            liveActiveCardKey = holaflyKey,
            autoSwitchEnabled = true,
            isDeferredForActiveCall = true
        )
        assertEquals(ConfigMutationTargetAction.UPDATE_BOUND_PROFILE, deferredDecision.action)
        assertEquals(voxiKey, deferredDecision.targetCardKey)
        assertFalse(deferredDecision.shouldScheduleSync)

        // 4. autoSwitch=false mismatch (live=Holafly, bound=VOXI): ignore without touching either profile
        val autoOffDecision = SimProfileSwitchPolicy.decideConfigMutationTarget(
            boundCardKey = voxiKey,
            liveActiveCardKey = holaflyKey,
            autoSwitchEnabled = false,
            isDeferredForActiveCall = false
        )
        assertEquals(ConfigMutationTargetAction.IGNORE_CARD_MISMATCH, autoOffDecision.action)
        assertNull(autoOffDecision.targetCardKey)
        assertFalse(autoOffDecision.shouldScheduleSync)

        // 5. Pre-debounce switch mismatch (autoSwitch=true, live=Holafly, bound=VOXI): ignore & poke sync
        val preDebounceDecision = SimProfileSwitchPolicy.decideConfigMutationTarget(
            boundCardKey = voxiKey,
            liveActiveCardKey = holaflyKey,
            autoSwitchEnabled = true,
            isDeferredForActiveCall = false
        )
        assertEquals(ConfigMutationTargetAction.IGNORE_CARD_MISMATCH, preDebounceDecision.action)
        assertNull(preDebounceDecision.targetCardKey)
        assertTrue(preDebounceDecision.shouldScheduleSync)
    }

    @Test
    fun reEnablingAutoSwitchAfterManualSlotEditPreservesPreviousCardSavedProfile() {
        val existingVoxi = SimCardProfile(
            cardKey = voxiKey,
            customAlias = "VOXI",
            displayName = "VOXI英国卡",
            config = voxiConfig
        )
        val existingHolafly = SimCardProfile(
            cardKey = holaflyKey,
            displayName = "Holafly",
            config = SimCardConfig.SAFE_DEFAULT
        )

        // User had autoSwitch=false, inserted Holafly, manually turned slot OFF (currentSlotConfig=SAFE_DEFAULT),
        // then turned autoSwitch back ON. Switching boundCardKey VOXI -> Holafly MUST NOT overwrite VOXI's saved
        // profile with SAFE_DEFAULT!
        val decision = SimProfileSwitchPolicy.evaluateSlot(
            slotId = 0,
            observed = obs(slotId = 0, subId = 6, iccid = holaflyIccid, displayName = "Holafly"),
            boundCardKey = voxiKey,
            existingProfiles = mapOf(voxiKey to existingVoxi, holaflyKey to existingHolafly),
            currentSlotConfig = SimCardConfig.SAFE_DEFAULT,
            autoSwitchEnabled = true,
            activeCallsOnSlot = 0,
            nowMs = 60_000L
        )

        assertEquals(SlotSwitchActionType.APPLY_REMEMBERED_CARD, decision.action)
        assertEquals(holaflyKey, decision.newBoundCardKey)
        // VOXI's authoritative saved config (enabled=true, disableCellularSearch=true) MUST stay intact!
        assertEquals(voxiConfig, decision.updatedPreviousProfile?.config)
        assertEquals(SimCardConfig.SAFE_DEFAULT, decision.targetSlotConfig)
    }
}
