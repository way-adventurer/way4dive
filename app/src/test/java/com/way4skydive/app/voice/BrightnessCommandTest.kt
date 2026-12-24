package com.way4skydive.app.voice

import org.junit.Assert.*
import org.junit.Test

class BrightnessCommandTest {
    @Test fun filteredBrightnessRequestsUseLocalLevels() {
        val levels = mutableListOf<Int>()
        val voice = VoiceCommands({}, { levels.add(LevelCommand.parseBrightness(it)!!.target(100, 255)) })
        listOf("亮度调到40", "请把屏幕亮度调到 40%。", "调整亮度到百分之四十", "调高亮度", "调低亮度")
            .forEach { voice.finalResult(it) }
        assertEquals(listOf(102, 102, 102, 138, 62), levels)
    }

    @Test fun relativeLevelsAreClamped() {
        assertEquals(255, LevelCommand.parseBrightness("亮度调高一点")!!.target(250, 255))
        assertEquals(0, LevelCommand.parseBrightness("降低屏幕亮度")!!.target(5, 255))
    }

    @Test fun onlyStandaloneRequestsMatch() {
        assertTrue(LevelCommand.restoreAutoBrightness("恢复自动亮度。"))
        assertFalse(LevelCommand.restoreAutoBrightness("关闭自动亮度"))
        listOf("音量调到40", "发消息说调高亮度", "亮度调到101", "调低亮度然后打开微信")
            .forEach { assertNull(LevelCommand.parseBrightness(it)) }
    }
}
