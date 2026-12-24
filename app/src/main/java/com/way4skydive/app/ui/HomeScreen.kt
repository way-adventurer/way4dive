package com.way4skydive.app.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import com.way4skydive.app.data.ModelConfig
import com.way4skydive.app.service.*

@Composable
private fun PermissionRow(icon: ImageVector, title: String, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.secondary)
        Text(title, Modifier.weight(1f))
        Text(if (enabled) "已开启" else "去开启 ›", color =
            if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun HomeScreen(config: ModelConfig, settings: () -> Unit) {
    val activity = LocalContext.current as Activity
    val lifecycle = (activity as LifecycleOwner).lifecycle
    val connected by AccessibilityBridge.isServiceConnected.collectAsState()
    val running by AccessibilityBridge.isOverlayRunning.collectAsState()
    val logs by AccessibilityBridge.logs.collectAsState()
    fun granted(name: String) = activity.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    var overlay by remember { mutableStateOf(Settings.canDrawOverlays(activity)) }
    var brightness by remember { mutableStateOf(Settings.System.canWrite(activity)) }
    var mic by remember { mutableStateOf(granted(Manifest.permission.RECORD_AUDIO)) }
    val audio = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { mic = it }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    DisposableEffect(lifecycle) {
        val listener = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                overlay = Settings.canDrawOverlays(activity)
                brightness = Settings.System.canWrite(activity)
                mic = granted(Manifest.permission.RECORD_AUDIO)
            }
        }
        lifecycle.addObserver(listener)
        onDispose {
            lifecycle.removeObserver(listener)
        }
    }
    val service = Intent(activity, FloatingOverlayService::class.java)
    fun toast(s: String) = Toast.makeText(activity, s, Toast.LENGTH_SHORT).show()
    fun launch(goal: String? = null) {
        if (config.apiKey.isBlank()) return settings()
        if (!connected || !overlay) return toast("请先开启无障碍和悬浮窗权限")
        if (AccessibilityBridge.agentState.value.running) return toast("请先停止当前任务")
        runCatching {
            if (config.duplex.video && !running) {
                (activity as com.way4skydive.app.MainActivity).requestProjection(goal)
                return
            }
            activity.startForegroundService(service.putExtra("goal", goal))
            if (goal != null) activity.moveTaskToBack(true)
            else if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }.onFailure { toast("启动失败，请检查系统权限") }
    }
    fun open(intent: Intent) {
        runCatching { activity.startActivity(intent) }.onFailure { toast("请在系统设置中手动开启权限") }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column {
            Text("Way4Skydive", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
            Text("Open-Source Skydive for Android", color = MaterialTheme.colorScheme.secondary)
        }
        Card(Modifier.fillMaxWidth()) {
            PermissionRow(Icons.Outlined.AccessibilityNew, "无障碍服务", connected) {
                open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            PermissionRow(Icons.Outlined.Layers, "悬浮窗", overlay) {
                open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${activity.packageName}")))
            }
            PermissionRow(Icons.Outlined.Brightness6, "亮度调节（可选）", brightness) {
                open(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${activity.packageName}")))
            }
            PermissionRow(Icons.Outlined.MicNone, "麦克风（可选）", mic) {
                if (!mic && !activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                    && activity.getPreferences(0).getBoolean("asked", false)) {
                    open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
                } else if (!mic) {
                    activity.getPreferences(0).edit().putBoolean("asked", true).apply()
                    audio.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
        if (config.apiKey.isEmpty()) {
            Text("请先设置模型和 API Key", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Button(onClick = { if (running) activity.stopService(service) else launch() },
            modifier = Modifier.fillMaxWidth().height(54.dp)) {
            Text(if (running) "关闭 Way4Skydive 悬浮胶囊" else "启动 Way4Skydive 悬浮胶囊")
        }
        Text("快捷指令", style = MaterialTheme.typography.titleMedium)
        listOf("打开设置查看电池", "打开浏览器搜索 OpenAI Skydive").forEach { goal ->
            Card(onClick = { launch(goal) }) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(goal, Modifier.weight(1f))
                    Icon(Icons.AutoMirrored.Filled.ArrowForward, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        Text("操作日志", style = MaterialTheme.typography.titleMedium)
        Surface(shape = MaterialTheme.shapes.medium) {
            LazyColumn(Modifier.fillMaxWidth().height(156.dp), contentPadding = PaddingValues(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (logs.isEmpty()) item { Text("暂无操作", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(logs) { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
