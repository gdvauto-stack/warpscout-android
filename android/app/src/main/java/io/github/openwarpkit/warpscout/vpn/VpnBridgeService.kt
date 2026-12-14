package io.github.openwarpkit.warpscout.vpn

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import io.github.openwarpkit.warpscout.MainActivity
import io.github.openwarpkit.warpscout.R
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.config.Config
import java.io.BufferedReader
import java.io.StringReader
import java.util.concurrent.Executors

class VpnBridgeService : Service() {
    companion object {
        const val ACTION_CONNECT = "io.github.openwarpkit.warpscout.vpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "io.github.openwarpkit.warpscout.vpn.ACTION_DISCONNECT"
        const val ACTION_RESTORE = "io.github.openwarpkit.warpscout.vpn.ACTION_RESTORE"
        const val ACTION_STATE_CHANGED = "io.github.openwarpkit.warpscout.vpn.ACTION_STATE_CHANGED"
        const val EXTRA_CONFIG = "config"
        const val EXTRA_STATE = "state"
        const val EXTRA_ERROR = "error"

        private const val CHANNEL_ID = "vpn_tunnel_persistent"
        private const val NOTIFICATION_ID = 2001
        private const val PREFS_VPN_PROC = "vpn_process_state"
        private const val KEY_SHOULD_RUN = "should_run"
        private const val KEY_ACTIVE_CONFIG = "active_config"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val backend: GoBackend by lazy { GoBackend(applicationContext) }
    private val vpnPrefs by lazy { getSharedPreferences(PREFS_VPN_PROC, Context.MODE_PRIVATE) }

    private val tunnel = object : Tunnel {
        override fun getName(): String = "AutoVpnTunnel"
        override fun onStateChange(newState: Tunnel.State) {
            sendStateBroadcast(newState.name)
            if (newState == Tunnel.State.UP) {
                promoteToForeground("VPN подключен и защищён")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action != ACTION_DISCONNECT) {
            promoteToForeground("Поддержание VPN-соединения...")
        }

        when (action) {
            ACTION_CONNECT -> {
                val cfgText = intent.getStringExtra(EXTRA_CONFIG)
                if (cfgText.isNullOrBlank()) {
                    if (!vpnPrefs.getBoolean(KEY_SHOULD_RUN, false)) stopForegroundAndSelf()
                    return START_NOT_STICKY
                }
                vpnPrefs.edit()
                    .putBoolean(KEY_SHOULD_RUN, true)
                    .putString(KEY_ACTIVE_CONFIG, cfgText)
                    .commit()
                connectInternal(cfgText)
            }
            ACTION_RESTORE, null -> {
                val shouldRun = vpnPrefs.getBoolean(KEY_SHOULD_RUN, false)
                val savedCfg = vpnPrefs.getString(KEY_ACTIVE_CONFIG, null)
                if (shouldRun && !savedCfg.isNullOrBlank()) {
                    connectInternal(savedCfg)
                } else {
                    stopForegroundAndSelf()
                    return START_NOT_STICKY
                }
            }
            ACTION_DISCONNECT -> {
                vpnPrefs.edit().putBoolean(KEY_SHOULD_RUN, false).commit()
                executor.execute {
                    runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
                    sendStateBroadcast("DOWN")
                    stopForegroundAndSelf()
                }
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (vpnPrefs.getBoolean(KEY_SHOULD_RUN, false)) {
            val restartIntent = Intent(applicationContext, VpnBridgeService::class.java).apply {
                action = ACTION_RESTORE
            }
            val pi = PendingIntent.getService(
                applicationContext,
                2002,
                restartIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1000L, pi)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun connectInternal(cfgText: String) {
        executor.execute {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:VpnConnectLock").apply {
                setReferenceCounted(false)
                acquire(20_000L)
            }
            try {
                val cfg = Config.parse(BufferedReader(StringReader(cfgText)))
                if (backend.getState(tunnel) == Tunnel.State.UP) {
                    backend.setState(tunnel, Tunnel.State.DOWN, null)
                }
                backend.setState(tunnel, Tunnel.State.UP, cfg)
                promoteToForeground("VPN подключен")
                sendStateBroadcast("UP")
            } catch (t: Throwable) {
                sendStateBroadcast(
                    state = "ERROR",
                    error = "${t.javaClass.simpleName}: ${t.message ?: t.cause?.message ?: "Ошибка запуска"}"
                )
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private fun sendStateBroadcast(state: String, error: String? = null) {
        sendBroadcast(Intent(ACTION_STATE_CHANGED).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            if (error != null) putExtra(EXTRA_ERROR, error)
        })
    }

    private fun promoteToForeground(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundAndSelf() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(statusText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VpnBridgeService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_status)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent)
            .addAction(0, "Отключить", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Состояние VPN-туннеля",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Постоянное уведомление для защиты VPN от выгрузки системой"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}
