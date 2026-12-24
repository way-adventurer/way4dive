package com.way4skydive.app.voice

import com.way4skydive.app.data.ModelConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

class AsrClient(private val http: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
    .followRedirects(false).retryOnConnectionFailure(true).build()) {

    internal fun request(config: ModelConfig, wav: ByteArray): Request {
        val a = config.asr
        require(a.cloud) { "请先开启云端 ASR" }
        val key = a.credential(config)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", a.modelId)
            .addFormDataPart("file", "speech.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .build()
        return Request.Builder().url(a.baseUrl.trimEnd('/').toHttpUrl().newBuilder()
            .addPathSegments("audio/transcriptions").build())
            .header("Authorization", "Bearer $key").post(body).build()
    }

    suspend fun testConnection(config: ModelConfig): Result<String> {
        val wav = VoiceSegmenter.encode(ShortArray(VoiceSegmenter.RATE / 2))
        val start = System.nanoTime()
        return try {
            transcribe(config, wav)
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            Result.success("ASR 连接成功（${ms} ms）")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun decode(response: Response): String {
        val code = response.code
        if (code == 401 || code == 403)
            throw AsrFailure("ASR 鉴权失败（HTTP ${code}），请检查 ASR API Key", fatal = true)
        if (!response.isSuccessful) {
            val key = response.request.header("Authorization")?.removePrefix("Bearer ")
            val body = response.peekBody(2048).string()
            val preview = if (key.isNullOrEmpty()) body else body.replace(key, "[已隐藏]")
            throw AsrFailure("ASR HTTP ${code}：${preview.take(80)}", fatal = code == 400)
        }
        val body = response.body?.string().orEmpty()
        val text = try {
            JSONObject(body).opt("text") as? String
        } catch (_: org.json.JSONException) { null }
        return text?.trim() ?: throw AsrFailure("ASR 响应无效（HTTP ${code}），请检查 JSON 的 text 字段")
    }

    suspend fun transcribe(config: ModelConfig, wav: ByteArray): String =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(request(config, wav))
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(AsrFailure("ASR 连接失败（${e.javaClass.simpleName}），请检查网络或代理", cause = e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { decode(it) }
                    } catch (e: AsrFailure) {
                        return cont.resumeWithException(e)
                    } catch (e: IOException) {
                        return onFailure(call, e)
                    }
                    cont.resumeWith(Result.success(result))
                }
            })
        }
}

internal class AsrFailure(message: String, val fatal: Boolean = false, cause: Throwable? = null) :
    IOException(message, cause)

internal class AsrSession {
    private var consecutive = 0

    suspend fun recognize(notify: (String) -> Unit, transcribe: suspend () -> String): String? {
        return try {
            transcribe().also { consecutive = 0 }
        } catch (e: IOException) {
            if (e is AsrFailure && e.fatal) throw e
            if (++consecutive >= 3) throw IOException("ASR 连续失败 3 次，已停止监听。${e.message}", e)
            notify("${e.message}（$consecutive/3），继续监听")
            null
        }
    }
}
