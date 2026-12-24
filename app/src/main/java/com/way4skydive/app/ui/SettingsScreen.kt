package com.way4skydive.app.ui

import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import com.way4skydive.app.data.*
import com.way4skydive.app.llm.LlmClient
import com.way4skydive.app.voice.AsrClient
import kotlinx.coroutines.*

@Composable
fun SettingsScreen(repo: SettingsRepository, saved: ModelConfig) {
    var draft by remember { mutableStateOf(saved) }
    var steps by remember { mutableStateOf(saved.maxSteps.toString()) }
    var delay by remember { mutableStateOf(saved.stepDelayMs.toString()) }
    var tokens by remember { mutableStateOf(saved.maxTokens.toString()) }
    var visible by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var testingAsr by remember { mutableStateOf(false) }
    var asrResult by remember(draft.asr, draft.baseUrl, draft.apiKey) { mutableStateOf<Result<String>?>(null) }
    var result by remember(draft, steps, delay, tokens) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun formConfig() = draft.copy(modelId = draft.modelId.trim(), baseUrl = draft.baseUrl.trim(),
            apiKey = draft.apiKey.trim(), maxSteps = steps.trim().toIntOrNull() ?: -1,
            stepDelayMs = delay.toLongOrNull() ?: 0, maxTokens = if (draft.protocol == ApiProtocol.OPENAI_COMPATIBLE)
                tokens.toIntOrNull() ?: 0 else draft.maxTokens,
            asr = draft.asr.run { copy(baseUrl = baseUrl.trim(), modelId = modelId.trim(), apiKey = apiKey.trim()) })
    fun applyChanges(test: Boolean) {
        val c = formConfig()
        busy = true
        scope.launch {
            try {
                c.validate()
                if (test) {
                    val start = SystemClock.elapsedRealtime()
                    val reply = LlmClient().testConnection(c)
                    result = (if (reply.isSuccess) if (reply.getOrNull() == "SSE OK") "流式探测成功" else "文本连接成功" else reply.exceptionOrNull()?.message.orEmpty()) +
                        " · ${SystemClock.elapsedRealtime()-start} ms"
                } else {
                    withContext(Dispatchers.IO) { repo.saveConfig(c) }
                    result = "配置已保存"
                }
            } catch (e: CancellationException) { throw e }
              catch (e: IllegalArgumentException) { result = e.message.orEmpty() }
              catch (_: Exception) { result = "保存或连接失败" }
            finally { busy = false }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("模型设置", style = MaterialTheme.typography.headlineMedium)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            presets.forEach { p ->
                FilterChip(draft.presetId == p.id, {
                    if (draft.presetId != p.id) {
                        draft = draft.copy(presetId = p.id, protocol = p.protocol, baseUrl = p.baseUrl,
                            modelId = p.defaultModel, fastMode = false, asr = draft.asr.copy(shareKey = false), apiKey = "", allowHttp = false)
                        visible = false
                    }
                }, { Text(p.displayName) }, enabled = !busy)
            }
        }
        Text(presets.firstOrNull { it.id == draft.presetId }?.description.orEmpty(),
            color = MaterialTheme.colorScheme.secondary)
        OutlinedTextField(draft.baseUrl, { draft = draft.copy(baseUrl = it, asr = draft.asr.copy(shareKey = false), apiKey = "", allowHttp = false) },
            Modifier.fillMaxWidth(), enabled = !busy, label = { Text("Base URL") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        if (draft.presetId == "custom" && draft.baseUrl.startsWith("http:", true)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("允许 HTTP 明文传输密钥和屏幕内容", Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                Switch(draft.allowHttp, { draft = draft.copy(allowHttp = it) }, enabled = !busy)
            }
        }
        OutlinedTextField(draft.apiKey, { draft = draft.copy(apiKey = it) },
            Modifier.fillMaxWidth(), enabled = !busy, label = { Text("API Key") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton({ visible = !visible }) {
                    Icon(if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        if (visible) "隐藏密钥" else "显示密钥")
                }
            })
        OutlinedTextField(draft.modelId, { draft = draft.copy(modelId = it) }, Modifier.fillMaxWidth(),
            enabled = !busy, label = { Text("Model ID") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val numeric = KeyboardOptions(keyboardType = KeyboardType.Number)
            OutlinedTextField(steps, { steps = it }, Modifier.weight(1f), label = { Text("最大步数") },
                enabled = !busy, keyboardOptions = numeric, singleLine = true)
            OutlinedTextField(delay, { delay = it }, Modifier.weight(1f), label = { Text("间隔 (ms)") },
                enabled = !busy, keyboardOptions = numeric, singleLine = true)
        }
        Text("0 = 不限步数（推荐，随时可点击或语音停止）", style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("敏感操作人工确认（关闭即全程免打扰自动执行）", Modifier.weight(1f))
            Switch(draft.safetyGuardEnabled, { draft = draft.copy(safetyGuardEnabled = it) }, enabled = !busy)
        }
        if (draft.protocol == ApiProtocol.OPENAI_COMPATIBLE && !draft.duplex.enabled) {
            OutlinedTextField(tokens, { tokens = it }, Modifier.fillMaxWidth(), enabled = !busy,
                label = { Text("最大输出 Token 数") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("极速模式（尝试关闭思考模式）", Modifier.weight(1f))
                Switch(draft.fastMode, { draft = draft.copy(fastMode = it) }, enabled = !busy)
            }
        }
        HorizontalDivider()
        DuplexSettings(draft.duplex, !busy, draft.protocol == ApiProtocol.OPENAI_COMPATIBLE) {
            draft = draft.copy(duplex = it)
        }
        HorizontalDivider()
        AsrSettings(draft, !busy) { draft = draft.copy(asr = it) }
        if (draft.asr.cloud) {
            OutlinedButton(onClick = {
                if (!busy) {
                    val config = formConfig()
                    busy = true
                    testingAsr = true
                    asrResult = null
                    scope.launch {
                        try {
                            asrResult = AsrClient().testConnection(config)
                        } finally {
                            testingAsr = false
                            busy = false
                        }
                    }
                }
            }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (testingAsr) "正在测试 ASR…" else "测试 ASR 连接")
            }
            asrResult?.let { reply ->
                Text(reply.getOrElse { it.message ?: "ASR 连接失败" },
                    color = if (reply.isSuccess) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("空闲时仅接受操作指令", Modifier.weight(1f))
            Switch(draft.requireCommandIntent, { draft = draft.copy(requireCommandIntent = it) }, enabled = !busy)
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (result.isNotBlank()) Text(result, color = MaterialTheme.colorScheme.primary)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton({ applyChanges(true) }, Modifier.weight(1f), enabled = !busy) { Text("测试主模型") }
            Button({ applyChanges(false) }, Modifier.weight(1f), enabled = !busy) { Text("保存配置") }
        }
        TextButton({
            scope.launch {
                busy = true
                try {
                    repo.clear()
                    draft = ModelConfig()
                    tokens = draft.maxTokens.toString()
                    steps = draft.maxSteps.toString()
                    delay = draft.stepDelayMs.toString()
                    visible = false
                } catch (_: java.io.IOException) { result = "清除失败" }
                finally { busy = false }
            }
        }, enabled = !busy) { Text("清除本机配置") }
    }
}

@Composable
private fun AsrSettings(config: ModelConfig, enabled: Boolean, change: (AsrConfig) -> Unit) {
    val a = config.asr
    var reveal by remember(a.baseUrl, a.cloud) { mutableStateOf(false) }
    val current = asrPresets.firstOrNull { it.url == a.baseUrl && it.model == a.modelId } ?: asrPresets.last()
    var preset by remember(a.cloud) { mutableStateOf(current) }
    Text("语音识别（ASR）", style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        FilterChip(!a.cloud, { change(a.copy(cloud = false)) }, { Text("系统语音") }, enabled = enabled)
        FilterChip(a.cloud, { change(a.copy(cloud = true)) }, { Text("云端 ASR") }, enabled = enabled)
    }
    if (!a.cloud) return
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        asrPresets.forEach { p ->
            FilterChip(p == preset, {
                if (p != preset) {
                    preset = p
                    change(AsrConfig(true, p.url, p.model))
                }
            }, { Text(p.name) }, enabled = enabled)
        }
    }
    OutlinedTextField(a.baseUrl, {
        preset = asrPresets.last()
        change(a.copy(baseUrl = it, apiKey = "", shareKey = false, allowHttp = false))
    }, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text("ASR Base URL") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    if (a.baseUrl.startsWith("http:", true)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("允许 HTTP 明文发送录音和密钥", Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
            Switch(a.allowHttp, { change(a.copy(allowHttp = it)) }, enabled = enabled)
        }
    }
    OutlinedTextField(a.apiKey, { change(a.copy(apiKey = it, shareKey = false)) },
        Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text("ASR API Key（留空复用主 Key）") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton({ reveal = !reveal }) {
                Icon(if (reveal) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    if (reveal) "隐藏 ASR 密钥" else "显示 ASR 密钥")
            }
        })
    if (a.apiKey.isBlank() && a.baseUrl.isNotBlank() && a.baseUrl.trimEnd('/') != config.baseUrl.trimEnd('/')) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(a.shareKey, { change(a.copy(shareKey = it)) }, enabled = enabled)
            Text("允许向 ${a.baseUrl} 发送主 Key", style = MaterialTheme.typography.bodySmall)
        }
    }
    OutlinedTextField(a.modelId, {
        preset = asrPresets.last()
        change(a.copy(modelId = it))
    }, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true, label = { Text("ASR Model ID") })
    Text("开启持续语音后，检测到的语音片段将上传至此地址。", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun DuplexSettings(d: DuplexConfig, enabled: Boolean, compatible: Boolean, change: (DuplexConfig) -> Unit) {
    Text("实时控制", style = MaterialTheme.typography.titleMedium)
    @Composable fun toggle(title: String, checked: Boolean, set: (Boolean) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f))
            Switch(checked, set, enabled = enabled)
        }
    }
    @Composable fun choices(values: List<String>, selected: Int, set: (Int) -> Unit) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            values.forEachIndexed { index, value ->
                FilterChip(selected == index, { set(index) }, { Text(value) }, enabled = enabled)
            }
        }
    }
    choices(listOf("Drive 代操", "Guide 指引", "Dry-Run 演练"), d.execution.ordinal) {
        change(d.copy(execution = ExecutionMode.entries[it]))
    }
    toggle("简短语音反馈", d.speak) { change(d.copy(speak = it)) }
    toggle("高速录屏（重启胶囊后授权）", d.video) { change(d.copy(video = it)) }
    if (d.video) choices((1..5).map { "$it FPS" }, d.captureFps-1) { change(d.copy(captureFps = it+1)) }
    if (!compatible) return
    toggle("全双工流式推理", d.enabled) { change(d.copy(enabled = it)) }
    if (!d.enabled) return
    Text("流式输出上限 · ${d.tokenCap} tokens（尝试关闭思考）")
    Slider(d.tokenCap.toFloat(), { change(d.copy(tokenCap = it.toInt())) },
        valueRange = 32f..128f, steps = 95, enabled = enabled)
    if (!d.video) return
    choices(listOf("自适应多帧", "高频单帧"), d.duplexInferenceMode.ordinal) {
        change(d.copy(duplexInferenceMode = InferenceMode.entries[it],
            minDispatchIntervalMs = if (it == 0) 1000 else 200, maxInFlight = it+1))
    }
    choices(listOf("单路请求", "双路并发"), d.maxInFlight-1) { change(d.copy(maxInFlight = it+1)) }
    Text("最短请求间隔 · ${d.minDispatchIntervalMs} ms")
    Slider(d.minDispatchIntervalMs.toFloat(), { change(d.copy(minDispatchIntervalMs = it.toLong())) },
        valueRange = 200f..2000f, steps = 17, enabled = enabled)
    if (d.minDispatchIntervalMs < 1000) Text("可能超过 60 RPM 配额", color = MaterialTheme.colorScheme.error)
}
