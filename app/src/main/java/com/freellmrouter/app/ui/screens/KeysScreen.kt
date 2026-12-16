package com.freellmrouter.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freellmrouter.app.domain.model.CardFilter
import com.freellmrouter.app.domain.model.KeyStatus
import com.freellmrouter.app.domain.model.Platform
import com.freellmrouter.app.ui.AppViewModel
import com.freellmrouter.app.ui.UiState
import com.freellmrouter.app.ui.components.SectionCard
import com.freellmrouter.app.ui.components.StatusPill
import com.freellmrouter.app.ui.components.copyPlainText

@Composable
fun KeysScreen(ui: UiState, vm: AppViewModel) {
    val context = LocalContext.current
    var showAddKey by remember { mutableStateOf(false) }
    var providerSearch by remember { mutableStateOf("") }
    var cardFilter by remember { mutableStateOf(CardFilter.ALL) }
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
            SectionCard {
                Text("Key Vault & Free Providers", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Keys are encrypted in Android Keystore (AES-256-GCM). Tap + Add Key for direct portal links.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { showAddKey = true }, shape = RoundedCornerShape(12.dp)) { Text("+ Add Key") }
                    OutlinedButton(onClick = { showEnvDialog = true }, shape = RoundedCornerShape(12.dp)) { Text("Paste .env") }
                    OutlinedButton(onClick = { showExportDialog = true }, shape = RoundedCornerShape(12.dp)) { Text("Backup Vault") }
                    OutlinedButton(onClick = { showImportBackupDialog = true }, shape = RoundedCornerShape(12.dp)) { Text("Restore Vault") }
                }
            }
        }

        items(ui.keys, key = { it.id }) { key ->
            val (pillTextColor, pillBgColor) = when (key.status) {
                KeyStatus.HEALTHY -> MaterialTheme.colorScheme.onPrimaryContainer to MaterialTheme.colorScheme.primaryContainer
                KeyStatus.INVALID, KeyStatus.RATE_LIMITED -> MaterialTheme.colorScheme.onErrorContainer to MaterialTheme.colorScheme.errorContainer
                KeyStatus.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant to MaterialTheme.colorScheme.surfaceVariant
            }
            SectionCard(modifier = Modifier.animateItem()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(key.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${key.platform.displayName} · ****${key.keyHint}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            StatusPill(
                                label = key.status.id.uppercase(),
                                contentColor = pillTextColor,
                                containerColor = pillBgColor
                            )
                        }
                        key.baseUrl?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary) }
                        key.lastError?.let {
                            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Switch(checked = key.enabled, onCheckedChange = { vm.toggleKey(key.id, it) })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.testKey(key) }, shape = RoundedCornerShape(12.dp)) { Text("Test Key") }
                    OutlinedButton(onClick = { vm.syncModelsFromKey(key) }, shape = RoundedCornerShape(12.dp)) { Text("Sync Models") }
                    if (!key.isKeylessSentinel) {
                        TextButton(onClick = { vm.deleteKey(key.id) }) { Text("Delete") }
                    }
                }
            }
        }
    }

    if (showAddKey) {
        val uriHandler = LocalUriHandler.current
        val filteredProviders = remember(providerSearch, cardFilter) { Platform.filterDirectory(providerSearch, cardFilter) }
        val keyCounts = remember(ui.keys) { ui.keys.groupingBy { it.platform }.eachCount() }
        val noCardCount = remember { Platform.entries.count { !it.cardRequired } }
        val cardRequiredCount = remember { Platform.entries.count { it.cardRequired } }
        fun openKeyPortal(url: String) {
            runCatching { uriHandler.openUri(url) }
                .onFailure { copyPlainText(context, "Key Portal URL", url) }
        }
        AlertDialog(
            onDismissRequest = {
                providerSearch = ""
                cardFilter = CardFilter.ALL
                showAddKey = false
            },
            title = { Text("Add Provider Key (${filteredProviders.size})") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "All free & trial providers (filter by card requirement, search, or tap Get Key):",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CardFilter.entries.forEach { filter ->
                            val count = when (filter) {
                                CardFilter.ALL -> Platform.entries.size
                                CardFilter.NO_CARD -> noCardCount
                                CardFilter.CARD_REQUIRED -> cardRequiredCount
                            }
                            FilterChip(
                                selected = cardFilter == filter,
                                onClick = { cardFilter = filter },
                                label = { Text("${filter.label} ($count)") }
                            )
                        }
                    }
                    OutlinedTextField(
                        value = providerSearch,
                        onValueChange = { providerSearch = it },
                        placeholder = { Text("Search ${Platform.entries.size} providers (groq, keyless, fireworks)…") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        trailingIcon = {
                            if (providerSearch.isNotEmpty()) {
                                IconButton(onClick = { providerSearch = "" }) {
                                    Icon(Icons.Default.Clear, contentDescription = "Clear search")
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (filteredProviders.isEmpty()) {
                            Text(
                                "No providers match \"$providerSearch\" under ${cardFilter.label}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp)
                            )
                        }
                        filteredProviders.forEach { p ->
                            val isSelected = selectedPlatform == p
                            val addedCount = keyCounts[p] ?: 0
                            val portalUrl = p.keyPortalUrl
                            val badgeLabel = when {
                                p.keylessSupported -> "Keyless · No Card"
                                p.cardRequired -> "Card Required"
                                else -> "No Card"
                            }
                            val (badgeTextCol, badgeBgCol) = when {
                                p.keylessSupported -> MaterialTheme.colorScheme.onPrimaryContainer to MaterialTheme.colorScheme.primaryContainer
                                p.cardRequired -> MaterialTheme.colorScheme.onErrorContainer to MaterialTheme.colorScheme.errorContainer
                                else -> MaterialTheme.colorScheme.onSecondaryContainer to MaterialTheme.colorScheme.secondaryContainer
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                                },
                                border = BorderStroke(
                                    if (isSelected) 1.5.dp else 1.dp,
                                    if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { selectedPlatform = p }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                                        ) {
                                            if (addedCount > 0) {
                                                Icon(
                                                    imageVector = Icons.Default.Check,
                                                    contentDescription = "Already added",
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(15.dp)
                                                )
                                            }
                                            Text(
                                                text = p.displayName,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            if (addedCount > 0) {
                                                StatusPill(
                                                    label = if (addedCount == 1) "Added" else "$addedCount keys",
                                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    containerColor = MaterialTheme.colorScheme.primaryContainer
                                                )
                                            }
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                            StatusPill(badgeLabel, badgeTextCol, badgeBgCol)
                                            Text(
                                                text = p.tierNote,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (portalUrl != null) {
                                            Text(
                                                text = portalUrl,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                textDecoration = TextDecoration.Underline,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.clickable {
                                                    selectedPlatform = p
                                                    openKeyPortal(portalUrl)
                                                }
                                            )
                                        }
                                    }
                                    if (portalUrl != null) {
                                        TextButton(onClick = {
                                            selectedPlatform = p
                                            openKeyPortal(portalUrl)
                                        }) { Text("Get Key ↗") }
                                    }
                                }
                            }
                        }
                    }
                    selectedPlatform.keyPortalUrl?.let { activeUrl ->
                        OutlinedButton(
                            onClick = { openKeyPortal(activeUrl) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Open ${selectedPlatform.displayName} Key Page ↗")
                        }
                    }
                    if (selectedPlatform == Platform.CLOUDFLARE) {
                        Text("Format: account_id:api_token", style = MaterialTheme.typography.labelSmall)
                    } else if (selectedPlatform == Platform.CUSTOM) {
                        Text("Leave API Key blank for keyless local servers (e.g. Ollama).", style = MaterialTheme.typography.labelSmall)
                    } else if (selectedPlatform.keylessSupported) {
                        Text("Already works without a key; add one only for higher personal limits.", style = MaterialTheme.typography.labelSmall)
                    }
                    OutlinedTextField(
                        value = keyLabel,
                        onValueChange = { keyLabel = it },
                        label = { Text("Label (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = rawKey,
                        onValueChange = { rawKey = it },
                        label = { Text("API Key") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (selectedPlatform == Platform.CUSTOM) {
                        OutlinedTextField(
                            value = customBaseUrl,
                            onValueChange = { customBaseUrl = it },
                            label = { Text("Base URL (e.g. http://192.168.1.5:11434/v1)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = customModelId,
                            onValueChange = { customModelId = it },
                            label = { Text("Model ID (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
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
                    providerSearch = ""
                    cardFilter = CardFilter.ALL
                    showAddKey = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = {
                    providerSearch = ""
                    cardFilter = CardFilter.ALL
                    showAddKey = false
                }) { Text("Cancel") }
            }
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
