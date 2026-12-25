package com.teslaaa.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.teslaaa.aap.model.BridgeVideoConfig
import com.teslaaa.aap.model.NightModeSetting
import com.teslaaa.aap.model.VideoResolutionProfile
import com.teslaaa.app.service.BridgeRuntimeSnapshot

@Composable
fun DashboardScreen(
    snapshot: BridgeRuntimeSnapshot,
    config: BridgeVideoConfig,
    onToggleBridge: () -> Unit,
    onOpenPreview: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onSelectResolution: (VideoResolutionProfile) -> Unit,
    onSelectDpi: (Int) -> Unit,
    onSelectNightMode: (NightModeSetting) -> Unit,
    onToggleMediaAudioSink: (Boolean) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "TeslaAABridge",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Model Y (MCU2) Android Auto Web Bridge",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Access URL banner
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                ),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Tesla Browser URL",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        text = "http://${snapshot.vpnAddress}:${snapshot.webPort}",
                        style = MaterialTheme.typography.titleLarge,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Domain alias: http://${snapshot.vpnAddress}.nip.io:${snapshot.webPort}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        text = "Audio stays on vehicle Bluetooth (A2DP/HFP). Video <video> is muted.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            // Primary Start / Stop CTA
            Button(
                onClick = onToggleBridge,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                colors = if (snapshot.bridgeRunning) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(
                    text = if (snapshot.bridgeRunning) "Stop Bridge" else "Start Bridge",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            // 4 live status cards (2x2 grid)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                StatusCard(
                    modifier = Modifier.weight(1f),
                    title = "VPN",
                    value = if (snapshot.vpnActive) snapshot.vpnAddress else "OFF",
                    ok = snapshot.vpnActive,
                    subtitle = "No default route",
                )
                StatusCard(
                    modifier = Modifier.weight(1f),
                    title = "AA Server",
                    value = snapshot.aaState.name,
                    ok = snapshot.aaState.name == "STREAMING",
                    subtitle = "127.0.0.1:5277",
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                StatusCard(
                    modifier = Modifier.weight(1f),
                    title = "Web Server",
                    value = if (snapshot.webServerActive) ":${snapshot.webPort}" else "OFF",
                    ok = snapshot.webServerActive,
                    subtitle = "Ktor CIO",
                )
                StatusCard(
                    modifier = Modifier.weight(1f),
                    title = "Clients / FPS",
                    value = "${snapshot.clients} / ${"%.1f".format(snapshot.fps)}",
                    ok = snapshot.clients > 0 && snapshot.fps > 1.0,
                    subtitle = "Dropped: ${snapshot.droppedFrames}",
                )
            }

            if (snapshot.aaDetail.isNotBlank() || snapshot.aaLastError != null) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "Status Detail",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = snapshot.aaDetail,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        snapshot.aaLastError?.takeIf { it != snapshot.aaDetail }?.let { err ->
                            Text(
                                text = "Last error: $err",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        snapshot.codec?.let { codec ->
                            Text(
                                text = "Codec: $codec • Frames: ${snapshot.framesReceived}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if (snapshot.netLog.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "Network / Web Log",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = snapshot.netLog.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            if (snapshot.eventLog.isNotEmpty()) {
                val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Protocol Log (latest ${snapshot.eventLog.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedButton(
                                onClick = {
                                    val combined = (snapshot.netLog + snapshot.eventLog).joinToString("\n")
                                    clipboard.setText(
                                        androidx.compose.ui.text.AnnotatedString(combined),
                                    )
                                },
                            ) {
                                Text("Copy Log")
                            }
                        }
                        Text(
                            text = snapshot.eventLog.takeLast(12).joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            // Actions row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onOpenPreview,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Local Preview")
                }
                OutlinedButton(
                    onClick = onRequestBatteryExemption,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Battery Excl.")
                }
            }

            // Settings panel
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Video & Display Settings",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )

                    Text("Resolution", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        VideoResolutionProfile.entries.forEach { profile ->
                            FilterChip(
                                selected = config.resolution == profile,
                                onClick = { onSelectResolution(profile) },
                                label = { Text(if (profile == VideoResolutionProfile.HD_720P) "720p" else "480p") },
                            )
                        }
                    }

                    Text("DPI", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(140, 160, 180).forEach { dpi ->
                            FilterChip(
                                selected = config.dpi == dpi,
                                onClick = { onSelectDpi(dpi) },
                                label = { Text(dpi.toString()) },
                            )
                        }
                    }

                    Text("Night Mode", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NightModeSetting.entries.forEach { mode ->
                            FilterChip(
                                selected = config.nightMode == mode,
                                onClick = { onSelectNightMode(mode) },
                                label = { Text(mode.label) },
                            )
                        }
                    }

                    Text("Media Audio Sink (Compat — turn OFF for BT music)", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = config.includeMediaAudioSink,
                            onClick = { onToggleMediaAudioSink(true) },
                            label = { Text("ON (Compat)") },
                        )
                        FilterChip(
                            selected = !config.includeMediaAudioSink,
                            onClick = { onToggleMediaAudioSink(false) },
                            label = { Text("OFF (BT Audio)") },
                        )
                    }

                    Text(
                        text = "Restart bridge after changing Resolution, DPI, or Media Audio Sink.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun StatusCard(
    modifier: Modifier = Modifier,
    title: String,
    value: String,
    ok: Boolean,
    subtitle: String,
) {
    Card(modifier = modifier) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = if (ok) Color(0xFF16A34A) else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
