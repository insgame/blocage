package com.example.gardefou

import android.app.admin.DeviceAdminReceiver
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat

/** Une fois actif, empêche la désinstallation de l'app tant qu'il n'est pas désactivé dans les Réglages. */
class AdminReceiver : DeviceAdminReceiver()

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED &&
            Store(context).vpn && VpnService.prepare(context) == null
        ) {
            ContextCompat.startForegroundService(context, Intent(context, DnsVpnService::class.java))
        }
    }
}
