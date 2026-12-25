package com.teslaaa.app.service

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * Binds `198.18.0.1/32` on a local TUN interface WITHOUT adding any route (`0.0.0.0/0`
 * is NEVER added), allowing Tesla MCU2's browser to reach the phone's embedded Ktor
 * server while leaving all internet/cellular traffic untouched.
 */
class LocalAddressVpnService : VpnService() {
    private var vpnInterface: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                tearDown()
                stopSelf()
            }

            else -> establishLocalAddress()
        }
        return START_NOT_STICKY
    }

    private fun establishLocalAddress() {
        if (vpnInterface != null) {
            BridgeRuntimeState.setVpnActive(true)
            return
        }
        try {
            val builder = Builder()
                .setSession("TeslaAABridge")
                .setMtu(1500)
                .setMetered(false)
                .allowBypass()
                .addAddress(LOCAL_ADDRESS, 32)
                .addAddress(FALLBACK_ADDRESS, 32)
            // Exclude our own app so Ktor's listening/reply sockets bypass VPN uidrange
            // rules and reply directly over the hotspot interface (swlan0/wlan2).
            runCatching { builder.addDisallowedApplication(packageName) }
            // IMPORTANT: Do NOT call addRoute("0.0.0.0", 0).
            val pfd = builder.establish()
            if (pfd != null) {
                vpnInterface = pfd
                BridgeRuntimeState.setVpnActive(true)
                val ifaces = collectIpv4Interfaces()
                BridgeRuntimeState.appendNetLog("VPN up: $ifaces")
                Log.i(TAG, "Established local VPN address $LOCAL_ADDRESS/32; ifaces=$ifaces")
            } else {
                Log.w(TAG, "VpnService.Builder.establish() returned null (consent missing?)")
                BridgeRuntimeState.setVpnActive(false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to establish local VPN address", e)
            BridgeRuntimeState.setVpnActive(false)
        }
    }

    private fun collectIpv4Interfaces(): String = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()
            ?.toList()
            ?.filter { it.isUp && !it.isLoopback }
            ?.mapNotNull { iface ->
                val v4 = iface.inetAddresses.toList()
                    .filterIsInstance<java.net.Inet4Address>()
                    .map { it.hostAddress }
                if (v4.isEmpty()) null else "${iface.name}=${v4.joinToString(",")}"
            }
            ?.joinToString(" ")
            ?.ifBlank { "none" }
            ?: "none"
    }.getOrDefault("err")

    private fun tearDown() {
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        BridgeRuntimeState.setVpnActive(false)
        Log.i(TAG, "Local VPN address released")
    }

    override fun onRevoke() {
        tearDown()
        super.onRevoke()
    }

    override fun onDestroy() {
        tearDown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LocalAddressVpn"
        const val LOCAL_ADDRESS = "3.3.3.3"
        const val FALLBACK_ADDRESS = "198.18.0.1"
        const val ACTION_START = "com.teslaaa.app.vpn.START"
        const val ACTION_STOP = "com.teslaaa.app.vpn.STOP"
    }
}
