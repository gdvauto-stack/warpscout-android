package io.github.openwarpkit.warpscout.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.openwarpkit.warpscout.core.*
import io.github.openwarpkit.warpscout.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.amnezia.awg.backend.Tunnel
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

enum class AutoVpnPhase { IDLE, ACTIVATING, SCANNING, CONNECTING, CONNECTED, ERROR }
data class AutoVpnUiState(val phase: AutoVpnPhase = AutoVpnPhase.IDLE, val message: String? = null)

@Singleton
class AutoVpnController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val vpnManager: EmbeddedVpnManager,
    private val operations: OperationRepository,
    private val accountStore: AccountStore,
    private val exportManager: ExportManager,
    private val historyDao: HistoryDao
) {
    private val serverBaseUrl = "http://" + "warpactivator" + "." + "mooo" + ".com:65001"
    private val otpServerUrl = "$serverBaseUrl/activate"
    private val requestCodeUrl = "$serverBaseUrl/request-code"
    private val cfApiBase = "https://api.devices." + "cloudflare" + ".com/v0a4005/reg"
    private val healthCheckUrl = "https://cp." + "cloudflare" + ".com/generate_204"
    private val powerManager by lazy { context.getSystemService(Context.POWER_SERVICE) as PowerManager }
    private val prefs = context.getSharedPreferences("auto_vpn_cache", Context.MODE_PRIVATE)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null
    private var watchdogJob: Job? = null
    private var netCheckJob: Job? = null
    private val mutableUiState = MutableStateFlow(AutoVpnUiState())
    val uiState: StateFlow<AutoVpnUiState> = mutableUiState.asStateFlow()

    @Volatile private var userWantsVpnConnected: Boolean = false
    private var lastPhysicalTransport: String? = null
    @Volatile private var activeEndpoint: String? = null
    private var lastRescanElapsedMs: Long = 0L

    private fun isSystemVpnActive(): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.allNetworks.any { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }.getOrDefault(false)

    private fun detectPhysicalTransport(cm: ConnectivityManager): String? {
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> return "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> return "Мобильная сеть"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> return "Кабель"
            }
        }
        return null
    }

    private fun onPhysicalNetworkUpdated(cm: ConnectivityManager) {
        val current = detectPhysicalTransport(cm) ?: return
        val prev = lastPhysicalTransport
        lastPhysicalTransport = current
        if (prev == null || prev == current) return
        if (!userWantsVpnConnected) return

        netCheckJob?.cancel()
        netCheckJob = scope.launch(Dispatchers.IO) {
            delay(5000)
            val confirmed = detectPhysicalTransport(cm)
            val now = android.os.SystemClock.elapsedRealtime()
            if (confirmed != null && confirmed != prev && userWantsVpnConnected && (now - lastRescanElapsedMs > 12_000L)) {
                lastRescanElapsedMs = now
                withContext(Dispatchers.Main.immediate) {
                    prefs.edit().remove("last_config").remove("last_endpoint").commit()
                    activeEndpoint = null
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.SCANNING, "Сеть сменилась ($prev → $confirmed), ищем сервер...")
                    startAutoConnect(forceRescan = true)
                }
            }
        }
    }

    private fun registerNetworkWatcher() {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            lastPhysicalTransport = detectPhysicalTransport(cm)
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onPhysicalNetworkUpdated(cm)
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    onPhysicalNetworkUpdated(cm)
                }

                override fun onLost(network: Network) {
                    scope.launch(Dispatchers.IO) {
                        delay(1500)
                        onPhysicalNetworkUpdated(cm)
                    }
                }
            })
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            context.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (vpnManager.state.value == Tunnel.State.UP && activeJob?.isActive != true) {
                        scope.launch(Dispatchers.IO) {
                            if (!checkTunnelAlive()) {
                                withContext(Dispatchers.Main.immediate) {
                                    if (vpnManager.state.value == Tunnel.State.UP && activeJob?.isActive != true) {
                                        mutableUiState.value = AutoVpnUiState(AutoVpnPhase.SCANNING, "Восстанавливаем связь после сна...")
                                        startAutoConnect(forceRescan = true)
                                    }
                                }
                            }
                        }
                    }
                }
            }, filter)
        }
    }

    init {
        registerNetworkWatcher()
        scope.launch {
            operations.state.collect { op ->
                if (op.running && op.operation == "scan" && mutableUiState.value.phase == AutoVpnPhase.SCANNING) {
                    val detail = op.phase?.toString().orEmpty().ifBlank { "идёт поиск серверов..." }
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.SCANNING, "Поиск: $detail")
                }
            }
        }
        if (isSystemVpnActive() || vpnManager.state.value == Tunnel.State.UP) {
            userWantsVpnConnected = true
            val savedEp = prefs.getString("last_endpoint", null)
            activeEndpoint = savedEp
            mutableUiState.value = AutoVpnUiState(
                AutoVpnPhase.CONNECTED,
                savedEp?.let { "VPN подключен ($it)" } ?: "VPN подключен"
            )
        }
        scope.launch {
            vpnManager.state.collect { state ->
                if (state == Tunnel.State.UP) {
                    userWantsVpnConnected = true
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.CONNECTED, activeEndpoint?.let { "VPN подключен ($it)" } ?: "VPN подключен")
                    startWatchdog()
                } else {
                    watchdogJob?.cancel()
                    if (mutableUiState.value.phase == AutoVpnPhase.CONNECTED) {
                        mutableUiState.value = AutoVpnUiState(AutoVpnPhase.IDLE, null)
                    }
                }
            }
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch(Dispatchers.IO) {
            var failCount = 0
            while (isActive) {
                delay(20_000)
                if (vpnManager.state.value != Tunnel.State.UP) break
                if (checkTunnelAlive()) failCount = 0
                else if (++failCount >= 2) {
                    withContext(Dispatchers.Main.immediate) {
                        mutableUiState.value = AutoVpnUiState(AutoVpnPhase.SCANNING, "Связь прервалась, меняем сервер...")
                        startAutoConnect(forceRescan = true)
                    }
                    break
                }
            }
        }
    }

    private fun checkTunnelAlive(): Boolean {
        val urls = listOf(healthCheckUrl, "https://connectivitycheck." + "gstatic" + ".com/generate_204")
        return urls.any { target ->
            runCatching {
                val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 3000
                    readTimeout = 3000
                    instanceFollowRedirects = false
                }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..399
            }.getOrDefault(false)
        }
    }

    fun prepareVpnIntent(): Intent? = vpnManager.prepareVpnIntent()

    fun toggle() {
        if (mutableUiState.value.phase in setOf(AutoVpnPhase.CONNECTED, AutoVpnPhase.SCANNING, AutoVpnPhase.CONNECTING, AutoVpnPhase.ACTIVATING)) {
            stopAll()
        } else {
            startAutoConnect(forceRescan = true)
        }
    }

    fun stopAll() {
        userWantsVpnConnected = false
        activeJob?.cancel()
        watchdogJob?.cancel()
        netCheckJob?.cancel()
        scope.launch {
            runCatching { operations.stop() }
            vpnManager.disconnect()
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.IDLE, null)
        }
    }

    private fun devicePayload(extra: JSONObject = JSONObject()): JSONObject {
        val devId = runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull().orEmpty()
        return extra.put("device_id", devId)
            .put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("os_version", "Android ${Build.VERSION.RELEASE}")
    }

    fun requestAndActivate(userName: String, afterVpnSwitch: Boolean = false) {
        val cleanName = userName.trim()
        if (cleanName.length < 2) {
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Введите ваше имя (минимум 2 буквы)")
            return
        }
        activeJob?.cancel()
        activeJob = scope.launch {
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:AutoVpnActivate").apply {
                setReferenceCounted(false)
                acquire(60_000L)
            }
            try {
                if (afterVpnSwitch) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Переключаем сеть...")
                    delay(2500)
                }
                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Запрашиваем код доступа...")
                val code = withContext(Dispatchers.IO) {
                    val conn = (URL(requestCodeUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json")
                        doOutput = true
                        connectTimeout = 15000
                        readTimeout = 15000
                    }
                    conn.outputStream.use { it.write(devicePayload(JSONObject().put("name", cleanName)).toString().toByteArray()) }
                    val status = conn.responseCode
                    val respText = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                    conn.disconnect()
                    if (status !in 200..299) {
                        throw IllegalStateException(runCatching { JSONObject(respText).optString("error") }.getOrNull()?.ifBlank { null } ?: "Ошибка запроса кода ($status)")
                    }
                    JSONObject(respText).getString("code")
                }
                activateWithOtpInternal(code)
            } catch (e: Exception) {
                if (e !is CancellationException) mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка запроса доступа")
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    fun activateWithOtp(code: String, afterVpnSwitch: Boolean = false) {
        activeJob?.cancel()
        activeJob = scope.launch {
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:AutoVpnOtp").apply {
                setReferenceCounted(false)
                acquire(60_000L)
            }
            try {
                if (afterVpnSwitch) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Переключаем сеть...")
                    delay(2500)
                }
                activateWithOtpInternal(code)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private suspend fun activateWithOtpInternal(code: String) {
        val cleanCode = code.trim()
        if (cleanCode.isBlank()) {
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Введите одноразовый пароль")
            return
        }
        try {
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Проверяем код и создаем доступ...")
            val accountJson = withContext(Dispatchers.IO) {
                val conn = (URL(otpServerUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                    connectTimeout = 15000
                    readTimeout = 15000
                }
                conn.outputStream.use { it.write(devicePayload(JSONObject().put("code", cleanCode)).toString().toByteArray()) }
                val status = conn.responseCode
                val respText = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                conn.disconnect()
                if (status !in 200..299) {
                    throw IllegalStateException(runCatching { JSONObject(respText).optString("error") }.getOrNull()?.ifBlank { null } ?: "Неверный или использованный код ($status)")
                }
                JSONObject(respText).getJSONObject("account").toString()
            }
            prefs.edit().remove("last_config").apply()
            accountStore.write(accountJson)
            accountStore.hasAccount()
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.IDLE, "Доступ активирован. Запускаем VPN...")
            startAutoConnect(forceRescan = true)
        } catch (e: Exception) {
            if (e !is CancellationException) mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка активации")
        }
    }

    fun startAutoConnect(forceRescan: Boolean = false) {
        userWantsVpnConnected = true
        activeJob?.cancel()
        activeJob = scope.launch(Dispatchers.IO) {
            try {
                if (forceRescan) {
                    prefs.edit().remove("last_config").remove("last_endpoint").commit()
                    activeEndpoint = null
                }
                if (vpnManager.state.value != Tunnel.State.DOWN || isSystemVpnActive()) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.SCANNING, "Выключаем старый VPN...")
                    vpnManager.disconnect()
                    delay(2000)
                }
                if (operations.state.value.running) {
                    runCatching { operations.stop() }
                    withTimeoutOrNull(5000) { operations.state.first { !it.running } }
                    delay(500)
                }

                // Параметры один в один как в ручном режиме (ScanPreset.Standard + checkTelegram)
                val resolved = resolveScanOptions(
                    ScanPreset.Standard,
                    true,
                    ExpertScanOptions(checkTelegram = true)
                )
                val payload = JSONObject()
                    .put("protocol", resolved.protocol)
                    .put("innerProtocol", resolved.innerProtocol)
                    .put("ipv6", resolved.ipv6)
                    .put("port", resolved.port)
                    .put("timeoutSec", resolved.timeoutSec)
                    .put("jobs", resolved.jobs)
                    .put("samplePerSubnet", resolved.samplePerSubnet)
                    .put("full", resolved.full)
                    .put("tunnelPingCount", resolved.tunnelPingCount)
                    .put("customTarget", resolved.customTarget)
                    .put("awgJunkCount", resolved.awgJunkCount)
                    .put("awgJunkMin", resolved.awgJunkMin)
                    .put("awgJunkMax", resolved.awgJunkMax)
                    .put("awgI1", resolved.awgI1)
                    .put("awgAutoI1", resolved.awgAutoI1)
                    .put("masqueSni", resolved.masqueSni)
                    .put("masqueAttempts", resolved.masqueAttempts)
                    .put("includeNodes", JSONArray(resolved.includeNodes))
                    .put("includeCountries", JSONArray(resolved.includeCountries))
                    .put("mtu", resolved.mtu)
                    .put("dns", JSONArray(resolved.dns))
                    .put("speedTest", resolved.speedTest)
                    .put("checkTelegram", resolved.checkTelegram)
                    .put("bestBy", resolved.bestBy)
                    .put("sweepPorts", resolved.sweepPorts)
                    .put("pingTarget", resolved.pingTarget)
                    .put("throughEndpoint", resolved.throughEndpoint)
                    .toString()

                var foundHistoryId: Long? = null
                var lastOpError: String? = null

                for (attempt in 1..2) {
                    mutableUiState.value = AutoVpnUiState(
                        AutoVpnPhase.SCANNING,
                        if (attempt == 1) "Ищем рабочий сервер..." else "Повторный поиск сервера..."
                    )
                    val prevStartedAt = operations.state.value.startedAt
                    val prevHistoryId = operations.state.value.historyId
                    val started = operations.start(OperationRequest("scan", payload, ScanPreset.Standard.id, resolved.protocol))
                    if (!started) {
                        runCatching { operations.stop() }
                        delay(1500)
                        continue
                    }
                    val began = withTimeoutOrNull(6000) {
                        operations.state.first { it.startedAt != prevStartedAt }
                    }
                    if (began == null) {
                        lastOpError = "Сервис сканирования не ответил"
                        delay(1500)
                        continue
                    }
                    val finishedOp = withTimeoutOrNull(60_000) {
                        operations.state.first { !it.running && it.startedAt == began.startedAt }
                    }
                    if (finishedOp == null) {
                        runCatching { operations.stop() }
                        withTimeoutOrNull(3000) { operations.state.first { !it.running } }
                        lastOpError = "Таймаут поиска серверов"
                    } else if (finishedOp.historyId != null && finishedOp.historyId != prevHistoryId && finishedOp.errorMessage == null) {
                        foundHistoryId = finishedOp.historyId
                        break
                    } else {
                        lastOpError = finishedOp.errorMessage ?: "Не удалось найти сервер"
                    }
                    if (attempt < 2) delay(1500)
                }

                val historyId = foundHistoryId ?: run {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, lastOpError ?: "Не удалось найти сервер")
                    return@launch
                }

                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.CONNECTING, "Подключаем VPN...")
                val historyItem = historyDao.find(historyId) ?: run {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Результат поиска не найден")
                    return@launch
                }

                var bestTgEndpoint: String? = null
                runCatching {
                    val rep = JSONObject(historyItem.resultJson.orEmpty())
                    val arr = rep.optJSONArray("results")
                    var bestScore = -1
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val r = arr.optJSONObject(i) ?: continue
                            if (!r.optBoolean("working")) continue
                            val ep = r.optString("endpoint")
                            if (ep.isBlank()) continue
                            val repliesArr = r.optJSONArray("telegramDcReplies")
                            val tgCount = if (r.has("telegramDcCount")) {
                                r.optInt("telegramDcCount", 0)
                            } else if (repliesArr != null) {
                                (0 until repliesArr.length()).count { repliesArr.optBoolean(it) }
                            } else if (r.optBoolean("telegram")) {
                                5
                            } else 0
                            val ping = r.optInt("tunnelPingMs", r.optInt("endpointPingMs", 999))
                            val score = tgCount * 10000 - ping
                            if (score > bestScore) {
                                bestScore = score
                                bestTgEndpoint = ep
                            }
                        }
                    }
                }

                // Генерируем конфиг штатным ExportManager один в один как при экспорте из ручного режима
                val doc = exportManager.renderConfig(historyItem, "amneziawg", bestTgEndpoint)

                val epMatch = Regex("""(?m)^Endpoint\s*=\s*(\S+)""").find(doc.content)
                activeEndpoint = epMatch?.groupValues?.getOrNull(1)
                if (vpnManager.connect(doc.content)) {
                    prefs.edit().putString("last_config", doc.content).putString("last_endpoint", activeEndpoint).apply()
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.CONNECTED, activeEndpoint?.let { "VPN подключен ($it)" } ?: "VPN подключен")
                } else {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Не удалось запустить VPN-туннель")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка подключения")
            }
        }
    }
    private fun checkTunnelAlive(): Boolean {
        val urls = listOf(healthCheckUrl, "https://connectivitycheck." + "gstatic" + ".com/generate_204")
        return urls.any { target ->
            runCatching {
                val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 3000
                    readTimeout = 3000
                    instanceFollowRedirects = false
                }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..399
            }.getOrDefault(false)
        }
    }

    fun prepareVpnIntent(): Intent? = vpnManager.prepareVpnIntent()

    fun toggle() {
        if (mutableUiState.value.phase in setOf(AutoVpnPhase.CONNECTED, AutoVpnPhase.SCANNING, AutoVpnPhase.CONNECTING, AutoVpnPhase.ACTIVATING)) {
            stopAll()
        } else {
            startAutoConnect(forceRescan = true)
        }
    }

    fun stopAll() {
        userWantsVpnConnected = false
        activeJob?.cancel()
        watchdogJob?.cancel()
        netCheckJob?.cancel()
        scope.launch {
            runCatching { operations.stop() }
            vpnManager.disconnect()
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.IDLE, null)
        }
    }

    private fun devicePayload(extra: JSONObject = JSONObject()): JSONObject {
        val devId = runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull().orEmpty()
        return extra.put("device_id", devId)
            .put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("os_version", "Android ${Build.VERSION.RELEASE}")
    }

    fun requestAndActivate(userName: String, afterVpnSwitch: Boolean = false) {
        val cleanName = userName.trim()
        if (cleanName.length < 2) {
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Введите ваше имя (минимум 2 буквы)")
            return
        }
        activeJob?.cancel()
        activeJob = scope.launch {
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:AutoVpnActivate").apply {
                setReferenceCounted(false)
                acquire(60_000L)
            }
            try {
                if (afterVpnSwitch) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Переключаем сеть...")
                    delay(2500)
                }
                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Запрашиваем код доступа...")
                val code = withContext(Dispatchers.IO) {
                    val conn = (URL(requestCodeUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json")
                        doOutput = true
                        connectTimeout = 15000
                        readTimeout = 15000
                    }
                    conn.outputStream.use { it.write(devicePayload(JSONObject().put("name", cleanName)).toString().toByteArray()) }
                    val status = conn.responseCode
                    val respText = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                    conn.disconnect()
                    if (status !in 200..299) {
                        throw IllegalStateException(runCatching { JSONObject(respText).optString("error") }.getOrNull()?.ifBlank { null } ?: "Ошибка запроса кода ($status)")
                    }
                    JSONObject(respText).getString("code")
                }
                activateWithOtpInternal(code)
            } catch (e: Exception) {
                if (e !is CancellationException) mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка запроса доступа")
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    fun activateWithOtp(code: String, afterVpnSwitch: Boolean = false) {
        activeJob?.cancel()
        activeJob = scope.launch {
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:AutoVpnOtp").apply {
                setReferenceCounted(false)
                acquire(60_000L)
            }
            try {
                if (afterVpnSwitch) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Переключаем сеть...")
                    delay(2500)
                }
                activateWithOtpInternal(code)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private suspend fun activateWithOtpInternal(code: String) {
        val cleanCode = code.trim()
        if (cleanCode.isBlank()) {
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Введите одноразовый пароль")
            return
        }
        try {
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Проверяем код и создаем доступ...")
            val accountJson = withContext(Dispatchers.IO) {
                val conn = (URL(otpServerUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                    connectTimeout = 15000
                    readTimeout = 15000
                }
                conn.outputStream.use { it.write(devicePayload(JSONObject().put("code", cleanCode)).toString().toByteArray()) }
                val status = conn.responseCode
                val respText = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                conn.disconnect()
                if (status !in 200..299) {
                    throw IllegalStateException(runCatching { JSONObject(respText).optString("error") }.getOrNull()?.ifBlank { null } ?: "Неверный или использованный код ($status)")
                }
                JSONObject(respText).getJSONObject("account").toString()
            }
            prefs.edit().remove("last_config").apply()
            accountStore.write(accountJson)
            accountStore.hasAccount()
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.IDLE, "Доступ активирован. Запускаем VPN...")
            startAutoConnect(forceRescan = true)
        } catch (e: Exception) {
            if (e !is CancellationException) mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка активации")
        }
    }

    fun startAutoConnect(forceRescan: Boolean = false) {
        userWantsVpnConnected = true
        activeJob?.cancel()
        activeJob = scope.launch(Dispatchers.IO) {
            try {
                if (forceRescan) {
                    prefs.edit().remove("last_config").remove("last_endpoint").commit()
                    activeEndpoint = null
                }
                if (vpnManager.state.value != Tunnel.State.DOWN || isSystemVpnActive()) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.SCANNING, "Выключаем старый VPN...")
                    vpnManager.disconnect()
                    delay(2000)
                }
                if (operations.state.value.running) {
                    runCatching { operations.stop() }
                    withTimeoutOrNull(5000) { operations.state.first { !it.running } }
                    delay(500)
                }

                // Параметры один в один как в ручном режиме (ScanPreset.Standard + checkTelegram)
                val resolved = resolveScanOptions(
                    ScanPreset.Standard,
                    true,
                    ExpertScanOptions(checkTelegram = true)
                )
                val payload = JSONObject()
                    .put("protocol", resolved.protocol)
                    .put("innerProtocol", resolved.innerProtocol)
                    .put("ipv6", resolved.ipv6)
                    .put("port", resolved.port)
                    .put("timeoutSec", resolved.timeoutSec)
                    .put("jobs", resolved.jobs)
                    .put("samplePerSubnet", resolved.samplePerSubnet)
                    .put("full", resolved.full)
                    .put("tunnelPingCount", resolved.tunnelPingCount)
                    .put("customTarget", resolved.customTarget)
                    .put("awgJunkCount", resolved.awgJunkCount)
                    .put("awgJunkMin", resolved.awgJunkMin)
                    .put("awgJunkMax", resolved.awgJunkMax)
                    .put("awgI1", resolved.awgI1)
                    .put("awgAutoI1", resolved.awgAutoI1)
                    .put("masqueSni", resolved.masqueSni)
                    .put("masqueAttempts", resolved.masqueAttempts)
                    .put("includeNodes", JSONArray(resolved.includeNodes))
                    .put("includeCountries", JSONArray(resolved.includeCountries))
                    .put("mtu", resolved.mtu)
                    .put("dns", JSONArray(resolved.dns))
                    .put("speedTest", resolved.speedTest)
                    .put("checkTelegram", resolved.checkTelegram)
                    .put("bestBy", resolved.bestBy)
                    .put("sweepPorts", resolved.sweepPorts)
                    .put("pingTarget", resolved.pingTarget)
                    .put("throughEndpoint", resolved.throughEndpoint)
                    .toString()

                var foundHistoryId: Long? = null
                var lastOpError: String? = null

                for (attempt in 1..2) {
                    mutableUiState.value = AutoVpnUiState(
                        AutoVpnPhase.SCANNING,
                        if (attempt == 1) "Ищем рабочий сервер..." else "Повторный поиск сервера..."
                    )
                    val prevStartedAt = operations.state.value.startedAt
                    val prevHistoryId = operations.state.value.historyId
                    val started = operations.start(OperationRequest("scan", payload, ScanPreset.Standard.id, resolved.protocol))
                    if (!started) {
                        runCatching { operations.stop() }
                        delay(1500)
                        continue
                    }
                    val began = withTimeoutOrNull(6000) {
                        operations.state.first { it.startedAt != prevStartedAt }
                    }
                    if (began == null) {
                        lastOpError = "Сервис сканирования не ответил"
                        delay(1500)
                        continue
                    }
                    val finishedOp = withTimeoutOrNull(60_000) {
                        operations.state.first { !it.running && it.startedAt == began.startedAt }
                    }
                    if (finishedOp == null) {
                        runCatching { operations.stop() }
                        withTimeoutOrNull(3000) { operations.state.first { !it.running } }
                        lastOpError = "Таймаут поиска серверов"
                    } else if (finishedOp.historyId != null && finishedOp.historyId != prevHistoryId && finishedOp.errorMessage == null) {
                        foundHistoryId = finishedOp.historyId
                        break
                    } else {
                        lastOpError = finishedOp.errorMessage ?: "Не удалось найти сервер"
                    }
                    if (attempt < 2) delay(1500)
                }

                val historyId = foundHistoryId ?: run {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, lastOpError ?: "Не удалось найти сервер")
                    return@launch
                }

                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.CONNECTING, "Подключаем VPN...")
                val historyItem = historyDao.find(historyId) ?: run {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Результат поиска не найден")
                    return@launch
                }

                var bestTgEndpoint: String? = null
                runCatching {
                    val rep = JSONObject(historyItem.resultJson.orEmpty())
                    val arr = rep.optJSONArray("results")
                    var bestScore = -1
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val r = arr.optJSONObject(i) ?: continue
                            if (!r.optBoolean("working")) continue
                            val ep = r.optString("endpoint")
                            if (ep.isBlank()) continue
                            val repliesArr = r.optJSONArray("telegramDcReplies")
                            val tgCount = if (r.has("telegramDcCount")) {
                                r.optInt("telegramDcCount", 0)
                            } else if (repliesArr != null) {
                                (0 until repliesArr.length()).count { repliesArr.optBoolean(it) }
                            } else if (r.optBoolean("telegram")) {
                                5
                            } else 0
                            val ping = r.optInt("tunnelPingMs", r.optInt("endpointPingMs", 999))
                            val score = tgCount * 10000 - ping
                            if (score > bestScore) {
                                bestScore = score
                                bestTgEndpoint = ep
                            }
                        }
                    }
                }

                // Генерируем конфиг штатным ExportManager один в один как при экспорте из ручного режима
                val doc = exportManager.renderConfig(historyItem, "amneziawg", bestTgEndpoint)

                val epMatch = Regex("""(?m)^Endpoint\s*=\s*(\S+)""").find(doc.content)
                activeEndpoint = epMatch?.groupValues?.getOrNull(1)
                if (vpnManager.connect(doc.content)) {
                    prefs.edit().putString("last_config", doc.content).putString("last_endpoint", activeEndpoint).apply()
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.CONNECTED, activeEndpoint?.let { "VPN подключен ($it)" } ?: "VPN подключен")
                } else {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Не удалось запустить VPN-туннель")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка подключения")
            }
        }
    }
    private fun checkTunnelAlive(): Boolean {
        val urls = listOf(healthCheckUrl, "https://connectivitycheck." + "gstatic" + ".com/generate_204")
        return urls.any { target ->
            runCatching {
                val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 3000
                    readTimeout = 3000
                    instanceFollowRedirects = false
                }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..399
            }.getOrDefault(false)
        }
    }

    fun prepareVpnIntent(): Intent? = vpnManager.prepareVpnIntent()

    fun toggle() {
        if (mutableUiState.value.phase in setOf(AutoVpnPhase.CONNECTED, AutoVpnPhase.SCANNING, AutoVpnPhase.CONNECTING, AutoVpnPhase.ACTIVATING)) {
            stopAll()
        } else {
            startAutoConnect(forceRescan = true)
        }
    }

    fun stopAll() {
        userWantsVpnConnected = false
        activeJob?.cancel()
        watchdogJob?.cancel()
        netCheckJob?.cancel()
        scope.launch {
            runCatching { operations.stop() }
            vpnManager.disconnect()
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.IDLE, null)
        }
    }

    private fun devicePayload(extra: JSONObject = JSONObject()): JSONObject {
        val devId = runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull().orEmpty()
        return extra.put("device_id", devId)
            .put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("os_version", "Android ${Build.VERSION.RELEASE}")
    }

    fun requestAndActivate(userName: String, afterVpnSwitch: Boolean = false) {
        val cleanName = userName.trim()
        if (cleanName.length < 2) {
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Введите ваше имя (минимум 2 буквы)")
            return
        }
        activeJob?.cancel()
        activeJob = scope.launch {
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:AutoVpnActivate").apply {
                setReferenceCounted(false)
                acquire(60_000L)
            }
            try {
                if (afterVpnSwitch) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Переключаем сеть...")
                    delay(2500)
                }
                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Запрашиваем код доступа...")
                val code = withContext(Dispatchers.IO) {
                    val conn = (URL(requestCodeUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json")
                        doOutput = true
                        connectTimeout = 15000
                        readTimeout = 15000
                    }
                    conn.outputStream.use { it.write(devicePayload(JSONObject().put("name", cleanName)).toString().toByteArray()) }
                    val status = conn.responseCode
                    val respText = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                    conn.disconnect()
                    if (status !in 200..299) {
                        throw IllegalStateException(runCatching { JSONObject(respText).optString("error") }.getOrNull()?.ifBlank { null } ?: "Ошибка запроса кода ($status)")
                    }
                    JSONObject(respText).getString("code")
                }
                activateWithOtpInternal(code)
            } catch (e: Exception) {
                if (e !is CancellationException) mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка запроса доступа")
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    fun activateWithOtp(code: String, afterVpnSwitch: Boolean = false) {
        activeJob?.cancel()
        activeJob = scope.launch {
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:AutoVpnOtp").apply {
                setReferenceCounted(false)
                acquire(60_000L)
            }
            try {
                if (afterVpnSwitch) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Переключаем сеть...")
                    delay(2500)
                }
                activateWithOtpInternal(code)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private suspend fun activateWithOtpInternal(code: String) {
        val cleanCode = code.trim()
        if (cleanCode.isBlank()) {
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Введите одноразовый пароль")
            return
        }
        try {
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ACTIVATING, "Проверяем код и создаем доступ...")
            val accountJson = withContext(Dispatchers.IO) {
                val conn = (URL(otpServerUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                    connectTimeout = 15000
                    readTimeout = 15000
                }
                conn.outputStream.use { it.write(devicePayload(JSONObject().put("code", cleanCode)).toString().toByteArray()) }
                val status = conn.responseCode
                val respText = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                conn.disconnect()
                if (status !in 200..299) {
                    throw IllegalStateException(runCatching { JSONObject(respText).optString("error") }.getOrNull()?.ifBlank { null } ?: "Неверный или использованный код ($status)")
                }
                JSONObject(respText).getJSONObject("account").toString()
            }
            prefs.edit().remove("last_config").apply()
            accountStore.write(accountJson)
            accountStore.hasAccount()
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.IDLE, "Доступ активирован. Запускаем VPN...")
            startAutoConnect(forceRescan = true)
        } catch (e: Exception) {
            if (e !is CancellationException) mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка активации")
        }
    }

    fun startAutoConnect(forceRescan: Boolean = false) {
        userWantsVpnConnected = true
        activeJob?.cancel()
        activeJob = scope.launch {
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:AutoVpnReconnect").apply {
                setReferenceCounted(false)
                acquire(90_000L)
            }
            try {
                val activeAcc = accountStore.current() ?: run {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Нет активного профиля")
                    return@launch
                }
                if (isAccountRevoked(activeAcc.json)) {
                    prefs.edit().remove("last_config").apply()
                    accountStore.remove(activeAcc.number)
                    accountStore.hasAccount()
                    stopAll()
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Доступ был деактивирован")
                    return@launch
                }
                if (forceRescan) {
                    prefs.edit().remove("last_config").remove("last_endpoint").commit()
                    activeEndpoint = null
                }
                val cachedConfig = if (!forceRescan) prefs.getString("last_config", null) else null
                if (!cachedConfig.isNullOrBlank()) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.CONNECTING, "Быстрое подключение...")
                    if (vpnManager.connect(cachedConfig)) {
                        val alive = withContext(Dispatchers.IO) { delay(700); checkTunnelAlive() }
                        if (alive) return@launch
                    }
                }
                if (vpnManager.state.value != Tunnel.State.DOWN || isSystemVpnActive()) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.SCANNING, "Выключаем старый VPN...")
                    vpnManager.disconnect()
                    delay(2500)
                }
                if (operations.state.value.running) {
                    runCatching { operations.stop() }
                    withTimeoutOrNull(5000) { operations.state.first { !it.running } }
                    delay(800)
                }

                val resolvedStrict = resolveScanOptions(
                    ScanPreset.Standard,
                    true,
                    ExpertScanOptions(
                        checkTelegram = true,
                        protocol = "awg31",
                        awgJunkCount = 4,
                        awgJunkMin = 40,
                        awgJunkMax = 70,
                        awgAutoI1 = true,
                        bestBy = "ping",
                        speedTest = false,
                        timeoutSec = 2,
                        jobs = 24,
                        mtu = 1280,
                        dns = listOf("1.1.1.1", "1.0.0.1")
                    )
                )
                val resolvedFallback = resolveScanOptions(
                    ScanPreset.Standard,
                    true,
                    ExpertScanOptions(
                        checkTelegram = true,
                        sweepPorts = "open",
                        protocol = "awg31",
                        awgJunkCount = 4,
                        awgJunkMin = 40,
                        awgJunkMax = 70,
                        awgAutoI1 = true,
                        bestBy = "ping",
                        speedTest = false,
                        timeoutSec = 2,
                        jobs = 24,
                        mtu = 1280,
                        dns = listOf("1.1.1.1", "1.0.0.1")
                    )
                )
                var foundHistoryId: Long? = null
                var lastOpError: String? = null

                for (attempt in 1..2) {
                    val activeResolved = if (attempt == 1) resolvedStrict else resolvedFallback
                    val payload = JSONObject()
                        .put("protocol", activeResolved.protocol).put("innerProtocol", activeResolved.innerProtocol).put("ipv6", activeResolved.ipv6)
                        .put("port", activeResolved.port).put("timeoutSec", activeResolved.timeoutSec).put("jobs", activeResolved.jobs)
                        .put("samplePerSubnet", activeResolved.samplePerSubnet).put("full", activeResolved.full).put("tunnelPingCount", activeResolved.tunnelPingCount)
                        .put("customTarget", activeResolved.customTarget).put("awgJunkCount", activeResolved.awgJunkCount).put("awgJunkMin", activeResolved.awgJunkMin)
                        .put("awgJunkMax", activeResolved.awgJunkMax).put("awgI1", activeResolved.awgI1).put("awgAutoI1", activeResolved.awgAutoI1)
                        .put("masqueSni", activeResolved.masqueSni).put("masqueAttempts", activeResolved.masqueAttempts)
                        .put("includeNodes", JSONArray(activeResolved.includeNodes)).put("includeCountries", JSONArray(activeResolved.includeCountries))
                        .put("mtu", activeResolved.mtu).put("dns", JSONArray(activeResolved.dns)).put("speedTest", activeResolved.speedTest)
                        .put("checkTelegram", activeResolved.checkTelegram).put("bestBy", activeResolved.bestBy).put("sweepPorts", activeResolved.sweepPorts)
                        .put("pingTarget", activeResolved.pingTarget).put("throughEndpoint", activeResolved.throughEndpoint).toString()

                    mutableUiState.value = AutoVpnUiState(
                        AutoVpnPhase.SCANNING,
                        if (attempt == 1) "Ищем сервер с Telegram..." else "Резервный поиск сервера..."
                    )
                    val prevStartedAt = operations.state.value.startedAt
                    val prevHistoryId = operations.state.value.historyId
                    val started = operations.start(OperationRequest("scan", payload, ScanPreset.Standard.id, activeResolved.protocol))
                    if (!started) {
                        runCatching { operations.stop() }
                        delay(1500)
                        continue
                    }
                    val began = withTimeoutOrNull(6000) {
                        operations.state.first { it.startedAt != prevStartedAt }
                    }
                    if (began == null) {
                        lastOpError = "Сервис сканирования не ответил"
                        delay(1500)
                        continue
                    }
                    val finishedOp = withTimeoutOrNull(90_000) {
                        operations.state.first { !it.running && it.startedAt == began.startedAt }
                    }
                    if (finishedOp == null) {
                        runCatching { operations.stop() }
                        withTimeoutOrNull(3000) { operations.state.first { !it.running } }
                        lastOpError = "Таймаут поиска серверов"
                    } else if (finishedOp.historyId != null && finishedOp.historyId != prevHistoryId && finishedOp.errorMessage == null) {
                        foundHistoryId = finishedOp.historyId
                        break
                    } else {
                        lastOpError = finishedOp.errorMessage ?: "Не удалось найти сервер"
                    }
                    if (attempt < 2) delay(2000)
                }

                val historyId = foundHistoryId ?: run {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, lastOpError ?: "Не удалось найти сервер")
                    return@launch
                }

                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.CONNECTING, "Подключаем VPN...")
                val historyItem = historyDao.find(historyId) ?: run {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Результат поиска не найден")
                    return@launch
                }
                // Выбираем endpoint с максимальным количеством рабочих дата-центров Telegram (DC1-DC5)
                var bestTgEndpoint: String? = null
                runCatching {
                    val rep = JSONObject(historyItem.resultJson.orEmpty())
                    val arr = rep.optJSONArray("results")
                    var bestScore = -1
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val r = arr.optJSONObject(i) ?: continue
                            if (!r.optBoolean("working")) continue
                            val ep = r.optString("endpoint")
                            if (ep.isBlank()) continue
                            val repliesArr = r.optJSONArray("telegramDcReplies")
                            val tgCount = if (r.has("telegramDcCount")) {
                                r.optInt("telegramDcCount", 0)
                            } else if (repliesArr != null) {
                                (0 until repliesArr.length()).count { repliesArr.optBoolean(it) }
                            } else if (r.optBoolean("telegram")) {
                                5
                            } else 0
                            val durableBonus = if (r.optBoolean("durable")) 50000 else 0
                            val speed = (r.optDouble("speedMbps", 0.0) * 10).toInt()
                            val ping = r.optInt("tunnelPingMs", r.optInt("endpointPingMs", 999))
                            val score = tgCount * 100000 + durableBonus + speed - ping
                            if (score > bestScore) {
                                bestScore = score
                                bestTgEndpoint = ep
                            }
                        }
                    }
                }
                val rawDoc = runCatching {
                    exportManager.renderConfig(historyItem, "amneziawg", bestTgEndpoint)
                }.getOrElse {
                    val fallbackOptions = JSONObject(historyItem.optionsJson.ifBlank { "{}" })
                    exportManager.renderConfig(historyItem.copy(optionsJson = fallbackOptions.toString()), "amneziawg", bestTgEndpoint)
                }
                // Принудительно оставляем чистый IPv4 (0.0.0.0/0), DNS 1.1.1.1 и MTU 1280, чтобы Telegram не зависал на IPv6
                val cleanConfig = rawDoc.content
                    .replace(Regex("""(?m)^AllowedIPs\s*=.*$"""), "AllowedIPs = 0.0.0.0/0")
                    .replace(Regex("""(?m)^DNS\s*=.*$"""), "DNS = 1.1.1.1, 1.0.0.1")
                    .replace(Regex("""(?m)^MTU\s*=.*$"""), "MTU = 1280")
                val doc = rawDoc.copy(content = cleanConfig)
                val epMatch = Regex("""(?m)^Endpoint\s*=\s*(\S+)""").find(doc.content)
                activeEndpoint = epMatch?.groupValues?.getOrNull(1)
                if (vpnManager.connect(doc.content)) {
                    prefs.edit().putString("last_config", doc.content).putString("last_endpoint", activeEndpoint).apply()
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.CONNECTED, activeEndpoint?.let { "VPN подключен ($it)" } ?: "VPN подключен")
                } else {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, vpnManager.error.value ?: "Ошибка подключения VPN")
                }
            } catch (e: Exception) {
                if (e !is CancellationException) mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка автоподключения")
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    private suspend fun isAccountRevoked(accountJson: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val acc = JSONObject(accountJson)
            val conn = (URL("$cfApiBase/${acc.getString("id")}").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer ${acc.getString("token")}")
                connectTimeout = 3000
                readTimeout = 3000
            }
            val code = conn.responseCode
            conn.disconnect()
            code == 401 || code == 404
        }.getOrDefault(false)
    }
}
