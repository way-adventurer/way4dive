package com.way4skydive.app.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Fixed 20 ms PCM frames. All counters are sample based, independent of device scheduling. */
internal class VoiceSegmenter(private val threshold: Int = 900) {
    companion object {
        const val RATE = 16000
        const val FRAME = RATE / 50
        private const val ONSET = 3
        // Retain 300 ms preceding speech plus the first two qualifying frames.
        private const val PRE = (15 + ONSET - 1) * FRAME
        private const val LIMIT = 15 * RATE

        fun encode(samples: ShortArray, count: Int = samples.size): ByteArray {
            val bytes = count * 2
            val out = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
            out.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
            out.putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2)
            out.putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes)
            out.asShortBuffer().put(samples, 0, count)
            return out.array()
        }
    }

    private val ring = ShortArray(PRE)
    private val samples = ShortArray(LIMIT)
    private var head = 0
    private var buffered = 0
    private var size = 0
    private var voiced = 0
    private var silence = 0
    private var consecutive = 0
    val speaking get() = size > 0

    fun accept(frame: ShortArray): ByteArray? {
        require(frame.size == FRAME)
        var energy = 0L
        for (sample in frame) energy += sample.toLong() * sample
        val loud = energy > threshold.toLong() * threshold * FRAME
        if (!speaking) {
            consecutive = if (loud) consecutive + 1 else 0
            if (consecutive < ONSET) {
                frame.copyInto(ring, head)
                head = (head + FRAME) % PRE
                buffered = minOf(PRE, buffered + FRAME)
                return null
            }
            val first = if (buffered == PRE) head else 0
            ring.copyInto(samples, 0, first, buffered)
            ring.copyInto(samples, buffered - first, 0, first)
            size = buffered
            voiced = ONSET - 1
            consecutive = 0
            head = 0
            buffered = 0
        }
        frame.copyInto(samples, size)
        size += FRAME
        if (loud) {
            voiced++
            silence = 0
        } else silence++
        if (size < LIMIT && silence < 60) return null
        // Reject short clicks but retain single-syllable commands such as 停.
        val wav = if (voiced >= 5) encode(samples, size) else null
        size = 0
        silence = 0
        voiced = 0
        return wav
    }

}

internal fun isStopCommand(text: String): Boolean =
    text.lowercase().filter { it.isLetterOrDigit() } in setOf(
        "停", "算了", "停止", "取消", "停下", "停一下", "停止执行", "取消任务", "stop", "cancel"
    )


private val intentWords = Regex(
    """帮我|请|打开|进入|去|搜|查|发|点|滑|翻|返回|回到|关闭|开启|切换|设置|下载|播放|暂停|点赞|收藏|评论|截图|看看|找|买|订|停|调|音量|声音|亮度|静音|增大|减小|提高|降低|放大|缩小|换|切|下一个|上一个|跳过|刷新|复制|粘贴|删除|清空|写|填|输|选|继续|开始|结束|退出|主页|桌面|(^|[^a-z])(open|search|tap|swipe|send|stop|back|home|play|pause|scroll|click|volume|mute|type|close)(?![a-z])""",
    RegexOption.IGNORE_CASE
)

internal class VoiceCommands(
    private val silenceSpeaker: () -> Unit,
    private val submit: (String) -> Unit,
    private val hold: (Boolean) -> Unit = {}
) {
    fun beginning() = silenceSpeaker()
    fun partialStop(text: String, running: Boolean) = running && isStopCommand(text)
    var heldText: String? = null
        private set

    fun partial(text: String, running: Boolean): Boolean {
        if (partialStop(text, running)) return true
        if (running && text.count { it.isLetterOrDigit() } >= 2) {
            if (heldText == null) hold(true)
            heldText = text
        }
        return false
    }

    fun release() {
        if (heldText == null) return
        heldText = null
        hold(false)
    }

    fun finalResult(
        text: String,
        running: Boolean = false,
        requireCommandIntent: Boolean = true,
        log: (String) -> Unit = {}
    ) {
        val command = text.trim()
        try {
            if (command.none { it.isLetterOrDigit() }) return
            if (requireCommandIntent && !running && heldText == null &&
                !isStopCommand(command) && !intentWords.containsMatchIn(command)) {
                log("已忽略非指令语音：$command")
                return
            }
            submit(command)
        } finally {
            release()
        }
    }
}
