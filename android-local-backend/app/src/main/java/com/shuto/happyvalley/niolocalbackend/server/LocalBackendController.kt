package com.shuto.happyvalley.niolocalbackend.server

import com.shuto.happyvalley.niolocalbackend.config.Brand
import com.shuto.happyvalley.niolocalbackend.config.LocalBackendConfig
import com.shuto.happyvalley.niolocalbackend.crypto.NioCrypto
import com.shuto.happyvalley.niolocalbackend.model.HealthResponse
import com.shuto.happyvalley.niolocalbackend.model.LocalBackendJson
import com.shuto.happyvalley.niolocalbackend.model.ServiceStatus
import com.shuto.happyvalley.niolocalbackend.upstream.UpstreamApiException
import com.shuto.happyvalley.niolocalbackend.upstream.UpstreamClientBundle
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal fun loginTokenUpdater(
    tokenRef: AtomicReference<String>,
    persist: suspend (String) -> Unit,
    onActivated: (String) -> Unit = {}
): suspend (String) -> Unit {
    val mutex = Mutex()
    return { token ->
        val normalized = LocalBackendConfig.normalizeBearerToken(token)
        mutex.withLock {
            try {
                persist(normalized)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw UpstreamApiException(500, "token_persistence_failed", "登录凭据保存失败，请检查本机配置和可用空间后重新登录")
            }
            tokenRef.set(normalized)
            onActivated(normalized)
        }
    }
}

data class ServerRuntimeState(
    val running: Boolean = false,
    val listenAddress: String = "http://127.0.0.1:8080",
    val brand: String = "onvo",
    val vehicleConfigured: Boolean = false,
    val controlEnabled: Boolean = false,
    val pinEnabled: Boolean = false,
    val cachedStationCount: Int = 0,
    val lastError: String? = null,
    val startedAt: String? = null
)

object LocalBackendController {
    private val lifecycleMutex = Mutex()
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var serverEngine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var upstreamBundle: UpstreamClientBundle? = null
    private var stateStore: LocalStateStore? = null
    private var sseHub: SseEventHub? = null
    private var stationCountObserverJob: Job? = null

    private val _runtimeState = MutableStateFlow(ServerRuntimeState())
    val runtimeState: StateFlow<ServerRuntimeState> = _runtimeState.asStateFlow()

    val logHub: RequestLogHub = RequestLogHub()

    suspend fun start(
        config: LocalBackendConfig,
        filesDir: File,
        onTokenRefreshed: suspend (String) -> Unit
    ): Result<Unit> = lifecycleMutex.withLock {
        startLocked(config, filesDir, onTokenRefreshed)
    }

    suspend fun restart(
        config: LocalBackendConfig,
        filesDir: File,
        onTokenRefreshed: suspend (String) -> Unit
    ): Result<Unit> = lifecycleMutex.withLock {
        stopLocked(logStop = false)
        startLocked(config, filesDir, onTokenRefreshed)
    }

    suspend fun stop() {
        lifecycleMutex.withLock {
            stopLocked(logStop = true)
        }
    }

