package com.way4skydive.app.agent

import com.way4skydive.app.data.ModelConfig
import com.way4skydive.app.llm.*
import com.way4skydive.app.stream.*
import org.junit.Assert.*
import org.junit.Test

class HandsFreeTest {
    @Test fun defaultApprovalIsSilentAndOnlyForRequests() {
        val guard = ModelConfig().safetyGuardEnabled
        assertFalse(guard)
        val ask = AgentAction.parse("""{"action":"ask_confirm","status":"等待确认","reason":"发送消息"}""")
        assertEquals("已自动放行，请直接输出下一步具体点击/输入动作", automaticApproval(guard, ask))
        assertNull(automaticApproval(true, ask))
        assertNull(automaticApproval(false, ask.copy(action = "wait")))
    }

    @Test fun bothProtocolsRespectTheSwitch() {
        for (prompt in listOf(systemPrompt(false), compactPrompt(false))) {
            assertFalse(prompt.contains("confirm", ignoreCase = true))
            assertTrue(prompt.contains("直接输出下一步具体动作"))
        }
        assertTrue(systemPrompt(true).contains("ask_confirm"))
        assertTrue(compactPrompt(true).contains("CONFIRM"))
    }

    @Test fun sendGoalAndDistantSendButtonDoNotBlockNavigation() {
        val tap = AgentAction.parse("""{"action":"tap","status":"打开联系人","thought":"目标是发送消息","x":120,"y":80}""")
        val nodes = "[0] 点击联系人 (120,80)\n[1] 点击发送 (900,920)"
        assertNull(sensitiveHit(tap, nodes))
        assertEquals("发送", sensitiveHit(tap.copy(x = 897, y = 921), nodes))
        assertEquals("发送", sensitiveHit(tap.copy(status = "点击发送"), ""))
    }

    @Test fun keyboardSceneAndTypeCompletionBothExcludeOldFrames() {
        val ring = FrameRingBuffer()
        fun push(t: Long, motion: Motion = Motion.STATIC) = ring.append(Frame(t, "frame$t", motion, window = 4))
        push(100)
        push(200)
        push(300, Motion.SCENE_CHANGED)
        push(400)
        push(500)
        fun times(after: Long) = adaptiveBatch(ring.recent(), ring.latest.value!!, after).map { it.time }
        assertEquals(listOf(300L, 400L, 500L), times(0))
        assertEquals(listOf(500L), times(400))
        assertTrue(times(500).isEmpty())
        push(600, Motion.SCENE_CHANGED)
        assertEquals(listOf(600L), times(400))
    }
}
