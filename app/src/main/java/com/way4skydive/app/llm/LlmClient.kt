package com.way4skydive.app.llm

import com.way4skydive.app.data.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private fun obj(vararg fields: Pair<String, Any>) = JSONObject(mapOf(*fields))
private fun array(vararg values: Any) = JSONArray(values.toList())

class LlmClient(private val http: OkHttpClient = shared) {
    companion object {
        private val shared = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS).followRedirects(false).build()
    }

    private val stream = StreamingPlanner(http)

    fun cancelInFlight() {
        // The dispatcher is shared with connection tests. Only abort calls owned by this client.
        val dispatcher = http.dispatcher
        (dispatcher.runningCalls() + dispatcher.queuedCalls()).forEach { call ->
            if (call.request().tag() === stream) call.cancel()
        }
    }

    suspend fun streamNextAction(c: ModelConfig, goal: String, frames: List<com.way4skydive.app.stream.Frame>,
                                 nodes: String, history: List<String>): Prediction =
        stream.predict(c, goal, frames, nodes, history)

    // Cancelling the owning task also cancels both SSE and non-streaming calls via invokeOnCancellation.
    suspend fun requestNextAction(c: ModelConfig, goal: String, screenshotBase64: String,
                                  uiNodesText: String, history: List<String>): AgentAction {
        val prompt = obj("目标" to goal, "历史" to JSONArray(history.takeLast(6)), "控件" to uiNodesText)
        val raw = send(c, prompt.toString(), screenshotBase64)
        return try { AgentAction.parse(raw) } catch (_: Exception) {
            throw IOException("模型动作格式无效，已停止")
        }
    }

    suspend fun testConnection(config: ModelConfig): Result<String> = try {
        if (config.protocol == ApiProtocol.OPENAI_COMPATIBLE && config.duplex.enabled) {
            val probe = stream.predict(config, "NOOP", emptyList(), "", emptyList())
            require(probe.action.action == "wait") { "流式探测未返回 NOOP" }
            Result.success("SSE OK")
        } else Result.success(send(config, "Reply OK", null))
    } catch (e: CancellationException) { throw e }
      catch (e: Exception) { Result.failure(e) }

    internal fun request(c: ModelConfig, text: String, image: String?): Request {
        c.validate()
        val url = c.baseUrl.trimEnd('/').toHttpUrl().newBuilder()
        val req = Request.Builder()
        val system = if (image == null) "Reply OK" else systemPrompt(c.safetyGuardEnabled)
        val block = obj("type" to "text", "text" to text)
        val body = when (c.protocol) {
            ApiProtocol.OPENAI_COMPATIBLE -> {
                url.addPathSegments("chat/completions")
                req.header("Authorization", "Bearer ${c.apiKey}")
                val parts: Any = if (image == null) text else array(block,
                    obj("type" to "image_url", "image_url" to obj("url" to "data:image/jpeg;base64,$image")))
                obj("model" to c.modelId, "max_tokens" to c.maxTokens, "messages" to array(
                    obj("role" to "system", "content" to system), obj("role" to "user", "content" to parts))).apply {
                    if (c.fastMode) put("enable_thinking", false)
                }
            }
            ApiProtocol.ANTHROPIC -> {
                url.addPathSegment("messages")
                req.header("x-api-key", c.apiKey).header("anthropic-version", "2023-06-01")
                val parts = array(block)
                if (image != null) parts.put(obj("type" to "image", "source" to
                    obj("type" to "base64", "media_type" to "image/jpeg", "data" to image)))
                obj("model" to c.modelId, "max_tokens" to 1024, "system" to system,
                    "messages" to array(obj("role" to "user", "content" to parts)))
            }
            ApiProtocol.GEMINI -> {
                url.addPathSegment("models").addPathSegment("${c.modelId}:generateContent")
                    .addQueryParameter("key", c.apiKey)
                val parts = array(obj("text" to text))
                if (image != null) parts.put(obj("inline_data" to obj("mime_type" to "image/jpeg", "data" to image)))
                obj("system_instruction" to obj("parts" to array(obj("text" to system))),
                    "contents" to array(obj("role" to "user", "parts" to parts)))
            }
        }
        return req.tag(stream).url(url.build()).post(body.toString().toRequestBody("application/json".toMediaType())).build()
    }

    internal fun extract(protocol: ApiProtocol, json: JSONObject): String {
        if (protocol == ApiProtocol.OPENAI_COMPATIBLE) {
            return json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").get("content") as String
        }
        val parts = if (protocol == ApiProtocol.GEMINI)
            json.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
        else json.getJSONArray("content")
        return (0 until parts.length()).map { parts.getJSONObject(it) }
            .filterNot { it.optBoolean("thought") }.joinToString("") { it.opt("text") as? String ?: "" }
    }

    private suspend fun send(c: ModelConfig, text: String, image: String?): String = withContext(Dispatchers.IO) {
        val call = http.newCall(request(c, text, image))
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(IOException("连接失败，请检查网络和地址"))
                }

                override fun onResponse(call: Call, response: Response) = response.use {
                    if (!it.isSuccessful) {
                        cont.resumeWithException(IOException("HTTP ${it.code}，请检查模型、密钥和额度"))
                    } else {
                        val answer = runCatching { extract(c.protocol, JSONObject(it.body!!.string())) }.getOrNull()
                        if (answer.isNullOrBlank()) cont.resumeWithException(IOException("模型未返回有效文本"))
                        else cont.resume(answer)
                    }
                }
            })
        }
    }
}
