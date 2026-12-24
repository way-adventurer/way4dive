package com.way4skydive.app.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class AsrPreset(val name: String, val url: String, val model: String)

val asrPresets = listOf(
    AsrPreset("SiliconFlow", "https://api.siliconflow.cn/v1", "FunAudioLLM/SenseVoiceSmall"),
    AsrPreset("Groq", "https://api.groq.com/openai/v1", "whisper-large-v3-turbo"),
    AsrPreset("OpenAI", "https://api.openai.com/v1", "whisper-1"),
    AsrPreset("自定义", "", "")
)

data class AsrConfig(
    val cloud: Boolean = false,
    val baseUrl: String = asrPresets.first().url,
    val modelId: String = asrPresets.first().model,
    val apiKey: String = "",
    val shareKey: Boolean = false,
    val allowHttp: Boolean = false
) {
    fun credential(main: ModelConfig): String {
        val url = baseUrl.toHttpUrlOrNull()
        require(url != null && (url.isHttps || allowHttp) && url.username.isEmpty() &&
            url.password.isEmpty() && url.query == null && url.fragment == null) {
            "请检查 ASR 地址及 HTTP 授权"
        }
        require(modelId.isNotBlank()) { "请填写 ASR Model ID" }
        val key = apiKey.ifBlank {
            require(shareKey || baseUrl.trimEnd('/') == main.baseUrl.trimEnd('/')) {
                "请填写 ASR Key 或确认向该地址发送主 Key"
            }
            main.apiKey
        }
        require(key.isNotBlank() && key.all { it.code in 33..126 }) { "请检查 ASR Key" }
        return key
    }
}
