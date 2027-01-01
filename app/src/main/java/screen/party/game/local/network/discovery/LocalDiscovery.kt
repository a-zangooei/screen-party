package screen.party.game.local.network.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import screen.party.game.local.network.protocol.NSD_SERVICE_TYPE
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

data class DiscoveredRoom(
    val serviceName: String,
    val hostIp: String,
    val port: Int,
    val roomCode: String
)

/**
 * Local Wi-Fi NSD/mDNS discovery helper with MulticastLock safety and
 * smart private IPv4 resolver preferring active TRANSPORT_WIFI links.
 */
class LocalDiscoveryManager(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private val _discoveredRooms = MutableStateFlow<List<DiscoveredRoom>>(emptyList())
    val discoveredRooms: StateFlow<List<DiscoveredRoom>> = _discoveredRooms.asStateFlow()

    private val _isAdvertising = MutableStateFlow(false)
    val isAdvertising: StateFlow<Boolean> = _isAdvertising.asStateFlow()

    private val _isBrowsing = MutableStateFlow(false)
    val isBrowsing: StateFlow<Boolean> = _isBrowsing.asStateFlow()

    private val roomsByName = linkedMapOf<String, DiscoveredRoom>()

    fun resolveLocalIpv4Address(): String {
        // Prefer active Wi-Fi network link address when available
        val wifiIp = runCatching {
            val cm = connectivityManager ?: return@runCatching null
            cm.allNetworks.firstNotNullOfOrNull { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@firstNotNullOfOrNull null
                cm.getLinkProperties(network)?.linkAddresses
                    ?.mapNotNull { it.address as? Inet4Address }
                    ?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                    ?.hostAddress
            }
        }.getOrNull()
        if (!wifiIp.isNullOrBlank()) return wifiIp

        // Fallback: enumerate network interfaces (covers hotspot/AP modes)
        val ifaceIp = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()

        return ifaceIp ?: "127.0.0.1"
    }

    fun startAdvertising(roomCode: String, port: Int) {
        stopAdvertising()
        val mgr = nsdManager ?: return
        acquireMulticastLock()
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "Mescla-$roomCode"
            serviceType = NSD_SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                _isAdvertising.value = true
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                _isAdvertising.value = false
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {
                _isAdvertising.value = false
            }
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        runCatching { mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun stopAdvertising() {
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { nsdManager?.unregisterService(listener) }
        _isAdvertising.value = false
        releaseMulticastLockIfIdle()
    }

    fun startBrowsing() {
        stopBrowsing()
        val mgr = nsdManager ?: return
        acquireMulticastLock()
        roomsByName.clear()
        _discoveredRooms.value = emptyList()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                _isBrowsing.value = true
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_mescla")) return
                if (!service.serviceName.startsWith("Mescla-")) return
                resolveServiceSafe(service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                synchronized(roomsByName) {
                    roomsByName.remove(service.serviceName)
                    _discoveredRooms.value = roomsByName.values.toList()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _isBrowsing.value = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                _isBrowsing.value = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = listener
        runCatching { mgr.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun stopBrowsing() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        runCatching { nsdManager?.stopServiceDiscovery(listener) }
        _isBrowsing.value = false
        releaseMulticastLockIfIdle()
    }

    @Suppress("DEPRECATION")
    private fun resolveServiceSafe(service: NsdServiceInfo) {
        val mgr = nsdManager ?: return
        runCatching {
            mgr.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    val host = resolved.host?.hostAddress ?: return
                    val code = resolved.serviceName.removePrefix("Mescla-").trim()
                    val room = DiscoveredRoom(
                        serviceName = resolved.serviceName,
                        hostIp = host,
                        port = resolved.port,
                        roomCode = code
                    )
                    synchronized(roomsByName) {
                        roomsByName[resolved.serviceName] = room
                        _discoveredRooms.value = roomsByName.values.toList()
                    }
                }
            })
        }
    }

    fun shutdown() {
        stopAdvertising()
        stopBrowsing()
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
    }

    private fun acquireMulticastLock() {
        runCatching {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("mescla_nsd_lock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        }
    }

    private fun releaseMulticastLockIfIdle() {
        if (!_isAdvertising.value && !_isBrowsing.value) {
            runCatching {
                if (multicastLock?.isHeld == true) {
                    multicastLock?.release()
                }
            }
        }
    }
}
