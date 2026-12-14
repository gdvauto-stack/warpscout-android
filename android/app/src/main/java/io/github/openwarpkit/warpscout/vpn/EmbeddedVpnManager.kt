package io.github.openwarpkit.warpscout.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.amnezia.awg.backend.Tunnel
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class EmbeddedVpnManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val mutableState = MutableStateFlow(Tunnel.State.DOWN)
    val state: StateFlow<Tunnel.State> = mutableState.asStateFlow()

    private val mutableError = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = mutableError.asStateFlow()

    private var pendingConnect: CompletableDeferred<Boolean>? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != VpnBridgeService.ACTION_STATE_CHANGED) return
            when (intent.getStringExtra(VpnBridgeService.EXTRA_STATE)) {
                "UP" -> {
                    mutableError.value = null
                    mutableState.value = Tunnel.State.UP
                    pendingConnect?.complete(true)
                }
                "DOWN" -> {
                    mutableState.value = Tunnel.State.DOWN
                    pendingConnect?.complete(false)
                }
                "ERROR" -> {
                    mutableError.value = intent.getStringExtra(VpnBridgeService.EXTRA_ERROR) ?: "Ошибка запуска VPN"
                    mutableState.value = Tunnel.State.DOWN
                    pendingConnect?.complete(false)
                }
            }
        }
    }

    init {
        val filter = IntentFilter(VpnBridgeService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    fun prepareVpnIntent(): Intent? = VpnService.prepare(context)

    suspend fun connect(configText: String): Boolean {
        mutableError.value = null
        pendingConnect?.cancel()
        val deferred = CompletableDeferred<Boolean>()
        pendingConnect = deferred
        return try {
            val intent = Intent(context, VpnBridgeService::class.java).apply {
                action = VpnBridgeService.ACTION_CONNECT
                putExtra(VpnBridgeService.EXTRA_CONFIG, configText)
            }
            ContextCompat.startForegroundService(context, intent)
            val res = withTimeoutOrNull(15_000) { deferred.await() }
            if (res == null) {
                mutableError.value = "Таймаут запуска туннеля VPN"
                false
            } else {
                res
            }
        } finally {
            if (pendingConnect === deferred) pendingConnect = null
        }
    }

    suspend fun disconnect() {
        pendingConnect?.cancel()
        pendingConnect = null
        runCatching {
            context.startService(Intent(context, VpnBridgeService::class.java).apply {
                action = VpnBridgeService.ACTION_DISCONNECT
            })
        }
        mutableState.value = Tunnel.State.DOWN
    }
}