    suspend fun runSelfTest(config: LocalBackendConfig): Result<String> = withContext(Dispatchers.IO) {
        val validated = LocalBackendConfig.validate(config).getOrElse { err ->
            logHub.append("ERROR", "TEST", "/healthz", null, null, "配置校验失败: ${err.message}")
            return@withContext Result.failure(err)
        }

        if (validated.isControlConfigured) {
            val brandProfile = validated.toBrandProfile()
            val host = brandProfile.controlHostPort()?.first
                ?: return@withContext Result.failure(IllegalArgumentException("车控域名格式无效"))
            val tlsTestClient = runCatching {
                NioCrypto.PinnedIcarTls.buildClient(
                    clientCertPem = validated.clientCertPem,
                    clientKeyPem = validated.clientKeyPem,
                    serverCaPem = validated.serverCaPem,
                    expectedHost = host,
                    expectedLeafSha256 = brandProfile.controlLeafSha256,
                    userAgent = brandProfile.controlUserAgent(validated.effectiveAppVersion)
                )
            }.getOrElse { err ->
                val msg = "mTLS 证书或私钥解析失败: ${err.message}"
                logHub.append("ERROR", "TEST", "/api/v1/vehicle/action", null, null, msg)
                return@withContext Result.failure(IllegalStateException(msg, err))
            }
            tlsTestClient.dispatcher.executorService.shutdown()
            tlsTestClient.connectionPool.evictAll()
        }

        val currentState = _runtimeState.value
        if (!currentState.running) {
            val msg = "配置校验已通过，但本地服务尚未启动，请先启动服务后再执行回环自检"
            logHub.append("WARN", "TEST", "/healthz", null, null, msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        val baseUrl = currentState.listenAddress.trimEnd('/')
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        try {
            val startMs = System.currentTimeMillis()
            val healthReq = Request.Builder().url("$baseUrl/healthz").get().build()
            client.newCall(healthReq).execute().use { resp ->
                if (resp.code != 200) {
                    return@withContext Result.failure(IllegalStateException("/healthz 返回异常状态码 ${resp.code}"))
                }
                val parsed = LocalBackendJson.decodeFromString<HealthResponse>(resp.body?.string().orEmpty())
                if (parsed.status != "ok") {
                    return@withContext Result.failure(IllegalStateException("/healthz 状态字段异常: ${parsed.status}"))
                }
            }

            val unauthReq = Request.Builder().url("$baseUrl/api/v1/status").get().build()
            client.newCall(unauthReq).execute().use { resp ->
                if (resp.code != 401) {
                    return@withContext Result.failure(IllegalStateException("未鉴权访问 /api/v1/status 应返回 401，实际为 ${resp.code}"))
                }
            }

            val authReq = Request.Builder()
                .url("$baseUrl/api/v1/status")
                .header("Authorization", "Bearer ${validated.apiKey}")
                .get()
                .build()
            val status = client.newCall(authReq).execute().use { resp ->
                if (resp.code != 200) {
                    return@withContext Result.failure(IllegalStateException("鉴权访问 /api/v1/status 返回异常状态码 ${resp.code}"))
                }
                LocalBackendJson.decodeFromString<ServiceStatus>(resp.body?.string().orEmpty())
            }

            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            val summary = buildString {
                append("自检通过 (${elapsed}ms)：")
                append("品牌=${validated.resolvedBrand.asWire()}，")
                append("车辆=${if (status.vehicleConfigured) "已就绪" else "未配置"}，")
                append("车控=${if (validated.isControlConfigured) "已启用" else "未启用"}，")
                append("PIN=${if (validated.isPinConfigured) "已配置" else "未配置"}，")
                append("缓存换电站=${currentState.cachedStationCount}")
            }
            logHub.append("INFO", "TEST", "/api/v1/status", 200, elapsed, summary)
            Result.success(summary)
        } catch (e: Throwable) {
            val msg = "自检失败: ${e.message ?: e::class.java.simpleName}"
            logHub.append("ERROR", "TEST", "/api/v1/status", null, null, msg)
            Result.failure(IllegalStateException(msg, e))
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private suspend fun startLocked(
        config: LocalBackendConfig,
        filesDir: File,
        onTokenRefreshed: suspend (String) -> Unit
    ): Result<Unit> {
        stopLocked(logStop = false)

        val validated = LocalBackendConfig.validate(config).getOrElse { err ->
            val listenAddress = "http://127.0.0.1:${config.listenPort.coerceIn(1024, 65535)}"
            _runtimeState.value = ServerRuntimeState(
                running = false,
                listenAddress = listenAddress,
                brand = config.resolvedBrand.asWire(),
                vehicleConfigured = config.isVehicleConfigured,
                controlEnabled = config.isControlConfigured,
                pinEnabled = config.isPinConfigured,
                cachedStationCount = stateStore?.stationCount() ?: 0,
                lastError = err.message,
                startedAt = null
            )
            logHub.append("ERROR", "SERVER", "/healthz", null, null, "配置校验失败: ${err.message}")
            return Result.failure(err)
        }

        val tokenRef = AtomicReference(validated.normalizedBearerToken)
        val store = LocalStateStore(stateDir = filesDir)
        val hub = SseEventHub()
        val listenAddress = "http://127.0.0.1:${validated.listenPort}"

        var bundle: UpstreamClientBundle? = null
        var engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
        try {
            bundle = UpstreamClientBundle(
                config = validated,
                tokenProvider = { tokenRef.get() },
                onTokenUpdated = loginTokenUpdater(tokenRef, onTokenRefreshed) { normalized ->
                    _runtimeState.update { state ->
                        state.copy(vehicleConfigured = hasLiveVehicle(validated, normalized))
                    }
                }
            )
            val runtime = LocalServerRuntime(
                config = validated,
                bundle = bundle,
                tokenProvider = { tokenRef.get() },
                stateStore = store,
                sseHub = hub,
                logHub = logHub
            )
            engine = embeddedServer(
                CIO,
                port = validated.listenPort,
                host = "127.0.0.1"
            ) {
                configureLocalHttpServer(runtime)
            }
            withContext(Dispatchers.IO) {
                engine.start(wait = false)
            }

            serverEngine = engine
            upstreamBundle = bundle
            stateStore = store
            sseHub = hub
            stationCountObserverJob = controllerScope.launch {
                store.cachedStationCount.collect { count ->
                    _runtimeState.update { it.copy(cachedStationCount = count) }
                }
            }

            _runtimeState.value = ServerRuntimeState(
                running = true,
                listenAddress = listenAddress,
                brand = validated.resolvedBrand.asWire(),
                vehicleConfigured = hasLiveVehicle(validated, tokenRef.get()),
                controlEnabled = bundle.controlClient != null,
                pinEnabled = validated.isPinConfigured,
                cachedStationCount = store.stationCount(),
                lastError = null,
                startedAt = Instant.now().toString()
            )
            logHub.append(
                level = "INFO",
                method = "SERVER",
                path = "/healthz",
                statusCode = 200,
                durationMs = null,
                summary = "本地服务已启动 ($listenAddress, ${validated.resolvedBrand.asWire()})"
            )
            return Result.success(Unit)
        } catch (e: Throwable) {
            runCatching { hub.closeAll() }
            runCatching { withContext(Dispatchers.IO) { engine?.stop(100, 500) } }
            runCatching { bundle?.close() }
            val errMsg = e.message ?: e::class.java.simpleName
            _runtimeState.value = ServerRuntimeState(
                running = false,
                listenAddress = listenAddress,
                brand = validated.resolvedBrand.asWire(),
                vehicleConfigured = hasLiveVehicle(validated, tokenRef.get()),
                controlEnabled = validated.isControlConfigured,
                pinEnabled = validated.isPinConfigured,
                cachedStationCount = store.stationCount(),
                lastError = errMsg,
                startedAt = null
            )
            logHub.append("ERROR", "SERVER", "/healthz", null, null, "服务启动失败: $errMsg")
            return Result.failure(e)
        }
    }

    private suspend fun stopLocked(logStop: Boolean) {
        val hadRunning = serverEngine != null
        stationCountObserverJob?.cancel()
        stationCountObserverJob = null

        runCatching { sseHub?.closeAll() }
        val engineToStop = serverEngine
        serverEngine = null
        if (engineToStop != null) {
            runCatching {
                withContext(Dispatchers.IO) {
                    engineToStop.stop(250L, 1500L)
                }
            }
        }
        val bundleToClose = upstreamBundle
        upstreamBundle = null
        runCatching { bundleToClose?.close() }
        sseHub = null

        _runtimeState.update { state ->
            state.copy(
                running = false,
                startedAt = null
            )
        }
        if (logStop && hadRunning) {
            logHub.append("INFO", "SERVER", "/healthz", null, null, "本地服务已停止")
        }
    }

    private fun hasLiveVehicle(config: LocalBackendConfig, bearerToken: String): Boolean {
        val saltOk = config.resolvedBrand == Brand.NIO || config.signingSalt.trim().isNotEmpty()
        return bearerToken.trim().isNotEmpty() &&
            config.vehicleId.trim().isNotEmpty() &&
            config.deviceId.trim().isNotEmpty() &&
            config.effectiveAppId.isNotEmpty() &&
            saltOk
    }
}
