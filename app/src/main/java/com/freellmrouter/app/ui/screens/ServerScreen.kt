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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.freellmrouter.app.service.ServerState
import com.freellmrouter.app.ui.AppTab
import com.freellmrouter.app.ui.AppViewModel
import com.freellmrouter.app.ui.UiState
import com.freellmrouter.app.ui.components.ClientPairingHelper
import com.freellmrouter.app.ui.components.CodeBlockCard
import com.freellmrouter.app.ui.components.LivePulseDot
import com.freellmrouter.app.ui.components.PortValidator
import com.freellmrouter.app.ui.components.QrCodePreview
import com.freellmrouter.app.ui.components.SectionCard
import com.freellmrouter.app.ui.components.StatusPill
import com.freellmrouter.app.ui.components.copyPlainText

@Composable
fun ServerScreen(
    ui: UiState,
    vm: AppViewModel,
    onOpenGuide: () -> Unit = {},
    onNavigate: (AppTab) -> Unit = {}
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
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
    var selectedSnippetTab by remember { mutableIntStateOf(0) }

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
            AnimatedVisibility(
                visible = !ui.quickStartDismissed,
                enter = expandVertically(tween(220)) + fadeIn(tween(220)),
                exit = shrinkVertically(tween(180)) + fadeOut(tween(180))
            ) {
                SectionCard(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.42f),
                    borderColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.4f)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Quick Start", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "New to FreeLLMRouter? Turn your phone into a multi-provider AI gateway in 3 steps.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = { vm.setQuickStartDismissed(true) }) { Text("Dismiss") }
                    }
                    listOf(
                        "1. Keyless models (Kilo, OVH, AI Horde) work immediately—or add free provider keys in Keys.",
                        "2. Tap Start below to launch the gateway on localhost or Wi-Fi LAN.",
                        "3. Paste URL + Token into Claude Code / Gemini CLI / Python, or chat in the Chat tab."
                    ).forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onOpenGuide, shape = RoundedCornerShape(12.dp)) {
                            Text("Open App Guide")
                        }
                        OutlinedButton(onClick = { onNavigate(AppTab.KEYS) }, shape = RoundedCornerShape(12.dp)) {
                            Text("Free Keys")
                        }
                    }
                }
            }
        }

        item {
            val isRunning = ui.serverState is ServerState.Running
            val isError = ui.serverState is ServerState.Error
            val heroBg by animateColorAsState(
                targetValue = when {
                    isRunning -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.52f)
                    isError -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                    else -> MaterialTheme.colorScheme.surfaceContainer
                },
                animationSpec = tween(300),
                label = "heroContainer"
            )
            val heroBorder by animateColorAsState(
                targetValue = when {
                    isRunning -> MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                    isError -> MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
                    else -> MaterialTheme.colorScheme.outlineVariant
                },
                animationSpec = tween(300),
                label = "heroBorder"
            )

            SectionCard(containerColor = heroBg, borderColor = heroBorder) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            LivePulseDot(
                                active = isRunning,
                                inactiveColor = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = when (ui.serverState) {
                                    is ServerState.Running -> "Gateway Running"
                                    is ServerState.Error -> "Server Error"
                                    ServerState.Stopped -> "Gateway Stopped"
                                },
                                style = MaterialTheme.typography.titleLarge
                            )
                        }
                        Text(
                            text = when (val st = ui.serverState) {
                                is ServerState.Running -> st.displayUrl
                                is ServerState.Error -> st.message
                                ServerState.Stopped -> "Ready on $activeUrl"
                            },
                            fontFamily = if (!isError) FontFamily.Monospace else FontFamily.Default,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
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
                        shape = RoundedCornerShape(14.dp),
                        colors = if (isRunning) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                        else ButtonDefaults.buttonColors()
                    ) {
                        Text(if (isRunning) "Stop" else "Start")
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Expose on Wi-Fi LAN (0.0.0.0)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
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
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = { copyPlainText(context, "API URL", activeUrl) },
                        shape = RoundedCornerShape(12.dp)
                    ) {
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
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Disable Battery Optimization for Background LAN")
                    }
                }
            }
        }

        item {
            SectionCard {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Unified API Key", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { showTokenDialog = true }) { Text("+ New Token") }
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = activeToken,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { copyPlainText(context, "Unified Token", activeToken) },
                        shape = RoundedCornerShape(12.dp)
                    ) {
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

        item {
            SectionCard {
                Text("Client Setup & QR Pairing", style = MaterialTheme.typography.titleMedium)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    QrCodePreview(payload = qrPayload)
                }
                Text(
                    "Scan QR or choose a client snippet below to connect laptops & CLIs.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val tabs = listOf("Claude Code", "Gemini CLI", "OpenAI Python", "curl")
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    tabs.forEachIndexed { idx, title ->
                        FilterChip(
                            selected = selectedSnippetTab == idx,
                            onClick = { selectedSnippetTab = idx },
                            label = { Text(title) }
                        )
                    }
                }
                AnimatedContent(
                    targetState = selectedSnippetTab,
                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                    label = "snippetSwitch"
                ) { idx ->
                    when (idx) {
                        0 -> CodeBlockCard("Claude Code (/v1/messages)", snippets.claudeCode)
                        1 -> CodeBlockCard("Gemini CLI (/v1beta)", snippets.geminiCli)
                        2 -> CodeBlockCard("OpenAI Python SDK", snippets.openAiPython)
                        else -> CodeBlockCard("curl", snippets.curl)
                    }
                }
            }
        }

        if (ui.logs.isNotEmpty()) {
            item {
                Text("Recent Requests", style = MaterialTheme.typography.titleMedium)
            }
            items(ui.logs.take(5), key = { it.id }) { log ->
                SectionCard(modifier = Modifier.animateItem()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("${log.endpoint} -> ${log.routedVia ?: "failed"}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text("Model: ${log.requestedModel} · ${log.totalMs}ms", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val ok = log.statusCode in 200..299
                        StatusPill(
                            label = "${log.statusCode}",
                            contentColor = if (ok) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer,
                            containerColor = if (ok) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer
                        )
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
