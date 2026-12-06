package com.example.mirrordrive

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.util.Log
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * A fixed name for the remote page: http://carmirror-remote.local:8765/
 *
 * The car's iPhone hotspot gives the cast only IPv6 (no IPv4 at all), and its global IPv6 changes
 * from drive to drive, so a typed or saved IP address would keep breaking. Safari finds ".local"
 * names over Bonjour by itself, so the home-screen icon keeps working wherever the cast is.
 * One small mDNS responder on the best link, refreshed when the network changes.
 *
 * Re-entering the car: the hotspot gives the cast the SAME link-local address (fe80::...) every
 * drive, so "same address = keep the responder" kept a responder whose multicast membership died
 * when Wi-Fi dropped, and the name stopped answering. Now the responder is started over whenever
 * the network changes (system callback, or any address on the cast changed), and every few
 * minutes as a safety net.
 */
class RemoteMdns(private val context: Context) {
    private val io = Executors.newSingleThreadScheduledExecutor()
    private val instances = LinkedHashMap<String, JmDNS>()
    private var lock: WifiManager.MulticastLock? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var netChanged = false
    private var lastSignature = ""
    private var startedAt = 0L

    fun start() {
        runCatching {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager?
            lock = wifi?.createMulticastLock("carmirror-remote")?.apply { setReferenceCounted(false); acquire() }
        }
        registerNetworkCallback()
        io.scheduleWithFixedDelay({ runCatching { refresh() } }, 0, 10, TimeUnit.SECONDS)
    }

    private fun connectivity() =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager?

    private fun registerNetworkCallback() {
        val cm = connectivity() ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = changed()
            private fun changed() {
                netChanged = true
                // Give the addresses a moment to settle, then answer again right away.
                runCatching { io.schedule({ runCatching { refresh() } }, 3, TimeUnit.SECONDS) }
            }
        }
        val req = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(req, cb); netCallback = cb }
            .onFailure { Log.w(TAG, "network callback unavailable; relying on polling", it) }
    }

    private fun closeAll() {
        instances.values.forEach { runCatching { it.unregisterAllServices(); it.close() } }
        instances.clear()
    }

    fun stop() {
        io.execute {
            netCallback?.let { cb -> runCatching { connectivity()?.unregisterNetworkCallback(cb) } }
            netCallback = null
            closeAll()
            active = false
            runCatching { lock?.let { if (it.isHeld) it.release() } }
        }
        io.shutdown()
    }

    private fun refresh() {
        // ONE responder only, on the best link (the hotspot / Wi-Fi the iPhone is on). With one per
        // interface the two copies heard each other, called it a name clash, and the Wi-Fi one
        // renamed itself "carmirror-remote-1" — so the iPhone never got an answer for the real name.
        // On the IPv6-only hotspot, answer with the cast's global address (2001:…), not fe80::…:
        // Safari can't open a page at a link-local address it got for a .local name.
        val wanted = candidateAddrs().take(1).map { withGlobalV6(it) }
            .associateBy { it.addr.hostAddress ?: "" }.filterKeys { it.isNotEmpty() }
        // Start over when the network changed (new drive, Wi-Fi rejoined) or the responder is old.
        val sig = netSignature(currentAddrs())
        val reason = needsRestart(netChanged, sig != lastSignature, System.currentTimeMillis() - startedAt, instances.isNotEmpty())
        netChanged = false
        lastSignature = sig
        if (reason != null) {
            Log.i(TAG, "restarting remote name ($reason)")
            closeAll()
            restarts++
        }
        // A responder that lost the name in a clash ("carmirror-remote-1") is useless: start it over.
        instances.filterValues { jm -> runCatching { !jm.hostName.startsWith("$REMOTE_HOST.") }.getOrDefault(true) }
            .keys.toList().forEach { ip -> instances.remove(ip)?.let { runCatching { it.unregisterAllServices(); it.close() } } }
        (instances.keys - wanted.keys).toList().forEach { ip ->
            instances.remove(ip)?.let { runCatching { it.unregisterAllServices(); it.close() } }
        }
        for ((ip, la) in wanted) {
            if (ip in instances) continue
            try {
                val jm = JmDNS.create(la.addr, REMOTE_HOST)
                jm.registerService(ServiceInfo.create("_http._tcp.local.", "CarMirror 리모컨", REMOTE_PORT, ""))
                instances[ip] = jm
                startedAt = System.currentTimeMillis()
                Log.i(TAG, "remote name on ${la.text}")
            } catch (t: Throwable) {
                Log.w(TAG, "remote name failed on ${la.text}", t)
                lastError = "${la.ifName}: ${t.javaClass.simpleName} ${t.message ?: ""}".take(120)
            }
        }
        active = instances.isNotEmpty()
        status = (if (instances.isEmpty()) "없음 (${wanted.size}개 주소 시도)" else
            instances.values.joinToString(", ") { jm -> runCatching { "${jm.hostName} @ ${jm.inetAddress.hostAddress}" }.getOrDefault("?") }) +
            " · 재시작 ${restarts}회"
    }

    companion object {
        private const val TAG = "RemoteMdns"
        const val REMOTE_HOST = "carmirror-remote"

        /** Diagnostics shown in the remote settings dialog. */
        @Volatile var status = "시작 전"
        @Volatile var lastError = "-"
        @Volatile var restarts = 0

        /** Start the responder over at least this often, even when nothing seems to change. */
        const val MAX_AGE_MS = 5 * 60_000L

        /** True while the .local name is being answered on at least one network. */
        @Volatile var active = false
            private set
    }
}

