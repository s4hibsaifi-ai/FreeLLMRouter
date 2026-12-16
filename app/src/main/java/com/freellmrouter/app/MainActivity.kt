package com.freellmrouter.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freellmrouter.app.service.ServerState
import com.freellmrouter.app.ui.AppTab
import com.freellmrouter.app.ui.AppViewModel
import com.freellmrouter.app.ui.components.AppGuideSheet
import com.freellmrouter.app.ui.components.LivePulseDot
import com.freellmrouter.app.ui.screens.AnalyticsScreen
import com.freellmrouter.app.ui.screens.KeysScreen
import com.freellmrouter.app.ui.screens.ModelsScreen
import com.freellmrouter.app.ui.screens.PlaygroundScreen
import com.freellmrouter.app.ui.screens.ServerScreen
import com.freellmrouter.app.ui.theme.FreeLlmRouterTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            FreeLlmRouterApp()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FreeLlmRouterApp(vm: AppViewModel = viewModel()) {
    val ui by vm.ui.collectAsState()
    var currentTab by rememberSaveable { mutableStateOf(AppTab.SERVER) }
    var showGuide by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val haptics = LocalHapticFeedback.current

    LaunchedEffect(ui.bannerMessage) {
        val msg = ui.bannerMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        vm.clearBanner()
    }

    FreeLlmRouterTheme(themeMode = ui.themeMode) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                val isRunning = ui.serverState is ServerState.Running
                val isError = ui.serverState is ServerState.Error
                Column {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            titleContentColor = MaterialTheme.colorScheme.onSurface
                        ),
                        title = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text("FreeLLMRouter", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = when {
                                        isRunning -> MaterialTheme.colorScheme.primaryContainer
                                        isError -> MaterialTheme.colorScheme.errorContainer
                                        else -> MaterialTheme.colorScheme.surfaceVariant
                                    },
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .clickable { currentTab = AppTab.SERVER }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        LivePulseDot(
                                            active = isRunning,
                                            activeColor = MaterialTheme.colorScheme.primary,
                                            inactiveColor = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = when {
                                                isRunning -> ":${ui.port}"
                                                isError -> "Error"
                                                else -> "Offline"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = when {
                                                isRunning -> MaterialTheme.colorScheme.onPrimaryContainer
                                                isError -> MaterialTheme.colorScheme.error
                                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                    }
                                }
                            }
                        },
                        actions = {
                            FilledTonalButton(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showGuide = true
                                },
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.padding(end = 10.dp)
                            ) {
                                Text("Guide", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            },
            bottomBar = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                        AppTab.entries.forEach { tab ->
                            val icon = when (tab) {
                                AppTab.SERVER -> Icons.Default.Home
                                AppTab.MODELS -> Icons.AutoMirrored.Filled.List
                                AppTab.KEYS -> Icons.Default.Lock
                                AppTab.PLAYGROUND -> Icons.AutoMirrored.Filled.Send
                                AppTab.ANALYTICS -> Icons.Default.Info
                            }
                            NavigationBarItem(
                                selected = currentTab == tab,
                                onClick = {
                                    if (currentTab != tab) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        currentTab = tab
                                    }
                                },
                                icon = { Icon(icon, contentDescription = tab.label) },
                                label = { Text(tab.label, maxLines = 1) }
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            AnimatedContent(
                targetState = currentTab,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                transitionSpec = {
                    val forward = targetState.ordinal >= initialState.ordinal
                    val shift = if (forward) 1 else -1
                    (fadeIn(tween(220)) + slideInHorizontally(tween(240)) { w -> shift * (w / 10) })
                        .togetherWith(fadeOut(tween(150)) + slideOutHorizontally(tween(180)) { w -> -shift * (w / 14) })
                },
                label = "tabTransition"
            ) { tab ->
                when (tab) {
                    AppTab.SERVER -> ServerScreen(
                        ui = ui,
                        vm = vm,
                        onOpenGuide = { showGuide = true },
                        onNavigate = { currentTab = it }
                    )
                    AppTab.MODELS -> ModelsScreen(ui, vm)
                    AppTab.KEYS -> KeysScreen(ui, vm)
                    AppTab.PLAYGROUND -> PlaygroundScreen(ui, vm)
                    AppTab.ANALYTICS -> AnalyticsScreen(ui, vm, onOpenGuide = { showGuide = true })
                }
            }
        }

        if (showGuide) {
            AppGuideSheet(
                onDismiss = { showGuide = false },
                onNavigate = { tab ->
                    showGuide = false
                    currentTab = tab
                }
            )
        }
    }
}
