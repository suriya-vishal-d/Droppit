package com.example.droppit.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

@Composable
fun DebugScreen(
    vm: DebugViewModel = viewModel()
) {
    val state by vm.uiState.collectAsStateWithLifecycle()

    var manualHost by rememberSaveable { mutableStateOf("") }
    var manualPort by rememberSaveable { mutableStateOf("") }
    var messageText by rememberSaveable { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(12.dp)
    ) {
        Text("Name: ${state.deviceName}")
        Text("IP: ${state.localIp}")
        Text("Server port: ${state.serverPort?.toString() ?: "not started"}")

        Button(
            onClick = { vm.start() },
            enabled = !state.isStarted,
            modifier = Modifier.padding(top = 8.dp, bottom = 8.dp)
        ) {
            Text(if (state.isStarted) "Started" else "Start")
        }

        HorizontalDivider()

        Text(
            text = "Discovered Devices (${state.peers.size})",
            modifier = Modifier.padding(top = 8.dp)
        )
        if (state.peers.isEmpty()) {
            Text("None", modifier = Modifier.padding(vertical = 4.dp))
        } else {
            state.peers.forEach { peer ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(peer.name)
                        Text("${peer.host}:${peer.port}")
                    }
                    Button(onClick = { vm.connect(peer.host, peer.port) }) {
                        Text("Connect")
                    }
                }
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Text("Manual Connect")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = manualHost,
                onValueChange = { manualHost = it },
                label = { Text("IP") },
                singleLine = true,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 4.dp)
            )
            OutlinedTextField(
                value = manualPort,
                onValueChange = { manualPort = it },
                label = { Text("Port") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier
                    .weight(0.5f)
                    .padding(end = 4.dp)
            )
            Button(
                onClick = {
                    val port = manualPort.trim().toIntOrNull() ?: -1
                    vm.connect(manualHost, port)
                }
            ) {
                Text("Connect")
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Text("Incoming Requests (${state.pendingRequests.size})")
        if (state.pendingRequests.isEmpty()) {
            Text("None", modifier = Modifier.padding(vertical = 4.dp))
        } else {
            state.pendingRequests.forEach { request ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${request.host}:${request.port}",
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = { vm.acceptConnection(request.connectionId) },
                        modifier = Modifier.padding(end = 4.dp)
                    ) {
                        Text("Accept")
                    }
                    Button(
                        onClick = { vm.rejectConnection(request.connectionId) }
                    ) {
                        Text("Reject")
                    }
                }
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        if (state.awaitingApprovalId != null) {
            Text("Waiting for response (${state.awaitingApprovalId})...")
        }
        Text("Current connectionId: ${state.currentConnectionId ?: "none"}")
        OutlinedTextField(
            value = messageText,
            onValueChange = { messageText = it },
            label = { Text("Message") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
        )
        Row(modifier = Modifier.padding(top = 4.dp)) {
            Button(
                onClick = {
                    vm.send(messageText)
                    messageText = ""
                },
                enabled = state.currentConnectionId != null,
                modifier = Modifier.padding(end = 8.dp)
            ) {
                Text("Send")
            }
            Button(
                onClick = { vm.disconnect() },
                enabled = state.currentConnectionId != null || state.awaitingApprovalId != null
            ) {
                Text("Disconnect")
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Log", modifier = Modifier.weight(1f))
            Button(onClick = { vm.clearLog() }) {
                Text("Clear")
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(240.dp)
                .verticalScroll(rememberScrollState())
                .padding(top = 4.dp)
        ) {
            if (state.logs.isEmpty()) {
                Text("No events yet")
            } else {
                state.logs.forEach { line ->
                    Text(line)
                }
            }
        }
    }
}
