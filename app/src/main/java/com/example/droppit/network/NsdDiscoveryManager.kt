package com.example.droppit.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.example.droppit.core.Peer

class NsdDiscoveryManager(context: Context) {

    private val nsdManager: NsdManager =
        context.getSystemService(Context.NSD_SERVICE) as NsdManager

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
                Log.d(TAG, "Service registered: ${info.serviceName} on port $port")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Registration failed (error=$errorCode) for ${info.serviceName}")
                registrationListener = null
                registeredServiceName = null
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.d(TAG, "Service unregistered: ${info.serviceName}")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Unregistration failed (error=$errorCode) for ${info.serviceName}")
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

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Start discovery failed (error=$errorCode)")
                discoveryListener = null
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Stop discovery failed (error=$errorCode)")
            }

            override fun onDiscoveryStarted(serviceType: String) {
                Log.d(TAG, "Discovery started for $serviceType")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "Discovery stopped for $serviceType")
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

                Log.d(TAG, "Service found: ${serviceInfo.serviceName}")
                resolveService(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "Service lost: ${serviceInfo.serviceName}")
                synchronized(resolveLock) {
                    resolveQueue.removeAll { it.serviceName == serviceInfo.serviceName }
                }
                // TODO: report lost peer name to UI/core later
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
                Log.e(TAG, "Resolve failed (error=$errorCode) for ${serviceInfo.serviceName}")
                // TODO: report error to UI/core later
                synchronized(resolveLock) {
                    isResolving = false
                }
                processNextResolve()
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host?.hostAddress
                if (host != null && serviceInfo.serviceName != registeredServiceName) {
                    val peer = Peer(
                        name = serviceInfo.serviceName,
                        host = host,
                        port = serviceInfo.port
                    )
                    Log.d(TAG, "Peer resolved: $peer")
                    // TODO: report resolved peer to UI/core later
                }
                synchronized(resolveLock) {
                    isResolving = false
                }
                processNextResolve()
            }
        }

        nsdManager.resolveService(next, resolveListener)
    }

    companion object {
        private const val TAG = "NsdDiscoveryManager"
        const val SERVICE_TYPE = "_droppit._tcp."
    }
}
