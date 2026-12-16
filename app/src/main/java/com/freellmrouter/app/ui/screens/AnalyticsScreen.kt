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
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freellmrouter.app.ui.AppViewModel
import com.freellmrouter.app.ui.UiState

@Composable
fun AnalyticsScreen(ui: UiState, vm: AppViewModel) {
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                windows.forEach { (label, ms) ->
                    FilterChip(
                        selected = ui.analyticsWindowMs == ms,
                        onClick = { vm.setAnalyticsWindow(ms) },
                        label = { Text(label) }
                    )
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Traffic & Latency", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Requests: ${a.totalRequests} (${successPct}% OK)", style = MaterialTheme.typography.bodyMedium)
                    Text("Tokens In / Out: ${a.promptTokens} / ${a.completionTokens}", style = MaterialTheme.typography.bodyMedium)
                    Text("Tokens Saved (Cache + Compression): ${a.savedTokens}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                    Text("Avg TTFT / Total Latency: ${a.avgTtftMs}ms / ${a.avgTotalMs}ms", style = MaterialTheme.typography.bodySmall)
                    if (a.byProvider.isNotEmpty()) {
                        Text(
                            "Providers: " + a.byProvider.entries.joinToString(", ") { "${it.key} (${it.value})" },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Gateway Settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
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

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Response Cache (exact SHA-256 LRU)", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = ui.cacheEnabled, onCheckedChange = vm::setCacheEnabled)
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Only list ready models on /v1/models", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = ui.readyModelsOnly, onCheckedChange = vm::setReadyOnlyDefault)
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Local Android TTS fallback (/v1/audio/speech)", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = ui.localTtsFallback, onCheckedChange = vm::setLocalTtsFallback)
                    }

                    Text("Theme", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("system", "dark", "light").forEach { mode ->
                            FilterChip(
                                selected = ui.themeMode == mode,
                                onClick = { vm.setThemeMode(mode) },
                                label = { Text(mode) }
                            )
                        }
                    }
                }
            }
        }

        item {
            Text("Redacted Request Logs (${ui.logs.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }

        items(ui.logs, key = { it.id }) { log ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${log.endpoint} · ${log.requestedModel}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            "${log.statusCode}",
                            color = if (log.statusCode in 200..299) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        "Via: ${log.routedVia ?: "none"} · ${log.totalMs}ms · ${log.promptTokens}+${log.completionTokens} tok",
                        style = MaterialTheme.typography.bodySmall
                    )
                    log.errorSummary?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}
