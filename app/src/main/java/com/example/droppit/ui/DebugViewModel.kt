package com.example.droppit.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.droppit.core.NameGenerator
import com.example.droppit.core.Peer
import com.example.droppit.network.NsdDiscoveryManager
import com.example.droppit.network.TcpConnectionManager
import com.example.droppit.network.TcpEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PendingRequest(
    val connectionId: String,
    val host: String,
    val port: Int
)

data class DebugUiState(
    val deviceName: String = "",
    val localIp: String = "unknown",
    val serverPort: Int? = null,
    val isStarted: Boolean = false,
    val peers: List<Peer> = emptyList(),
    val pendingRequests: List<PendingRequest> = emptyList(),
    val awaitingApprovalId: String? = null,
    val currentConnectionId: String? = null,
    val logs: List<String> = emptyList()
)

class DebugViewModel(application: Application) : AndroidViewModel(application) {

    private val nsdManager = NsdDiscoveryManager(application.applicationContext)
    private val tcpManager = TcpConnectionManager()

    private val deviceName: String = NameGenerator.generate()
    private val peersMap = LinkedHashMap<String, Peer>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _uiState = MutableStateFlow(
        DebugUiState(
            deviceName = deviceName,
            localIp = getLocalIpv4Address() ?: "unknown"
        )
    )
    val uiState: StateFlow<DebugUiState> = _uiState.asStateFlow()

    init {
        nsdManager.onPeerFound = { peer ->
            val updated = synchronized(peersMap) {
                peersMap[peer.name] = peer
                peersMap.values.toList()
            }
            _uiState.update { it.copy(peers = updated) }
        }
        nsdManager.onPeerLost = { name ->
            val updated = synchronized(peersMap) {
                if (peersMap.remove(name) != null) peersMap.values.toList() else null
            }
            if (updated != null) {
                _uiState.update { it.copy(peers = updated) }
            }
        }
        nsdManager.onLog = { msg ->
            appendLog("NSD: $msg")
        }

        viewModelScope.launch {
            tcpManager.events.collect { event ->
                handleTcpEvent(event)
            }
        }
    }

    fun start() {
        if (_uiState.value.isStarted) return
        _uiState.update {
            it.copy(
                isStarted = true,
                localIp = getLocalIpv4Address() ?: "unknown"
            )
        }

        viewModelScope.launch {
            try {
                val port = tcpManager.startServer()
                _uiState.update { it.copy(serverPort = port) }
                nsdManager.startRegistration(deviceName, port)
                nsdManager.startDiscovery()
            } catch (e: Exception) {
                _uiState.update { it.copy(isStarted = false) }
                appendLog("ERROR: Failed to start server: ${e.message}")
            }
        }
    }

    fun connect(host: String, port: Int) {
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty() || port !in 1..65535) {
            appendLog("ERROR: Invalid host/port ($trimmedHost:$port)")
            return
        }

        viewModelScope.launch {
            try {
                tcpManager.connect(trimmedHost, port)
            } catch (_: Exception) {
                // Error event is already emitted by TcpConnectionManager.
            }
        }
    }

    fun send(message: String) {
        val connectionId = _uiState.value.currentConnectionId
        if (connectionId == null) {
            appendLog("ERROR: No active connection")
            return
        }
        if (message.isEmpty()) {
            appendLog("ERROR: Message is empty")
            return
        }

        viewModelScope.launch {
            try {
                tcpManager.send(connectionId, message)
                appendLog("TX [$connectionId]: $message")
            } catch (_: Exception) {
                // Error event is already emitted by TcpConnectionManager.
            }
        }
    }

    fun acceptConnection(connectionId: String) {
        _uiState.update { state ->
            state.copy(pendingRequests = state.pendingRequests.filterNot { it.connectionId == connectionId })
        }
        tcpManager.acceptConnection(connectionId)
    }

    fun rejectConnection(connectionId: String) {
        _uiState.update { state ->
            state.copy(pendingRequests = state.pendingRequests.filterNot { it.connectionId == connectionId })
        }
        tcpManager.rejectConnection(connectionId)
    }

    fun disconnect() {
        val connectionId = _uiState.value.currentConnectionId ?: _uiState.value.awaitingApprovalId ?: return
        tcpManager.disconnect(connectionId)
    }

    fun clearLog() {
        _uiState.update { it.copy(logs = emptyList()) }
    }

    private fun handleTcpEvent(event: TcpEvent) {
        when (event) {
            is TcpEvent.ServerStarted -> {
                _uiState.update { it.copy(serverPort = event.port) }
                appendLog("TCP ServerStarted: port ${event.port}")
            }

            is TcpEvent.AwaitingApproval -> {
                _uiState.update { it.copy(awaitingApprovalId = event.connectionId) }
                appendLog("TCP Waiting for approval: ${event.connectionId}")
            }

            is TcpEvent.ConnectionRequested -> {
                val request = PendingRequest(
                    connectionId = event.connectionId,
                    host = event.host,
                    port = event.port
                )
                _uiState.update { state ->
                    state.copy(pendingRequests = state.pendingRequests + request)
                }
                appendLog("TCP Incoming request: ${event.connectionId}")
            }

            is TcpEvent.Connected -> {
                _uiState.update { state ->
                    state.copy(
                        awaitingApprovalId = if (state.awaitingApprovalId == event.connectionId) null else state.awaitingApprovalId,
                        currentConnectionId = event.connectionId,
                        pendingRequests = state.pendingRequests.filterNot { it.connectionId == event.connectionId }
                    )
                }
                val direction = if (event.isIncoming) "in" else "out"
                appendLog("TCP Connected ($direction): ${event.connectionId}")
            }

            is TcpEvent.MessageReceived -> {
                appendLog("RX [${event.connectionId}]: ${event.message}")
            }

            is TcpEvent.Disconnected -> {
                _uiState.update { state ->
                    state.copy(
                        awaitingApprovalId = if (state.awaitingApprovalId == event.connectionId) null else state.awaitingApprovalId,
                        currentConnectionId = if (state.currentConnectionId == event.connectionId) null else state.currentConnectionId,
                        pendingRequests = state.pendingRequests.filterNot { it.connectionId == event.connectionId }
                    )
                }
                val reason = event.reason ?: "unknown"
                appendLog("TCP Disconnected [${event.connectionId}]: $reason")
            }

            is TcpEvent.Error -> {
                val target = event.connectionId?.let { " [$it]" } ?: ""
                appendLog("TCP ERROR$target: ${event.message}")
            }
        }
    }

    private fun appendLog(message: String) {
        val timestamp = timeFormat.format(Date())
        val line = "[$timestamp] $message"
        _uiState.update { it.copy(logs = it.logs + line) }
    }

    private fun getLocalIpv4Address(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: SocketException) {
            null
        }
    }

    override fun onCleared() {
        nsdManager.stopAll()
        tcpManager.close()
        super.onCleared()
    }
}
