package com.freellmrouter.app.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freellmrouter.app.domain.model.ExecutionStatus
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.domain.model.ModelQuotaInfo
import com.freellmrouter.app.domain.model.QuotaFormatter
import com.freellmrouter.app.ui.AppViewModel
import com.freellmrouter.app.ui.UiState
import com.freellmrouter.app.ui.components.KpiMetricTile
import com.freellmrouter.app.ui.components.SectionCard
import com.freellmrouter.app.ui.components.StatusPill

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

    val readyCount = remember(ui.modelStatuses) {
        ui.modelStatuses.values.count { it == ExecutionStatus.READY }
    }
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
            val q = ui.totalQuota
            val rpdRem = (q.configuredRpdLimit - q.configuredRpdUsed).coerceAtLeast(0)
            val rpmRem = (q.configuredRpmLimit - q.configuredRpmUsed).coerceAtLeast(0)
            val rpdFraction = if (q.configuredRpdLimit > 0) {
                (q.configuredRpdUsed.toFloat() / q.configuredRpdLimit.toFloat()).coerceIn(0f, 1f)
            } else 0f
            SectionCard(
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Total Quota Pool", style = MaterialTheme.typography.titleMedium)
                    StatusPill(
                        label = "${q.readyModelCount} / ${q.totalModelCount} ready",
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    KpiMetricTile(
                        label = "Active Daily Quota",
                        value = "${QuotaFormatter.formatCount(rpdRem)} left",
                        hint = "${QuotaFormatter.formatCount(q.configuredRpdUsed)} / ${QuotaFormatter.formatCount(q.configuredRpdLimit)} req/day",
                        accent = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    KpiMetricTile(
                        label = "Active Speed Cap",
                        value = "${QuotaFormatter.formatCount(rpmRem)} left",
                        hint = "${QuotaFormatter.formatCount(q.configuredRpmUsed)} / ${QuotaFormatter.formatCount(q.configuredRpmLimit)} rpm",
                        accent = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (q.configuredRpdLimit > 0) {
                    LinearProgressIndicator(
                        progress = { rpdFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(999.dp))
                    )
                }
                if (q.configuredTpdLimit > 0) {
                    val tpdRem = (q.configuredTpdLimit - q.configuredTpdUsed).coerceAtLeast(0)
                    Text(
                        "Daily Token Pool: ${QuotaFormatter.formatCount(tpdRem)} left / ${QuotaFormatter.formatCount(q.configuredTpdLimit)} tok/day (${QuotaFormatter.formatCount(q.configuredTpmLimit)} tpm)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    buildString {
                        append("Catalog Total (1×/provider): ${QuotaFormatter.formatCount(q.catalogRpdTotal)} req/day")
                        if (q.catalogTpdTotal > 0L) append(" · ${QuotaFormatter.formatCount(q.catalogTpdTotal)} tok/day")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            SectionCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Routing Strategy", style = MaterialTheme.typography.titleMedium)
                    StatusPill(
                        label = "$readyCount / ${ui.models.size} ready",
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                }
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
                    OutlinedButton(onClick = { showChainEditor = true }, shape = RoundedCornerShape(12.dp)) { Text("Reorder Chain") }
                    OutlinedButton(onClick = { showCreateProfile = true }, shape = RoundedCornerShape(12.dp)) { Text("+ Profile") }
                }
            }
        }

        item {
            SectionCard {
                Text("Aliases, Embeddings & Fusion", style = MaterialTheme.typography.titleMedium)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { editingAliasPattern = "claude-*" }, shape = RoundedCornerShape(12.dp)) {
                        Text("claude-* -> ${ui.aliases["claude-*"] ?: "auto"}")
                    }
                    OutlinedButton(onClick = { editingAliasPattern = "gemini-*" }, shape = RoundedCornerShape(12.dp)) {
                        Text("gemini-* -> ${ui.aliases["gemini-*"] ?: "auto"}")
                    }
                    OutlinedButton(onClick = { editingAliasPattern = "embedding_default" }, shape = RoundedCornerShape(12.dp)) {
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
                    OutlinedButton(onClick = { showImportJson = true }, shape = RoundedCornerShape(12.dp)) { Text("Import Catalog JSON") }
                    val firstSyncKey = ui.keys.firstOrNull { it.enabled && it.platform.keylessSupported }
                        ?: ui.keys.firstOrNull { it.enabled }
                    if (firstSyncKey != null) {
                        OutlinedButton(onClick = { vm.syncModelsFromKey(firstSyncKey) }, shape = RoundedCornerShape(12.dp)) {
                            Text("Sync ${firstSyncKey.platform.id}")
                        }
                    }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text("Search ${ui.models.size} models") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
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
        }

        items(filteredModels, key = { it.id }) { m ->
            val st = ui.modelStatuses[m.id] ?: ExecutionStatus.NEEDS_KEY
            val q = ui.modelQuotas[m.id] ?: ModelQuotaInfo(
                rpmLimit = m.rpmLimit,
                rpdLimit = m.rpdLimit,
                tpmLimit = m.tpmLimit,
                tpdLimit = m.tpdLimit
            )
            val (pillTextColor, pillBgColor) = when (st) {
                ExecutionStatus.READY -> MaterialTheme.colorScheme.onPrimaryContainer to MaterialTheme.colorScheme.primaryContainer
                ExecutionStatus.EXHAUSTED -> MaterialTheme.colorScheme.onErrorContainer to MaterialTheme.colorScheme.errorContainer
                ExecutionStatus.NEEDS_KEY -> MaterialTheme.colorScheme.onSurfaceVariant to MaterialTheme.colorScheme.surfaceVariant
            }
            val quotaSummary = buildList {
                q.rpdLimit?.let { lim ->
                    add("Day: ${QuotaFormatter.formatCount(q.rpdRemaining ?: 0)} left (${QuotaFormatter.formatCount(q.rpdUsed)}/${QuotaFormatter.formatCount(lim)})")
                }
                q.rpmLimit?.let { lim ->
                    add("${q.rpmUsed}/${QuotaFormatter.formatCount(lim)} rpm")
                }
                q.tpdLimit?.let { lim ->
                    add("${QuotaFormatter.formatCount(q.tpdUsed)}/${QuotaFormatter.formatCount(lim)} tok/d")
                }
                q.tpmLimit?.let { lim ->
                    add("${QuotaFormatter.formatCount(q.tpmUsed)}/${QuotaFormatter.formatCount(lim)} tpm")
                }
                if (q.activeKeyCount > 1) add("${q.activeKeyCount}× keys")
            }.joinToString(" · ").ifEmpty {
                "Quota: provider-managed · Used today: ${q.rpdUsed} req · ${QuotaFormatter.formatCount(q.tpdUsed)} tok"
            }
            SectionCard(modifier = Modifier.animateItem()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(m.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${m.id} · ${m.modality.id} · tier ${m.intelligenceTier}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            quotaSummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (st == ExecutionStatus.READY) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (q.rpdLimit != null && q.rpdLimit > 0) {
                            val ratio = (q.rpdUsed.toFloat() / q.rpdLimit.toFloat()).coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { ratio },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(999.dp))
                            )
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            StatusPill(st.wireName.uppercase(), pillTextColor, pillBgColor)
                            if (m.isKeyless) StatusPill("Keyless", MaterialTheme.colorScheme.onSecondaryContainer, MaterialTheme.colorScheme.secondaryContainer)
                            if (m.supportsVision) StatusPill("Vision", MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceContainerHigh)
                            if (m.supportsTools) StatusPill("Tools", MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceContainerHigh)
                            if (m.supportsReasoning) StatusPill("Reasoning", MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceContainerHigh)
                            m.embeddingDimensions?.let {
                                StatusPill("${it}d", MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceContainerHigh)
                            }
                        }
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
