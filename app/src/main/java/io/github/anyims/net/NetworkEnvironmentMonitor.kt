package io.github.anyims.net

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.ims.stub.ImsRegistrationImplBase
import androidx.core.content.ContextCompat
import io.github.anyims.util.AnyImsLog
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Race-safe multi-network connectivity monitor for AnyIMS.
 *
 * Explicitly models real-world Android network environments:
 * - Make-before-break Wi-Fi / Cellular handoffs (tracks ALL active Networks in a map so an old
 *   Network's onLost() never clears a newly established Network).
 * - Captive portal / unvalidated Wi-Fi detection (avoids blind ePDG retry loops).
 * - Airplane Mode + Wi-Fi ON support.
 * - VPN presence detection alongside raw underlying Wi-Fi & Cellular Network handles (so future
 *   IKEv2/ESP transport can choose VPN vs underlying bindSocket policy).
 * - IPv4 / IPv6 / Dual-Stack & local address fingerprint change detection (triggers rebind/MOBIKE).
 * - Debounced snapshot emission with monotonic [generation] to prevent flapping races.
 */
object NetworkEnvironmentMonitor {
    private const val TAG = "NetEnv"
    private const val DEBOUNCE_HANDOFF_MS = 500L
    private const val ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED =
        "android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED"

    enum class TransportKind {
        NONE,
        WIFI,
        CELLULAR,
        ETHERNET,
        OTHER
    }

    data class TrackedNetwork(
        val network: Network?,
        val handle: Long,
        val kind: TransportKind,
        val hasInternet: Boolean,
        val isValidated: Boolean,
        val isCaptivePortal: Boolean,
        val isMetered: Boolean,
        val isVpn: Boolean,
        val interfaceName: String?,
        val hasIpv4: Boolean,
        val hasIpv6: Boolean,
        val dnsCount: Int,
        val addressFingerprint: String
    )

    data class NetworkSnapshot(
        val generation: Long,
        val airplaneModeOn: Boolean,
        val defaultDataSubId: Int,
        val defaultNetworkHandle: Long?,
        val vpnActive: Boolean,
        val bestWifi: TrackedNetwork?,
        val bestCellular: TrackedNetwork?,
        val bestEthernet: TrackedNetwork?,
        val tproxyActive: Boolean = false,
        val tproxyBypassed: Boolean = false,
        val rootTunActive: Boolean = false,
        val proxyDetail: String = ""
    ) {
        /**
         * Selects the recommended IMS registration technology and underlying Network for a given
         * SIM [targetSubId], respecting Wi-Fi preference, captive portals, and Cross-SIM data.
         */
        fun recommendForSlot(
            targetSubId: Int,
            allowCrossSim: Boolean = true,
            allowSameSimCellular: Boolean = false
        ): Pair<Int, TrackedNetwork?> {
            // 1. Prefer validated Wi-Fi (works in normal mode AND Airplane Mode + Wi-Fi)
            if (bestWifi != null && bestWifi.hasInternet && !bestWifi.isCaptivePortal && bestWifi.isValidated) {
                return ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN to bestWifi
            }
            // 2. Ethernet (e.g., USB-C Ethernet dock) also maps to IWLAN
            if (bestEthernet != null && bestEthernet.hasInternet && bestEthernet.isValidated) {
                return ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN to bestEthernet
            }
            // 3. Cellular Backup Calling (Cross-SIM when default data is on another active SIM)
            if (bestCellular != null && bestCellular.hasInternet && bestCellular.isValidated) {
                val isOtherSimData = defaultDataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID &&
                    targetSubId >= 0 &&
                    defaultDataSubId != targetSubId
                if (allowCrossSim && isOtherSimData) {
                    return ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM to bestCellular
                }
                if (allowSameSimCellular) {
                    return ImsRegistrationImplBase.REGISTRATION_TECH_CROSS_SIM to bestCellular
                }
            }
            // 4. Fallback: unvalidated (non-captive) Wi-Fi that already has an IP address
            // (e.g., private LAN / firewall blocking Google 204 connectivity probe)
            if (bestWifi != null && bestWifi.hasInternet && !bestWifi.isCaptivePortal &&
                (bestWifi.hasIpv4 || bestWifi.hasIpv6)
            ) {
                return ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN to bestWifi
            }
            return ImsRegistrationImplBase.REGISTRATION_TECH_NONE to null
        }

        fun findNetworkByHandle(handle: Long): TrackedNetwork? {
            return listOfNotNull(bestWifi, bestEthernet, bestCellular)
                .firstOrNull { it.handle == handle }
        }

        /**
         * Returns true when any observable environment property (including [defaultDataSubId])
         * differs from [other], ignoring the monotonic [generation] counter.
         */
        fun hasMeaningfulChangeFrom(other: NetworkSnapshot): Boolean {
            return copy(generation = other.generation) != other
        }

        fun summary(targetSubId: Int = -1): String {
            val (recTech, recNet) = recommendForSlot(targetSubId)
            val wifiDesc = bestWifi?.let {
                "wifi(if=${it.interfaceName},val=${it.isValidated},captive=${it.isCaptivePortal},v4=${it.hasIpv4},v6=${it.hasIpv6})"
            } ?: "wifi(none)"
            val cellDesc = bestCellular?.let {
                "cell(if=${it.interfaceName},val=${it.isValidated},v4=${it.hasIpv4},v6=${it.hasIpv6},dataSub=$defaultDataSubId)"
            } ?: "cell(none,dataSub=$defaultDataSubId)"
            val proxyTag = when {
                tproxyActive -> " tproxy=true(bypass=$tproxyBypassed,$proxyDetail)"
                rootTunActive -> " rootTun=true($proxyDetail)"
                else -> ""
            }
            return "gen=$generation airplane=$airplaneModeOn vpn=$vpnActive$proxyTag $wifiDesc $cellDesc -> recTech=$recTech(if=${recNet?.interfaceName})"
        }
    }

    private val started = AtomicBoolean(false)
    private val genCounter = AtomicLong(0L)
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(NetworkSnapshot) -> Unit>()

    private var appContext: Context? = null
    private var cm: ConnectivityManager? = null

    private val trackedNetworks = HashMap<Network, NetworkStateEntry>()
    private var defaultNetwork: Network? = null
    private var defaultNetworkIsVpn: Boolean = false
    private var airplaneModeOn: Boolean = false
    private var lastActiveSubKey: String = ""
    private var defaultDataSubReceiver: BroadcastReceiver? = null
    private var subscriptionsChangedListener: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private var lastProxyDetection: TproxyDetector.DetectionResult = TproxyDetector.DetectionResult(false)
    private val lastProxyProbeMs = AtomicLong(0L)
    private val proxyProbeInFlight = AtomicBoolean(false)
    private var proxyProbeFile: File? = null
    private var proxyFileObserver: FileObserver? = null
    private val proxyProbeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AnyIMS-ProxyProbe").apply { isDaemon = true }
    }

    private data class NetworkStateEntry(
        var caps: NetworkCapabilities? = null,
        var lp: LinkProperties? = null
    )

    @Volatile
    var currentSnapshot: NetworkSnapshot = NetworkSnapshot(
        generation = 0L,
        airplaneModeOn = false,
        defaultDataSubId = SubscriptionManager.INVALID_SUBSCRIPTION_ID,
        defaultNetworkHandle = null,
        vpnActive = false,
        bestWifi = null,
        bestCellular = null,
        bestEthernet = null
    )
        private set

    private val emitRunnable = Runnable {
        val changed = recomputeSnapshotIfChanged() ?: return@Runnable
        AnyImsLog.i(TAG, "Network changed: ${changed.summary()}")
        notifyListenersNow(changed)
    }

    private fun notifyListenersNow(snapshot: NetworkSnapshot) {
        for (l in listeners) {
            try {
                l(snapshot)
            } catch (t: Throwable) {
                AnyImsLog.w(TAG, "Listener failed: ${t.message}")
            }
        }
    }

    fun ensureStarted(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val ctx = context.applicationContext
        appContext = ctx
        val connMgr = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (connMgr == null) {
            AnyImsLog.e(TAG, "ConnectivityManager unavailable")
            started.set(false)
            return
        }
        cm = connMgr
        airplaneModeOn = queryAirplaneMode(ctx)

        // 1. Track default network (reveals VPN presence & system default route)
        try {
            connMgr.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(lock) {
                        defaultNetwork = network
                    }
                    scheduleRecompute(immediate = false)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    synchronized(lock) {
                        defaultNetwork = network
                        defaultNetworkIsVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    }
                    scheduleRecompute(immediate = false)
                }

                override fun onLost(network: Network) {
                    synchronized(lock) {
                        if (defaultNetwork == network) {
                            defaultNetwork = null
                            defaultNetworkIsVpn = false
                        }
                    }
                    scheduleRecompute(immediate = true)
                }
            })
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "registerDefaultNetworkCallback failed: ${t.message}")
        }

        // 2. Track ALL non-VPN internet-capable underlying transports (Wi-Fi, Cellular, Ethernet).
        // NOTE: NetworkRequest.Builder.addTransportType() is logical AND, NOT OR!
        // Keeping only NET_CAPABILITY_INTERNET (plus default NET_CAPABILITY_NOT_VPN) matches
        // Wi-Fi, Cellular, and Ethernet independently of any active VPN.
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        try {
            connMgr.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = try { connMgr.getNetworkCapabilities(network) } catch (_: Throwable) { null }
                    val lp = try { connMgr.getLinkProperties(network) } catch (_: Throwable) { null }
                    synchronized(lock) {
                        val entry = trackedNetworks.getOrPut(network) { NetworkStateEntry() }
                        if (caps != null) entry.caps = caps
                        if (lp != null) entry.lp = lp
                    }
                    scheduleRecompute(immediate = false)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    synchronized(lock) {
                        val entry = trackedNetworks.getOrPut(network) { NetworkStateEntry() }
                        entry.caps = caps
                    }
                    scheduleRecompute(immediate = false)
                }

                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                    synchronized(lock) {
                        val entry = trackedNetworks.getOrPut(network) { NetworkStateEntry() }
                        entry.lp = lp
                    }
                    scheduleRecompute(immediate = false)
                }

                override fun onLost(network: Network) {
                    val becameEmpty: Boolean
                    synchronized(lock) {
                        trackedNetworks.remove(network)
                        becameEmpty = trackedNetworks.isEmpty()
                    }
                    scheduleRecompute(immediate = becameEmpty)
                }
            })
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "registerNetworkCallback failed: ${t.message}")
        }

        // 3. Observe Airplane Mode changes
        try {
            ctx.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.AIRPLANE_MODE_ON),
                false,
                object : ContentObserver(mainHandler) {
                    override fun onChange(selfChange: Boolean) {
                        val newMode = queryAirplaneMode(ctx)
                        synchronized(lock) {
                            airplaneModeOn = newMode
                        }
                        scheduleRecompute(immediate = true)
                    }
                }
            )
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "Airplane mode observer failed: ${t.message}")
        }

        // 4. Observe default mobile data SIM switches & active SIM subscription changes
        registerDefaultDataSubscriptionReceiver(ctx)
        registerSubscriptionObserver(ctx)

        // 5. Observe Root-module TPROXY probe file in DE files/ directory (zero-CPU inotify)
        setupProxyProbeObserver(ctx)

        // Seed initial state synchronously
        seedCurrentNetworks(connMgr)
        val initial = recomputeSnapshot()
        scheduleProxyProbe(force = true)
        AnyImsLog.i(TAG, "Monitor started: ${initial.summary()}")
    }

    private fun registerDefaultDataSubscriptionReceiver(ctx: Context) {
        try {
            val filter = IntentFilter(ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED) return
                    AnyImsLog.i(TAG, "Default data subscription changed broadcast received")
                    scheduleRecompute(immediate = true)
                }
            }
            ContextCompat.registerReceiver(ctx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            synchronized(lock) {
                defaultDataSubReceiver = receiver
            }
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "Default data subscription receiver registration failed: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerSubscriptionObserver(ctx: Context) {
        val registerAction = Runnable {
            try {
                val subMgr = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                if (subMgr == null) {
                    AnyImsLog.w(TAG, "SubscriptionManager unavailable; skipping subscription observer")
                    return@Runnable
                }
                val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                    override fun onSubscriptionsChanged() {
                        scheduleRecompute(immediate = false)
                    }
                }
                subMgr.addOnSubscriptionsChangedListener(ctx.mainExecutor, listener)
                synchronized(lock) {
                    subscriptionsChangedListener = listener
                }
            } catch (t: Throwable) {
                AnyImsLog.w(TAG, "OnSubscriptionsChangedListener registration failed: ${t.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            registerAction.run()
        } else {
            mainHandler.post(registerAction)
        }
    }

    private fun setupProxyProbeObserver(ctx: Context) {
        try {
            val deFilesDir = ctx.createDeviceProtectedStorageContext().filesDir
            if (!deFilesDir.exists()) deFilesDir.mkdirs()
            proxyProbeFile = File(deFilesDir, TproxyDetector.PROBE_FILE_NAME)
            val mask = FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE or FileObserver.DELETE
            val observer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                object : FileObserver(deFilesDir, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == TproxyDetector.PROBE_FILE_NAME) {
                            scheduleProxyProbe(force = true)
                        }
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                object : FileObserver(deFilesDir.absolutePath, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == TproxyDetector.PROBE_FILE_NAME) {
                            scheduleProxyProbe(force = true)
                        }
                    }
                }
            }
            observer.startWatching()
            proxyFileObserver = observer
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "Proxy probe FileObserver unavailable: ${t.message}")
        }
    }

    fun addListener(listener: (NetworkSnapshot) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (NetworkSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun refreshNow(notifyListeners: Boolean = true): NetworkSnapshot {
        cm?.let { seedCurrentNetworks(it) }
        val vpnNow = synchronized(lock) { defaultNetworkIsVpn }
        val proxyRes = TproxyDetector.detectRuntime(
            androidVpnActive = vpnNow,
            probeFile = proxyProbeFile,
            appUid = Process.myUid()
        )
        synchronized(lock) {
            lastProxyDetection = proxyRes
            lastProxyProbeMs.set(System.currentTimeMillis())
        }
        val changed = recomputeSnapshotIfChanged()
        if (changed != null) {
            if (notifyListeners) {
                AnyImsLog.i(TAG, "Network changed (refresh): ${changed.summary()}")
                notifyListenersNow(changed)
            }
            return changed
        }
        return currentSnapshot
    }

    private fun scheduleProxyProbe(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastProxyProbeMs.get() < 2_500L) return
        if (!proxyProbeInFlight.compareAndSet(false, true)) return
        proxyProbeExecutor.execute {
            try {
                val vpnNow = synchronized(lock) { defaultNetworkIsVpn }
                val res = TproxyDetector.detectRuntime(
                    androidVpnActive = vpnNow,
                    probeFile = proxyProbeFile,
                    appUid = Process.myUid()
                )
                lastProxyProbeMs.set(System.currentTimeMillis())
                val changed = synchronized(lock) {
                    val diff = lastProxyDetection != res
                    lastProxyDetection = res
                    diff
                }
                if (changed) {
                    scheduleRecompute(immediate = true)
                }
            } catch (_: Throwable) {
            } finally {
                proxyProbeInFlight.set(false)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun seedCurrentNetworks(connMgr: ConnectivityManager) {
        try {
            val active = connMgr.activeNetwork
            val activeCaps = active?.let { connMgr.getNetworkCapabilities(it) }
            synchronized(lock) {
                defaultNetwork = active
                defaultNetworkIsVpn = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                for (net in connMgr.allNetworks) {
                    val caps = connMgr.getNetworkCapabilities(net) ?: continue
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                    val lp = connMgr.getLinkProperties(net)
                    val entry = trackedNetworks.getOrPut(net) { NetworkStateEntry() }
                    entry.caps = caps
                    entry.lp = lp
                }
            }
        } catch (t: Throwable) {
            AnyImsLog.w(TAG, "seedCurrentNetworks failed: ${t.message}")
        }
    }

    private fun scheduleRecompute(immediate: Boolean) {
        scheduleProxyProbe(force = false)
        mainHandler.removeCallbacks(emitRunnable)
        if (immediate) {
            mainHandler.post(emitRunnable)
        } else {
            mainHandler.postDelayed(emitRunnable, DEBOUNCE_HANDOFF_MS)
        }
    }

    private fun recomputeSnapshot(): NetworkSnapshot {
        return recomputeSnapshotInternal(onlyIfChanged = false) ?: currentSnapshot
    }

    private fun recomputeSnapshotIfChanged(): NetworkSnapshot? {
        return recomputeSnapshotInternal(onlyIfChanged = true)
    }

    private fun recomputeSnapshotInternal(onlyIfChanged: Boolean): NetworkSnapshot? {
        synchronized(lock) {
            val dataSubId = try {
                SubscriptionManager.getDefaultDataSubscriptionId()
            } catch (_: Throwable) {
                SubscriptionManager.INVALID_SUBSCRIPTION_ID
            }
            val activeSubKey = queryActiveSubKey(appContext)
            val subsChanged = activeSubKey != lastActiveSubKey

            val all = trackedNetworks.entries.mapNotNull { (net, entry) ->
                val caps = entry.caps ?: return@mapNotNull null
                val lp = entry.lp
                val kind = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> TransportKind.WIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> TransportKind.CELLULAR
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> TransportKind.ETHERNET
                    else -> TransportKind.OTHER
                }
                val addrs = lp?.linkAddresses.orEmpty().map { it.address }
                val hasV4 = addrs.any { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                val hasV6 = addrs.any { it is Inet6Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                val fp = addrs.mapNotNull { it.hostAddress }.sorted().joinToString(",")
                TrackedNetwork(
                    network = net,
                    handle = net.networkHandle,
                    kind = kind,
                    hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    isCaptivePortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
                    isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                    isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                    interfaceName = lp?.interfaceName,
                    hasIpv4 = hasV4,
                    hasIpv6 = hasV6,
                    dnsCount = lp?.dnsServers?.size ?: 0,
                    addressFingerprint = fp
                )
            }

            fun pickBest(kind: TransportKind): TrackedNetwork? {
                return all.filter { it.kind == kind && !it.isVpn }
                    .sortedWith(
                        compareByDescending<TrackedNetwork> { it.isValidated }
                            .thenBy { it.isCaptivePortal }
                            .thenByDescending { it.hasIpv4 || it.hasIpv6 }
                            .thenByDescending { it.handle }
                    )
                    .firstOrNull()
            }

            val prev = currentSnapshot
            val proxy = lastProxyDetection
            val candidate = NetworkSnapshot(
                generation = prev.generation,
                airplaneModeOn = airplaneModeOn,
                defaultDataSubId = dataSubId,
                defaultNetworkHandle = defaultNetwork?.networkHandle,
                vpnActive = defaultNetworkIsVpn,
                bestWifi = pickBest(TransportKind.WIFI),
                bestCellular = pickBest(TransportKind.CELLULAR),
                bestEthernet = pickBest(TransportKind.ETHERNET),
                tproxyActive = proxy.isTproxy,
                tproxyBypassed = proxy.isVoWiFiBypassed,
                rootTunActive = proxy.detected && proxy.kind == TproxyDetector.ProxyKind.ROOT_TUN,
                proxyDetail = proxy.summary
            )
            if (onlyIfChanged && !candidate.hasMeaningfulChangeFrom(prev) && !subsChanged) {
                return null
            }
            lastActiveSubKey = activeSubKey
            val next = candidate.copy(generation = genCounter.incrementAndGet())
            currentSnapshot = next
            return next
        }
    }

    @SuppressLint("MissingPermission")
    private fun queryActiveSubKey(ctx: Context?): String {
        if (ctx == null) return ""
        return try {
            val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                ?: return ""
            sm.activeSubscriptionInfoList
                .orEmpty()
                .sortedBy { it.simSlotIndex }
                .joinToString(",") { "${it.simSlotIndex}:${it.subscriptionId}" }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun queryAirplaneMode(context: Context): Boolean {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        } catch (_: Throwable) {
            false
        }
    }
}
