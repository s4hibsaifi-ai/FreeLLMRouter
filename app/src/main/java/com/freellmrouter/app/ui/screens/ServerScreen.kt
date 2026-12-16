package com.freellmrouter.app.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.freellmrouter.app.service.ServerState
import com.freellmrouter.app.ui.AppViewModel
import com.freellmrouter.app.ui.UiState
import com.freellmrouter.app.ui.components.ClientPairingHelper
import com.freellmrouter.app.ui.components.CodeBlockCard
import com.freellmrouter.app.ui.components.PortValidator
import com.freellmrouter.app.ui.components.QrCodePreview
import com.freellmrouter.app.ui.components.copyPlainText

@Composable
fun ServerScreen(ui: UiState, vm: AppViewModel) {
    val context = LocalContext.current
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        vm.startServer()
    }
    var portInput by remember { mutableStateOf(ui.port.toString()) }
    LaunchedEffect(ui.port) {
        if (PortValidator.parseValidPort(portInput) != ui.port) {
            portInput = ui.port.toString()
        }
    }
    var showTokenDialog by remember { mutableStateOf(false) }
    var newTokenLabel by remember { mutableStateOf("") }

    val pm = remember { context.getSystemService(PowerManager::class.java) }
    val ignoringBattery = remember(ui.serverState) {
        pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
    }

    val activeToken = ui.tokens.firstOrNull { it.revokedAt == null && !it.rawToken.isNullOrBlank() }?.rawToken
        ?: "freellmapi-create-token-below"
    val previewHost = if (ui.lanMode) (ui.lanIp ?: "127.0.0.1") else "127.0.0.1"
    val activeUrl = when (val st = ui.serverState) {
        is ServerState.Running -> st.displayUrl
        else -> "http://$previewHost:${ui.port}/v1"
    }
    val snippets = remember(activeUrl, activeToken) { ClientPairingHelper.buildSnippets(activeUrl, activeToken) }
    val qrPayload = remember(activeUrl, activeToken) { ClientPairingHelper.buildQrPayload(activeUrl, activeToken) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            val isRunning = ui.serverState is ServerState.Running
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (isRunning) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when (val st = ui.serverState) {
                                    is ServerState.Running -> "Gateway Running"
                                    is ServerState.Error -> "Server Error"
                                    ServerState.Stopped -> "Gateway Stopped"
                                },
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = when (val st = ui.serverState) {
                                    is ServerState.Running -> st.displayUrl
                                    is ServerState.Error -> st.message
                                    ServerState.Stopped -> "Ready to serve on $activeUrl"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (ui.serverState is ServerState.Error) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(
                            onClick = {
                                if (isRunning) {
                                    vm.stopServer()
                                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    vm.startServer()
                                }
                            },
                            colors = if (isRunning) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                            else ButtonDefaults.buttonColors()
                        ) {
                            Text(if (isRunning) "Stop" else "Start")
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Expose on Wi-Fi LAN (0.0.0.0)", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (ui.lanIp != null) "Detected LAN IP: ${ui.lanIp}" else "No Wi-Fi LAN IPv4 detected",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(checked = ui.lanMode, onCheckedChange = vm::setLanMode)
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("Keep CPU & Wi-Fi awake while serving", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = ui.keepAwake, onCheckedChange = vm::setKeepAwake)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        val validPort = PortValidator.parseValidPort(portInput) != null
                        OutlinedTextField(
                            value = portInput,
                            onValueChange = {
                                val digits = it.filter { ch -> ch.isDigit() }
                                portInput = digits
                                vm.setPort(digits)
                            },
                            label = { Text(if (validPort) "Port" else "Port (1024-65535)") },
                            isError = !validPort,
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(onClick = { copyPlainText(context, "API URL", activeUrl) }) {
                            Text("Copy /v1 URL")
                        }
                    }

                    if (!ignoringBattery) {
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                }
                                runCatching { context.startActivity(intent) }.onFailure {
                                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Disable Battery Optimization for Background LAN")
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Unified API Key", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = { showTokenDialog = true }) { Text("+ New Token") }
                    }
                    Text(
                        text = activeToken,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { copyPlainText(context, "Unified Token", activeToken) }) {
                            Text("Copy Token")
                        }
                    }
                    ui.tokens.filter { it.revokedAt == null }.drop(1).forEach { tok ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("${tok.label} (${tok.prefix})", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { vm.revokeToken(tok.id) }) { Text("Revoke") }
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("QR Pairing (URL + Unified Key)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    QrCodePreview(payload = qrPayload)
                    Text("Scan or copy snippets below to connect laptop IDEs.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        item { CodeBlockCard("Claude Code (/v1/messages)", snippets.claudeCode) }
        item { CodeBlockCard("Gemini CLI (/v1beta)", snippets.geminiCli) }
        item { CodeBlockCard("OpenAI Python SDK", snippets.openAiPython) }
        item { CodeBlockCard("curl", snippets.curl) }

        if (ui.logs.isNotEmpty()) {
            item {
                Spacer(Modifier.height(4.dp))
                Text("Recent Requests", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            items(ui.logs.take(5), key = { it.id }) { log ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(12.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${log.endpoint} -> ${log.routedVia ?: "failed"}", style = MaterialTheme.typography.bodyMedium)
                            Text("Requested: ${log.requestedModel} · ${log.totalMs}ms", style = MaterialTheme.typography.bodySmall)
                        }
                        Text("${log.statusCode}", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }

    if (showTokenDialog) {
        AlertDialog(
            onDismissRequest = { showTokenDialog = false },
            title = { Text("Create Unified Client Token") },
            text = {
                OutlinedTextField(
                    value = newTokenLabel,
                    onValueChange = { newTokenLabel = it },
                    label = { Text("Label (e.g. Laptop Claude Code)") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    vm.createToken(newTokenLabel)
                    newTokenLabel = ""
                    showTokenDialog = false
                }) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showTokenDialog = false }) { Text("Cancel") }
            }
        )
    }
}
