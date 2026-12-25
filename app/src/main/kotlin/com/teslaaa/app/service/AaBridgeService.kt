package com.teslaaa.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.teslaaa.aap.crypto.HeadUnitCertProvider
import com.teslaaa.aap.model.BridgeVideoConfig
import com.teslaaa.aap.model.NightModeSetting
import com.teslaaa.aap.session.AapSessionStateMachine
import com.teslaaa.app.R
import com.teslaaa.app.config.BridgePreferences
import com.teslaaa.app.ui.MainActivity
import com.teslaaa.media.StreamBroadcaster
import com.teslaaa.web.EmbeddedWebServer
import com.teslaaa.web.WebServerBridgeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class AaBridgeService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var preferences: BridgePreferences
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var broadcaster: StreamBroadcaster? = null
    private var webServer: EmbeddedWebServer? = null
    private var aapSession: AapSessionStateMachine? = null

    @Volatile
    private var currentConfig: BridgeVideoConfig = BridgeVideoConfig()

    private val webStateFlow = MutableStateFlow(WebServerBridgeState())

    @Volatile
    private var started = false

    override fun onCreate() {
        super.onCreate()
        preferences = BridgePreferences(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridge()
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                startForegroundWithNotification("Starting TeslaAABridge...")
                if (!started) {
                    started = true
                    startBridge()
                }
            }
        }
        return START_STICKY
    }

    private fun startBridge() {
        acquireLocks()

        // Bind 198.18.0.1/32 via local VPN service (no default route).
        val vpnIntent = Intent(this, LocalAddressVpnService::class.java).apply {
            action = LocalAddressVpnService.ACTION_START
        }
        startService(vpnIntent)

        val pipe = StreamBroadcaster(
            onKeyframeRequested = {
                serviceScope.launch {
                    aapSession?.requestKeyframe(force = false)
                }
            },
        )
        broadcaster = pipe

        val session = AapSessionStateMachine(
            sslContextProvider = {
                resources.openRawResource(R.raw.hu_cert).use { cert ->
                    resources.openRawResource(R.raw.hu_key).use { key ->
                        HeadUnitCertProvider.createClientSslContext(cert, key)
                    }
                }
            },
            videoConfigProvider = { currentConfig },
            isNightModeProvider = { resolveNightMode(currentConfig.nightMode) },
            onVideoFrame = { annexB, timestampUs ->
                pipe.onAnnexBData(annexB, timestampUs)
            },
            onLogEvent = { line ->
                Log.i(TAG, "[AAP] $line")
            },
        )
        aapSession = session

        val server = EmbeddedWebServer(
            host = EmbeddedWebServer.DEFAULT_HOST,
            port = EmbeddedWebServer.DEFAULT_PORT,
            broadcaster = pipe,
            bridgeStateProvider = { webStateFlow.value },
            bridgeStateFlow = webStateFlow,
            onTouch = { touch -> session.sendTouch(touch) },
            onKey = { key -> session.sendVirtualKey(key) },
            onRequestKeyframe = { session.requestKeyframe(force = false) },
            defaultWidthProvider = { currentConfig.resolution.width },
            defaultHeightProvider = { currentConfig.resolution.height },
            onClientEvent = { ev ->
                Log.i(TAG, "[WEB] $ev")
                BridgeRuntimeState.appendNetLog(ev)
            },
        )
        webServer = server

        runCatching { server.start() }
            .onFailure { Log.e(TAG, "Failed to start Ktor web server", it) }

        BridgeRuntimeState.update {
            it.copy(
                bridgeRunning = true,
                webServerActive = server.isRunning,
                webPort = EmbeddedWebServer.DEFAULT_PORT,
            )
        }

        // Observe preference changes (live night mode updates).
        serviceScope.launch {
            preferences.configFlow.collect { cfg ->
                val nightChanged = cfg.nightMode != currentConfig.nightMode
                currentConfig = cfg
                if (nightChanged) {
                    session.updateNightMode(resolveNightMode(cfg.nightMode))
                }
            }
        }

        serviceScope.launch {
            session.status.collect { status ->
                val wsState = WebServerBridgeState(
                    state = status.state.name,
                    aaConnected = status.isConnected,
                )
                webStateFlow.value = wsState
                BridgeRuntimeState.update {
                    it.copy(
                        aaState = status.state,
                        aaDetail = status.detail,
                        aaLastError = status.lastError,
                        phoneName = status.phoneName,
                        framesReceived = status.framesReceived,
                        eventLog = status.eventLog,
                    )
                }
                updateNotification("AA: ${status.state.name} • http://198.18.0.1:8080")
            }
        }

        serviceScope.launch {
            pipe.stats.collect { stats ->
                BridgeRuntimeState.update {
                    it.copy(
                        clients = stats.clients,
                        fps = stats.fps,
                        droppedFrames = stats.droppedFrames,
                        codec = stats.codec,
                    )
                }
            }
        }

        session.start(serviceScope)
    }

    private fun stopBridge() {
        if (!started) return
        started = false

        val session = aapSession
        aapSession = null
        runBlocking {
            session?.stop()
        }

        webServer?.stop()
        webServer = null
        broadcaster = null

        val vpnStop = Intent(this, LocalAddressVpnService::class.java).apply {
            action = LocalAddressVpnService.ACTION_STOP
        }
        startService(vpnStop)

        releaseLocks()
        BridgeRuntimeState.update {
            it.copy(
                bridgeRunning = false,
                webServerActive = false,
                clients = 0,
                fps = 0.0,
            )
        }
    }

    private fun resolveNightMode(setting: NightModeSetting): Boolean = when (setting) {
        NightModeSetting.DAY -> false
        NightModeSetting.NIGHT -> true
        NightModeSetting.AUTO -> {
            val uiMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            uiMode == Configuration.UI_MODE_NIGHT_YES
        }
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:WakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(wifiMode, "$TAG:WifiLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AaBridgeService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun startForegroundWithNotification(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopBridge()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AaBridgeService"
        private const val CHANNEL_ID = "tesla_aa_bridge_channel"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.teslaaa.app.bridge.START"
        const val ACTION_STOP = "com.teslaaa.app.bridge.STOP"
    }
}
