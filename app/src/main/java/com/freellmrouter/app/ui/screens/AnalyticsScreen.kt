package com.freellmrouter.app.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freellmrouter.app.ui.AppViewModel
import com.freellmrouter.app.ui.UiState
import com.freellmrouter.app.ui.components.KpiMetricTile
import com.freellmrouter.app.ui.components.SectionCard
import com.freellmrouter.app.ui.components.StatusPill

@Composable
fun AnalyticsScreen(
    ui: UiState,
    vm: AppViewModel,
    onOpenGuide: () -> Unit = {}
) {
    val windows = listOf(
        "24h" to 24L * 60 * 60 * 1000L,
        "7d" to 7L * 24 * 60 * 60 * 1000L,
        "30d" to 30L * 24 * 60 * 60 * 1000L
    )
    val a = ui.analytics
    val successPct = if (a.totalRequests == 0) 100 else (a.successCount * 100 / a.totalRequests)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    windows.forEach { (label, ms) ->
                        FilterChip(
                            selected = ui.analyticsWindowMs == ms,
                            onClick = { vm.setAnalyticsWindow(ms) },
                            label = { Text(label) }
                        )
                    }
                }
                OutlinedButton(onClick = onOpenGuide, shape = RoundedCornerShape(12.dp)) {
                    Text("Guide")
                }
            }
        }

        item {
            SectionCard {
                Text("Traffic & Performance", style = MaterialTheme.typography.titleMedium)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    KpiMetricTile(
                        label = "Requests",
                        value = "${a.totalRequests}",
                        hint = "${successPct}% success",
                        accent = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    KpiMetricTile(
                        label = "Tokens Saved",
                        value = "${a.savedTokens}",
                        hint = "Cache + compression",
                        accent = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    KpiMetricTile(
                        label = "Tokens In / Out",
                        value = "${a.promptTokens + a.completionTokens}",
                        hint = "${a.promptTokens} in · ${a.completionTokens} out",
                        accent = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    KpiMetricTile(
                        label = "Avg TTFT / Total",
                        value = "${a.avgTtftMs}ms",
                        hint = "Total avg ${a.avgTotalMs}ms",
                        accent = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (a.byProvider.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        a.byProvider.entries.forEach { (prov, count) ->
                            StatusPill(
                                label = "$prov ($count)",
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                containerColor = MaterialTheme.colorScheme.secondaryContainer
                            )
                        }
                    }
                }
            }
        }

        item {
            SectionCard {
                Text("Gateway Settings", style = MaterialTheme.typography.titleMedium)
                Text("Prompt Compression", style = MaterialTheme.typography.labelLarge)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("off", "lossless", "standard", "aggressive").forEach { mode ->
                        FilterChip(
                            selected = ui.compressionMode == mode,
                            onClick = { vm.setCompressionMode(mode) },
                            label = { Text(mode) }
                        )
                    }
                }

                Text("Auto-Reconnect Wait (429 / Quota Reset / Disconnect)", style = MaterialTheme.typography.labelLarge)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0, 30, 60, 90).forEach { sec ->
                        FilterChip(
                            selected = ui.reconnectWaitSec == sec,
                            onClick = { vm.setReconnectWaitSec(sec) },
                            label = { Text(if (sec == 0) "Off" else "${sec}s") }
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Response Cache (exact SHA-256 LRU)", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(checked = ui.cacheEnabled, onCheckedChange = vm::setCacheEnabled)
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Only list ready models on /v1/models", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(checked = ui.readyModelsOnly, onCheckedChange = vm::setReadyOnlyDefault)
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Local Android TTS fallback (/v1/audio/speech)", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(checked = ui.localTtsFallback, onCheckedChange = vm::setLocalTtsFallback)
                }

                Text("Theme", style = MaterialTheme.typography.labelLarge)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("system", "dark", "light", "dynamic").forEach { mode ->
                        FilterChip(
                            selected = ui.themeMode == mode,
                            onClick = { vm.setThemeMode(mode) },
                            label = { Text(mode.replaceFirstChar { it.uppercase() }) }
                        )
                    }
                }
            }
        }

        item {
            Text("Redacted Request Logs (${ui.logs.size})", style = MaterialTheme.typography.titleMedium)
        }

        items(ui.logs, key = { it.id }) { log ->
            SectionCard(modifier = Modifier.animateItem()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${log.endpoint} · ${log.requestedModel}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    val ok = log.statusCode in 200..299
                    StatusPill(
                        label = "${log.statusCode}",
                        contentColor = if (ok) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer,
                        containerColor = if (ok) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer
                    )
                }
                Text(
                    "Via: ${log.routedVia ?: "none"} · ${log.totalMs}ms · ${log.promptTokens}+${log.completionTokens} tok",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                log.errorSummary?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
