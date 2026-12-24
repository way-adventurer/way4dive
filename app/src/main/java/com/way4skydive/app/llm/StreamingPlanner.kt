package com.way4skydive.app.llm

import com.way4skydive.app.data.ModelConfig
import com.way4skydive.app.stream.Frame
import com.way4skydive.app.service.AccessibilityBridge
import java.io.EOFException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resumeWithException

data class Prediction(val action: AgentAction, val ttfaMs: Long, val tokens: Int,
                      val estimated: Boolean, val firstContentMs: Long, val boundary: String)

internal class StreamActionException(message: String, cause: Exception? = null) : IOException(message, cause)

internal class StreamingPlanner(private val http: OkHttpClient) {
    companion object {
        private val unsupported = ConcurrentHashMap.newKeySet<Pair<String, String>>()
    }
    private class Rejected(val code: Int) : IOException("HTTP $code，流式请求失败")

    suspend fun predict(c: ModelConfig, goal: String, frames: List<Frame>, nodes: String,
                        history: List<String>, json: Boolean = false): Prediction {
        c.validate()
        val key = c.baseUrl to c.modelId
        val start = System.nanoTime()
        val parts = JSONArray()
        val input = JSONObject().put("目标", goal).put("历史", JSONArray(history.takeLast(6))).put("控件", nodes)
        fun text(s: String) = JSONObject().put("type", "text").put("text", s)
        parts.put(text(input.toString()))
        for (frame in frames) {
            if (frames.size > 1) parts.put(text("t=${frame.time - frames.last().time}ms"))
            parts.put(JSONObject().put("type", "image_url").put("image_url",
                JSONObject().put("url", "data:image/jpeg;base64,${frame.jpeg}")))
        }
        val system = when {
            frames.isEmpty() -> "Reply with only NOOP followed by a newline."
            json -> "只输出下一步单个紧凑JSON，点击格式 {\"a\":\"tap\",\"x\":整数,\"y\":整数}，坐标左上到右下 0..1000。"
            else -> compactPrompt(c.safetyGuardEnabled)
        }
        val messages = JSONArray().put(JSONObject().put("role","system").put("content", system))
            .put(JSONObject().put("role","user").put("content", if (frames.isEmpty()) "NOOP" else parts))
        suspend fun attempt(fast: Boolean): Prediction {
            val body = JSONObject().put("model", c.modelId).put("messages", messages).put("stream", true)
                .put("max_tokens", if (fast) c.duplex.tokenCap else maxOf(c.duplex.tokenCap, c.maxTokens))
            if (fast) body.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            val request = Request.Builder().tag(this@StreamingPlanner).url(c.baseUrl.trimEnd('/').toHttpUrl().newBuilder()
                .addPathSegments("chat/completions").build()).header("Authorization", "Bearer ${c.apiKey}")
                .header("Accept", "text/event-stream")
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            return read(request, start)
        }
        if (key in unsupported && frames.isNotEmpty()) return attempt(false)
        return try {
            attempt(true).also { unsupported.remove(key) }
        } catch (e: Rejected) {
            if (e.code !in listOf(400, 422)) throw e
            attempt(false).also { unsupported.add(key) }
        }
    }

    private suspend fun read(request: Request, start: Long): Prediction = suspendCancellableCoroutine { cont ->
        val call = http.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cont.resumeWithException(IOException("流式连接中断（${e.javaClass.simpleName}）", e))
            }

            override fun onResponse(call: Call, response: Response) {
                val parsed = runCatching {
                    response.use {
                        if (!it.isSuccessful) throw Rejected(it.code)
                        // Abort the unread tail before close() can spend time draining the SSE body.
                        parse(it, start).also { call.cancel() }
                    }
                }
                cont.resumeWith(parsed)
            }
        })
    }

    private fun parse(response: Response, start: Long): Prediction {
        val source = response.body!!.source()
        val parser = CompactActionParser()
        val preview = StringBuilder()
        var reason = "未提供"
        var first = -1L
        var chunks = 0
        var usage = 0
        fun elapsed() = (System.nanoTime() - start) / 1_000_000
        fun result(a: AgentAction, boundary: String) =
            Prediction(a, elapsed(), if (usage > 0) usage else chunks, usage <= 0, first, boundary)

        fun fail(detail: String, cause: Exception? = null): Nothing {
            val raw = preview.toString()
            val prefix = raw.substring(0, raw.offsetByCodePoints(0, minOf(120, raw.codePointCount(0, raw.length))))
            AccessibilityBridge.log("流式解析失败 · ${detail.take(48)} · finish_reason=${reason.take(32)} · 原文=$prefix")
            throw StreamActionException(detail, cause)
        }

        fun action(delta: String? = null): AgentAction? = try {
            if (delta == null) parser.finish() else parser.push(delta)
        } catch (e: Exception) {
            val detail = when {
                reason == "length" -> "达到 Token 上限，动作不完整"
                e is org.json.JSONException -> "动作 JSON 格式错误"
                e is IllegalArgumentException && e.message != "Failed requirement." -> e.message ?: "动作参数错误"
                else -> "动作指令或坐标无效（${e.javaClass.simpleName}）"
            }
            fail(detail, e)
        }

        while (true) {
            val line = try {
                source.readUtf8Line()
            } catch (e: EOFException) {
                fail("SSE 数据提前中断", e)
            } ?: fail("SSE 未收到动作结束标记")
            if (!line.startsWith("data:")) continue
            val data = line.substring(5).trim()
            if (data == "[DONE]") return result(action()!!, "done")
            if (data.isEmpty()) continue
            val packet = try {
                JSONObject(data)
            } catch (e: org.json.JSONException) {
                fail("SSE 数据包不是有效 JSON", e)
            }
            if (packet.has("error")) throw IOException("服务端返回流式错误")
            usage = packet.optJSONObject("usage")?.optInt("completion_tokens") ?: usage
            val choice = packet.optJSONArray("choices")?.optJSONObject(0) ?: continue
            val rawReason = choice.opt("finish_reason")
            if (rawReason != null) reason = when (rawReason) {
                "" -> "\"\""
                "null" -> "\"null\""
                else -> rawReason.toString()
            }
            val boundary = (rawReason as? String)?.trim()?.lowercase()
            val content = choice.optJSONObject("delta")?.opt("content") as? String
            if (!content.isNullOrEmpty()) {
                if (first < 0) first = elapsed()
                chunks++
                // Keep at most 120 Unicode code points, including any skipped preamble.
                if (preview.length < 240) preview.append(content.take(240 - preview.length))
            }
            when (boundary) {
                null, "", "null", "stop", "length", "eos" -> Unit
                else -> throw IOException("流式服务终止输出（${boundary.take(32)}）")
            }
            if (!content.isNullOrEmpty()) action(content)?.let { return result(it, "delimiter") }
            if (boundary == "stop" || boundary == "length" || boundary == "eos") {
                return result(action()!!, boundary)
            }
        }
    }
}
