package com.shuto.happyvalley.niolocalbackend.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.shuto.happyvalley.niolocalbackend.LocalBackendApp
import com.shuto.happyvalley.niolocalbackend.MainActivity
import com.shuto.happyvalley.niolocalbackend.R
import com.shuto.happyvalley.niolocalbackend.server.LocalBackendController
import com.shuto.happyvalley.niolocalbackend.server.ServerRuntimeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class LocalBackendService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lifecycleJob: Job? = null
    private var observerJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel(this)
        val action = intent?.action ?: ACTION_START

        if (action == ACTION_STOP) {
            lifecycleJob?.cancel()
            observerJob?.cancel()
            lifecycleJob = serviceScope.launch {
                LocalBackendController.stop()
                ServiceCompat.stopForeground(
                    this@LocalBackendService,
                    ServiceCompat.STOP_FOREGROUND_REMOVE
                )
                stopSelf()
            }
            return START_NOT_STICKY
        }

        val initialState = LocalBackendController.runtimeState.value
        promoteForeground(
            buildNotification(
                listenAddress = initialState.listenAddress,
                subtitle = "正在启动本地网关 ${initialState.listenAddress}…"
            )
        )

        lifecycleJob?.cancel()
        observerJob?.cancel()
        lifecycleJob = serviceScope.launch {
            val app = application as LocalBackendApp
            val store = app.configStore
            val config = store.currentConfig()
            val listenAddress = "http://127.0.0.1:${config.listenPort}"
            updateNotificationIfPermitted(
                buildNotification(
                    listenAddress = listenAddress,
                    subtitle = "正在启动 $listenAddress…"
                )
            )

            val onTokenRefreshed: suspend (String) -> Unit = { newToken ->
                runCatching { store.updateBearerToken(newToken) }
            }
            val result = if (action == ACTION_RESTART) {
                LocalBackendController.restart(config, filesDir, onTokenRefreshed)
            } else {
                LocalBackendController.start(config, filesDir, onTokenRefreshed)
            }

            if (result.isFailure) {
                ServiceCompat.stopForeground(
                    this@LocalBackendService,
                    ServiceCompat.STOP_FOREGROUND_REMOVE
                )
                stopSelf()
                return@launch
            }

            observeRuntimeState()
        }

        return START_STICKY
    }

    override fun onDestroy() {
        observerJob?.cancel()
        lifecycleJob?.cancel()
        serviceScope.cancel()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            LocalBackendController.stop()
        }
        super.onDestroy()
    }

    private fun observeRuntimeState() {
        observerJob?.cancel()
        observerJob = serviceScope.launch {
            LocalBackendController.runtimeState.collect { state ->
                if (state.running) {
                    updateNotificationIfPermitted(buildRunningNotification(state))
                }
            }
        }
    }

    private fun promoteForeground(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun updateNotificationIfPermitted(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun buildRunningNotification(state: ServerRuntimeState): Notification {
        val brandText = if (state.brand.equals("nio", ignoreCase = true)) "蔚来 NIO" else "乐道 ONVO"
        val vehicleText = if (state.vehicleConfigured) "车辆已就绪" else "待配置车辆"
        val controlText = if (state.controlEnabled) " · 车控已启用" else ""
        return buildNotification(
            listenAddress = state.listenAddress,
            subtitle = "${state.listenAddress} · $brandText · $vehicleText$controlText"
        )
    }

    private fun buildNotification(listenAddress: String, subtitle: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            REQ_STOP_SERVICE,
            Intent(this, LocalBackendService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_server)
            .setContentTitle("本地后端运行中 · $listenAddress")
            .setContentText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.notification_action_stop), stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "local_backend_server"
        const val NOTIFICATION_ID = 5201

        const val ACTION_START = "com.shuto.happyvalley.niolocalbackend.action.START"
        const val ACTION_RESTART = "com.shuto.happyvalley.niolocalbackend.action.RESTART"
        const val ACTION_STOP = "com.shuto.happyvalley.niolocalbackend.action.STOP"

        private const val REQ_OPEN_APP = 2001
        private const val REQ_STOP_SERVICE = 2002

        fun start(context: Context) {
            val intent = Intent(context, LocalBackendService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun restart(context: Context) {
            val intent = Intent(context, LocalBackendService::class.java).setAction(ACTION_RESTART)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LocalBackendService::class.java))
        }

        fun ensureNotificationChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_server_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notification_channel_server_desc)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }
    }
}
