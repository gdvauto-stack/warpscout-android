package io.github.openwarpkit.warpscout.vpn

import android.app.Service
import android.content.Intent
import android.os.IBinder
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
        const val ACTION_STATE_CHANGED = "io.github.openwarpkit.warpscout.vpn.ACTION_STATE_CHANGED"
        const val EXTRA_CONFIG = "config"
        const val EXTRA_STATE = "state"
        const val EXTRA_ERROR = "error"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val backend: GoBackend by lazy { GoBackend(applicationContext) }

    private val tunnel = object : Tunnel {
        override fun getName(): String = "AutoVpnTunnel"
        override fun onStateChange(newState: Tunnel.State) {
            sendBroadcast(Intent(ACTION_STATE_CHANGED).apply {
                setPackage(packageName)
                putExtra(EXTRA_STATE, newState.name)
            })
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val cfgText = intent.getStringExtra(EXTRA_CONFIG) ?: return START_NOT_STICKY
                executor.execute {
                    try {
                        val cfg = Config.parse(BufferedReader(StringReader(cfgText)))
                        if (backend.getState(tunnel) == Tunnel.State.UP) {
                            backend.setState(tunnel, Tunnel.State.DOWN, null)
                        }
                        backend.setState(tunnel, Tunnel.State.UP, cfg)
                        sendBroadcast(Intent(ACTION_STATE_CHANGED).apply {
                            setPackage(packageName)
                            putExtra(EXTRA_STATE, "UP")
                        })
                    } catch (t: Throwable) {
                        sendBroadcast(Intent(ACTION_STATE_CHANGED).apply {
                            setPackage(packageName)
                            putExtra(EXTRA_STATE, "ERROR")
                            putExtra(EXTRA_ERROR, "${t.javaClass.simpleName}: ${t.message ?: t.cause?.message ?: "Ошибка запуска"}")
                        })
                    }
                }
            }
            ACTION_DISCONNECT -> {
                executor.execute {
                    runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
                    sendBroadcast(Intent(ACTION_STATE_CHANGED).apply {
                        setPackage(packageName)
                        putExtra(EXTRA_STATE, "DOWN")
                    })
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }
}
