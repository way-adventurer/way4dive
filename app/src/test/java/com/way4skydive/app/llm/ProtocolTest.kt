package com.way4skydive.app.llm

import com.way4skydive.app.data.*
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun sixPresetsKeepQwenAsDefault() {
        assertEquals(listOf("custom", "cn", "openai", "google", "claude", "router"), presets.map { it.id })
        assertEquals(listOf("自定义", "Qwen4", "OpenAI", "Gemini", "Claude", "OpenRouter"), presets.map { it.displayName })
        assertEquals("cn", ModelConfig().presetId)
        assertEquals("qwen4-max", ModelConfig().modelId)
        for (preset in presets) {
            val config = ModelConfig(presetId = preset.id)
            assertSame(config, config.resolvePreset())
        }
    }

    @Test fun removedPresetsKeepCredentialsAndProtocol() {
        for (id in listOf("sg", "fast", "native", "deepseek", "unknown")) {
            val old = ModelConfig(presetId = id, baseUrl = "https://example.org/v1",
                protocol = if (id == "native") ApiProtocol.GEMINI else ApiProtocol.OPENAI_COMPATIBLE,
                modelId = "existing-model", apiKey = "existing-key")
            assertEquals(old.copy(presetId = "custom"), old.resolvePreset())
        }
    }

    @Test fun directionsMapToExactFingerCoordinatesAcrossProtocols() {
        val cases = mapOf(
            "SWIPE_UP" to listOf(500, 780, 500, 280),
            "SWIPE_DOWN" to listOf(500, 280, 500, 780),
            "SWIPE_LEFT" to listOf(820, 500, 180, 500),
            "SWIPE_RIGHT" to listOf(180, 500, 820, 500)
        )
        for ((verb, expected) in cases) {
            val parser = CompactActionParser()
            assertNull(parser.push("SWIPE_"))
            val actions = listOf(
                parser.push(verb.removePrefix("SWIPE_") + "\n")!!,
                CompactActionParser().push("""{"a":"$verb"}""")!!,
                AgentAction.parse("""{"action":"${verb.lowercase()}","x":1,"y":2,"x2":3,"y2":4}""")
            )
            for (action in actions) {
                assertEquals("swipe", action.action)
                assertEquals(expected, listOf(action.x, action.y, action.x2, action.y2))
            }
        }
    }

    @Test fun customDragAndSingleGestureHaveDistinctScopes() {
        val drag = CompactActionParser().push("SWIPE 123 456 789 100\n")!!
        assertEquals(listOf(123,456,789,100), listOf(drag.x,drag.y,drag.x2,drag.y2))
        for ((word, direction) in listOf("上","下","左","右").zip(SwipeDirection.entries)) {
            assertEquals(direction, SwipeDirection.singleGoal("请往${word}滑一下。"))
            assertEquals(direction, SwipeDirection.singleGoal("${word}滑"))
        }
        assertNull(SwipeDirection.singleGoal("向上滑两次"))
        assertNull(SwipeDirection.singleGoal("往上滑一下再打开设置"))
        assertNull(SwipeDirection.singleGoal("不要往下滑"))
        assertTrue(runCatching { CompactActionParser().push("SWIPE_UP SWIPE_LEFT\n") }.isFailure)
    }

    @Test fun promptsDescribeFingerMotionWithoutListSearchPriority() {
        for (prompt in listOf(compactPrompt(false), systemPrompt(true))) {
            assertTrue(prompt.contains("看下面内容 → SWIPE_UP"))
            assertTrue(prompt.contains("看上面内容 → SWIPE_DOWN"))
            assertTrue(prompt.contains("单次滑动"))
            assertFalse(prompt.contains("再使用搜索框"))
            assertFalse(prompt.contains("优先向下浏览"))
        }
    }

    @org.junit.Test fun typeStripsOnlyTrailingEscapesAndLineBreaks() {
        for (suffix in listOf("\\n", "\\\\n", "\\r", "\r\n", "\\r\\n  ", "\\n \r\n\\\\n")) {
            check(cleanTypeText("中英文🙂" + suffix) == "中英文🙂")
            val parser = CompactActionParser()
            parser.push("TYPE 300 700 中英文🙂" + suffix)
            check(parser.finish().text == "中英文🙂")
        }
        check(cleanTypeText("A\\nB\nC\\n") == "A\\nB\nC")
        check(AgentAction.parse("""{"action":"type","status":"输入","text":"hi\\n"}""").text == "hi")
    }

    @org.junit.Test fun longPressUsesLatestCoordinatesAnd650ms() = kotlinx.coroutines.runBlocking {
        val parser = CompactActionParser()
        check(parser.push("LONG") == null)
        val action = checkNotNull(parser.push("PRESS (450, 607)\n"))
        check(action.action == "longpress")
        var count = 0
        action.dispatchLongPress { x, y, duration ->
            check(x == 450 && y == 607 && duration == 650L)
            count++
        }
        check(count == 1)
        check(runCatching { CompactActionParser().push("LONGPRESS 1001 20\n") }.isFailure)
        check(AgentAction.parse("""{"action":"longpress","status":"长按","x":12,"y":30}""").x == 12)
    }

    private val config = ModelConfig(apiKey = "dummy")
    private val tap = """{"action":"tap","x":0,"y":1000,"status":"正在点击搜索框"}"""
    private val client = LlmClient()

    @Test fun fencedAction() {
        val a = AgentAction.parse("```json\n$tap\n```")
        assertEquals(0, a.x)
        assertEquals(1000, a.y)
    }

    @Test fun invalidActionsStop() {
        for (raw in listOf(tap + tap, tap.replace("1000", "1001"), tap.replace("1000", "-1"),
            tap.replace("1000", "1.2"), tap.replace("tap", "swipe"), tap.replace("tap", "exec"),
            """{"action":"type","text":"hello","status":"填写","x":12}""",
            """{"action":"ask_confirm","status":"等待"}""")) {
            assertTrue(raw, runCatching { AgentAction.parse(raw) }.isFailure)
        }
    }

    @Test fun onlyExplicitCustomHttp() {
        val c = config.copy(baseUrl = "http://localhost:4000/v1")
        assertThrows(IllegalArgumentException::class.java) { c.validate() }
        assertThrows(IllegalArgumentException::class.java) { c.copy(allowHttp = true).validate() }
        c.copy(allowHttp = true, presetId = "custom").validate()
        assertThrows(IllegalArgumentException::class.java) { c.copy(baseUrl = "https://foo:bar@localhost").validate() }
    }

    @Test fun formats() {
        fun request(p: ApiProtocol) = client.request(config.copy(protocol = p), "goal", "img")
        fun Request.json() = JSONObject(Buffer().also { body!!.writeTo(it) }.readUtf8())
        val open = request(ApiProtocol.OPENAI_COMPATIBLE)
        assertEquals("/compatible-mode/v1/chat/completions", open.url.encodedPath)
        assertEquals("Bearer dummy", open.header("Authorization"))
        assertEquals("data:image/jpeg;base64,img", open.json().getJSONArray("messages").getJSONObject(1)
            .getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("url"))
        val claude = request(ApiProtocol.ANTHROPIC)
        assertEquals("dummy", claude.header("x-api-key"))
        assertEquals("2023-06-01", claude.header("anthropic-version"))
        assertEquals("img", claude.json().getJSONArray("messages").getJSONObject(0)
            .getJSONArray("content").getJSONObject(1).getJSONObject("source").getString("data"))
        val gemini = request(ApiProtocol.GEMINI)
        assertTrue(gemini.url.encodedPath.endsWith("/models/qwen4-max:generateContent"))
        assertEquals("dummy", gemini.url.queryParameter("key"))
        assertEquals("img", gemini.json().getJSONArray("contents").getJSONObject(0)
            .getJSONArray("parts").getJSONObject(1).getJSONObject("inline_data").getString("data"))
    }

    @Test fun extractTextBlocks() {
        assertEquals("OK", client.extract(ApiProtocol.ANTHROPIC,
            JSONObject("""{"content":[{"type":"thinking"},{"type":"text","text":"OK"}]}""")))
        assertEquals("OK", client.extract(ApiProtocol.GEMINI, JSONObject(
            """{"candidates":[{"content":{"parts":[{"thought":true,"text":"skip"},{"text":"OK"}]}}]}""")))
    }

    @Test fun recentHistoryOnly() = runBlocking {
        var body = ""
        val mock = LlmClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("OK").code(200)
                .body("""{"choices":[{"message":{"content":${JSONObject.quote(tap)}}}]}""".toResponseBody()).build()
        }.build())
        val a = mock.requestNextAction(config, "goal", "img", "node", (1..8).map { "step$it" })
        assertEquals("tap", a.action)
        assertFalse(body.contains("step2"))
        assertTrue(body.contains("step3") && body.contains("step8"))
        assertEquals(1, "data:image".toRegex().findAll(body).count())
        assertTrue(mock.testConnection(config.copy(duplex = config.duplex.copy(enabled = false))).isSuccess)
        assertFalse(body.contains("data:image"))
    }

    @Test fun stopCancelsInFlightRequest() = runBlocking {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val mock = LlmClient(OkHttpClient.Builder().addInterceptor { chain ->
            started.countDown()
            for (i in 1..200) {
                if (chain.call().isCanceled()) {
                    cancelled.countDown()
                    break
                }
                Thread.sleep(10)
            }
            throw java.io.IOException("closed")
        }.build())
        val job = launch(Dispatchers.Default) { mock.testConnection(config) }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(cancelled.await(3, TimeUnit.SECONDS))
    }
}
