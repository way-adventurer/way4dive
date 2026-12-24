package com.way4skydive.app.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class ApiProtocol { OPENAI_COMPATIBLE, ANTHROPIC, GEMINI }

data class ModelPreset(
    val id: String, val displayName: String, val protocol: ApiProtocol,
    val baseUrl: String, val defaultModel: String, val description: String
)

private const val CN = "https://dashscope.aliyuncs.com/compatible-mode/v1"
private const val GOOGLE = "https://generativelanguage.googleapis.com/v1beta"
private val compatible = ApiProtocol.OPENAI_COMPATIBLE

private val qwen = ModelPreset("cn", "Qwen4", compatible, CN, "qwen4-max", "阿里云百炼")

val presets = listOf(
    ModelPreset("custom", "自定义", compatible, "", "", "OpenAI 兼容接口 · 内网或本地模型"),
    qwen,
    ModelPreset("openai", "OpenAI", compatible, "https://api.openai.com/v1", "gpt-4o", "Chat Completions"),
    ModelPreset("google", "Gemini", compatible, "$GOOGLE/openai", "gemini-2.5-pro", "Google · OpenAI 兼容"),
    ModelPreset("claude", "Claude", ApiProtocol.ANTHROPIC, "https://api.anthropic.com/v1", "claude-sonnet-4-20250514", "Anthropic Messages"),
    ModelPreset("router", "OpenRouter", compatible, "https://openrouter.ai/api/v1", "openai/gpt-4o", "多模型聚合路由")
)

internal fun ModelConfig.resolvePreset(): ModelConfig =
    if (presets.any { it.id == presetId }) this else copy(presetId = "custom")

data class ModelConfig(
    val presetId: String = qwen.id,
    val protocol: ApiProtocol = compatible,
    val baseUrl: String = CN,
    val apiKey: String = "",
    val modelId: String = qwen.defaultModel,
    val maxSteps: Int = 0,
    val stepDelayMs: Long = 800,
    val safetyGuardEnabled: Boolean = false,
    val allowHttp: Boolean = false,
    val maxTokens: Int = 1024,
    val fastMode: Boolean = false,
    val asr: AsrConfig = AsrConfig(),
    val duplex: DuplexConfig = DuplexConfig(),
    val requireCommandIntent: Boolean = true
) {
    fun validate() {
        duplex.validate()
        require(maxTokens in 1..131072) { "最大输出 Token 数应为 1–131072" }
        val url = baseUrl.toHttpUrlOrNull()
        require(url != null && (url.isHttps || allowHttp && presetId == "custom") &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
            "请检查地址，默认仅限 HTTPS，不能含凭据或查询参数"
        }
        require(modelId.isNotBlank() && modelId !in listOf(".", "..")) { "请填写模型 ID" }
        require(apiKey.isNotBlank() && apiKey.all { it.code in 33..126 }) { "请填写有效 API Key" }
        require(maxSteps >= 0 && stepDelayMs in 300..30000) { "步数须为 0 或正整数，间隔 300–30000 ms" }
    }
}
