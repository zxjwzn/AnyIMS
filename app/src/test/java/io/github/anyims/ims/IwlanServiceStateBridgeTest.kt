package io.github.anyims.ims

import android.telephony.CarrierConfigManager
import io.github.anyims.poc.CarrierConfigHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IwlanServiceStateBridgeTest {

    private class FakeScheduler : IwlanDelayedScheduler {
        data class Entry(
            val delayMs: Long,
            val task: Runnable,
            var cancelled: Boolean = false,
            var executed: Boolean = false
        )

        val entries = mutableListOf<Entry>()

        override fun schedule(delayMs: Long, task: Runnable): IwlanScheduledHandle {
            val entry = Entry(delayMs, task)
            entries.add(entry)
            return IwlanScheduledHandle { entry.cancelled = true }
        }

        fun runAllPending() {
            val snapshot = entries.filter { !it.cancelled && !it.executed }
            for (e in snapshot) {
                if (!e.cancelled && !e.executed) {
                    e.executed = true
                    e.task.run()
                }
            }
        }

        fun pendingDelays(): List<Long> =
            entries.filter { !it.cancelled && !it.executed }.map { it.delayMs }
    }

    private class RecordingQnsProvider(
        private val events: MutableList<String>,
        private val tag: String = "qns",
        private val shouldThrow: Boolean = false
    ) : IwlanQnsProviderAdapter {
        override fun updateIwlanPreferred(iwlanPreferred: Boolean) {
            events.add("$tag:$iwlanPreferred")
            if (shouldThrow) throw IllegalStateException("simulated QNS failure")
        }
    }

    private class RecordingNetProvider(
        private val events: MutableList<String>,
        private val tag: String = "net",
        private val shouldThrow: Boolean = false
    ) : IwlanNetworkProviderAdapter {
        override fun notifyNetworkRegistrationInfoChanged() {
            events.add("$tag:notify")
            if (shouldThrow) throw IllegalStateException("simulated NetSvc failure")
        }
    }

    @Test
    fun registerUpdatesQnsStrictlyBeforeNetworkServiceAndSchedulesFollowUp() {
        val events = mutableListOf<String>()
        val scheduler = FakeScheduler()
        val coordinator = IwlanServiceStateCoordinator(scheduler)

        coordinator.attachQnsProvider(0, RecordingQnsProvider(events))
        coordinator.attachNetworkProvider(0, RecordingNetProvider(events))
        events.clear()

        coordinator.setSlotRegistered(0, true)

        assertTrue(coordinator.isSlotRegistered(0))
        assertEquals(listOf("qns:true", "net:notify"), events)
        assertEquals(
            listOf(IwlanServiceStateCoordinator.FOLLOW_UP_NOTIFY_DELAY_MS),
            scheduler.pendingDelays()
        )

        scheduler.runAllPending()
        assertEquals(listOf("qns:true", "net:notify", "net:notify"), events)
    }

    @Test
    fun repeatedRegisterDuringRatHandoffDoesNotFlapOrDuplicateUpdates() {
        val events = mutableListOf<String>()
        val scheduler = FakeScheduler()
        val coordinator = IwlanServiceStateCoordinator(scheduler)

        coordinator.attachQnsProvider(0, RecordingQnsProvider(events))
        coordinator.attachNetworkProvider(0, RecordingNetProvider(events))
        events.clear()

        coordinator.setSlotRegistered(0, true)
        scheduler.runAllPending()
        events.clear()

        // Second register call (e.g. IWLAN <-> CROSS_SIM handoff) must stay registered with no flap
        coordinator.setSlotRegistered(0, true)

        assertTrue(coordinator.isSlotRegistered(0))
        assertTrue(events.isEmpty())
        assertTrue(scheduler.pendingDelays().isEmpty())
    }

    @Test
    fun deregisterClearsQnsNotifiesNetworkServiceAndCancelsPendingFollowUps() {
        val events = mutableListOf<String>()
        val scheduler = FakeScheduler()
        val coordinator = IwlanServiceStateCoordinator(scheduler)

        coordinator.attachQnsProvider(0, RecordingQnsProvider(events))
        coordinator.attachNetworkProvider(0, RecordingNetProvider(events))
        events.clear()

        coordinator.setSlotRegistered(0, true)
        assertEquals(1, scheduler.pendingDelays().size)

        events.clear()
        coordinator.setSlotRegistered(0, false)

        assertFalse(coordinator.isSlotRegistered(0))
        assertEquals(listOf("qns:false", "net:notify"), events)
        assertTrue(scheduler.pendingDelays().isEmpty())

        // Running scheduler must not fire the cancelled registration follow-up
        scheduler.runAllPending()
        assertEquals(listOf("qns:false", "net:notify"), events)
    }

    @Test
    fun lateBindingQnsReplaysRegisteredStateAndNudgesNetworkService() {
        val events = mutableListOf<String>()
        val scheduler = FakeScheduler()
        val coordinator = IwlanServiceStateCoordinator(scheduler)

        coordinator.attachNetworkProvider(0, RecordingNetProvider(events))
        coordinator.setSlotRegistered(0, true)
        scheduler.runAllPending()
        events.clear()

        // QNS binds after VoWiFi has already registered
        coordinator.attachQnsProvider(0, RecordingQnsProvider(events))

        assertEquals(listOf("qns:true", "net:notify"), events)
        assertEquals(
            listOf(IwlanServiceStateCoordinator.FOLLOW_UP_NOTIFY_DELAY_MS),
            scheduler.pendingDelays()
        )
        scheduler.runAllPending()
        assertEquals(listOf("qns:true", "net:notify", "net:notify"), events)
    }

    @Test
    fun lateBindingNetworkServiceSchedulesSettleNotifiesAndCancelsOnDeregister() {
        val events = mutableListOf<String>()
        val scheduler = FakeScheduler()
        val coordinator = IwlanServiceStateCoordinator(scheduler)

        coordinator.attachQnsProvider(0, RecordingQnsProvider(events))
        coordinator.setSlotRegistered(0, true)
        events.clear()

        // NetworkService binds after VoWiFi has already registered
        coordinator.attachNetworkProvider(0, RecordingNetProvider(events))

        // QNS re-asserted immediately; NetworkService notifies are deferred so framework callback registers first
        assertEquals(listOf("qns:true"), events)
        assertEquals(
            listOf(
                IwlanServiceStateCoordinator.BIND_SETTLE_NOTIFY_DELAY_MS,
                IwlanServiceStateCoordinator.BIND_RETRY_NOTIFY_DELAY_MS
            ),
            scheduler.pendingDelays()
        )

        scheduler.runAllPending()
        assertEquals(listOf("qns:true", "net:notify", "net:notify"), events)

        // Repeat and deregister before settle timers fire: delayed notifies must NOT run
        val events2 = mutableListOf<String>()
        val scheduler2 = FakeScheduler()
        val coordinator2 = IwlanServiceStateCoordinator(scheduler2)
        coordinator2.setSlotRegistered(0, true)
        coordinator2.attachNetworkProvider(0, RecordingNetProvider(events2))
        coordinator2.setSlotRegistered(0, false)
        events2.clear()
        scheduler2.runAllPending()
        assertTrue(events2.isEmpty())
    }

    @Test
    fun attachingProvidersWhileUnregisteredDoesNotSpamNetworkNotifies() {
        val events = mutableListOf<String>()
        val scheduler = FakeScheduler()
        val coordinator = IwlanServiceStateCoordinator(scheduler)

        coordinator.attachQnsProvider(0, RecordingQnsProvider(events))
        coordinator.attachNetworkProvider(0, RecordingNetProvider(events))

        assertEquals(listOf("qns:false"), events)
        assertTrue(scheduler.pendingDelays().isEmpty())
    }

    @Test
    fun dualSimSlotsAreStrictlyIsolated() {
        val events = mutableListOf<String>()
        val scheduler = FakeScheduler()
        val coordinator = IwlanServiceStateCoordinator(scheduler)

        val qns0 = RecordingQnsProvider(events, "qns0")
        val net0 = RecordingNetProvider(events, "net0")
        val qns1 = RecordingQnsProvider(events, "qns1")
        val net1 = RecordingNetProvider(events, "net1")

        coordinator.attachQnsProvider(0, qns0)
        coordinator.attachNetworkProvider(0, net0)
        coordinator.attachQnsProvider(1, qns1)
        coordinator.attachNetworkProvider(1, net1)
        events.clear()

        coordinator.setSlotRegistered(0, true)

        assertTrue(coordinator.isSlotRegistered(0))
        assertFalse(coordinator.isSlotRegistered(1))
        assertEquals(listOf("qns0:true", "net0:notify"), events)

        // Closing slot 0 providers must leave slot 1 untouched
        coordinator.detachQnsProvider(0, qns0)
        coordinator.detachNetworkProvider(0, net0)
        events.clear()

        coordinator.setSlotRegistered(1, true)
        assertTrue(coordinator.isSlotRegistered(1))
        assertEquals(listOf("qns1:true", "net1:notify"), events)
    }

    @Test
    fun staleProviderDetachDoesNotClobberReplacementProvider() {
        val events = mutableListOf<String>()
        val scheduler = FakeScheduler()
        val coordinator = IwlanServiceStateCoordinator(scheduler)

        val oldQns = RecordingQnsProvider(events, "oldQns")
        val newQns = RecordingQnsProvider(events, "newQns")
        val oldNet = RecordingNetProvider(events, "oldNet")
        val newNet = RecordingNetProvider(events, "newNet")

        coordinator.attachQnsProvider(0, oldQns)
        coordinator.attachNetworkProvider(0, oldNet)
        coordinator.attachQnsProvider(0, newQns)
        coordinator.attachNetworkProvider(0, newNet)

        // Late close() callbacks from old instances arrive after replacement bound
        coordinator.detachQnsProvider(0, oldQns)
        coordinator.detachNetworkProvider(0, oldNet)
        events.clear()

        coordinator.setSlotRegistered(0, true)
        assertEquals(listOf("newQns:true", "newNet:notify"), events)
    }

    @Test
    fun republishIfRegisteredNudgesRegisteredSlotAndNoOpsWhenUnregistered() {
        val events = mutableListOf<String>()
        val scheduler = FakeScheduler()
        val coordinator = IwlanServiceStateCoordinator(scheduler)

        coordinator.attachQnsProvider(0, RecordingQnsProvider(events))
        coordinator.attachNetworkProvider(0, RecordingNetProvider(events))
        events.clear()

        // Unregistered slot -> complete no-op
        coordinator.republishIfRegistered(0)
        assertTrue(events.isEmpty())
        assertTrue(scheduler.pendingDelays().isEmpty())

        // Registered slot (e.g. Cellular Search Block enabled AFTER VoWiFi registered)
        coordinator.setSlotRegistered(0, true)
        scheduler.runAllPending()
        events.clear()

        coordinator.republishIfRegistered(0)
        assertEquals(listOf("qns:true", "net:notify"), events)
        assertEquals(
            listOf(
                IwlanServiceStateCoordinator.FOLLOW_UP_NOTIFY_DELAY_MS,
                IwlanServiceStateCoordinator.REPUBLISH_SETTLE_DELAY_MS
            ),
            scheduler.pendingDelays()
        )
        scheduler.runAllPending()
        assertEquals(listOf("qns:true", "net:notify", "net:notify", "net:notify"), events)
    }

    @Test
    fun qnsFailureDoesNotBlockNetworkServiceNotification() {
        val events = mutableListOf<String>()
        val scheduler = FakeScheduler()
        val coordinator = IwlanServiceStateCoordinator(scheduler)

        coordinator.attachQnsProvider(0, RecordingQnsProvider(events, shouldThrow = true))
        coordinator.attachNetworkProvider(0, RecordingNetProvider(events))
        events.clear()

        coordinator.setSlotRegistered(0, true)
        assertEquals(listOf("qns:true", "net:notify"), events)
    }

    @Test
    fun carrierConfigServiceOverridesIncludeAllFourIwlanAndQnsKeys() {
        val disabled = CarrierConfigHelper.buildServiceOverrideEntries("io.github.anyims", false)
        assertNull(disabled)

        val enabled = CarrierConfigHelper.buildServiceOverrideEntries("io.github.anyims", true)
        assertNotNull(enabled)
        assertEquals(5, enabled!!.size)
        assertEquals(
            "io.github.anyims",
            enabled[CarrierConfigManager.KEY_CONFIG_IMS_MMTEL_PACKAGE_OVERRIDE_STRING]
        )
        assertEquals(
            "io.github.anyims",
            enabled["carrier_network_service_wlan_package_override_string"]
        )
        assertEquals(
            "io.github.anyims.ims.AnyImsNetworkService",
            enabled["carrier_network_service_wlan_class_override_string"]
        )
        assertEquals(
            "io.github.anyims",
            enabled["carrier_qualified_networks_service_package_override_string"]
        )
        assertEquals(
            "io.github.anyims.ims.AnyImsQualifiedNetworksService",
            enabled["carrier_qualified_networks_service_class_override_string"]
        )
    }
}
