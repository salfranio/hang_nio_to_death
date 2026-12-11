package com.shuto.happyvalley.niolocalbackend

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.shuto.happyvalley.niolocalbackend.ui.BackendStatusPill
import com.shuto.happyvalley.niolocalbackend.ui.ConfigScreen
import com.shuto.happyvalley.niolocalbackend.ui.DashboardScreen
import com.shuto.happyvalley.niolocalbackend.ui.LocalBackendColors
import com.shuto.happyvalley.niolocalbackend.ui.LocalBackendTheme
import com.shuto.happyvalley.niolocalbackend.ui.LogsScreen
import com.shuto.happyvalley.niolocalbackend.ui.MainViewModel

private enum class BackendTab(
    val label: String,
    val title: String,
    val icon: ImageVector
) {
    DASHBOARD("控制台", "换电本地后端", Icons.Outlined.PowerSettingsNew),
    CONFIG("配置", "凭据与协议配置", Icons.Outlined.Settings),
    LOGS("日志", "请求与运行日志", Icons.AutoMirrored.Outlined.ReceiptLong)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            LocalBackendTheme {
                LocalBackendRoot()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocalBackendRoot(
    viewModel: MainViewModel = viewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = LocalBackendColors.current
    var selectedTabIndex by rememberSaveable { mutableIntStateOf(0) }
    val activeTab = BackendTab.entries[selectedTabIndex]

    Scaffold(
        containerColor = colors.canvas,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = activeTab.title,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    )
                },
                actions = {
                    BackendStatusPill(
                        text = if (state.runtimeState.running) "运行中" else "已停止",
                        tint = if (state.runtimeState.running) colors.green else colors.textSecondary,
                        icon = Icons.Outlined.Dns,
                        modifier = Modifier.padding(end = 12.dp)
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.canvas,
                    titleContentColor = colors.textPrimary
                )
            )
        },
        bottomBar = {
            NavigationBar(containerColor = colors.navContainer) {
                BackendTab.entries.forEachIndexed { index, tab ->
                    val selected = index == selectedTabIndex
                    NavigationBarItem(
                        selected = selected,
                        onClick = { selectedTabIndex = index },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = colors.blue,
                            selectedTextColor = colors.blue,
                            indicatorColor = colors.navIndicator,
                            unselectedIconColor = colors.textSecondary,
                            unselectedTextColor = colors.textSecondary
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
        ) {
            when (activeTab) {
                BackendTab.DASHBOARD -> DashboardScreen(
                    state = state,
                    viewModel = viewModel,
                    onOpenConfig = { selectedTabIndex = BackendTab.CONFIG.ordinal }
                )
                BackendTab.CONFIG -> ConfigScreen(
                    state = state,
                    viewModel = viewModel
                )
                BackendTab.LOGS -> LogsScreen(
                    state = state,
                    viewModel = viewModel
                )
            }
        }
    }
}
