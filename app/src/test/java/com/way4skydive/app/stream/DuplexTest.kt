package com.way4skydive.app.stream

import com.way4skydive.app.data.ModelConfig
import com.way4skydive.app.llm.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DuplexTest {
    private val config = ModelConfig(apiKey = "fake")
    private fun frame(time: Long, epoch: Long = 1) = Frame(time, "test", Motion.STATIC, epoch = epoch)

    @Test fun grayscaleAndThresholds() {
        val diff = FrameDiffDetector()
        val black = diff.sample(IntArray(64 * 66), 64, 64, 66)
        val white = diff.sample(IntArray(1024) { -1 }, 32, 32)
        assertEquals(1.0, FrameDiffDetector.mad(white, black), 0.000001)
        assertEquals(Motion.SCENE_CHANGED, diff.detect(black))
        assertEquals(Motion.STATIC, diff.detect(black))
        assertEquals(Motion.ANIMATING, diff.detect(IntArray(1024) { 12 }))
        assertEquals(Motion.SCENE_CHANGED, diff.detect(white))
        assertEquals(Motion.STATIC, FrameDiffDetector.classify(.01499))
        assertEquals(Motion.ANIMATING, FrameDiffDetector.classify(.015))
        assertEquals(Motion.ANIMATING, FrameDiffDetector.classify(.08))
        assertEquals(Motion.SCENE_CHANGED, FrameDiffDetector.classify(.08001))
    }

    @Test fun ringRetainsLatestInOrderAndInvalidatesOnWindowOrScene() {
        val r = FrameRingBuffer()
        for (i in 1..8) r.append(frame(i.toLong()))
        r.append(frame(2))
        assertEquals(listOf(4L,5L,6L,7L,8L),r.recent().map { it.time })
        assertEquals(listOf(7L,8L),r.recent(2).map { it.time })
        val before = r.latest.value!!.epoch
        r.append(frame(9).copy(motion = Motion.SCENE_CHANGED))
        r.append(frame(10).copy(window = 3))
        assertEquals(before + 2, r.latest.value!!.epoch)
        r.clear()
        assertNull(r.latest.value)
        assertTrue(r.recent().isEmpty())
    }

    @Test fun concurrentAppendsNeverRegress() = runBlocking {
        val ring = FrameRingBuffer()
        coroutineScope {
            repeat(4) { n ->
                launch(Dispatchers.Default) { repeat(500) { ring.append(frame(it * 4L + n)) } }
            }
        }
        assertEquals(1999L, ring.latest.value!!.time)
        assertTrue(ring.recent().zipWithNext().all { it.first.time < it.second.time })
    }

    @Test fun debounceOnlyBlocksRepeatOnUnchangedScreen() {
        val guard = ActionDebouncer()
        assertFalse(guard.repeated("tap 10 20", true))
        assertTrue(guard.repeated("tap 10 20", true))
        assertFalse(guard.repeated("tap 10 20", false))
        assertFalse(guard.repeated("tap 20 10", true))
        assertFalse(guard.repeated(null, true))
    }

    @Test fun latestResultWinsAndOlderFlightCancelled() {
        val gate = FrameGate()
        gate.observe(1)
        val old = Job()
        gate.track(frame(1), old)
        gate.track(frame(2), Job().apply { complete() })
        val hand = LatestSlot<String>()
        hand.offer(2, "new")
        hand.offer(1, "old")
        assertEquals("new", hand.take())
        assertNull(hand.take())
        assertTrue(gate.accept(frame(2)))
        assertTrue(old.isCancelled)
        assertFalse(gate.accept(frame(1)))
        assertEquals(0, gate.size)
    }

    @Test fun lineFragmentsAndFirstCommandOnly() {
        val p = CompactActionParser()
        assertNull(p.push("TA"))
        assertNull(p.push("P 250 8"))
        val a = p.push("00\r\nHOME\n")!!
        assertEquals("tap", a.action)
        assertEquals(800, a.y)
        assertSame(a, p.finish())
        val type = CompactActionParser().push("TYPE 10 20 打开 GitHub 项目\n")!!
        assertEquals("打开 GitHub 项目", type.text)
        assertEquals(200, CompactActionParser().push("SWIPE 500 800 500 200\n")!!.y2)
        for ((cmd, name) in mapOf("BACK" to "back", "HOME" to "home", "NOOP" to "wait",
            "CONFIRM 发送消息" to "ask_confirm", "DONE 已完成" to "done")) {
            assertEquals(name, CompactActionParser().push(cmd + "\n")!!.action)
        }
    }

    @Test fun incrementalJsonHandlesEscapesAndCompleteLegacyAction() {
        val parser = CompactActionParser()
        val raw = JSONObject().put("a","confirm").put("t","发送 \"{内容}\" 吗").toString()
        for (c in raw.dropLast(1)) assertNull(parser.push(c.toString()))
        assertEquals("发送 \"{内容}\" 吗", parser.push("}")!!.reason)
        val legacy = """{"action":"tap","x":123,"y":200,"status":"点击窗口"}"""
        assertEquals("点击窗口", CompactActionParser().push(legacy)!!.status)
        assertEquals(10, CompactActionParser().push("""{"a":"tap","x":10,"y":12}""")!!.x)
    }

    @Test fun malformedCommandsFailClosed() {
        for (bad in listOf("TAP 0 1001", "SWIPE 1 2 3", "CONFIRM", "TAP 1 2 HOME", "TAP -1 5",
            "TYPE 2 3", "EXEC test", """{"a":"tap","x":0}""", """{"a":"tap","x":1""")) {
            assertTrue(bad, runCatching {
                val parser = CompactActionParser()
                parser.push(bad)
                parser.finish()
            }.isFailure)
        }
    }

    private fun packet(text: String) = "data: " + JSONObject().put("choices", JSONArray().put(
        JSONObject().put("delta", JSONObject().put("content", text)))) + "\n\n"

    @Test fun sseWithoutDoneAndTimestampedMultiframe() = runBlocking {
        var sent = ""
        val mock = LlmClient(OkHttpClient.Builder().addInterceptor { chain ->
            sent = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("test").code(200)
                .body((packet("TAP 12 ") + packet("456\n") + "data: invalid\n").toResponseBody()).build()
        }.build())
        val p = mock.streamNextAction(config,"goal",listOf(frame(0),frame(200),frame(400)),"",emptyList())
        assertEquals(456, p.action.y)
        assertEquals("delimiter", p.boundary)
        val json = JSONObject(sent)
        assertTrue(json.getBoolean("stream"))
        assertEquals(96, json.getInt("max_tokens"))
        assertFalse(json.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"))
        assertTrue(sent.contains("t=-400ms"))
        assertEquals(3, Regex("data:image").findAll(sent).count())
    }

    @Test fun unsupportedTemplateRetriesWithLargerBudget() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        val mock = LlmClient(OkHttpClient.Builder().addInterceptor { chain ->
            val json = JSONObject(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
            requests.add(json)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("test")
                .code(if (json.has("chat_template_kwargs")) 422 else 200)
                .body(packet("NOOP\n").toResponseBody()).build()
        }.build())
        val c = config.copy(modelId = "fallback-test")
        assertTrue(mock.testConnection(c).isSuccess)
        mock.streamNextAction(c, "goal", listOf(frame(1)), "", emptyList())
        assertEquals(listOf(96,1024,1024), requests.map { it.getInt("max_tokens") })
        assertFalse(requests.last().has("chat_template_kwargs"))
    }

    @Test fun epochChangeCancelsActualSseCallAndRejectsLateResponse() = runBlocking {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val mock = LlmClient(OkHttpClient.Builder().addInterceptor { chain ->
            entered.countDown()
            for (i in 1..250) {
                if (chain.call().isCanceled()) { cancelled.countDown(); break }
                Thread.sleep(10)
            }
            throw java.io.IOException("cancelled")
        }.build())
        val gate = FrameGate()
        gate.observe(1)
        val job = launch(Dispatchers.Default) {
            mock.streamNextAction(config, "goal", listOf(frame(1)), "", emptyList())
        }
        gate.track(frame(1), job)
        assertTrue(entered.await(3,TimeUnit.SECONDS))
        gate.observe(2)
        job.join()
        assertTrue(cancelled.await(3,TimeUnit.SECONDS))
        assertTrue(job.isCancelled)
        assertFalse(gate.accept(frame(1)))
        assertTrue(gate.accept(frame(2,2)))
    }
}
