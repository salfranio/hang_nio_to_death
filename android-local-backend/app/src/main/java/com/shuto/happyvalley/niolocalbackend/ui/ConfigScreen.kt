package com.shuto.happyvalley.niolocalbackend.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfigScreen(
    state: MainUiState,
    viewModel: MainViewModel
) {
    val colors = LocalBackendColors.current
    val context = LocalContext.current

    var showApiKey by remember { mutableStateOf(false) }
    var showControlKey by remember { mutableStateOf(false) }
    var showBearerToken by remember { mutableStateOf(false) }
    var showSigningSalt by remember { mutableStateOf(false) }
    var showControlPin by remember { mutableStateOf(false) }
    var showClearAllConfirm by remember { mutableStateOf(false) }
    var pendingPemSlot by remember { mutableStateOf(PemSlot.CLIENT_CERT) }

    val jsonImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importConfigFromUri(context, uri)
        }
    }

    val pemPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importPemFromUri(context, uri, pendingPemSlot)
        }
    }

    if (showClearAllConfirm) {
        AlertDialog(
            onDismissRequest = { showClearAllConfirm = false },
            title = { Text("确认清空全部凭据？") },
            text = {
                Text("将停止本地服务并删除所有已加密保存的密钥、Bearer Token、Signing Salt、PIN 及 mTLS 证书。此操作不可恢复。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearAllConfirm = false
                        viewModel.clearAllCredentials()
                    }
                ) {
                    Text("确认清空", color = colors.red)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (state.showDeleteImportReminder) {
            BackendCard(
                backgroundColor = colors.amber.copy(alpha = 0.14f),
                borderColor = colors.amber.copy(alpha = 0.35f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = colors.amber
                    )
                    Text(
                        text = "安全提醒：请立即删除手机中的中转配置 JSON 文件",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.amber
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "该 JSON 文件包含 Bearer Token、Signing Salt、PIN 与 mTLS 私钥等高敏凭据；本应用已用 Android Keystore 加密存妥，不再需要保留外部中转文件。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textPrimary
                )
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { viewModel.dismissDeleteImportReminder() }) {
                        Text("我已了解")
                    }
                }
            }
        }

        if (!state.errorMessage.isNullOrBlank()) {
            StatusBannerCard(
                text = state.errorMessage.orEmpty(),
                tint = colors.red,
                icon = Icons.Outlined.ErrorOutline
            )
        }
        if (!state.noticeMessage.isNullOrBlank()) {
            StatusBannerCard(
                text = state.noticeMessage.orEmpty(),
                tint = colors.green,
                icon = Icons.Outlined.CheckCircle
            )
        }
        if (state.hasUnsavedChanges) {
            StatusBannerCard(
                text = "当前表单有未保存修改，完成后请点击底部「保存配置」",
                tint = colors.amber,
                icon = Icons.Outlined.WarningAmber
            )
        }

        // 1. One-click JSON Import
        BackendCard {
            BackendSectionHeader(
                title = "一键导入配置 JSON",
                subtitle = "支持导入包含账号凭据、PIN 与 mTLS 三证书的 JSON 打包文件"
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    jsonImportLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                },
                enabled = !state.isImporting,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                if (state.isImporting) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                } else {
                    Icon(Icons.Outlined.UploadFile, contentDescription = null)
                }
                Spacer(Modifier.width(8.dp))
                Text(if (state.isImporting) "正在导入并加密保存…" else "一键导入配置 JSON")
            }
        }

        // 2. Brand, Listen Port & Local API Keys
        BackendCard {
            BackendSectionHeader(
                title = "品牌协议与本地访问密钥",
                subtitle = "仅对本机 127.0.0.1 监听并要求 API Key 鉴权"
            )
            Spacer(Modifier.height(12.dp))

            val brandOptions = listOf("onvo" to "乐道 ONVO", "nio" to "蔚来 NIO")
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                brandOptions.forEachIndexed { index, (wire, label) ->
                    SegmentedButton(
                        selected = state.brand.equals(wire, ignoreCase = true),
                        onClick = { viewModel.selectBrand(wire) },
                        shape = SegmentedButtonDefaults.itemShape(index, brandOptions.size)
                    ) {
                        Text(label)
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = state.listenPortInput,
                onValueChange = viewModel::updateListenPort,
                label = { Text("监听端口（1024–65535）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(10.dp))
            SecretOutlinedField(
                value = state.apiKeyInput,
                onValueChange = viewModel::updateApiKey,
                label = "API Key（32–512 字符）",
                revealed = showApiKey,
                onToggleReveal = { showApiKey = !showApiKey },
                extraTrailing = {
                    IconButton(onClick = viewModel::generateDraftApiKey) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "生成随机 API Key"
                        )
                    }
                }
            )

            Spacer(Modifier.height(10.dp))
            SecretOutlinedField(
                value = state.controlApiKeyInput,
                onValueChange = viewModel::updateControlApiKey,
                label = "车控 Key（可选，用于锁车/空调等写指令）",
                revealed = showControlKey,
                onToggleReveal = { showControlKey = !showControlKey },
                extraTrailing = {
                    IconButton(onClick = viewModel::generateDraftControlKey) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "生成随机车控 Key"
                        )
                    }
                }
            )
        }

        // 3. Account & Vehicle Fields
        BackendCard {
            BackendSectionHeader(
                title = "账号与车辆参数",
                subtitle = "经 Android Keystore AES-256-GCM 加密后持久化"
            )
            Spacer(Modifier.height(12.dp))

            OutlinedTextField(
                value = state.deviceIdInput,
                onValueChange = viewModel::updateDeviceId,
                label = { Text("Device ID（32 位十六进制）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = state.vehicleIdInput,
                onValueChange = viewModel::updateVehicleId,
                label = { Text("Vehicle ID") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = state.appIdInput,
                onValueChange = viewModel::updateAppId,
                label = { Text("App ID（NIO 默认 10002，ONVO 必填）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = state.appVersionInput,
                    onValueChange = viewModel::updateAppVersion,
                    label = { Text("App Version") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = state.modelTypeInput,
                    onValueChange = viewModel::updateModelType,
                    label = { Text("Model Type") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = state.regionInput,
                    onValueChange = viewModel::updateRegion,
                    label = { Text("Region") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = state.languageInput,
                    onValueChange = viewModel::updateLanguage,
                    label = { Text("Language") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = state.accountIdInput,
                onValueChange = viewModel::updateAccountId,
                label = { Text("Account ID（可选）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))

            SecretOutlinedField(
                value = state.signingSaltInput,
                onValueChange = viewModel::updateSigningSalt,
                label = "Signing Salt（ONVO 必填）",
                revealed = showSigningSalt,
                onToggleReveal = { showSigningSalt = !showSigningSalt }
            )
            Spacer(Modifier.height(10.dp))

            SecretOutlinedField(
                value = state.bearerTokenInput,
                onValueChange = viewModel::updateBearerToken,
                label = "Bearer Token",
                revealed = showBearerToken,
                onToggleReveal = { showBearerToken = !showBearerToken }
            )
            Spacer(Modifier.height(10.dp))

            SecretOutlinedField(
                value = state.controlPinInput,
                onValueChange = viewModel::updateControlPin,
                label = "车控 PIN（仅本地用于 RSA-OAEP 加密指令）",
                revealed = showControlPin,
                onToggleReveal = { showControlPin = !showControlPin }
            )
        }

        // 4. mTLS 3 PEM File Pickers
        BackendCard {
            BackendSectionHeader(
                title = "mTLS 车控证书（3 个 PEM 文件）",
                subtitle = "用于双向 TLS 与服务端 Pinning 校验"
            )
            Spacer(Modifier.height(12.dp))

            PemPickerRow(
                slot = PemSlot.CLIENT_CERT,
                pemContent = state.clientCertPem,
                onPick = {
                    pendingPemSlot = PemSlot.CLIENT_CERT
                    pemPickerLauncher.launch(
                        arrayOf("application/x-pem-file", "application/pkix-cert", "text/plain", "*/*")
                    )
                }
            )
            HorizontalDivider(color = colors.hairline, modifier = Modifier.padding(vertical = 8.dp))

            PemPickerRow(
                slot = PemSlot.CLIENT_KEY,
                pemContent = state.clientKeyPem,
                onPick = {
                    pendingPemSlot = PemSlot.CLIENT_KEY
                    pemPickerLauncher.launch(
                        arrayOf("application/x-pem-file", "application/pkcs8", "text/plain", "*/*")
                    )
                }
            )
            HorizontalDivider(color = colors.hairline, modifier = Modifier.padding(vertical = 8.dp))

            PemPickerRow(
                slot = PemSlot.SERVER_CA,
                pemContent = state.serverCaPem,
                onPick = {
                    pendingPemSlot = PemSlot.SERVER_CA
                    pemPickerLauncher.launch(
                        arrayOf("application/x-pem-file", "application/pkix-cert", "text/plain", "*/*")
                    )
                }
            )

            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = state.controlLeafSha256Override,
                onValueChange = viewModel::updateControlLeafSha256Override,
                label = { Text("Leaf SHA-256 覆盖（可选，64 位十六进制）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = { viewModel.clearCerts() },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("清空证书")
            }
        }

        // 5. Save & Clear Actions
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { viewModel.saveConfig() },
                enabled = !state.isSaving,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                if (state.isSaving) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                } else {
                    Icon(Icons.Outlined.Key, contentDescription = null)
                }
                Spacer(Modifier.width(8.dp))
                Text(if (state.runtimeState.running) "保存配置并重启服务" else "保存配置")
            }

            OutlinedButton(
                onClick = { showClearAllConfirm = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.red),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("清空全部凭据")
            }
        }
    }
}

@Composable
private fun SecretOutlinedField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    revealed: Boolean,
    onToggleReveal: () -> Unit,
    extraTrailing: (@Composable () -> Unit)? = null
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (extraTrailing != null) {
                    extraTrailing()
                }
                IconButton(onClick = onToggleReveal) {
                    Icon(
                        imageVector = if (revealed) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = "显示或隐藏$label"
                    )
                }
            }
        },
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun PemPickerRow(
    slot: PemSlot,
    pemContent: String,
    onPick: () -> Unit
) {
    val colors = LocalBackendColors.current
    val loaded = pemContent.isNotBlank()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = slot.label,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = colors.textPrimary
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = slot.fileNameHint,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = colors.textSecondary
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = if (loaded) "已加载 · ${pemContent.length} 字符" else "未加载",
                style = MaterialTheme.typography.labelMedium,
                color = if (loaded) colors.green else colors.textSecondary
            )
        }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = onPick) {
            Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (loaded) "替换" else "选择文件")
        }
    }
}
