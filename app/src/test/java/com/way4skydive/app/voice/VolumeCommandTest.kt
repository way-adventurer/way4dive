package com.way4skydive.app.voice

import org.junit.Assert.*
import org.junit.Test

class VolumeCommandTest {
    @Test fun intentFilterDeliversVolumeRequestsForLocalExecution() {
        val targets = mutableListOf<Int>()
        val commands = VoiceCommands({}, { targets.add(LevelCommand.parseVolume(it)!!.target(1, 15)) })
        listOf("调整音量大小到40", "音量调到 40%。", "请把声音调到百分之四十").forEach {
            commands.finalResult(it, requireCommandIntent = true)
        }
        assertEquals(listOf(6, 6, 6), targets)
    }

    @Test fun additionalIntentsReachTheCommandHandler() {
        val accepted = mutableListOf<String>()
        val voice = VoiceCommands({}, { accepted.add(it) })
        val inputs = listOf("亮度", "静音", "下一个", "清空", "继续", "换", "切", "写", "填", "选", "volume", "mute", "type")
        (inputs + "大家好").forEach { voice.finalResult(it) }
        assertEquals(inputs, accepted)
    }

    @Test fun muteAndRelativeChangesRespectDeviceBounds() {
        fun target(text: String, current: Int) = LevelCommand.parseVolume(text)!!.target(current, 20)
        listOf("静音", "关掉声音", "音量调到0").forEach { assertEquals(0, target(it, 10)) }
        listOf("调大音量", "增大音量").forEach {
            assertEquals(13, target(it, 10))
            assertEquals(20, target(it, 19))
        }
        listOf("调小音量", "减小音量").forEach {
            assertEquals(7, target(it, 10))
            assertEquals(0, target(it, 1))
        }
        assertEquals(20, target("调整音量到100%", 1))
        assertEquals(7, target("音量调到33", 1))
    }

    @Test fun neverInterceptUnrelatedOrCompoundCommands() {
        listOf("发消息说静音", "音量调到101", "音量调到40再打开微信", "亮度调到40", "取消静音").forEach {
            assertNull(LevelCommand.parseVolume(it))
        }
    }
}
