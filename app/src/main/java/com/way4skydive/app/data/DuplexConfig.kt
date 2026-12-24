package com.way4skydive.app.data

enum class InferenceMode { ADAPTIVE_MULTI_FRAME, BURST_STREAM }
enum class ExecutionMode { DRIVE, GUIDE, DRY_RUN }

// v0.3.0 persisted 64 even when the slider had never been touched.
internal fun readTokenCap(saved: Int?, legacy: Int?): Int =
    saved ?: legacy?.takeUnless { it == 64 } ?: DuplexConfig().tokenCap

data class DuplexConfig(
    val enabled: Boolean = true,
    val video: Boolean = false,
    val captureFps: Int = 5,
    val duplexInferenceMode: InferenceMode = InferenceMode.ADAPTIVE_MULTI_FRAME,
    val maxInFlight: Int = 1,
    val minDispatchIntervalMs: Long = 1000,
    val tokenCap: Int = 96,
    val execution: ExecutionMode = ExecutionMode.DRIVE,
    val speak: Boolean = false
) {
    fun validate() {
        require(captureFps in 1..5 && maxInFlight in 1..2 && tokenCap in 32..128)
        require(minDispatchIntervalMs in 200..5000)
    }
}
