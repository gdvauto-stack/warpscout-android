package io.github.openwarpkit.warpscout.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat

class VpnBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (VpnService.prepare(context) != null) return

        val serviceIntent = Intent(context, VpnBridgeService::class.java).apply {
            this.action = VpnBridgeService.ACTION_RESTORE
        }
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }
    }
}
