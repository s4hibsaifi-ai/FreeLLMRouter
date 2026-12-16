package com.freellmrouter.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freellmrouter.app.ui.AppTab
import com.freellmrouter.app.ui.AppViewModel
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

@Composable
fun FreeLlmRouterApp(vm: AppViewModel = viewModel()) {
    val ui by vm.ui.collectAsState()
    var currentTab by rememberSaveable { mutableStateOf(AppTab.SERVER) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(ui.bannerMessage) {
        val msg = ui.bannerMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        vm.clearBanner()
    }

    FreeLlmRouterTheme(themeMode = ui.themeMode) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                NavigationBar {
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
                            onClick = { currentTab = tab },
                            icon = { Icon(icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                when (currentTab) {
                    AppTab.SERVER -> ServerScreen(ui, vm)
                    AppTab.MODELS -> ModelsScreen(ui, vm)
                    AppTab.KEYS -> KeysScreen(ui, vm)
                    AppTab.PLAYGROUND -> PlaygroundScreen(ui, vm)
                    AppTab.ANALYTICS -> AnalyticsScreen(ui, vm)
                }
            }
        }
    }
}
