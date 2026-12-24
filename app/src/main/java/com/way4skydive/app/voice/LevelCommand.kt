package com.way4skydive.app.voice

import kotlin.math.roundToInt

internal class LevelCommand private constructor(private val percent: Int, private val relative: Boolean = false) {
    fun target(current: Int, max: Int): Int {
        val delta = max * percent / 100.0
        return ((if (relative) current else 0) + delta).roundToInt().coerceIn(0, max)
    }

    companion object {
        private const val volume = "(?:媒体)?(?:音量|声音)(?:大小)?"
        private val prefix = Regex("^(?:请)?(?:帮我)?(?:把|将)?")
        private fun absolute(subject: String) = Regex("(?:调整|调节|设置|调)?$subject(?:调整|调节|设置|调|设)?(?:到|至|为)(?:百分之)?([0-9]{1,3}|一百|[零一二三四五六七八九十]{1,3})[%％]?")
        private val volumeLevel = absolute(volume)
        private const val brightness = "(?:屏幕)?亮度"
        private val brightnessLevel = absolute(brightness)
        private val brighter = direction("调高|调大|增大|提高|调亮|升高")
        private val dimmer = direction("调低|调小|减小|降低|调暗")
        private fun direction(verbs: String) =
            Regex("(?:$brightness(?:$verbs)|(?:$verbs)$brightness)(?:一点|一些)?")
        private val louder = Regex("(?:$volume(?:调大|增大|提高)|(?:调大|增大|提高)$volume)(?:一点)?")
        private val quieter = Regex("(?:$volume(?:调小|减小|降低)|(?:调小|减小|降低)$volume)(?:一点)?")
        private val tens = Regex("([一二三四五六七八九]?)十([一二三四五六七八九]?)")

        private fun number(value: String): Int? {
            value.toIntOrNull()?.let { return it }
            if (value == "一百") return 100
            val digits = "零一二三四五六七八九"
            if (value.length == 1 && value[0] in digits) return digits.indexOf(value)
            val (high, low) = tens.matchEntire(value)?.destructured ?: return null
            return digits.indexOf(high.ifEmpty { "一" }) * 10 + digits.indexOf(low.ifEmpty { "零" })
        }

        private fun normalize(text: String) = text.filterNot { it.isWhitespace() }
            .trimEnd('。', '.', '！', '!', '，', ',').replaceFirst(prefix, "")

        private fun level(pattern: Regex, command: String): LevelCommand? {
            val value = pattern.matchEntire(command)?.groupValues?.get(1) ?: return null
            return number(value)?.takeIf { it in 0..100 }?.let { LevelCommand(it) }
        }

        fun restoreAutoBrightness(text: String) =
            normalize(text) in setOf("恢复自动亮度", "开启自动亮度", "打开自动亮度")

        fun parseBrightness(text: String): LevelCommand? {
            val command = normalize(text)
            return when {
                brighter.matches(command) -> LevelCommand(15, true)
                dimmer.matches(command) -> LevelCommand(-15, true)
                else -> level(brightnessLevel, command)
            }
        }

        fun parseVolume(text: String): LevelCommand? {
            val command = normalize(text)
            return when {
                command in setOf("静音", "关掉声音", "关闭声音", "声音关掉") -> LevelCommand(0)
                louder.matches(command) -> LevelCommand(15, true)
                quieter.matches(command) -> LevelCommand(-15, true)
                else -> level(volumeLevel, command)
            }
        }
    }
}
