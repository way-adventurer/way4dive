package com.way4skydive.app.stream

import com.way4skydive.app.agent.inferAction
import com.way4skydive.app.data.ModelConfig
import com.way4skydive.app.data.readTokenCap
import com.way4skydive.app.llm.*
import com.way4skydive.app.service.AccessibilityBridge
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class StreamRecoveryTest {
    private val config = ModelConfig(apiKey = "dummy")
    private val frames = listOf(Frame(1, "earlier", Motion.STATIC), Frame(2, "latest", Motion.STATIC))
    private val requests = mutableListOf<JSONObject>()
    private fun packet(content: String, reason: Any) = "data: " + JSONObject().put("choices",
        JSONArray().put(JSONObject().put("finish_reason", reason)
            .put("delta", JSONObject().put("content", content)))) + "\n\n"

    private fun client(first: String, fallback: String = "", status: Int = 200): LlmClient {
        requests.clear()
        return LlmClient(OkHttpClient.Builder().addInterceptor { chain ->
            val json = JSONObject(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
            requests.add(json)
            val body = if (json.optBoolean("stream")) first else fallback
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(status).message("mock").body(body.toResponseBody()).build()
        }.build())
    }

    private suspend fun infer(c: LlmClient) = inferAction(c, config, true, "目标", listOf("历史"), "控件", frames)

    @Test fun upgradeOldDefaultOnlyAndRespectNewExplicitSetting() {
        assertEquals(96, readTokenCap(null, null))
        assertEquals(96, readTokenCap(null, 64))
        assertEquals(112, readTokenCap(null, 112))
        assertEquals(64, readTokenCap(64, null))
    }

    @Test fun emptyAndNullReasonsAreNotTerminal() = runBlocking {
        val result = infer(client(packet("T", "") + packet("AP (25", "null") +
            packet("0, 80", JSONObject.NULL) + packet("0) 说明", "length")))
        assertEquals("length", result.boundary)
        assertEquals(250, result.action.x)
        assertEquals(800, result.action.y)
        assertEquals(1, requests.size)
    }

    @Test fun stopEosAndLengthFlushTheLastLine() = runBlocking {
        for (reason in listOf("stop","eos","length")) {
            val prediction = infer(client(packet("TYPE 500 120 搜索 A12", reason)))
            assertEquals("搜索 A12", prediction.action.text)
            assertEquals(reason, prediction.boundary)
        }
    }

    @Test fun ignoresPreambleFencesAndHumanExplanations() {
        val parser = CompactActionParser()
        assertNull(parser.push("\n下一步操作如下：\r\n```d"))
        assertNull(parser.push("sl\n\nTAP (250,"))
        assertEquals(800, parser.push(" 800) 说明\n```\n")!!.y)
        for (line in listOf("TAP 250, 800", "TAP 250 800 点击设置", "TAP（250，800）")) {
            assertEquals(250, CompactActionParser().push("$line\n")!!.x)
        }
        assertEquals(200, CompactActionParser().push("SWIPE (500, 800) -> (500, 200) 滑动\n")!!.y2)
        assertEquals("2026 年 12 月", CompactActionParser().push("TYPE (10, 20) 2026 年 12 月\n")!!.text)
        for ((cmd, key) in mapOf("HOME" to "home","BACK" to "back","NOOP" to "wait","WAIT" to "wait")) {
            assertEquals(key, CompactActionParser().push("$cmd 说明\n")!!.action)
        }
    }

    @Test fun allShortJsonAliasesUseNormalValidation() {
        val names = listOf("tap","swipe","type","back","home","wait","ask_confirm","done")
        "tsibhncd".forEachIndexed { i, name ->
            val json = JSONObject().put("a", name.toString()).put("t", "内容")
            if (i <= 2) json.put("x", 250).put("y", 800)
            if (i == 1) json.put("x2", 400).put("y2", 50)
            val result = CompactActionParser().push("说明\n```json\n$json\n```")!!
            assertEquals(names[i], result.action)
            if (i == 2) assertEquals("内容", result.text)
            if (i == 6) assertEquals("内容", result.reason)
            if (i == 7) assertEquals("内容", result.summary)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CompactActionParser().push("""{"a":"t","x":1001,"y":5}""")
        }
    }

    @Test fun truncatedStreamLogsRawPrefixAndRetriesLatestImageOnly() = runBlocking {
        val prefix = "引".repeat(120)
        val output = prefix + "隐藏后缀\nTAP 25"
        val reply = """{"action":"tap","status":"点按","x":123,"y":456}"""
        val result = infer(client(packet(output, "length"),
            """{"choices":[{"message":{"content":${JSONObject.quote(reply)}}}]}"""))
        assertEquals(2, requests.size)
        assertEquals(96, requests.first().getInt("max_tokens"))
        assertFalse(requests.last().optBoolean("stream"))
        val body = requests.last().toString()
        assertTrue(body.contains("latest") && !body.contains("earlier"))
        assertTrue(body.contains("目标") && body.contains("历史") && body.contains("控件"))
        assertEquals("fallback", result.boundary)
        assertEquals(456, result.action.y)
        val log = AccessibilityBridge.logs.value.first { it.contains(prefix) }
        assertTrue(log.contains("finish_reason=length") && !log.contains("隐藏后缀"))
    }

    @Test fun fallbackIsBoundedAndHttpErrorsNeverTriggerIt() = runBlocking {
        for (bad in listOf(packet("TAP 10", "stop"), "data: invalid\n", packet("TAP 20", ""))) {
            assertTrue(runCatching { infer(client(bad, "invalid")) }.exceptionOrNull() is IOException)
            assertEquals(2, requests.size)
        }
        for (status in listOf(401,429,503)) {
            val error = runCatching { infer(client("",status = status)) }.exceptionOrNull()
            assertTrue(error is IOException && error.message!!.contains("$status"))
            assertEquals(1, requests.size)
        }
        val filtered = runCatching { infer(client(packet("HOME", "content_filter"))) }
        assertTrue(filtered.isFailure)
        assertEquals(1, requests.size)
    }
}
