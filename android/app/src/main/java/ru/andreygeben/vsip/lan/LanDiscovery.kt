package ru.andreygeben.vsip.lan

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Поиск устройств vSIP в локальной сети через NSD/mDNS.
 * Обнаружение работает только пока экран приглашения открыт.
 */
class LanDiscovery(
    context: Context,
    private val onError: (String) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val nsdManager =
        appContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    private val _peers = MutableStateFlow<List<LanPeer>>(emptyList())
    val peers: StateFlow<List<LanPeer>> = _peers.asStateFlow()

    private val started = AtomicBoolean(false)
    private val lock = Any()
    private val pending = ArrayDeque<NsdServiceInfo>()
    private val queuedNames = HashSet<String>()
    private val found = LinkedHashMap<String, LanPeer>()
    private var resolving = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        try {
            acquireMulticastLock()
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {
                    Log.i(TAG, "NSD discovery started")
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!started.get()) return
                    enqueue(serviceInfo)
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    synchronized(lock) {
                        if (found.remove(serviceInfo.serviceName) != null) {
                            publishLocked()
                        }
                    }
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    Log.i(TAG, "NSD discovery stopped")
                }

                override fun onStartDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) {
                    Log.w(TAG, "NSD start failed: $errorCode")
                    started.set(false)
                    discoveryListener = null
                    releaseMulticastLock()
                    synchronized(lock) {
                        pending.clear()
                        queuedNames.clear()
                        resolving = false
                    }
                    onError("LAN-поиск не запустился (код $errorCode)")
                }

                override fun onStopDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) {
                    Log.w(TAG, "NSD stop failed: $errorCode")
                }
            }
            discoveryListener = listener
            nsdManager.discoverServices(
                LAN_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener,
            )
        } catch (e: Exception) {
            Log.w(TAG, "start", e)
            started.set(false)
            discoveryListener = null
            releaseMulticastLock()
            onError("LAN-поиск недоступен: ${e.message ?: "ошибка"}")
        }
    }

    fun stop() {
        if (!started.getAndSet(false)) return
        val listener = discoveryListener
        discoveryListener = null
        if (listener != null) {
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (e: Exception) {
                Log.w(TAG, "stop", e)
            }
        }
        synchronized(lock) {
            pending.clear()
            queuedNames.clear()
            found.clear()
            resolving = false
            _peers.value = emptyList()
        }
        releaseMulticastLock()
    }

    private fun enqueue(serviceInfo: NsdServiceInfo) {
        val key = serviceInfo.serviceName
        synchronized(lock) {
            if (!started.get()) return
            if (found.containsKey(key) || queuedNames.contains(key)) return
            queuedNames.add(key)
            pending.addLast(serviceInfo)
            if (resolving) return
            resolving = true
        }
        resolveNext()
    }

    private fun resolveNext() {
        val info = synchronized(lock) {
            if (!started.get() || pending.isEmpty()) {
                resolving = false
                null
            } else {
                pending.removeFirst()
            }
        }
        if (info == null) return

        val resolveListener = object : NsdManager.ResolveListener {
            override fun onServiceResolved(resolveInfo: NsdServiceInfo) {
                if (!started.get()) return
                try {
                    handleResolved(resolveInfo)
                } catch (e: Exception) {
                    Log.w(TAG, "handleResolved", e)
                }
                synchronized(lock) {
                    resolving = false
                    queuedNames.remove(info.serviceName)
                }
                resolveNext()
            }

            override fun onResolveFailed(
                serviceInfo: NsdServiceInfo,
                errorCode: Int,
            ) {
                Log.w(TAG, "resolve failed: $errorCode / ${serviceInfo.serviceName}")
                synchronized(lock) {
                    resolving = false
                    queuedNames.remove(serviceInfo.serviceName)
                }
                if (started.get()) {
                    resolveNext()
                }
            }
        }

        try {
            @Suppress("DEPRECATION")
            nsdManager.resolveService(info, resolveListener)
        } catch (e: Exception) {
            Log.w(TAG, "resolveService", e)
            synchronized(lock) {
                resolving = false
                queuedNames.remove(info.serviceName)
            }
            if (started.get()) {
                resolveNext()
            }
        }
    }

    private fun handleResolved(resolveInfo: NsdServiceInfo) {
        val host = resolveInfo.host ?: return
        val address = host.hostAddress ?: return
        val port = resolveInfo.port
        if (port <= 0) return
        val serviceName = resolveInfo.serviceName

        var displayName: String? = null
        var deviceId: String? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val attributes = resolveInfo.attributes
                displayName = attributes["name"]
                    ?.let { String(it, Charsets.UTF_8) }
                    ?.takeIf { it.isNotBlank() }
                deviceId = attributes["id"]
                    ?.let { String(it, Charsets.UTF_8) }
                    ?.takeIf { it.isNotBlank() }
            } catch (e: Exception) {
                Log.w(TAG, "attributes", e)
            }
        }

        val id = deviceId ?: serviceName.removePrefix("vSIP-")
        val peer = LanPeer(
            serviceName = serviceName,
            name = displayName ?: "vSIP ${id.take(8)}",
            deviceId = id,
            host = address,
            port = port,
        )
        synchronized(lock) {
            found[serviceName] = peer
            publishLocked()
        }
    }

    private fun publishLocked() {
        _peers.value = found.values.sortedBy { it.name.lowercase() }
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE)
                as? WifiManager ?: return
            multicastLock = wifi.createMulticastLock("vsip-lan-discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "multicast lock", e)
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private companion object {
        const val TAG = "LanDiscovery"
    }
}
