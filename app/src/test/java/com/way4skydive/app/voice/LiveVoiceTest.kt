package com.way4skydive.app.voice

import com.way4skydive.app.data.*
import com.way4skydive.app.llm.LlmClient
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LiveVoiceTest {
    @Test fun constructionDoesNotAccessUnattachedServiceContext() = runBlocking {
        var accesses = 0
        val manager = ContinuousVoiceManager(
            contextProvider = { accesses++; error("Service context not attached") },
            scope = this, onState = { _, _ -> }, onCommand = {}, taskRunning = { false },
            silenceSpeaker = {}, pauseForVoice = {}, onError = {}
        )
        assertEquals(0, accesses)
        assertEquals(VoicePhase.OFF, manager.phase)
    }

    @Test fun idleSpeechFilterLogsChatAndAcceptsCommands() {
        val accepted = mutableListOf<String>()
        val ignored = mutableListOf<String>()
        val voice = VoiceCommands({}, { accepted.add(it) })
        val chat = listOf("大家好", "哈哈哈", "welcome to the workshop", "background")
        val commands = listOf("打开微信", "帮我找文件", "往右滑一下", "请截图", "OPEN settings", "stop", "取消")
        for (text in chat + commands) voice.finalResult(text, log = { ignored.add(it) })
        assertEquals(chat.map { "已忽略非指令语音：$it" }, ignored)
        assertEquals(commands, accepted)
    }

    @Test fun activeTaskAndDisabledFilterAllowFreeFormSpeech() {
        assertTrue(ModelConfig().requireCommandIntent)
        val accepted = mutableListOf<String>()
        val voice = VoiceCommands({}, { accepted.add(it) })
        voice.finalResult("改成周三", running = true)
        voice.finalResult("大家好", requireCommandIntent = false)
        voice.finalResult(" ... ", running = true)
        assertEquals(listOf("改成周三", "大家好"), accepted)
    }

    private val quiet = ShortArray(VoiceSegmenter.FRAME)
    private val loud = ShortArray(VoiceSegmenter.FRAME) { if (it % 2 == 0) 1000 else -1000 }
    private val main = ModelConfig(apiKey = "main")
    private val cloud = main.copy(asr = AsrConfig(cloud = true, apiKey = "separate"))

    @Test fun retainsLast300msAndCutsAt1200ms() {
        val vad = VoiceSegmenter()
        repeat(20) { n -> assertNull(vad.accept(ShortArray(320) { n.toShort() })) }
        repeat(10) { assertNull(vad.accept(loud)) }
        repeat(59) { assertNull(vad.accept(quiet)) }
        assertTrue(vad.speaking)
        val wav = vad.accept(quiet)!!
        assertFalse(vad.speaking)
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVEfmt ", String(wav, 8, 8))
        assertEquals("data", String(wav, 36, 4))
        assertEquals(wav.size - 8, header.getInt(4))
        assertEquals(1, header.getShort(20).toInt())
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(16000, header.getInt(24))
        assertEquals(16, header.getShort(34).toInt())
        assertEquals(85 * 320 * 2, header.getInt(40))
        assertEquals(5, header.getShort(44).toInt())
        assertEquals(1000, header.getShort(44 + 15 * 640).toInt())
        assertEquals(-1000, header.getShort(46 + 15 * 640).toInt())
    }

    @Test fun onsetRequiresThreeConsecutiveFramesAbove900() {
        val vad = VoiceSegmenter()
        repeat(20) { vad.accept(ShortArray(320) { 900 }) }
        repeat(2) { vad.accept(loud) }
        assertFalse(vad.speaking)
        vad.accept(quiet)
        repeat(2) { vad.accept(loud) }
        assertFalse(vad.speaking)
        vad.accept(loud)
        assertTrue(vad.speaking)
    }

    @Test fun speechOnsetOnlySilencesSpeakerAndCommandsNeedMeaning() {
        val commands = mutableListOf<String>()
        var running = true
        var silenced = false
        val voice = VoiceCommands({ silenced = true }, { running = false; commands.add(it) })
        voice.beginning()
        assertTrue(silenced)
        assertFalse(voice.partialStop("打开微信", running))
        assertFalse(voice.partialStop("停止播放音乐", running))
        voice.finalResult(" ... ")
        assertTrue(running)
        assertTrue(voice.partialStop("停止！", running))
        voice.finalResult("停止！")
        assertFalse(running)
        running = true
        voice.finalResult("  打开微信 ")
        assertFalse(running)
        assertEquals(listOf("停止！", "打开微信"), commands)
    }

    @Test fun rejectsClicksAndSilence() {
        val vad = VoiceSegmenter()
        repeat(4) { assertNull(vad.accept(loud)) }
        repeat(100) { assertNull(vad.accept(quiet)) }
        assertFalse(vad.speaking)
    }

    @Test fun limitsContinuousSpeechTo15Seconds() {
        val vad = VoiceSegmenter()
        repeat(749) { assertNull(vad.accept(loud)) }
        assertEquals(480044, vad.accept(loud)!!.size)
        assertFalse(vad.speaking)
        repeat(3) { assertNull(vad.accept(loud)) }
        assertTrue(vad.speaking)
    }

    @Test fun shortPauseDoesNotSplitSpeech() {
        val vad = VoiceSegmenter()
        repeat(2) {
            repeat(5) { assertNull(vad.accept(loud)) }
            repeat(59) { assertNull(vad.accept(quiet)) }
        }
        assertEquals(44 + 129 * 640, vad.accept(quiet)!!.size)
    }

    @Test fun standaloneStopWordsOnly() {
        for (s in listOf("停", "停止。", "取消！", " STOP. ", "停一下")) assertTrue(isStopCommand(s))
        for (s in listOf("搜索停车场", "取消订阅", "打开 StopWatch", "点击停止按钮")) assertFalse(isStopCommand(s))
    }

    @Test fun endpointAndSecretIsolation() {
        val a = AsrConfig(cloud = true)
        assertThrows(IllegalArgumentException::class.java) { a.credential(main) }
        assertEquals("main", a.copy(shareKey = true).credential(main))
        assertEquals("main", a.copy(baseUrl = main.baseUrl + "/").credential(main))
        assertEquals("separate", cloud.asr.credential(main))
        assertThrows(IllegalArgumentException::class.java) {
            cloud.asr.copy(baseUrl = "http://localhost/v1").credential(main)
        }
    }

    @Test fun multipartAndMixedLanguageResponse() = runBlocking {
        var captured: Request? = null
        val mock = AsrClient(OkHttpClient.Builder().addInterceptor { chain ->
            captured = chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body("""{"text":" 打开 GitHub 搜索 Android "}""".toResponseBody()).build()
        }.build())
        assertEquals("打开 GitHub 搜索 Android", mock.transcribe(cloud, "RIFF".toByteArray()))
        val req = captured!!
        assertEquals("https://api.siliconflow.cn/v1/audio/transcriptions", req.url.toString())
        assertEquals("Bearer separate", req.header("Authorization"))
        val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
        assertTrue(req.body!!.contentType().toString().startsWith("multipart/form-data"))
        for (s in listOf("name=\"model\"", "FunAudioLLM/SenseVoiceSmall", "name=\"file\"", "audio/wav", "RIFF"))
            assertTrue(s, body.contains(s))
    }

    @Test fun cancelledAsrCannotDeliverLateResults() = runBlocking {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val mock = AsrClient(OkHttpClient.Builder().addInterceptor { chain ->
            started.countDown()
            for (i in 1..200) {
                if (chain.call().isCanceled()) {
                    cancelled.countDown()
                    break
                }
                Thread.sleep(10)
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body("""{"text":"late"}""".toResponseBody()).build()
        }.build())
        var delivered = false
        val job = launch(Dispatchers.Default) {
            mock.transcribe(cloud, byteArrayOf(0))
            delivered = true
        }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(cancelled.await(3, TimeUnit.SECONDS))
        assertFalse(delivered)
    }

    @Test fun invalidTranscriptsAreNotCommands() = runBlocking {
        suspend fun response(body: String, code: Int = 200): String {
            val mock = AsrClient(OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code)
                    .message("test").body(body.toResponseBody()).build()
            }.build())
            return mock.transcribe(cloud, byteArrayOf(0))
        }
        assertEquals("", response("""{"text":" "}"""))
        assertTrue(runCatching { response("""{"text":null}""") }.isFailure)
        val error = runCatching { response("sensitive detail", 401) }.exceptionOrNull()
        assertTrue(error?.message?.contains("401") == true)
        assertFalse(error!!.message!!.contains("sensitive detail"))
    }

    @Test fun tokenBudgetAndThinkingSwitch() {
        fun body(c: ModelConfig) = JSONObject(Buffer().also {
            LlmClient().request(c, "goal", "test").body!!.writeTo(it)
        }.readUtf8())
        assertEquals(1024, body(main).getInt("max_tokens"))
        assertFalse(body(main).has("enable_thinking"))
        val fast = body(main.copy(fastMode = true, maxTokens = 2048))
        assertEquals(2048, fast.getInt("max_tokens"))
        assertFalse(fast.getBoolean("enable_thinking"))
    }
}
