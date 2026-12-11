package com.shuto.happyvalley.niolocalbackend.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.shuto.happyvalley.niolocalbackend.config.Brand
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    state: MainUiState,
    viewModel: MainViewModel,
    onOpenConfig: () -> Unit
) {
    val colors = LocalBackendColors.current
    val context = LocalContext.current

    var showApiKey by remember { mutableStateOf(false) }
    var showControlKey by remember { mutableStateOf(false) }
    var copyFeedback by remember { mutableStateOf<String?>(null) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            viewModel.notifyNotificationPermissionDenied()
        }
        viewModel.startService()
    }

    val handleStartService = {
        if (viewModel.validateBeforeStart()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                viewModel.startService()
            }
        }
    }

    val cfg = state.savedConfig
    val runtime = state.runtimeState
    val effectiveAddress = if (runtime.running) {
        runtime.listenAddress
    } else {
        "http://127.0.0.1:${cfg.listenPort}"
    }
    val certLoadedCount = listOf(
        cfg.clientCertPem,
        cfg.clientKeyPem,
        cfg.serverCaPem
    ).count { it.isNotBlank() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (!state.errorMessage.isNullOrBlank()) {
            StatusBannerCard(
                text = state.errorMessage.orEmpty(),
                tint = colors.red,
                icon = Icons.Outlined.ErrorOutline
            )
        }
        if (!runtime.lastError.isNullOrBlank() && !runtime.running) {
            StatusBannerCard(
                text = "服务上次错误：${runtime.lastError}",
                tint = colors.red,
                icon = Icons.Outlined.WarningAmber
            )
        }
        if (!state.noticeMessage.isNullOrBlank()) {
            StatusBannerCard(
                text = state.noticeMessage.orEmpty(),
                tint = colors.green,
                icon = Icons.Outlined.CheckCircle
            )
        }
        if (!copyFeedback.isNullOrBlank()) {
            StatusBannerCard(
                text = copyFeedback.orEmpty(),
                tint = colors.blue,
                icon = Icons.Outlined.ContentCopy
            )
        }

        // 1. Hero Start/Stop Card
        BackendCard(
            backgroundColor = if (runtime.running) {
                colors.green.copy(alpha = if (colors.isDark) 0.14f else 0.08f)
            } else {
                colors.surface
            },
            borderColor = if (runtime.running) colors.green.copy(alpha = 0.35f) else colors.hairline
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (runtime.running) "本地网关运行中" else "本地网关已停止",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = if (runtime.running) colors.green else colors.textPrimary
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = effectiveAddress,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium
                        ),
                        color = colors.textPrimary
                    )
                }
                BackendStatusPill(
                    text = if (runtime.running) "ON" else "OFF",
                    tint = if (runtime.running) colors.green else colors.textSecondary,
                    icon = Icons.Outlined.Dns
                )
            }

            if (runtime.running && !runtime.startedAt.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "启动时间：${formatLocalTime(runtime.startedAt)} · 已缓存换电站 ${runtime.cachedStationCount} 座",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary
                )
            } else {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "仅绑定 127.0.0.1 本机回环接口，不对外网暴露端口。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary
                )
            }

            Spacer(Modifier.height(14.dp))
            Button(
                onClick = {
                    if (runtime.running) viewModel.stopService() else handleStartService()
                },
                colors = if (runtime.running) {
                    ButtonDefaults.buttonColors(
                        containerColor = colors.red,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Icon(
                    imageVector = if (runtime.running) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
                    contentDescription = null
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (runtime.running) "停止本地后端服务" else "启动本地后端服务",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                )
            }
        }

        // 2. 4 Status Chips Card
        BackendCard {
            BackendSectionHeader(
                title = "凭据与协议就绪状态",
                subtitle = "品牌协议、车辆参数、mTLS 双向证书与车控 PIN"
            )
            Spacer(Modifier.height(12.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val brandLabel = if (cfg.resolvedBrand == Brand.NIO) "蔚来 NIO" else "乐道 ONVO"
                BackendStatusPill(
                    text = "品牌：$brandLabel",
                    tint = colors.blue,
                    icon = Icons.Outlined.DirectionsCar
                )
                val vehicleReady = if (runtime.running) runtime.vehicleConfigured else cfg.isVehicleConfigured
                BackendStatusPill(
                    text = if (vehicleReady) "车辆：已就绪" else "车辆：未配置",
                    tint = if (vehicleReady) colors.green else colors.amber,
                    icon = Icons.Outlined.CheckCircle
                )
                BackendStatusPill(
                    text = "mTLS：$certLoadedCount/3 文件",
                    tint = when (certLoadedCount) {
                        3 -> colors.green
                        0 -> colors.textSecondary
                        else -> colors.amber
                    },
                    icon = Icons.Outlined.Security
                )
                BackendStatusPill(
                    text = if (cfg.isPinConfigured) "PIN：已配置" else "PIN：未配置",
                    tint = if (cfg.isPinConfigured) colors.green else colors.textSecondary,
                    icon = Icons.Outlined.Lock
                )
            }

            if (!cfg.isVehicleConfigured || certLoadedCount < 3) {
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = onOpenConfig,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("前往配置参数 / 一键导入 JSON")
                }
            }
        }

        // 3. Quick-Copy Card for Main App
        BackendCard {
            BackendSectionHeader(
                title = "换电助手直连参数",
                subtitle = "复制到主 App「设置 → 后端服务器配置」即可使用"
            )
            Spacer(Modifier.height(10.dp))

            CopyableEndpointRow(
                label = "后端地址",
                displayValue = effectiveAddress,
                onCopy = {
                    copyToClipboard(context, "后端地址", effectiveAddress, sensitive = false)
                    copyFeedback = "已复制后端地址：$effectiveAddress"
                }
            )
            HorizontalDivider(color = colors.hairline, modifier = Modifier.padding(vertical = 8.dp))

            CopyableKeyRow(
                label = "API Key",
                rawValue = cfg.apiKey,
                revealed = showApiKey,
                onToggleReveal = { showApiKey = !showApiKey },
                onCopy = {
                    if (cfg.apiKey.isNotBlank()) {
                        copyToClipboard(context, "API Key", cfg.apiKey, sensitive = true)
                        copyFeedback = "已复制 API Key 至剪贴板"
                    }
                },
                onRegenerate = { viewModel.regenerateAndSaveApiKey() }
            )
            HorizontalDivider(color = colors.hairline, modifier = Modifier.padding(vertical = 8.dp))

            CopyableKeyRow(
                label = "车控 Key",
                rawValue = cfg.controlApiKey,
                revealed = showControlKey,
                onToggleReveal = { showControlKey = !showControlKey },
                onCopy = {
                    if (cfg.controlApiKey.isNotBlank()) {
                        copyToClipboard(context, "车控 Key", cfg.controlApiKey, sensitive = true)
                        copyFeedback = "已复制车控 Key 至剪贴板"
                    }
                },
                onRegenerate = { viewModel.regenerateAndSaveControlKey() }
            )
        }

        // 4. Self-Test Card
        BackendCard {
            BackendSectionHeader(
                title = "自检诊断",
                subtitle = "检查 mTLS 证书加载、本机 /healthz 与 /api/v1/status 鉴权"
            )
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = { viewModel.runSelfTest() },
                enabled = !state.isRunningSelfTest,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (state.isRunningSelfTest) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp)
                    )
                } else {
                    Icon(Icons.Outlined.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text(if (state.isRunningSelfTest) "正在执行自检诊断…" else "自检诊断")
            }

            if (!state.selfTestMessage.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                val passed = state.selfTestSuccess == true
                val tint = if (passed) colors.green else colors.red
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = tint.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, tint.copy(alpha = 0.25f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = state.selfTestMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = tint,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun StatusBannerCard(
    text: String,
    tint: androidx.compose.ui.graphics.Color,
    icon: androidx.compose.ui.graphics.vector.ImageVector
) {
    BackendCard(
        backgroundColor = tint.copy(alpha = 0.12f),
        borderColor = tint.copy(alpha = 0.3f)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = tint
            )
        }
    }
}

@Composable
private fun CopyableEndpointRow(
    label: String,
    displayValue: String,
    onCopy: () -> Unit
) {
    val colors = LocalBackendColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = displayValue,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold
                ),
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onCopy) {
            Icon(
                imageVector = Icons.Outlined.ContentCopy,
                contentDescription = "复制$label",
                tint = colors.blue
            )
        }
    }
}

