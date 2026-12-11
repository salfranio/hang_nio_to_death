package com.shuto.happyvalley.niolocalbackend.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.shuto.happyvalley.niolocalbackend.LocalBackendApp
import com.shuto.happyvalley.niolocalbackend.config.Brand
import com.shuto.happyvalley.niolocalbackend.config.BrandProfile
import com.shuto.happyvalley.niolocalbackend.config.LocalBackendConfig
import com.shuto.happyvalley.niolocalbackend.server.LocalBackendController
import com.shuto.happyvalley.niolocalbackend.server.RequestLogEntry
import com.shuto.happyvalley.niolocalbackend.server.ServerRuntimeState
import com.shuto.happyvalley.niolocalbackend.service.LocalBackendService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

enum class PemSlot(val label: String, val fileNameHint: String) {
    CLIENT_CERT("客户端证书", "tls-certificate.pem"),
    CLIENT_KEY("客户端私钥", "tls-private-key.pem"),
    SERVER_CA("服务端 CA", "server-ca.pem")
}

data class MainUiState(
    val savedConfig: LocalBackendConfig = LocalBackendConfig(),
    val runtimeState: ServerRuntimeState = ServerRuntimeState(),
    val logs: List<RequestLogEntry> = emptyList(),
    val brand: String = "onvo",
    val listenPortInput: String = "8080",
    val apiKeyInput: String = "",
    val controlApiKeyInput: String = "",
    val bearerTokenInput: String = "",
    val vehicleIdInput: String = "",
    val deviceIdInput: String = "",
    val appIdInput: String = "",
    val appVersionInput: String = "2.10.0",
    val regionInput: String = "cn",
    val languageInput: String = "zh-CN",
    val accountIdInput: String = "",
    val modelTypeInput: String = "L90",
    val signingSaltInput: String = "",
    val controlPinInput: String = "",
    val clientCertPem: String = "",
    val clientKeyPem: String = "",
    val serverCaPem: String = "",
    val controlLeafSha256Override: String = "",
    val isConfigLoaded: Boolean = false,
    val isSaving: Boolean = false,
    val isImporting: Boolean = false,
    val isRunningSelfTest: Boolean = false,
    val selfTestSuccess: Boolean? = null,
    val selfTestMessage: String? = null,
    val noticeMessage: String? = null,
    val errorMessage: String? = null,
    val showDeleteImportReminder: Boolean = false
) {
    val hasUnsavedChanges: Boolean
        get() = isConfigLoaded && (
            brand != savedConfig.brand ||
                listenPortInput.trim() != savedConfig.listenPort.toString() ||
                apiKeyInput.trim() != savedConfig.apiKey ||
                controlApiKeyInput.trim() != savedConfig.controlApiKey ||
                LocalBackendConfig.normalizeBearerToken(bearerTokenInput) != savedConfig.bearerToken ||
                vehicleIdInput.trim() != savedConfig.vehicleId ||
                deviceIdInput.trim() != savedConfig.deviceId ||
                appIdInput.trim() != savedConfig.appId ||
                appVersionInput.trim() != savedConfig.appVersion ||
                regionInput.trim() != savedConfig.region ||
                languageInput.trim() != savedConfig.language ||
                accountIdInput.trim() != savedConfig.accountId ||
                modelTypeInput.trim() != savedConfig.modelType ||
                signingSaltInput.trim() != savedConfig.signingSalt ||
                controlPinInput.trim() != savedConfig.controlPin ||
                clientCertPem != savedConfig.clientCertPem ||
                clientKeyPem != savedConfig.clientKeyPem ||
                serverCaPem != savedConfig.serverCaPem ||
                controlLeafSha256Override.trim().lowercase() != savedConfig.controlLeafSha256Override
            )
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app: LocalBackendApp = getApplication()
    private val configStore = app.configStore
    private val formState = MutableStateFlow(MainUiState())

    val uiState: StateFlow<MainUiState> = combine(
        formState,
        LocalBackendController.runtimeState,
        LocalBackendController.logHub.logs
    ) { form, runtime, logs ->
        form.copy(
            runtimeState = runtime,
            logs = logs
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(
            runtimeState = LocalBackendController.runtimeState.value,
            logs = LocalBackendController.logHub.logs.value
        )
    )

    init {
        viewModelScope.launch {
            val initialStored = configStore.currentConfig()
            val bootstrap = if (
                initialStored.apiKey.isBlank() &&
                initialStored.controlApiKey.isBlank() &&
                initialStored.bearerToken.isBlank() &&
                initialStored.vehicleId.isBlank()
            ) {
                val generatedApi = LocalBackendConfig.generateRandomHexKey(32)
                var generatedControl = LocalBackendConfig.generateRandomHexKey(32)
                while (generatedControl == generatedApi) {
                    generatedControl = LocalBackendConfig.generateRandomHexKey(32)
                }
                configStore.save(
                    initialStored.copy(
                        apiKey = generatedApi,
                        controlApiKey = generatedControl
                    )
                ).getOrElse { initialStored }
            } else {
                initialStored
            }

            var lastObservedToken = bootstrap.bearerToken
            applyConfigToDraft(bootstrap, markLoaded = true)

            configStore.configFlow.collect { stored ->
                val tokenChangedExternally = stored.bearerToken != lastObservedToken
                lastObservedToken = stored.bearerToken
                formState.update { state ->
                    state.copy(
                        savedConfig = stored,
                        bearerTokenInput = if (tokenChangedExternally) stored.bearerToken else state.bearerTokenInput,
                        isConfigLoaded = true
                    )
                }
            }
        }
    }

    fun selectBrand(newBrandWire: String) {
        val targetBrand = Brand.parse(newBrandWire) ?: return
        val newProfile = BrandProfile.forBrand(targetBrand)
        formState.update { state ->
            val updatedVersion = if (
                state.appVersionInput.isBlank() ||
                state.appVersionInput == "2.10.0" ||
                state.appVersionInput == "6.9.0"
            ) {
                newProfile.defaultAppVersion
            } else {
                state.appVersionInput
            }
            val updatedModel = if (
                state.modelTypeInput.isBlank() ||
                state.modelTypeInput == "L90" ||
                state.modelTypeInput == "L60" ||
                state.modelTypeInput == "ET5T"
            ) {
                if (targetBrand == Brand.NIO) "ET5T" else "L90"
            } else {
                state.modelTypeInput
            }
            val updatedAppId = if (targetBrand == Brand.NIO && state.appIdInput.isBlank()) {
                newProfile.defaultAppId.orEmpty()
            } else {
                state.appIdInput
            }
            state.copy(
                brand = targetBrand.asWire(),
                appVersionInput = updatedVersion,
                modelTypeInput = updatedModel,
                appIdInput = updatedAppId,
                errorMessage = null
            )
        }
    }

    fun updateListenPort(raw: String) {
        val digits = raw.filter { it.isDigit() }.take(5)
        formState.update { it.copy(listenPortInput = digits, errorMessage = null) }
    }

    fun updateApiKey(raw: String) = updateSingleLineField(raw, warnOnBreak = true) { state, value ->
        state.copy(apiKeyInput = value)
    }

    fun updateControlApiKey(raw: String) = updateSingleLineField(raw, warnOnBreak = true) { state, value ->
        state.copy(controlApiKeyInput = value)
    }

    fun updateBearerToken(raw: String) = updateSingleLineField(raw, warnOnBreak = true) { state, value ->
        state.copy(bearerTokenInput = value)
    }

    fun updateVehicleId(raw: String) = updateSingleLineField(raw, warnOnBreak = false) { state, value ->
        state.copy(vehicleIdInput = value)
    }

    fun updateDeviceId(raw: String) = updateSingleLineField(raw, warnOnBreak = false) { state, value ->
        state.copy(deviceIdInput = value)
    }

    fun updateAppId(raw: String) = updateSingleLineField(raw, warnOnBreak = false) { state, value ->
        state.copy(appIdInput = value)
    }

    fun updateAppVersion(raw: String) = updateSingleLineField(raw, warnOnBreak = false) { state, value ->
        state.copy(appVersionInput = value)
    }

    fun updateRegion(raw: String) = updateSingleLineField(raw, warnOnBreak = false) { state, value ->
        state.copy(regionInput = value)
    }

    fun updateLanguage(raw: String) = updateSingleLineField(raw, warnOnBreak = false) { state, value ->
        state.copy(languageInput = value)
    }

    fun updateAccountId(raw: String) = updateSingleLineField(raw, warnOnBreak = false) { state, value ->
        state.copy(accountIdInput = value)
    }

    fun updateModelType(raw: String) = updateSingleLineField(raw, warnOnBreak = false) { state, value ->
        state.copy(modelTypeInput = value)
    }

    fun updateSigningSalt(raw: String) = updateSingleLineField(raw, warnOnBreak = true) { state, value ->
        state.copy(signingSaltInput = value)
    }

    fun updateControlPin(raw: String) = updateSingleLineField(raw, warnOnBreak = true) { state, value ->
        state.copy(controlPinInput = value)
    }

    fun updateControlLeafSha256Override(raw: String) =
        updateSingleLineField(raw, warnOnBreak = true) { state, value ->
            state.copy(controlLeafSha256Override = value)
        }

    fun generateDraftApiKey() {
        val currentCtrl = formState.value.controlApiKeyInput.trim()
        var next = LocalBackendConfig.generateRandomHexKey(32)
        while (next == currentCtrl) {
            next = LocalBackendConfig.generateRandomHexKey(32)
        }
        formState.update {
            it.copy(
                apiKeyInput = next,
                errorMessage = null,
                noticeMessage = "已生成新的随机 API Key（点击「保存配置」生效）"
            )
        }
    }

    fun generateDraftControlKey() {
        val currentApi = formState.value.apiKeyInput.trim()
        var next = LocalBackendConfig.generateRandomHexKey(32)
        while (next == currentApi) {
            next = LocalBackendConfig.generateRandomHexKey(32)
        }
        formState.update {
            it.copy(
                controlApiKeyInput = next,
                errorMessage = null,
                noticeMessage = "已生成新的随机车控 Key（点击「保存配置」生效）"
            )
        }
    }

    fun regenerateAndSaveApiKey() {
        viewModelScope.launch {
            val base = formState.value.savedConfig
            var nextApi = LocalBackendConfig.generateRandomHexKey(32)
            while (nextApi == base.controlApiKey) {
                nextApi = LocalBackendConfig.generateRandomHexKey(32)
            }
            val updated = base.copy(apiKey = nextApi)
            configStore.save(updated)
                .onSuccess { saved ->
                    applyConfigToDraft(saved, markLoaded = true)
                    val restarted = restartIfRunning()
                    formState.update {
                        it.copy(
                            noticeMessage = if (restarted) {
                                "已重置 API Key 并重启本地服务生效"
                            } else {
                                "已重置 API Key 并加密保存"
                            },
                            errorMessage = null
                        )
                    }
                }
                .onFailure { err ->
                    formState.update { it.copy(errorMessage = err.message ?: "重置 API Key 失败") }
                }
        }
    }

    fun regenerateAndSaveControlKey() {
        viewModelScope.launch {
            val base = formState.value.savedConfig
            val ensuredApiKey = base.apiKey.ifBlank { LocalBackendConfig.generateRandomHexKey(32) }
            var nextControl = LocalBackendConfig.generateRandomHexKey(32)
            while (nextControl == ensuredApiKey) {
                nextControl = LocalBackendConfig.generateRandomHexKey(32)
            }
            val updated = base.copy(apiKey = ensuredApiKey, controlApiKey = nextControl)
            configStore.save(updated)
                .onSuccess { saved ->
                    applyConfigToDraft(saved, markLoaded = true)
                    val restarted = restartIfRunning()
                    formState.update {
                        it.copy(
                            noticeMessage = if (restarted) {
                                "已重置车控 Key 并重启本地服务生效"
                            } else {
                                "已重置车控 Key 并加密保存"
                            },
                            errorMessage = null
                        )
                    }
                }
                .onFailure { err ->
                    formState.update { it.copy(errorMessage = err.message ?: "重置车控 Key 失败") }
                }
        }
    }

    fun importPemFromUri(context: Context, uri: Uri, slot: PemSlot) {
        viewModelScope.launch {
            val raw = readUriText(context, uri, MAX_PEM_READ_BYTES)
                .getOrElse { err ->
                    formState.update { it.copy(errorMessage = "读取 ${slot.fileNameHint} 失败：${err.message}") }
                    return@launch
                }
            val normalized = raw.replace("\r\n", "\n").trim()
            if (!normalized.contains("-----BEGIN ")) {
                formState.update {
                    it.copy(errorMessage = "${slot.fileNameHint} 不是有效的 PEM 文件（缺少 -----BEGIN 标识）")
                }
                return@launch
            }
            formState.update { state ->
                val next = when (slot) {
                    PemSlot.CLIENT_CERT -> state.copy(clientCertPem = normalized)
                    PemSlot.CLIENT_KEY -> state.copy(clientKeyPem = normalized)
                    PemSlot.SERVER_CA -> state.copy(serverCaPem = normalized)
                }
                next.copy(
                    errorMessage = null,
                    noticeMessage = "已载入${slot.label}（${normalized.length} 字符），点击「保存配置」后生效"
                )
            }
        }
    }

    fun clearCerts() {
        formState.update {
            it.copy(
                clientCertPem = "",
                clientKeyPem = "",
                serverCaPem = "",
                errorMessage = null,
                noticeMessage = "已清空 3 个 mTLS 证书/私钥栏位，点击「保存配置」生效"
            )
        }
    }

    fun importConfigFromUri(context: Context, uri: Uri) {
        viewModelScope.launch {
            formState.update { it.copy(isImporting = true, errorMessage = null, noticeMessage = null) }
            val rawJson = readUriText(context, uri, MAX_JSON_READ_BYTES)
                .getOrElse { err ->
                    formState.update {
                        it.copy(isImporting = false, errorMessage = "读取配置 JSON 失败：${err.message}")
                    }
                    return@launch
                }

            val parsed = LocalBackendConfig.parseImportJson(rawJson)
                .getOrElse { err ->
                    formState.update {
                        it.copy(isImporting = false, errorMessage = "导入配置校验失败：${err.message}")
                    }
                    return@launch
                }

            configStore.save(parsed)
                .onSuccess { saved ->
                    applyConfigToDraft(saved, markLoaded = true)
                    val restarted = restartIfRunning()
                    formState.update {
                        it.copy(
                            isImporting = false,
                            showDeleteImportReminder = true,
                            noticeMessage = if (restarted) {
                                "配置 JSON 已成功导入、加密保存并重启服务（请立即删除手机中的中转 JSON 文件）"
                            } else {
                                "配置 JSON 已成功导入并加密保存（请立即删除手机中的中转 JSON 文件）"
                            },
                            errorMessage = null
                        )
                    }
                }
                .onFailure { err ->
                    formState.update {
                        it.copy(isImporting = false, errorMessage = "保存导入配置失败：${err.message}")
                    }
                }
        }
    }

    fun dismissDeleteImportReminder() {
        formState.update { it.copy(showDeleteImportReminder = false) }
    }

    fun saveConfig() {
        val current = formState.value
        val parsedPort = current.listenPortInput.trim().toIntOrNull() ?: -1
        val candidate = LocalBackendConfig(
            brand = current.brand,
            listenPort = parsedPort,
            apiKey = current.apiKeyInput,
            controlApiKey = current.controlApiKeyInput,
            bearerToken = current.bearerTokenInput,
            vehicleId = current.vehicleIdInput,
            deviceId = current.deviceIdInput,
            appId = current.appIdInput,
            appVersion = current.appVersionInput,
            region = current.regionInput,
            language = current.languageInput,
            accountId = current.accountIdInput,
            modelType = current.modelTypeInput,
            signingSalt = current.signingSaltInput,
            controlPin = current.controlPinInput,
            clientCertPem = current.clientCertPem,
            clientKeyPem = current.clientKeyPem,
            serverCaPem = current.serverCaPem,
            controlLeafSha256Override = current.controlLeafSha256Override
        )

        viewModelScope.launch {
            formState.update { it.copy(isSaving = true, errorMessage = null, noticeMessage = null) }
            configStore.save(candidate)
                .onSuccess { saved ->
                    applyConfigToDraft(saved, markLoaded = true)
                    val restarted = restartIfRunning()
                    formState.update {
                        it.copy(
                            isSaving = false,
                            noticeMessage = if (restarted) {
                                "配置已加密保存（Android Keystore AES-256-GCM），本地服务已自动重启生效"
                            } else {
                                "配置已加密保存（Android Keystore AES-256-GCM）"
                            },
                            errorMessage = null
                        )
                    }
                }
                .onFailure { err ->
                    formState.update {
                        it.copy(
                            isSaving = false,
                            errorMessage = err.message ?: "配置校验失败"
                        )
                    }
                }
        }
    }

    fun clearAllCredentials() {
        viewModelScope.launch {
            if (LocalBackendController.runtimeState.value.running) {
                LocalBackendService.stop(app)
                LocalBackendController.stop()
            }
            configStore.clear()
            applyConfigToDraft(LocalBackendConfig(), markLoaded = true)
            formState.update {
                it.copy(
                    selfTestSuccess = null,
                    selfTestMessage = null,
                    showDeleteImportReminder = false,
                    errorMessage = null,
                    noticeMessage = "已清空全部本地凭据与证书（Keystore 加密配置已移除）"
                )
            }
        }
    }

    fun validateBeforeStart(): Boolean {
        val cfg = formState.value.savedConfig
        val result = LocalBackendConfig.validate(cfg)
        result.onFailure { err ->
            formState.update {
                it.copy(
                    errorMessage = "当前配置尚不可启动：${err.message ?: "请先在「配置」页生成 API Key 或导入配置"}",
                    noticeMessage = null
                )
            }
        }
        return result.isSuccess
    }

    fun startService() {
        if (!validateBeforeStart()) return
        formState.update { it.copy(errorMessage = null) }
        LocalBackendService.start(app)
    }

    fun stopService() {
        LocalBackendService.stop(app)
        viewModelScope.launch {
            LocalBackendController.stop()
        }
    }

    fun notifyNotificationPermissionDenied() {
        formState.update {
            it.copy(
                noticeMessage = "未授予通知权限：本地服务仍会在后台运行，但前台通知可能被系统隐藏，可在系统设置中随时开启。"
            )
        }
    }

    fun runSelfTest() {
        val cfg = formState.value.savedConfig
        viewModelScope.launch {
            formState.update {
                it.copy(
                    isRunningSelfTest = true,
                    selfTestSuccess = null,
                    selfTestMessage = null,
                    errorMessage = null
                )
            }
            LocalBackendController.runSelfTest(cfg)
                .onSuccess { summary ->
                    formState.update {
                        it.copy(
                            isRunningSelfTest = false,
                            selfTestSuccess = true,
                            selfTestMessage = summary
                        )
                    }
                }
                .onFailure { err ->
                    formState.update {
                        it.copy(
                            isRunningSelfTest = false,
                            selfTestSuccess = false,
                            selfTestMessage = err.message ?: "自检诊断失败"
                        )
                    }
                }
        }
    }

    fun clearLogs() {
        LocalBackendController.logHub.clear()
    }

    fun clearMessages() {
        formState.update { it.copy(noticeMessage = null, errorMessage = null) }
    }

    private fun restartIfRunning(): Boolean {
        return if (LocalBackendController.runtimeState.value.running) {
            LocalBackendService.restart(app)
            true
        } else {
            false
        }
    }

    private fun applyConfigToDraft(config: LocalBackendConfig, markLoaded: Boolean) {
        formState.update { state ->
            state.copy(
                savedConfig = config,
                brand = config.brand,
                listenPortInput = config.listenPort.toString(),
                apiKeyInput = config.apiKey,
                controlApiKeyInput = config.controlApiKey,
                bearerTokenInput = config.bearerToken,
                vehicleIdInput = config.vehicleId,
                deviceIdInput = config.deviceId,
                appIdInput = config.appId,
                appVersionInput = config.appVersion,
                regionInput = config.region,
                languageInput = config.language,
                accountIdInput = config.accountId,
                modelTypeInput = config.modelType,
                signingSaltInput = config.signingSalt,
                controlPinInput = config.controlPin,
                clientCertPem = config.clientCertPem,
                clientKeyPem = config.clientKeyPem,
                serverCaPem = config.serverCaPem,
                controlLeafSha256Override = config.controlLeafSha256Override,
                isConfigLoaded = markLoaded || state.isConfigLoaded
            )
        }
    }

    private fun updateSingleLineField(
        raw: String,
        warnOnBreak: Boolean,
        transform: (MainUiState, String) -> MainUiState
    ) {
        val hadInnerLineBreak = raw.trim().any { it == '\r' || it == '\n' }
        val sanitized = raw.filterNot { it == '\r' || it == '\n' || it.isISOControl() }
        formState.update { state ->
            val updated = transform(state, sanitized)
            updated.copy(
                errorMessage = if (warnOnBreak && hadInnerLineBreak) {
                    "检测到粘贴内容包含换行符，已自动去除换行，请核对输入内容"
                } else {
                    null
                }
            )
        }
    }

    private suspend fun readUriText(context: Context, uri: Uri, maxBytes: Int): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("无法打开所选文件")
                input.use { stream ->
                    val buffer = ByteArray(8192)
                    val out = ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > maxBytes) {
                            throw IllegalArgumentException("文件体积超过限制（最大 ${maxBytes / 1024} KiB）")
                        }
                        out.write(buffer, 0, read)
                    }
                    out.toString(Charsets.UTF_8.name())
                }
            }
        }

    companion object {
        private const val MAX_PEM_READ_BYTES = 1024 * 1024
        private const val MAX_JSON_READ_BYTES = 4 * 1024 * 1024
    }
}
