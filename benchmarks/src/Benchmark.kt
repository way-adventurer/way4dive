package com.way4skydive.app.llm

import com.way4skydive.app.data.*
import com.way4skydive.app.stream.*
import java.util.Base64
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.junit.Test

class Benchmark {
    @Test fun run() = runBlocking {
        val planner = StreamingPlanner(OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
            .followRedirects(false).retryOnConnectionFailure(false).build())
        val c = ModelConfig(presetId="custom",apiKey=System.getenv("WAY_BENCH_KEY")!!,
            baseUrl=System.getenv("WAY_BENCH_URL")!!, allowHttp=System.getenv("WAY_ALLOW_HTTP")=="1",modelId="qwen4-35b-a3b-basalt")
        val image = Base64.getEncoder().encodeToString(java.io.File(System.getenv("WAY_FIXTURE")!!).readBytes())
        val frame = Frame(400,image,Motion.STATIC)
        var hits = 0
        repeat(5) { i ->
            for (kind in listOf("DSL","JSON","MULTI")) {
                val frames = if (kind=="MULTI") listOf(frame.copy(time=0),frame.copy(time=200),frame) else listOf(frame)
                val start = System.nanoTime()
                try {
                    val p = planner.predict(c,"点击 Save draft 保存草稿",frames,"",emptyList(),kind=="JSON")
                    val ms=(System.nanoTime()-start)/1000000
                    val a = p.action
                    val hit = a.action=="tap" && a.x!! in 56..444 && a.y!! in 750..850
                    if (hit) hits++
                    println("BENCH $kind $i first=${p.firstContentMs} ttfa=${p.ttfaMs} return=$ms chunks=${p.tokens} end=${p.boundary} action=${a.action}${a.location} hit=$hit")
                } catch (e: Exception) { println("BENCH $kind $i failed=${e.javaClass.simpleName}") }
                delay(1050)
            }
        }
        check(hits == 15) { "Only $hits/15 valid taps" }
    }
}
