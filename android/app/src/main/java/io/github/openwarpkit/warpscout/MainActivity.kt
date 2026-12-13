package io.github.openwarpkit.warpscout

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dagger.hilt.android.AndroidEntryPoint
import io.github.openwarpkit.warpscout.ui.WarpScoutApp
import java.io.File

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val crashFile = File(filesDir, "last_crash.txt")
        val initialCrash = if (crashFile.exists()) crashFile.readText() else null

        setContent {
            var crashText by remember { mutableStateOf(initialCrash) }
            if (crashText != null) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .padding(16.dp)
                    ) {
                        Text("Отчет об ошибке (Crash Log)", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(8.dp))
                        Row {
                            Button(onClick = {
                                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("crash", crashText))
                            }) { Text("Скопировать") }
                            Spacer(Modifier.width(8.dp))
                            Button(onClick = {
                                crashFile.delete()
                                crashText = null
                            }) { Text("Закрыть") }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = crashText!!,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.verticalScroll(rememberScrollState())
                        )
                    }
                }
            } else {
                WarpScoutApp()
            }
        }
    }
}
