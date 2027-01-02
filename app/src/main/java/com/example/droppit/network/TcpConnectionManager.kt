package com.example.droppit.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed interface TcpEvent {
    data class ServerStarted(val port: Int) : TcpEvent

    data class AwaitingApproval(
        val connectionId: String,
        val host: String,
        val port: Int
    ) : TcpEvent

    data class ConnectionRequested(
        val connectionId: String,
        val host: String,
        val port: Int
    ) : TcpEvent

    data class Connected(
        val connectionId: String,
        val host: String,
        val port: Int,
        val isIncoming: Boolean
    ) : TcpEvent

    data class MessageReceived(
        val connectionId: String,
        val host: String,
        val port: Int,
        val message: String
    ) : TcpEvent

    data class Disconnected(
        val connectionId: String,
        val host: String,
        val port: Int,
        val reason: String? = null
    ) : TcpEvent

    data class Error(
        val message: String,
        val connectionId: String? = null,
        val cause: Throwable? = null
    ) : TcpEvent
}

class TcpConnectionManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _events = MutableSharedFlow<TcpEvent>(extraBufferCapacity = EVENT_BUFFER_CAPACITY)
    val events: SharedFlow<TcpEvent> = _events.asSharedFlow()

    private val serverLock = Mutex()
    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    private val connections = ConcurrentHashMap<String, ClientConnection>()
    private val pendingConnections = ConcurrentHashMap<String, ClientConnection>()
    private val connectionCounter = AtomicInteger(0)

    suspend fun startServer(): Int = withContext(Dispatchers.IO) {
        serverLock.withLock {
            val existing = serverSocket
            if (existing != null && !existing.isClosed) {
                return@withLock existing.localPort
            }

            try {
                val server = ServerSocket(0)
                val port = server.localPort
                serverSocket = server
                emitEvent(TcpEvent.ServerStarted(port))
                acceptJob = scope.launch {
                    acceptLoop(server)
                }
                port
            } catch (e: IOException) {
                emitEvent(TcpEvent.Error("Failed to start server: ${e.message}", cause = e))
                throw e
            }
        }
    }

    suspend fun connect(host: String, port: Int): String = withContext(Dispatchers.IO) {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            val connection = queueOutgoingConnection(socket)
            connection.id
        } catch (e: CancellationException) {
            closeQuietly(socket)
            throw e
        } catch (e: IOException) {
            closeQuietly(socket)
            emitEvent(TcpEvent.Error("Failed to connect to $host:$port: ${e.message}", cause = e))
            throw e
        }
    }

    suspend fun send(connectionId: String, message: String) = withContext(Dispatchers.IO) {
        val connection = connections[connectionId]
        if (connection == null || connection.closed.get() || connection.socket.isClosed) {
            val errorMessage = "Connection not active: $connectionId"
            emitEvent(TcpEvent.Error(errorMessage, connectionId = connectionId))
            throw IOException(errorMessage)
        }

        val payload = message.toByteArray(Charsets.UTF_8)
        if (payload.isEmpty() || payload.size > MAX_MESSAGE_BYTES) {
            val errorMessage =
                "Invalid message size (${payload.size} bytes). Must be 1..$MAX_MESSAGE_BYTES bytes."
            emitEvent(TcpEvent.Error(errorMessage, connectionId = connectionId))
            throw IllegalArgumentException(errorMessage)
        }

        try {
            connection.writeMutex.withLock {
                connection.output.writeInt(payload.size)
                connection.output.write(payload)
                connection.output.flush()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            emitEvent(
                TcpEvent.Error(
                    message = "Send failed on $connectionId: ${e.message}",
                    connectionId = connectionId,
                    cause = e
                )
            )
            closeConnection(connection, reason = "Send failed: ${e.message}")
            throw e
        }
    }

    fun acceptConnection(connectionId: String) {
        val connection = pendingConnections.remove(connectionId) ?: return
        if (connection.closed.get() || connection.socket.isClosed) {
            return
        }
        scope.launch {
            try {
                writeFrame(connection, CONTROL_ACCEPT.toByteArray(Charsets.UTF_8))
                if (connection.closed.get() || connection.socket.isClosed) {
                    return@launch
                }
                connections[connection.id] = connection
                emitEvent(
                    TcpEvent.Connected(
                        connectionId = connection.id,
                        host = connection.host,
                        port = connection.port,
                        isIncoming = true
                    )
                )
                connection.readerJob = scope.launch {
                    readLoop(connection)
                }
            } catch (e: CancellationException) {
                closeConnection(connection, reason = "Closed locally")
                throw e
            } catch (e: IOException) {
                emitEvent(
                    TcpEvent.Error(
                        message = "Failed to accept ${connection.id}: ${e.message}",
                        connectionId = connection.id,
                        cause = e
                    )
                )
                closeConnection(connection, reason = "Accept send failed: ${e.message}")
            }
        }
    }

    fun rejectConnection(connectionId: String) {
        val connection = pendingConnections.remove(connectionId) ?: return
        scope.launch {
            try {
                if (!connection.closed.get() && !connection.socket.isClosed) {
                    writeFrame(connection, CONTROL_REJECT.toByteArray(Charsets.UTF_8))
                }
            } catch (_: IOException) {
                // Best effort; socket will be closed below regardless.
            } finally {
                closeConnection(connection, reason = "Rejected locally")
            }
        }
    }

    fun disconnect(connectionId: String) {
        val connection = connections[connectionId] ?: pendingConnections[connectionId] ?: return
        closeConnection(connection, reason = "Disconnected locally")
    }

    fun close() {
        val server = serverSocket
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        closeQuietly(server)

        val pending = pendingConnections.values.toList()
        pendingConnections.clear()
        for (connection in pending) {
            closeConnection(connection, reason = "Closed locally")
        }

        val activeConnections = connections.values.toList()
        connections.clear()
        for (connection in activeConnections) {
            closeConnection(connection, reason = "Closed locally")
        }

        scope.cancel()
    }

    private suspend fun acceptLoop(server: ServerSocket) {
        while (currentCoroutineContext().isActive && !server.isClosed) {
            val clientSocket = try {
                server.accept()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (server.isClosed || !currentCoroutineContext().isActive) {
                    break
                }
                emitEvent(TcpEvent.Error("Accept failed: ${e.message}", cause = e))
                continue
            }

            try {
                queueIncomingConnection(clientSocket)
            } catch (e: IOException) {
                closeQuietly(clientSocket)
                emitEvent(
                    TcpEvent.Error(
                        message = "Failed to initialize accepted connection: ${e.message}",
                        cause = e
                    )
                )
            }
        }
    }

    private fun queueOutgoingConnection(socket: Socket): ClientConnection {
        val connection = createConnection(socket)
        pendingConnections[connection.id] = connection
        emitEvent(
            TcpEvent.AwaitingApproval(
                connectionId = connection.id,
                host = connection.host,
                port = connection.port
            )
        )
        connection.readerJob = scope.launch {
            awaitApproval(connection)
        }
        return connection
    }

    private suspend fun awaitApproval(connection: ClientConnection) {
        var disconnectReason: String? = null
        var accepted = false
        try {
            val length = connection.input.readInt()
            if (length <= 0 || length > MAX_MESSAGE_BYTES) {
                disconnectReason = "Invalid handshake frame length: $length"
                emitEvent(
                    TcpEvent.Error(
                        message = "Rejected handshake frame with invalid length ($length bytes)",
                        connectionId = connection.id
                    )
                )
                return
            }

            val payload = ByteArray(length)
            connection.input.readFully(payload)
            val response = payload.toString(Charsets.UTF_8)

            when (response) {
                CONTROL_ACCEPT -> {
                    val removed = pendingConnections.remove(connection.id)
                    if (removed == null || connection.closed.get() || connection.socket.isClosed) {
                        return
                    }
                    accepted = true
                    connections[connection.id] = connection
                    emitEvent(
                        TcpEvent.Connected(
                            connectionId = connection.id,
                            host = connection.host,
                            port = connection.port,
                            isIncoming = false
                        )
                    )
                    readLoop(connection)
                }

                CONTROL_REJECT -> {
                    disconnectReason = "Rejected by peer"
                }

                else -> {
                    disconnectReason = "Unexpected handshake response"
                    emitEvent(
                        TcpEvent.Error(
                            message = "Unexpected handshake response from ${connection.id}: $response",
                            connectionId = connection.id
                        )
                    )
                }
            }
        } catch (_: EOFException) {
            disconnectReason = "Remote closed connection before accepting"
        } catch (e: CancellationException) {
            disconnectReason = disconnectReason ?: "Closed locally"
            throw e
        } catch (e: IOException) {
            if (!connection.closed.get()) {
                disconnectReason = e.message ?: "I/O error"
                emitEvent(
                    TcpEvent.Error(
                        message = "Handshake error on ${connection.id}: ${e.message}",
                        connectionId = connection.id,
                        cause = e
                    )
                )
            }
        } finally {
            if (!accepted) {
                closeConnection(connection, reason = disconnectReason)
            }
        }
    }

    private suspend fun writeFrame(connection: ClientConnection, payload: ByteArray) {
        connection.writeMutex.withLock {
            connection.output.writeInt(payload.size)
            connection.output.write(payload)
            connection.output.flush()
        }
    }

    private fun queueIncomingConnection(socket: Socket): ClientConnection {
        val connection = createConnection(socket)
        pendingConnections[connection.id] = connection
        emitEvent(
            TcpEvent.ConnectionRequested(
                connectionId = connection.id,
                host = connection.host,
                port = connection.port
            )
        )
        return connection
    }

    private fun registerConnection(socket: Socket, isIncoming: Boolean): ClientConnection {
        val connection = createConnection(socket)
        connections[connection.id] = connection
        emitEvent(
            TcpEvent.Connected(
                connectionId = connection.id,
                host = connection.host,
                port = connection.port,
                isIncoming = isIncoming
            )
        )

        connection.readerJob = scope.launch {
            readLoop(connection)
        }
        return connection
    }

    private fun createConnection(socket: Socket): ClientConnection {
        socket.tcpNoDelay = true
        val host = socket.inetAddress?.hostAddress ?: "unknown"
        val port = socket.port
        val id = "$host:$port#${connectionCounter.incrementAndGet()}"

        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

        return ClientConnection(
            id = id,
            host = host,
            port = port,
            socket = socket,
            input = input,
            output = output
        )
    }

    private suspend fun readLoop(connection: ClientConnection) {
        var disconnectReason: String? = null
        try {
            while (currentCoroutineContext().isActive && !connection.closed.get() && !connection.socket.isClosed) {
                val length = connection.input.readInt()
                if (length <= 0 || length > MAX_MESSAGE_BYTES) {
                    disconnectReason = "Invalid frame length: $length"
                    emitEvent(
                        TcpEvent.Error(
                            message = "Rejected frame with invalid length ($length bytes, max $MAX_MESSAGE_BYTES)",
                            connectionId = connection.id
                        )
                    )
                    break
                }

                val payload = ByteArray(length)
                connection.input.readFully(payload)
                val message = payload.toString(Charsets.UTF_8)

                emitEvent(
                    TcpEvent.MessageReceived(
                        connectionId = connection.id,
                        host = connection.host,
                        port = connection.port,
                        message = message
                    )
                )
            }
        } catch (_: EOFException) {
            disconnectReason = "Remote closed connection"
        } catch (e: CancellationException) {
            disconnectReason = disconnectReason ?: "Closed locally"
            throw e
        } catch (e: IOException) {
            if (!connection.closed.get()) {
                disconnectReason = e.message ?: "I/O error"
                emitEvent(
                    TcpEvent.Error(
                        message = "Read error on ${connection.id}: ${e.message}",
                        connectionId = connection.id,
                        cause = e
                    )
                )
            }
        } catch (e: Exception) {
            if (!connection.closed.get()) {
                disconnectReason = e.message ?: "Unexpected error"
                emitEvent(
                    TcpEvent.Error(
                        message = "Unexpected error on ${connection.id}: ${e.message}",
                        connectionId = connection.id,
                        cause = e
                    )
                )
            }
        } finally {
            closeConnection(connection, reason = disconnectReason)
        }
    }

    private fun closeConnection(connection: ClientConnection, reason: String?) {
        if (!connection.closed.compareAndSet(false, true)) {
            return
        }
        connections.remove(connection.id)
        pendingConnections.remove(connection.id)
        connection.readerJob?.cancel()
        closeQuietly(connection.socket)
        emitEvent(
            TcpEvent.Disconnected(
                connectionId = connection.id,
                host = connection.host,
                port = connection.port,
                reason = reason
            )
        )
    }

    private fun emitEvent(event: TcpEvent) {
        _events.tryEmit(event)
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
    }

    private fun closeQuietly(server: ServerSocket?) {
        try {
            server?.close()
        } catch (_: IOException) {
        }
    }

    private class ClientConnection(
        val id: String,
        val host: String,
        val port: Int,
        val socket: Socket,
        val input: DataInputStream,
        val output: DataOutputStream,
        val writeMutex: Mutex = Mutex(),
        val closed: AtomicBoolean = AtomicBoolean(false),
        @Volatile var readerJob: Job? = null
    )

    companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val MAX_MESSAGE_BYTES = 64 * 1024 // 64 KB cap for short text messages
        private const val EVENT_BUFFER_CAPACITY = 64
        private const val CONTROL_ACCEPT = "__DROPPIT_ACCEPT__"
        private const val CONTROL_REJECT = "__DROPPIT_REJECT__"
    }
}
