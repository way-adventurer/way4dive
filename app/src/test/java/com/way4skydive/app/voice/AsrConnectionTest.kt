package com.way4skydive.app.voice

import java.net.ServerSocket
import com.way4skydive.app.data.AsrConfig
import com.way4skydive.app.data.ModelConfig
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import okio.buffer
import okio.source

class AsrConnectionTest {
    private val config = ModelConfig(asr = AsrConfig(cloud = true, apiKey = "test-asr-key", modelId = "draft-model"))

    @Test fun sendsHalfSecondSilentWavAndAcceptsEmptyText() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val received = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val source = socket.getInputStream().source().buffer()
                    val requestLine = source.readUtf8LineStrict()
                    val headers = generateSequence { source.readUtf8LineStrict().takeIf { it.isNotEmpty() } }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    val data = source.readByteArray(headers.getValue("content-length").toLong())
                    val reply = """{"text":""}"""
                    socket.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Length: ${reply.length}\r\nConnection: close\r\n\r\n$reply".toByteArray())
                    Triple(requestLine, headers["authorization"], data)
                }
            }
            val draft = config.copy(asr = config.asr.copy(
                baseUrl = "http://127.0.0.1:${server.localPort}/v1", allowHttp = true))
            val message = AsrClient().testConnection(draft).getOrThrow()
            assertTrue(Regex("ASR 连接成功（[0-9]+ ms）").matches(message))
            val (method, auth, bytes) = received.await()
            assertEquals("POST /v1/audio/transcriptions HTTP/1.1", method)
            assertEquals("Bearer test-asr-key", auth)
            val body = bytes.toString(Charsets.ISO_8859_1)
            assertTrue(body.contains("draft-model"))
            val start = body.indexOf("RIFF")
            assertTrue(start > 0)
            val wav = ByteBuffer.wrap(bytes, start, 16044).slice().order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(16036, wav.getInt(4))
            assertEquals(1, wav.getShort(22).toInt())
            assertEquals(16000, wav.getInt(24))
            assertEquals(16, wav.getShort(34).toInt())
            assertEquals(16000, wav.getInt(40))
            assertTrue((44 until 16044).all { wav.get(it) == 0.toByte() })
        }
    }

    private fun client(code: Int, body: String) = AsrClient(OkHttpClient.Builder().addInterceptor {
        Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1)
            .code(code).message("mock").body(body.toResponseBody()).build()
    }.build())

    @Test fun diagnosticMessagesAndFatalCodes() = runBlocking {
        for (code in listOf(401, 403, 400, 429, 503)) {
            val failure = client(code, "错".repeat(120)).testConnection(config).exceptionOrNull() as AsrFailure
            assertEquals(code in listOf(400, 401, 403), failure.fatal)
            val expected = if (code == 401 || code == 403) "ASR 鉴权失败（HTTP ${code}），请检查 ASR API Key"
                else "ASR HTTP ${code}：" + "错".repeat(80)
            assertEquals(expected, failure.message)
        }
        assertTrue(client(200, "{}").testConnection(config).isFailure)
        assertTrue(client(200, "not JSON").testConnection(config).isFailure)
        assertFalse(client(404, "test-asr-key").testConnection(config).exceptionOrNull()!!.message!!.contains("test-asr-key"))
    }

    @Test fun networkDiagnosisIncludesExceptionType() = runBlocking {
        val client = AsrClient(OkHttpClient.Builder().addInterceptor { throw UnknownHostException() }.build())
        val error = client.testConnection(config).exceptionOrNull()!!
        assertEquals("ASR 连接失败（UnknownHostException），请检查网络或代理", error.message)
        assertTrue(error.cause is UnknownHostException)
    }

    @Test fun transientFailureRecoversAndOnlyThreeConsecutiveFailuresStop() = runBlocking {
        val session = AsrSession()
        val notices = mutableListOf<String>()
        suspend fun fail() = session.recognize({ notices.add(it) }) { throw AsrFailure("timeout") }
        assertNull(fail())
        assertEquals("打开微信", session.recognize({}) { "打开微信" })
        assertNull(fail())
        assertNull(fail())
        assertEquals(3, notices.size)
        assertTrue(runCatching { fail() }.exceptionOrNull()!!.message!!.contains("连续失败 3 次"))
        val fatal = AsrFailure("ASR 401", fatal = true)
        assertSame(fatal, runCatching { AsrSession().recognize({}) { throw fatal } }.exceptionOrNull())
    }
}
