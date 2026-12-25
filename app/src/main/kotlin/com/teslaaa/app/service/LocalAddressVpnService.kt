package com.teslaaa.app.service

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log

/**
 * Exposes `3.3.3.3/32` to hotspot clients (such as Tesla MCU2's browser) without root
 * and without redirecting internet traffic (`0.0.0.0/0` is NEVER added).
 *
 * On Android 12–16, `netd` applies active-VPN isolation rules to the current active
 * TUN interface, which blocks hotspot (`swlan0`) packets from reaching `3.3.3.3`.
 *
 * To bypass that active-VPN isolation cleanly using public `VpnService.Builder` APIs:
 * 1. Establish `tun0` with `3.3.3.3/32` (+ matching `/32` route, bypass allowed) and
 *    retain both the original FD and a `dup()` copy so the kernel keeps `3.3.3.3` alive.
 * 2. Immediately establish a second dummy TUN (`192.168.229.229/32`), transferring the
 *    active-VPN slot (and its isolation rules) to the dummy TUN while `3.3.3.3` remains
 *    bound in the kernel `local` table and reachable from `swlan0`.
 */
class LocalAddressVpnService : VpnService() {
    private var addressPfd: ParcelFileDescriptor? = null
    private var addressPfdDup: ParcelFileDescriptor? = null
    private var compatPfd: ParcelFileDescriptor? = null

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
        if (addressPfd != null && compatPfd != null) {
            BridgeRuntimeState.setVpnActive(true)
            return
        }
        tearDown()
        try {
            val primary = buildHostTun(
                sessionName = "TeslaAABridge",
                address = LOCAL_ADDRESS,
            ).establish()
            if (primary == null) {
                Log.w(TAG, "VpnService.Builder.establish() returned null (consent missing?)")
                BridgeRuntimeState.setVpnActive(false)
                return
            }
            val primaryDup = primary.dup()
            addressPfd = primary
            addressPfdDup = primaryDup

            // Hand off the active VPN slot to a dummy private-IP TUN so Android netd
            // removes active-VPN isolation from the 3.3.3.3 interface while keeping
            // 3.3.3.3 bound via the retained FDs.
            val compat = buildHostTun(
                sessionName = "TeslaAABridge-Compat",
                address = COMPAT_ADDRESS,
            ).establish()
            if (compat == null) {
                Log.w(TAG, "Compat TUN establish() returned null; rolling back")
                tearDown()
                return
            }
            compatPfd = compat

            BridgeRuntimeState.setVpnActive(true)
            val ifaces = collectIpv4Interfaces()
            BridgeRuntimeState.appendNetLog("VPN up (dual-tun): $ifaces")
            Log.i(TAG, "Established dual-TUN local address $LOCAL_ADDRESS/32; ifaces=$ifaces")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to establish local VPN address", e)
            BridgeRuntimeState.appendNetLog("VPN err: ${e.message}")
            tearDown()
        }
    }

    private fun buildHostTun(sessionName: String, address: String): Builder {
        val builder = Builder()
            .setSession(sessionName)
            .setMtu(1500)
            .setMetered(false)
            .allowBypass()
            .allowFamily(OsConstants.AF_INET)
            .allowFamily(OsConstants.AF_INET6)
            .addAddress(address, 32)
            .addRoute(address, 32)
        // Exclude our own app so Ktor's listening/reply sockets always route directly
        // back over the hotspot interface.
        runCatching { builder.addDisallowedApplication(packageName) }
        return builder
    }

    private fun collectIpv4Interfaces(): String = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()
            ?.toList()
            ?.filter { !it.isLoopback }
            ?.mapNotNull { iface ->
                val v4 = iface.inetAddresses.toList()
                    .filterIsInstance<java.net.Inet4Address>()
                    .map { it.hostAddress }
                if (v4.isEmpty()) null else "${iface.name}(${if (iface.isUp) "U" else "D"})=${v4.joinToString(",")}"
            }
            ?.joinToString(" ")
            ?.ifBlank { "none" }
            ?: "none"
    }.getOrDefault("err")

    private fun tearDown() {
        runCatching { compatPfd?.close() }
        runCatching { addressPfdDup?.close() }
        runCatching { addressPfd?.close() }
        compatPfd = null
        addressPfdDup = null
        addressPfd = null
        BridgeRuntimeState.setVpnActive(false)
        Log.i(TAG, "Local VPN interfaces released")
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
        private const val COMPAT_ADDRESS = "192.168.229.229"
        const val ACTION_START = "com.teslaaa.app.vpn.START"
        const val ACTION_STOP = "com.teslaaa.app.vpn.STOP"
    }
}