/**
 * Hosts the iPhone can open by number, for when the .local name does not work: IPv4 on the
 * hotspot or Wi-Fi first, then global IPv6 (in brackets, as a URL needs).
 */
fun remoteIpHosts(): List<String> = runCatching {
    val v4 = candidateAddrs().map { it.addr }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
    val v6 = NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("usb") || it.name.startsWith("eth")) }
        .flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<Inet6Address>()
        .filter { !it.isLinkLocalAddress && !it.isLoopbackAddress && !it.isMulticastAddress }
        .mapNotNull { it.hostAddress?.substringBefore('%') }
        .map { "[$it]" }
        .toList()
    (v4 + v6).distinct()
}.getOrDefault(emptyList())

/** Every address on the cast's up interfaces (the global IPv6 changes from drive to drive). */
private fun currentAddrs(): List<String> = runCatching {
    NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { nif -> nif.inetAddresses.asSequence().mapNotNull { a -> a.hostAddress?.let { "${nif.name}=$it" } } }
        .toList()
}.getOrDefault(emptyList())

/** Order-independent fingerprint of the cast's addresses. */
fun netSignature(addrs: List<String>): String = addrs.distinct().sorted().joinToString(" ")

/**
 * Why the running responder should be started over, or null to keep it.
 * Nothing to restart when no responder is running (the normal start path handles that).
 */
fun needsRestart(netChanged: Boolean, addrsChanged: Boolean, ageMs: Long, running: Boolean): String? = when {
    !running -> null
    netChanged -> "network"
    addrsChanged -> "addresses"
    ageMs >= RemoteMdns.MAX_AGE_MS -> "age"
    else -> null
}

/** For an IPv6 link-local pick, the same interface's global IPv6 instead (when it has one). */
private fun withGlobalV6(la: LocalAddr): LocalAddr {
    val ll = la.addr as? Inet6Address ?: return la
    if (!ll.isLinkLocalAddress) return la
    val ifName = la.ifName.substringBefore("(")
    val globals = runCatching {
        NetworkInterface.getByName(ifName)?.inetAddresses?.asSequence()?.filterIsInstance<Inet6Address>()?.toList()
    }.getOrNull().orEmpty()
    return pickGlobalV6(ll, globals)?.let { LocalAddr(la.ifName, it) } ?: la
}

/**
 * The global IPv6 to announce: prefer the stable one that shares the link-local's interface ID
 * (same last 8 bytes, as QR 2 shows), else any global one; null if there is none.
 */
fun pickGlobalV6(linkLocal: Inet6Address, addrs: List<Inet6Address>): Inet6Address? {
    val globals = addrs.filter { !it.isLinkLocalAddress && !it.isLoopbackAddress && !it.isMulticastAddress && !it.isSiteLocalAddress }
    val iid = linkLocal.address.copyOfRange(8, 16)
    return globals.firstOrNull { it.address.copyOfRange(8, 16).contentEquals(iid) } ?: globals.firstOrNull()
}
