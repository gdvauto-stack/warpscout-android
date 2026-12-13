package io.github.openwarpkit.warpscout.ui.components

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.openwarpkit.warpscout.vpn.AutoVpnController
import io.github.openwarpkit.warpscout.BuildConfig
import io.github.openwarpkit.warpscout.data.UpdateChecker
import io.github.openwarpkit.warpscout.data.UpdateResult
import io.github.openwarpkit.warpscout.vpn.AutoVpnPhase

@Composable
fun SimpleVpnHomeScreen(controller: AutoVpnController, onOpenExpertMode: () -> Unit, onInstallUpdate: ((UpdateResult) -> Unit)? = null) {
    val state by controller.uiState.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var batteryUnrestricted by remember {
        mutableStateOf(
            runCatching {
                (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
            }.getOrDefault(true)
        )
    }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = runCatching {
                    (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
                }.getOrDefault(true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) controller.startAutoConnect()
    }
    val isBusy = state.phase in setOf(AutoVpnPhase.ACTIVATING, AutoVpnPhase.SCANNING, AutoVpnPhase.CONNECTING)
    val isConnected = state.phase == AutoVpnPhase.CONNECTED
    var updateInfo by remember { mutableStateOf<UpdateResult?>(null) }
    var checkTrigger by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.phase, checkTrigger) {
        if (updateInfo == null) {
            runCatching {
                val res = UpdateChecker().check()
                if (res.updateAvailable) updateInfo = res
            }
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            var secretTaps by remember { mutableIntStateOf(0) }
            var lastTapTime by remember { mutableLongStateOf(0L) }
            Text(
                text = "VPN",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    val now = System.currentTimeMillis()
                    secretTaps = if (now - lastTapTime < 1500L) secretTaps + 1 else 1
                    lastTapTime = now
                    if (secretTaps >= 7) {
                        secretTaps = 0
                        onOpenExpertMode()
                    }
                }
            )
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Button(
                    onClick = {
                        if (!isConnected && !isBusy) {
                            controller.prepareVpnIntent()?.let { launcher.launch(it); return@Button }
                        }
                        controller.toggle()
                    },
                    shape = CircleShape,
                    modifier = Modifier.size(190.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = when {
                            isConnected -> MaterialTheme.colorScheme.primary
                            isBusy -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = when {
                            isConnected -> MaterialTheme.colorScheme.onPrimary
                            isBusy -> MaterialTheme.colorScheme.onSecondary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (isBusy) {
                            CircularProgressIndicator(Modifier.size(36.dp), color = MaterialTheme.colorScheme.onSecondary, strokeWidth = 3.dp)
                            Spacer(Modifier.height(10.dp))
                        }
                        Text(
                            text = when { isConnected -> "ОТКЛЮЧИТЬ"; isBusy -> "СТОП"; else -> "ПОДКЛЮЧИТЬ" },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                Spacer(Modifier.height(28.dp))
                Text(
                    text = when {
                        isConnected -> "Защита включена"
                        isBusy -> "Настройка соединения..."
                        state.phase == AutoVpnPhase.ERROR -> "Ошибка подключения"
                        else -> "Отключено"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (state.phase == AutoVpnPhase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = state.message ?: "Нажмите на кнопку выше для запуска",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!batteryUnrestricted) {
                OutlinedButton(
                    onClick = {
                        val opened = runCatching {
                            ctx.startActivity(
                                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                            true
                        }.getOrDefault(false)
                        if (!opened) {
                            runCatching {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    }
                ) {
                    Text("⚡ Разрешить работу в фоне")
                }
            } else {
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
fun AutoVpnBanner(controller: AutoVpnController, onBackToSimple: () -> Unit) {
    val state by controller.uiState.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var batteryUnrestricted by remember {
        mutableStateOf(
            runCatching {
                (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
            }.getOrDefault(true)
        )
    }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = runCatching {
                    (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
                }.getOrDefault(true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val isBusy = state.phase in setOf(AutoVpnPhase.ACTIVATING, AutoVpnPhase.SCANNING, AutoVpnPhase.CONNECTING)
    val isConnected = state.phase == AutoVpnPhase.CONNECTED
    var updateInfo by remember { mutableStateOf<UpdateResult?>(null) }
    var checkTrigger by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.phase, checkTrigger) {
        if (updateInfo == null) {
            runCatching {
                val res = UpdateChecker().check()
                if (res.updateAvailable) updateInfo = res
            }
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = if (isConnected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBackToSimple) { Text("← Назад") }
            Text(state.message ?: if (isConnected) "VPN Активен" else "Отключено", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
            Button(onClick = { controller.toggle() }) { Text(if (isConnected) "Откл." else if (isBusy) "Стоп" else "Вкл.") }
        }
    }
}

@Composable
fun OtpActivationScreen(controller: AutoVpnController) {
    val state by controller.uiState.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var batteryUnrestricted by remember {
        mutableStateOf(
            runCatching {
                (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
            }.getOrDefault(true)
        )
    }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = runCatching {
                    (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
                }.getOrDefault(true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    var userName by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var showManualCode by rememberSaveable { mutableStateOf(false) }
    val isBusy = state.phase in setOf(AutoVpnPhase.ACTIVATING, AutoVpnPhase.SCANNING, AutoVpnPhase.CONNECTING)

    val autoLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) controller.requestAndActivate(userName, afterVpnSwitch = true)
    }
    val manualLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) controller.activateWithOtp(code, afterVpnSwitch = true)
    }

    Column(modifier = Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Подключение VPN", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text("Укажите ваше имя и нажмите кнопку ниже для автоматической активации.", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(20.dp))

        if (!showManualCode) {
            OutlinedTextField(value = userName, onValueChange = { userName = it }, label = { Text("Ваше имя (например, Иван)") }, singleLine = true, enabled = !isBusy, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(16.dp))
            if (isBusy) {
                CircularProgressIndicator()
                Spacer(Modifier.height(8.dp))
                Text(state.message ?: "Запрос доступа...")
            } else {
                Button(
                    onClick = {
                        controller.prepareVpnIntent()?.let { autoLauncher.launch(it) }
                            ?: controller.requestAndActivate(userName, afterVpnSwitch = false)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Запросить доступ и подключить") }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { showManualCode = true }) { Text("У меня уже есть код") }
            }
        } else {
            OutlinedTextField(value = code, onValueChange = { code = it }, label = { Text("Одноразовый пароль") }, singleLine = true, enabled = !isBusy, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(16.dp))
            if (isBusy) {
                CircularProgressIndicator()
                Spacer(Modifier.height(8.dp))
                Text(state.message ?: "Активация...")
            } else {
                Button(
                    onClick = {
                        controller.prepareVpnIntent()?.let { manualLauncher.launch(it) }
                            ?: controller.activateWithOtp(code, afterVpnSwitch = false)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Активировать по коду") }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { showManualCode = false }) { Text("← Запросить код автоматически") }
            }
        }

        if (state.phase == AutoVpnPhase.ERROR && state.message != null) {
            Spacer(Modifier.height(12.dp))
            Text(state.message!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }
    }
}