@Composable
private fun CopyableKeyRow(
    label: String,
    rawValue: String,
    revealed: Boolean,
    onToggleReveal: () -> Unit,
    onCopy: () -> Unit,
    onRegenerate: () -> Unit
) {
    val colors = LocalBackendColors.current
    val shownText = when {
        rawValue.isBlank() -> "未生成（点击右侧按钮生成）"
        revealed -> rawValue
        else -> maskSecretPreview(rawValue)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Outlined.Key,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(15.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary,
                modifier = Modifier.weight(1f)
            )
            if (rawValue.isNotBlank()) {
                IconButton(onClick = onToggleReveal, modifier = Modifier.size(36.dp)) {
                    Icon(
                        imageVector = if (revealed) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = "显示或隐藏$label",
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(onClick = onCopy, modifier = Modifier.size(36.dp)) {
                    Icon(
                        imageVector = Icons.Outlined.ContentCopy,
                        contentDescription = "复制$label",
                        tint = colors.blue,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            IconButton(onClick = onRegenerate, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = "重新生成$label",
                    tint = colors.amber,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = shownText,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = if (rawValue.isBlank()) colors.textSecondary else colors.textPrimary,
            maxLines = if (revealed) 3 else 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun maskSecretPreview(secret: String): String {
    if (secret.length <= 14) return "•".repeat(secret.length.coerceAtLeast(8))
    return "${secret.take(8)}••••••••${secret.takeLast(6)}"
}

private fun copyToClipboard(context: Context, label: String, value: String, sensitive: Boolean) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, value)
    if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    manager.setPrimaryClip(clip)
}

private val DASHBOARD_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

private fun formatLocalTime(isoTimestamp: String): String =
    runCatching { DASHBOARD_TIME_FORMATTER.format(Instant.parse(isoTimestamp)) }
        .getOrElse { isoTimestamp }
