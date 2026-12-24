package com.way4skydive.app.agent

import com.way4skydive.app.service.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TaskLoopTest {
    @Test fun pauseCancelsInferenceAndResumeReplansWithoutSpendingStep() = runBlocking {
        val gate = VoiceGate()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val actions = mutableListOf<Int>()
        val loop = TaskLoop(gate)
        val result = async {
            loop.run(1, {}) { round ->
                if (round == 1) {
                    record("原任务")
                    started.complete(Unit)
                    try { awaitCancellation() } finally { cancelled.complete(Unit) }
                }
                assertEquals("原任务", history.single())
                execute("tap") { actions.add(round) }
                null
            }
        }
        withTimeout(3000) {
            started.await()
            gate.pause(true)
            cancelled.await()
            yield()
            assertTrue(actions.isEmpty())
            assertTrue(result.isActive)
            gate.pause(false)
            assertEquals("已达步数上限", result.await())
        }
        assertEquals(listOf(2), actions)
    }

    @Test fun cancelledHeldTaskCannotRunWhenReplacementStarts() = runBlocking {
        val old = VoiceGate()
        old.pause(true)
        val task = launch(start = CoroutineStart.UNDISPATCHED) { old.runStep { fail("old action") } }
        task.cancel()
        old.pause(false)
        task.join()
        assertEquals("new", VoiceGate().runStep { "new" })
    }

    @Test fun unlimitedDefaultRunsPastOldCap() = runBlocking {
        val loop = TaskLoop()
        val max = com.way4skydive.app.data.ModelConfig().maxSteps
        assertEquals(0, max)
        val result = loop.run(max, {}) {
            execute("tap") {}
            if (completedSteps == 125L) "done" else null
        }
        assertEquals("done", result)
        assertEquals(125L, loop.completedSteps)
    }

    @Test fun onlySuccessfulActionsSpendBudget() = runBlocking {
        val loop = TaskLoop()
        var rounds = 0
        val result = loop.run(2, {}) { i ->
            rounds++
            when (i) {
                1 -> record("等待画面变化")
                2 -> throw StaleFrameException()
                3 -> execute("type") { throw VisualPastePending("hello", true) }
                4 -> execute("tap") { throw RecoverableActionException("打断") }
                5, 7 -> execute("tap") {}
                6 -> record("等待画面变化")
                else -> fail()
            }
            null
        }
        assertEquals("已达步数上限", result)
        assertEquals(7, rounds)
        assertEquals(2L, loop.completedSteps)
    }

    @Test fun unlimitedStillBoundsIdlePlanning() = runBlocking {
        val loop = TaskLoop()
        val result = loop.run(0, {}) { record("等待画面变化"); null }
        assertTrue("停止等待" in result)
        assertEquals(0L, loop.completedSteps)
    }

    @Test fun emptyTreeWaitsAndPollsBeforeCopying() = runBlocking {
        val events = mutableListOf<String>()
        val result = TaskLoop().run(3, {}, {}) { i ->
            if (i == 1) execute("type") {
                enterText("你好", InputPoint(500, 939), { _, y -> events.add("tap:$y") }, { null },
                    { events.add("wait:$it") }, copyForVisualPaste = { events.add("copy:$it") })
            }
            assertEquals(2, i)
            assertTrue(history.single().contains("已将「你好」复制到剪贴板并激活输入框/搜索框"))
            assertTrue(history.single().contains("TAP"))
            assertTrue(history.single().contains("当前输入框位置执行 LONGPRESS"))
            "done"
        }
        assertEquals("done", result)
        assertEquals(listOf("tap:939", "wait:500") + List(5) { "wait:100" } + "copy:你好", events)
    }

    @Test fun interruptedTapNeverReportsPasteMenuReady() = runBlocking {
        val result = TaskLoop().run(2, {}, {}) { i ->
            if (i == 1) execute("type") {
                enterText("hello", InputPoint(400, 900), { _, _ -> requireCompletedGesture(false) },
                    { null }, {}, copyForVisualPaste = {})
            }
            assertEquals(2, i)
            assertFalse(history.single().contains("LONGPRESS"))
            assertTrue(history.single().contains("手势被系统打断"))
            "done"
        }
        assertEquals("done", result)
    }

    @Test fun stalePlansAreDiscardedWithoutDispatchOrFalseSuccess() = runBlocking {
        val windows = listOf(1, 2, 3)
        val dispatched = mutableListOf<Int>()
        val result = TaskLoop().run(4, {}) { i ->
            if (i == 1) throw StaleFrameException() // changed while encoding the screenshot
            val plannedWindow = windows[i-1]
            checkCurrent(plannedWindow == 3)
            assertTrue(history.isEmpty())
            execute("tap") { dispatched.add(plannedWindow) }
            "done"
        }
        assertEquals("done", result)
        assertEquals(listOf(3), dispatched)
    }

    @Test fun loadingThenTwoCorrectionsBeforeFourthDuplicateStops() {
        val loop = TaskLoop()
        val key = "tap (100,120)"
        assertEquals(RepeatDecision.EXECUTE, loop.repeatDecision(key, false))
        assertEquals(RepeatDecision.OBSERVE, loop.repeatDecision(key, true))
        assertTrue("加载" in loop.history.last())
        repeat(2) {
            assertEquals(RepeatDecision.CORRECT, loop.repeatDecision(key, true))
            assertTrue("NOOP" in loop.history.last())
        }
        assertEquals(RepeatDecision.STOP, loop.repeatDecision(key, true))
        assertEquals(RepeatDecision.EXECUTE, loop.repeatDecision(key, false))
        assertEquals(RepeatDecision.OBSERVE, loop.repeatDecision(key, true))
        assertEquals(RepeatDecision.EXECUTE, loop.repeatDecision("tap (500,500)", true))
    }

    @Test fun missingEditorAndInterruptedGestureReachTheNextPlannerStep() = runBlocking {
        val result = TaskLoop().run(5, {}) { i ->
            when (i) {
                1 -> execute("type (500,900)") {
                    enterText("hello", null, { _, _ -> }, { null }, {})
                }
                2 -> {
                    assertTrue("未找到可编辑输入框" in history.last())
                    assertTrue("键盘图标" in history.last())
                    repeatDecision("tap (100,900)", true)
                    execute("tap (100,900)") { requireCompletedGesture(false) }
                }
                3 -> {
                    assertTrue("手势被系统打断" in history.last())
                    assertEquals(RepeatDecision.EXECUTE, repeatDecision("tap (100,900)", true))
                    execute("tap (100,900)") { requireCompletedGesture(true) }
                    record("已执行 tap")
                }
                else -> return@run "done"
            }
            null
        }
        assertEquals("done", result)
    }

    @Test fun fourthRecoverableFailureStopsAndSuccessfulActionResetsBudget() = runBlocking {
        var attempts = 0
        val loop = TaskLoop()
        val result = loop.run(12, {}) { i ->
            attempts++
            execute("type") { if (i != 4) throw RecoverableActionException("输入失败") }
            null
        }
        assertEquals(8, attempts)
        assertTrue("连续 4 次" in result)
        assertEquals(6, loop.history.size)
    }

    @Test fun cancellationAndSecurityBlocksEscapeImmediately() = runBlocking {
        for (error in listOf(CancellationException("停止"), IllegalStateException("密码框"))) {
            val cause = runCatching {
                TaskLoop().run(10, { fail() }) { execute("type") { throw error }; null }
            }.exceptionOrNull()
            // Coroutine stack recovery may copy the exception across the child boundary.
            assertEquals(error.javaClass, cause?.javaClass)
            assertEquals(error.message, cause?.message)
        }
    }

    @Test fun transientNetworkFailureBacksOffAndSuccessResetsCounter() = runBlocking {
        val delays = mutableListOf<Long>()
        val result = TaskLoop().run(10, {}, { delays.add(it) }) { i ->
            if (i == 3) receivedPrediction() else throw IOException("HTTP 503")
            null
        }
        assertEquals(listOf(600L, 1200L, 600L, 1200L), delays)
        assertTrue("连续 3 次请求失败" in result)
    }
}
