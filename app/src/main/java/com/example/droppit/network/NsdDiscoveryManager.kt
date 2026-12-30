package com.example.droppit.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.example.droppit.core.Peer
import java.net.NetworkInterface
import java.net.SocketException

class NsdDiscoveryManager(context: Context) {

    private val appContext = context.applicationContext
    private val nsdManager: NsdManager =
        appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager: WifiManager? =
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null

    var onPeerFound: ((Peer) -> Unit)? = null
    var onPeerLost: ((String) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registeredServiceName: String? = null

    private val resolveLock = Any()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var isResolving = false

    fun startRegistration(deviceName: String, port: Int) {
        if (registrationListener != null) {
            Log.d(TAG, "Already registered as $registeredServiceName")
            return
        }

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = deviceName
            serviceType = SERVICE_TYPE
            setPort(port)
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                // Android may rename the service (e.g. add a suffix) if another device uses the same name.
                registeredServiceName = info.serviceName
                log("NSD registered: ${info.serviceName} on port $port")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                logError("NSD registration failed (error=$errorCode) for ${info.serviceName}")
                registrationListener = null
                registeredServiceName = null
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                log("NSD unregistered: ${info.serviceName}")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                logError("NSD unregistration failed (error=$errorCode) for ${info.serviceName}")
            }
        }

        registeredServiceName = deviceName
        registrationListener = listener
        nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun stopRegistration() {
        val listener = registrationListener ?: return
        registrationListener = null
        registeredServiceName = null
        try {
            nsdManager.unregisterService(listener)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Registration listener was already unregistered", e)
        }
    }

    fun startDiscovery() {
        if (discoveryListener != null) {
            Log.d(TAG, "Discovery already running")
            return
        }

        acquireMulticastLock()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                logError("NSD start discovery failed (error=$errorCode)")
                discoveryListener = null
                releaseMulticastLock()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                logError("NSD stop discovery failed (error=$errorCode)")
            }

            override fun onDiscoveryStarted(serviceType: String) {
                log("NSD discovery started for $serviceType")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                log("NSD discovery stopped for $serviceType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val foundType = serviceInfo.serviceType.trimEnd('.')
                val expectedType = SERVICE_TYPE.trimEnd('.')
                if (!foundType.equals(expectedType, ignoreCase = true)) {
                    return
                }

                // Ignore our own broadcast.
                if (serviceInfo.serviceName == registeredServiceName) {
                    return
                }

                log("NSD found: ${serviceInfo.serviceName}")
                resolveService(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                log("NSD lost: ${serviceInfo.serviceName}")
                synchronized(resolveLock) {
                    resolveQueue.removeAll { it.serviceName == serviceInfo.serviceName }
                }
                onPeerLost?.invoke(serviceInfo.serviceName)
            }
        }

        discoveryListener = listener
        nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun stopDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        synchronized(resolveLock) {
            resolveQueue.clear()
            isResolving = false
        }
        try {
            nsdManager.stopServiceDiscovery(listener)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Discovery listener was already stopped", e)
        } finally {
            releaseMulticastLock()
        }
    }

    fun stopAll() {
        stopRegistration()
        stopDiscovery()
    }

    private fun resolveService(serviceInfo: NsdServiceInfo) {
        synchronized(resolveLock) {
            if (resolveQueue.any { it.serviceName == serviceInfo.serviceName }) {
                return
            }
            resolveQueue.addLast(serviceInfo)
        }
        processNextResolve()
    }

    @Suppress("DEPRECATION")
    private fun processNextResolve() {
        val next = synchronized(resolveLock) {
            if (isResolving) return
            val service = resolveQueue.removeFirstOrNull() ?: return
            isResolving = true
            service
        }

        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                logError("NSD resolve failed (error=$errorCode) for ${serviceInfo.serviceName}")
                synchronized(resolveLock) {
                    isResolving = false
                }
                processNextResolve()
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host?.hostAddress
                if (host != null && serviceInfo.serviceName != registeredServiceName) {
                    if (isLocalIp(host)) {
                        log("Ignored self peer: ${serviceInfo.serviceName} ($host:${serviceInfo.port})")
                    } else {
                        val peer = Peer(
                            name = serviceInfo.serviceName,
                            host = host,
                            port = serviceInfo.port
                        )
                        log("Peer resolved: ${peer.name} (${peer.host}:${peer.port})")
                        onPeerFound?.invoke(peer)
                    }
                }
                synchronized(resolveLock) {
                    isResolving = false
                }
                processNextResolve()
            }
        }

        nsdManager.resolveService(next, resolveListener)
    }

    private fun isLocalIp(address: String): Boolean {
        val target = address.substringBefore('%')
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val addresses = interfaces.nextElement().inetAddresses
                while (addresses.hasMoreElements()) {
                    val local = addresses.nextElement().hostAddress?.substringBefore('%')
                    if (local == target) {
                        return true
                    }
                }
            }
            false
        } catch (e: SocketException) {
            Log.w(TAG, "Could not enumerate network interfaces", e)
            false
        }
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("droppit_nsd")?.apply {
                    setReferenceCounted(false)
                }
            }
            multicastLock?.takeIf { !it.isHeld }?.acquire()
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not acquire multicast lock", e)
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Error releasing multicast lock", e)
        }
    }

    private fun log(message: String) {
        Log.d(TAG, message)
        onLog?.invoke(message)
    }

    private fun logError(message: String) {
        Log.e(TAG, message)
        onLog?.invoke("ERROR: $message")
    }

    companion object {
        private const val TAG = "NsdDiscoveryManager"
        const val SERVICE_TYPE = "_droppit._tcp."
    }
}
