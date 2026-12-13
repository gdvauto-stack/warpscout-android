#!/usr/bin/env bash
set -e

cd /workspaces/warpscout-android

echo "=== 1. Ставим Android API 37 (preview канал) и возвращаем compileSdk = 37 ==="
export ANDROID_HOME="$HOME/Android/Sdk"
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"


sed -i 's/compileSdk = 36/compileSdk = 37/g; s/targetSdk = 36/targetSdk = 37/g' android/app/build.gradle.kts android/awg-tunnel/build.gradle.kts

echo "=== 2. Чиним WarpScoutApp.kt (замена s.replace зацепила BoxWithConstraints) ==="
git checkout android/app/src/main/java/io/github/openwarpkit/warpscout/ui/WarpScoutApp.kt

python3 - << 'EOF'
path = "android/app/src/main/java/io/github/openwarpkit/warpscout/ui/WarpScoutApp.kt"
with open(path, "r") as f:
    src = f.read()

src = src.replace(
    "import androidx.compose.foundation.layout.Box\n",
    "import androidx.compose.foundation.layout.Box\nimport androidx.compose.foundation.layout.Column\nimport io.github.openwarpkit.warpscout.ui.components.AutoVpnBanner\nimport io.github.openwarpkit.warpscout.ui.components.OtpActivationScreen\n"
)
src = src.replace("false -> OnboardingScreen(viewModel)", "false -> OtpActivationScreen()")
src = src.replace(
    "true -> MainNavigation(viewModel)",
    "true -> Column(Modifier.fillMaxSize()) { AutoVpnBanner(); Box(Modifier.weight(1f)) { MainNavigation(viewModel) } }"
)

with open(path, "w") as f:
    f.write(src)
print("WarpScoutApp.kt успешно исправлен!")
EOF

echo "=== 3. Чиним AutoVpnController.kt (подключаем HistoryDao для чтения результата скана) ==="
cat << 'EOF' > android/app/src/main/java/io/github/openwarpkit/warpscout/vpn/AutoVpnController.kt
package io.github.openwarpkit.warpscout.vpn

import android.content.Intent
import io.github.openwarpkit.warpscout.core.OperationRepository
import io.github.openwarpkit.warpscout.core.OperationRequest
import io.github.openwarpkit.warpscout.data.AccountStore
import io.github.openwarpkit.warpscout.data.ExportManager
import io.github.openwarpkit.warpscout.data.HistoryDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.amnezia.awg.backend.Tunnel
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

enum class AutoVpnPhase { IDLE, ACTIVATING, SCANNING, CONNECTING, CONNECTED, ERROR }
data class AutoVpnUiState(val phase: AutoVpnPhase = AutoVpnPhase.IDLE, val message: String? = null)

@Singleton
class AutoVpnController @Inject constructor(
    private val vpnManager: EmbeddedVpnManager,
    private val operations: OperationRepository,
    private val accountStore: AccountStore,
    private val exportManager: ExportManager,
    private val historyDao: HistoryDao
) {
    private val otpServerUrl = "http://warpactivator.mooo.com:65001/activate"
    private val cfApiBase = "https://api.devices.cloudflare.com/v0a4005/reg"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null
    private val mutableUiState = MutableStateFlow(AutoVpnUiState())
    val uiState: StateFlow<AutoVpnUiState> = mutableUiState.asStateFlow()

    init {
        scope.launch {
            vpnManager.state.collect { state ->
                if (state == Tunnel.State.UP) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.CONNECTED, "VPN подключен")
                } else if (mutableUiState.value.phase == AutoVpnPhase.CONNECTED) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.IDLE, null)
                }
            }
        }
    }

    fun prepareVpnIntent(): Intent? = vpnManager.prepareVpnIntent()

    fun toggle() {
        val current = mutableUiState.value.phase
        if (current in setOf(AutoVpnPhase.CONNECTED, AutoVpnPhase.SCANNING, AutoVpnPhase.CONNECTING, AutoVpnPhase.ACTIVATING)) {
            stopAll()
        } else {
            startAutoConnect()
        }
    }

    fun stopAll() {
        activeJob?.cancel()
        scope.launch {
            operations.stop()
            vpnManager.disconnect()
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.IDLE, null)
        }
    }

    fun activateWithOtp(code: String) {
        val cleanCode = code.trim()
        if (cleanCode.isBlank()) {
            mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Введите одноразовый пароль")
            return
        }
        activeJob?.cancel()
        activeJob = scope.launch {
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
                    val body = JSONObject().put("code", cleanCode).toString()
                    conn.outputStream.use { it.write(body.toByteArray()) }
                    val status = conn.responseCode
                    val respText = (if (status in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.readText().orEmpty()
                    conn.disconnect()
                    if (status !in 200..299) {
                        val err = runCatching { JSONObject(respText).optString("error") }.getOrNull()
                        throw IllegalStateException(err?.ifBlank { null } ?: "Неверный или использованный код ($status)")
                    }
                    JSONObject(respText).getJSONObject("account").toString()
                }
                accountStore.write(accountJson)
                accountStore.hasAccount()
                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.IDLE, "Доступ активирован. Запускаем VPN...")
                startAutoConnect()
            } catch (e: Exception) {
                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка активации")
            }
        }
    }

    fun startAutoConnect() {
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                val activeAcc = accountStore.current()
                if (activeAcc == null) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Нет активного профиля. Введите код доступа")
                    return@launch
                }
                if (isAccountRevoked(activeAcc.json)) {
                    accountStore.remove(activeAcc.number)
                    accountStore.hasAccount()
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Доступ был деактивирован. Требуется новый код")
                    return@launch
                }
                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.SCANNING, "Ищем рабочий сервер VPN...")
                val payload = JSONObject()
                    .put("protocol", "awg")
                    .put("autoI1", true)
                    .put("bestBy", "ping")
                    .put("timeout", 2)
                    .put("jobs", 12)
                    .toString()

                operations.start(OperationRequest(operation = "scan", payloadJson = payload, preset = "standard", protocol = "awg"))
                val finishedOp = operations.state.first { !it.running }
                val historyId = finishedOp.historyId
                if (historyId == null) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, finishedOp.errorMessage ?: "Не удалось найти сервер")
                    return@launch
                }
                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.CONNECTING, "Подключаем VPN...")
                val historyItem = withContext(Dispatchers.IO) { historyDao.findById(historyId) }
                if (historyItem == null) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, "Результат поиска не найден")
                    return@launch
                }
                val doc = exportManager.renderConfig(historyItem, "amneziawg", null)
                val ok = vpnManager.connect(doc.content)
                if (!ok) {
                    mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, vpnManager.error.value ?: "Ошибка подключения VPN")
                }
            } catch (e: Exception) {
                mutableUiState.value = AutoVpnUiState(AutoVpnPhase.ERROR, e.message ?: "Ошибка автоподключения")
            }
        }
    }

    private suspend fun isAccountRevoked(accountJson: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val acc = JSONObject(accountJson)
            val id = acc.getString("id")
            val token = acc.getString("token")
            val conn = (URL("$cfApiBase/$id").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $token")
                connectTimeout = 5000
                readTimeout = 5000
            }
            val code = conn.responseCode
            conn.disconnect()
            code == 401 || code == 404
        }.getOrDefault(false)
    }
}
EOF

echo "=== 4. Запускаем сборку APK ==="
cd /workspaces/warpscout-android/android
./gradlew assembleDebug --max-workers=2 -Dorg.gradle.jvmargs="-Xmx2048m" 2>&1 | tee ../build.log
