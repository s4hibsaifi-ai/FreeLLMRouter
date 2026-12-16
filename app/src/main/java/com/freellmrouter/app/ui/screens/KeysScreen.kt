package com.freellmrouter.app.ui.screens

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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freellmrouter.app.domain.model.KeyStatus
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.ui.AppViewModel
import com.freellmrouter.app.ui.UiState
import com.freellmrouter.app.ui.components.copyPlainText

@Composable
fun KeysScreen(ui: UiState, vm: AppViewModel) {
    val context = LocalContext.current
    var showAddKey by remember { mutableStateOf(false) }
    var selectedPlatform by remember { mutableStateOf(Platform.GROQ) }
    var keyLabel by remember { mutableStateOf("") }
    var rawKey by remember { mutableStateOf("") }
    var customBaseUrl by remember { mutableStateOf("") }
    var customModelId by remember { mutableStateOf("") }

    var showEnvDialog by remember { mutableStateOf(false) }
    var envText by remember { mutableStateOf("") }

    var showExportDialog by remember { mutableStateOf(false) }
    var exportPassphrase by remember { mutableStateOf("") }

    var showImportBackupDialog by remember { mutableStateOf(false) }
    var importPassphrase by remember { mutableStateOf("") }
    var importBlob by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { showAddKey = true }) { Text("+ Add Key") }
                OutlinedButton(onClick = { showEnvDialog = true }) { Text("Paste .env") }
                OutlinedButton(onClick = { showExportDialog = true }) { Text("Backup Vault") }
                OutlinedButton(onClick = { showImportBackupDialog = true }) { Text("Restore Vault") }
            }
        }

        items(ui.keys, key = { it.id }) { key ->
            val statusColor = when (key.status) {
                KeyStatus.HEALTHY -> MaterialTheme.colorScheme.primary
                KeyStatus.INVALID, KeyStatus.RATE_LIMITED -> MaterialTheme.colorScheme.error
                KeyStatus.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(key.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${key.platform.displayName} · ****${key.keyHint} · ${key.status.id}",
                                style = MaterialTheme.typography.bodySmall,
                                color = statusColor
                            )
                            key.baseUrl?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                            key.lastError?.let {
                                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                        Switch(checked = key.enabled, onCheckedChange = { vm.toggleKey(key.id, it) })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.testKey(key) }) { Text("Test Key") }
                        OutlinedButton(onClick = { vm.syncModelsFromKey(key) }) { Text("Sync Models") }
                        if (!key.isKeylessSentinel) {
                            TextButton(onClick = { vm.deleteKey(key.id) }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }

    if (showAddKey) {
        AlertDialog(
            onDismissRequest = { showAddKey = false },
            title = { Text("Add Provider Key") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Platform.entries.forEach { p ->
                            FilterChip(
                                selected = selectedPlatform == p,
                                onClick = { selectedPlatform = p },
                                label = { Text(p.id) }
                            )
                        }
                    }
                    if (selectedPlatform == Platform.CLOUDFLARE) {
                        Text("Format: account_id:api_token", style = MaterialTheme.typography.labelSmall)
                    } else if (selectedPlatform == Platform.CUSTOM) {
                        Text("Leave API Key blank for keyless local servers (e.g. Ollama).", style = MaterialTheme.typography.labelSmall)
                    }
                    OutlinedTextField(
                        value = keyLabel,
                        onValueChange = { keyLabel = it },
                        label = { Text("Label (optional)") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = rawKey,
                        onValueChange = { rawKey = it },
                        label = { Text("API Key") },
                        singleLine = true
                    )
                    if (selectedPlatform == Platform.CUSTOM) {
                        OutlinedTextField(
                            value = customBaseUrl,
                            onValueChange = { customBaseUrl = it },
                            label = { Text("Base URL (e.g. http://192.168.1.5:11434/v1)") },
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = customModelId,
                            onValueChange = { customModelId = it },
                            label = { Text("Model ID (optional)") },
                            singleLine = true
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    vm.addKey(selectedPlatform, keyLabel, rawKey, customBaseUrl.takeIf { selectedPlatform == Platform.CUSTOM }, customModelId)
                    keyLabel = ""
                    rawKey = ""
                    customBaseUrl = ""
                    customModelId = ""
                    showAddKey = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showAddKey = false }) { Text("Cancel") } }
        )
    }

    if (showEnvDialog) {
        AlertDialog(
            onDismissRequest = { showEnvDialog = false },
            title = { Text("Bulk .env Key Importer") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = envText,
                        onValueChange = {
                            envText = it
                            vm.previewEnvPaste(it)
                        },
                        label = { Text("Paste .env lines (GROQ_API_KEY=...)") },
                        minLines = 4,
                        maxLines = 8
                    )
                    ui.envPreview.take(8).forEach { row ->
                        val note = row.validationError ?: if (row.isDuplicate) "duplicate" else "ready"
                        Text(
                            "${row.keyName} -> ${row.detectedPlatform?.id ?: "unknown"} ($note)",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (row.validationError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val ready = ui.envPreview.mapNotNull { p ->
                        val plat = p.detectedPlatform ?: return@mapNotNull null
                        if (p.validationError == null && !p.isDuplicate) p to plat else null
                    }
                    vm.commitEnvKeys(ready)
                    envText = ""
                    showEnvDialog = false
                }) { Text("Import Valid") }
            },
            dismissButton = { TextButton(onClick = { showEnvDialog = false }) { Text("Cancel") } }
        )
    }

    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = {
                vm.clearExportedBlob()
                showExportDialog = false
            },
            title = { Text("Encrypted Vault Backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = exportPassphrase,
                        onValueChange = { exportPassphrase = it },
                        label = { Text("Passphrase") },
                        singleLine = true
                    )
                    ui.exportedBackupBlob?.let { blob ->
                        Text(blob.take(160) + "...", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { copyPlainText(context, "Vault Backup", blob) }) {
                            Text("Copy Encrypted Backup")
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = { vm.exportVault(exportPassphrase) }) { Text("Generate") }
            },
            dismissButton = {
                TextButton(onClick = {
                    exportPassphrase = ""
                    vm.clearExportedBlob()
                    showExportDialog = false
                }) { Text("Close") }
            }
        )
    }

    if (showImportBackupDialog) {
        AlertDialog(
            onDismissRequest = { showImportBackupDialog = false },
            title = { Text("Restore Encrypted Backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = importPassphrase,
                        onValueChange = { importPassphrase = it },
                        label = { Text("Passphrase") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = importBlob,
                        onValueChange = { importBlob = it },
                        label = { Text("Encrypted backup JSON") },
                        minLines = 3,
                        maxLines = 6
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    vm.importVault(importPassphrase, importBlob)
                    importPassphrase = ""
                    importBlob = ""
                    showImportBackupDialog = false
                }) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { showImportBackupDialog = false }) { Text("Cancel") } }
        )
    }
}
