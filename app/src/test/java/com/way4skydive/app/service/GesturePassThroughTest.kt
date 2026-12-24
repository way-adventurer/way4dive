package com.way4skydive.app.service

import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class GesturePassThroughTest {
    private val bridge = AccessibilityBridge
    private val events = mutableListOf<String>()

    @Before fun attach() {
        bridge.blocked = { x, y -> x in 10f..20f && y in 10f..20f }
        bridge.passThroughForGesture = {
            events.add("pass")
            val restore: () -> Unit = { events.add("restore") }
            restore
        }
    }

    @After fun detach() {
        bridge.blocked = null
        bridge.passThroughForGesture = null
    }

    @Test fun tapAndEitherSwipeEndpointWaitTwoFramesAndRestoreOnce() = runBlocking {
        for ((start, end) in listOf(15f to 15f, 15f to 40f, 40f to 15f, 12f to 18f)) {
            events.clear()
            bridge.withGesturePassThrough(start, 15f, end, 15f, { events.add("frame") }) {
                events.add("dispatch")
            }
            assertEquals(listOf("pass", "frame", "frame", "dispatch", "restore"), events)
        }
    }

    @Test fun outsideGesturesHaveNoExtraWait() = runBlocking {
        bridge.withGesturePassThrough(35f, 15f, awaitFrame = { fail("unnecessary wait") }) {
            events.add("dispatch")
        }
        assertEquals(listOf("dispatch"), events)
    }

    @Test fun restoreOnFrameOrDispatchFailure() = runBlocking {
        for (frameFailure in listOf(true, false)) {
            events.clear()
            val failure = IllegalStateException("test failure")
            val result = runCatching {
                bridge.withGesturePassThrough(14f, 14f, awaitFrame = {
                    if (frameFailure) throw failure
                }) {
                    assertFalse(frameFailure)
                    throw failure
                }
            }
            assertSame(failure, result.exceptionOrNull())
            assertEquals(listOf("pass", "restore"), events)
        }
    }

    @Test fun cancellationDuringSwipeRestoresTouchability() = runBlocking {
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            bridge.withGesturePassThrough(30f, 15f, 15f, 15f, {}) {
                events.add("swipe")
                awaitCancellation()
            }
        }
        job.cancelAndJoin()
        assertEquals(listOf("pass", "swipe", "restore"), events)
    }

    @Test fun bothOverlayWindowsStayWithinTouchOpacityLimit() {
        for (limit in listOf(0.5f, 0.75f, 0.76f, 0.8f, 1f)) {
            val cursor = minOf(0.75f, limit)
            val panel = gestureWindowAlpha(limit, cursor)
            assertTrue(panel in 0f..0.2f)
            assertTrue(1f - (1f - cursor) * (1f - panel) <= limit)
        }
    }
}
