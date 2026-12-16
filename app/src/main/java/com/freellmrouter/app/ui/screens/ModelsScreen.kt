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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freellmrouter.app.domain.model.ExecutionStatus
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.ui.AppViewModel
import com.freellmrouter.app.ui.UiState

@Composable
fun ModelsScreen(ui: UiState, vm: AppViewModel) {
    var searchQuery by remember { mutableStateOf("") }
    var filterChip by remember { mutableStateOf("All") }
    var showCreateProfile by remember { mutableStateOf(false) }
    var newProfileName by remember { mutableStateOf("") }
    var showImportJson by remember { mutableStateOf(false) }
    var importJsonText by remember { mutableStateOf("") }
    var showChainEditor by remember { mutableStateOf(false) }
    var editingAliasPattern by remember { mutableStateOf<String?>(null) }

    val filteredModels = remember(ui.models, ui.modelStatuses, searchQuery, filterChip) {
        ui.models.filter { m ->
            val st = ui.modelStatuses[m.id] ?: ExecutionStatus.NEEDS_KEY
            val matchesQuery = searchQuery.isBlank() ||
                m.id.contains(searchQuery, true) ||
                m.displayName.contains(searchQuery, true) ||
                m.platform.displayName.contains(searchQuery, true)
            val matchesChip = when (filterChip) {
                "Ready" -> st == ExecutionStatus.READY
                "Needs Key" -> st == ExecutionStatus.NEEDS_KEY
                "Exhausted" -> st == ExecutionStatus.EXHAUSTED
                "Vision" -> m.supportsVision
                "Tools" -> m.supportsTools
                else -> true
            }
            matchesQuery && matchesChip
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Routing Strategy", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("active", "balanced", "smart", "fast", "reliable").forEach { s ->
                            FilterChip(
                                selected = ui.routingStrategy == s,
                                onClick = { vm.setRoutingStrategy(s) },
                                label = { Text(s) }
                            )
                        }
                    }
                    Text("Fallback Profile (active: ${ui.activeProfile})", style = MaterialTheme.typography.labelLarge)
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ui.profiles.forEach { p ->
                            FilterChip(
                                selected = p.name == ui.activeProfile,
                                onClick = { vm.setActiveProfile(p.name) },
                                label = { Text(p.name) }
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { showChainEditor = true }) { Text("Reorder Chain") }
                        OutlinedButton(onClick = { showCreateProfile = true }) { Text("+ Profile") }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Aliases, Embeddings & Fusion", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = { editingAliasPattern = "claude-*" }) {
                            Text("claude-* -> ${ui.aliases["claude-*"] ?: "auto"}")
                        }
                        OutlinedButton(onClick = { editingAliasPattern = "gemini-*" }) {
                            Text("gemini-* -> ${ui.aliases["gemini-*"] ?: "auto"}")
                        }
                        OutlinedButton(onClick = { editingAliasPattern = "embedding_default" }) {
                            Text("embed auto -> ${ui.aliases["embedding_default"] ?: "Qwen3-Embedding-8B"}")
                        }
                    }
                    Text("Fusion Panel Size (${ui.fusionPanelSize} models)", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(2, 3, 4, 5).forEach { sz ->
                            FilterChip(
                                selected = ui.fusionPanelSize == sz,
                                onClick = { vm.setFusionConfig(sz, ui.fusionJudgeBudgetMs) },
                                label = { Text("$sz") }
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { showImportJson = true }) { Text("Import Catalog JSON") }
                        val firstSyncKey = ui.keys.firstOrNull { it.enabled && it.platform.keylessSupported }
                            ?: ui.keys.firstOrNull { it.enabled }
                        if (firstSyncKey != null) {
                            OutlinedButton(onClick = { vm.syncModelsFromKey(firstSyncKey) }) {
                                Text("Sync ${firstSyncKey.platform.id}")
                            }
                        }
                    }
                }
            }
        }

        item {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = { Text("Search ${ui.models.size} models") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("All", "Ready", "Needs Key", "Exhausted", "Vision", "Tools").forEach { chip ->
                    FilterChip(
                        selected = filterChip == chip,
                        onClick = { filterChip = chip },
                        label = { Text(chip) }
                    )
                }
            }
        }

        items(filteredModels, key = { it.id }) { m ->
            val st = ui.modelStatuses[m.id] ?: ExecutionStatus.NEEDS_KEY
            val statusColor = when (st) {
                ExecutionStatus.READY -> MaterialTheme.colorScheme.primary
                ExecutionStatus.EXHAUSTED -> MaterialTheme.colorScheme.error
                ExecutionStatus.NEEDS_KEY -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(12.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(m.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                        Text(
                            "${m.id} · ${m.modality.id} · tier ${m.intelligenceTier}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val caps = buildList {
                            add(st.wireName)
                            if (m.isKeyless) add("Keyless")
                            if (m.supportsVision) add("Vision")
                            if (m.supportsTools) add("Tools")
                            if (m.supportsReasoning) add("Reasoning")
                            m.embeddingDimensions?.let { add("${it}d") }
                        }.joinToString(" · ")
                        Text(caps, style = MaterialTheme.typography.labelSmall, color = statusColor)
                    }
                    Switch(checked = m.enabled, onCheckedChange = { vm.toggleModelEnabled(m.id, it) })
                }
            }
        }
    }

    if (showCreateProfile) {
        AlertDialog(
            onDismissRequest = { showCreateProfile = false },
            title = { Text("New Fallback Profile") },
            text = {
                OutlinedTextField(
                    value = newProfileName,
                    onValueChange = { newProfileName = it },
                    label = { Text("Profile name (e.g. fast-code)") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    vm.createProfile(newProfileName)
                    newProfileName = ""
                    showCreateProfile = false
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { showCreateProfile = false }) { Text("Cancel") } }
        )
    }

    if (showImportJson) {
        AlertDialog(
            onDismissRequest = { showImportJson = false },
            title = { Text("Import Catalog / Models JSON") },
            text = {
                OutlinedTextField(
                    value = importJsonText,
                    onValueChange = { importJsonText = it },
                    label = { Text("Paste app catalog.json or /v1/models JSON") },
                    minLines = 5,
                    maxLines = 10
                )
            },
            confirmButton = {
                Button(onClick = {
                    vm.importCatalogJson(importJsonText)
                    importJsonText = ""
                    showImportJson = false
                }) { Text("Import") }
            },
            dismissButton = { TextButton(onClick = { showImportJson = false }) { Text("Cancel") } }
        )
    }

    if (showChainEditor) {
        val activeProf = ui.profiles.firstOrNull { it.name == ui.activeProfile }
        AlertDialog(
            onDismissRequest = { showChainEditor = false },
            title = { Text("Chain: ${ui.activeProfile}") },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val itemsList = activeProf?.modelIds.orEmpty().take(20)
                    items(itemsList.size) { idx ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("${idx + 1}. ${itemsList[idx]}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            Row {
                                TextButton(onClick = { vm.moveProfileModel(ui.activeProfile, idx, -1) }) { Text("Up") }
                                TextButton(onClick = { vm.moveProfileModel(ui.activeProfile, idx, 1) }) { Text("Dn") }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showChainEditor = false }) { Text("Done") } }
        )
    }

    editingAliasPattern?.let { pattern ->
        val options = if (pattern == "embedding_default") {
            ui.models.filter { it.modality == Modality.EMBEDDING }
                .mapNotNull { it.embeddingFamily ?: it.id }.distinct()
        } else {
            listOf("auto", "auto:smart", "auto:fast") +
                ui.models.filter { it.enabled && it.modality == Modality.CHAT }.map { it.id }
        }
        AlertDialog(
            onDismissRequest = { editingAliasPattern = null },
            title = { Text("Select target for $pattern") },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(options) { target ->
                        TextButton(onClick = {
                            vm.setAlias(pattern, target)
                            editingAliasPattern = null
                        }) { Text(target) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { editingAliasPattern = null }) { Text("Close") } }
        )
    }
}
