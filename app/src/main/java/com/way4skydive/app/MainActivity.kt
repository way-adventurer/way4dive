package com.way4skydive.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import com.way4skydive.app.ui.*
import com.way4skydive.app.ui.theme.DiveTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn

class MainActivity : ComponentActivity() {
    private var pendingGoal: String? = null
    private val captureConsent = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val service = android.content.Intent(this, com.way4skydive.app.service.FloatingOverlayService::class.java)
            .putExtra("goal", pendingGoal)
        if (result.resultCode == RESULT_OK && result.data != null) {
            service.putExtra("projection", result.data)
        } else android.widget.Toast.makeText(this, "未授权录屏，使用单帧截图", android.widget.Toast.LENGTH_SHORT).show()
        runCatching {
            startForegroundService(service)
            if (pendingGoal != null) moveTaskToBack(true)
        }.onFailure {
            android.widget.Toast.makeText(this, "启动失败，请检查权限", android.widget.Toast.LENGTH_SHORT).show()
        }
        pendingGoal = null
    }

    fun requestProjection(goal: String?) {
        pendingGoal = goal
        val manager = getSystemService(android.media.projection.MediaProjectionManager::class.java)!!
        captureConsent.launch(if (android.os.Build.VERSION.SDK_INT >= 34)
            manager.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val repo = Way4SkydiveApp.instance.settingsRepository
        setContent {
            DiveTheme {
                var settings by rememberSaveable { mutableStateOf(false) }
                var failed by remember { mutableStateOf(false) }
                val config by remember {
                    repo.configFlow.flowOn(Dispatchers.IO).catch { failed = true }
                }.collectAsState(initial = null)
                Scaffold(bottomBar = {
                    NavigationBar {
                        NavigationBarItem(!settings, { settings = false },
                            { Icon(Icons.Outlined.Home, null) }, label = { Text("首页") })
                        NavigationBarItem(settings, { settings = true },
                            { Icon(Icons.Outlined.Tune, null) }, label = { Text("模型设置") })
                    }
                }) { insets ->
                    Box(Modifier.padding(insets).fillMaxSize().imePadding()) {
                        val current = config
                        when {
                            failed -> Text("读取配置失败，请检查设备存储")
                            current == null -> CircularProgressIndicator()
                            settings -> SettingsScreen(repo, current)
                            else -> HomeScreen(current) { settings = true }
                        }
                    }
                }
            }
        }
    }
}
