package com.teslaaa.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.teslaaa.aap.model.BridgeVideoConfig
import com.teslaaa.app.config.BridgePreferences
import com.teslaaa.app.service.AaBridgeService
import com.teslaaa.app.service.BridgeRuntimeState
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var preferences: BridgePreferences

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Best-effort; service still runs even if user declines. */ }

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            launchBridgeService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferences = BridgePreferences(applicationContext)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            val snapshot by BridgeRuntimeState.state.collectAsState()
            val config by preferences.configFlow.collectAsState(initial = BridgeVideoConfig())

            MaterialTheme(colorScheme = darkColorScheme()) {
                DashboardScreen(
                    snapshot = snapshot,
                    config = config,
                    onToggleBridge = {
                        if (snapshot.bridgeRunning) {
                            stopBridgeService()
                        } else {
                            ensureVpnAndStart()
                        }
                    },
                    onOpenPreview = {
                        startActivity(Intent(this, LocalPreviewActivity::class.java))
                    },
                    onRequestBatteryExemption = { requestBatteryOptimizationExemption() },
                    onSelectResolution = { res ->
                        lifecycleScope.launch { preferences.setResolution(res) }
                    },
                    onSelectDpi = { dpi ->
                        lifecycleScope.launch { preferences.setDpi(dpi) }
                    },
                    onSelectNightMode = { mode ->
                        lifecycleScope.launch { preferences.setNightMode(mode) }
                    },
                    onToggleMediaAudioSink = { enabled ->
                        lifecycleScope.launch { preferences.setIncludeMediaAudioSink(enabled) }
                    },
                )
            }
        }
    }

    private fun ensureVpnAndStart() {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnConsentLauncher.launch(prepareIntent)
        } else {
            launchBridgeService()
        }
    }

    private fun launchBridgeService() {
        val intent = Intent(this, AaBridgeService::class.java).apply {
            action = AaBridgeService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopBridgeService() {
        val intent = Intent(this, AaBridgeService::class.java).apply {
            action = AaBridgeService.ACTION_STOP
        }
        startService(intent)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }
    }
}
