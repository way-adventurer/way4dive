package com.way4skydive.app.voice

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SystemRecognitionTest {
    @Test fun taskSilenceDoesNotSleepOrCountTowardLaterIdleLimit() = runBlocking {
        var rounds = 0
        var rebuilds = 0
        val commands = mutableListOf<String>()
        listenContinuously(
            recognize = {
                rounds++
                check(rounds <= 15)
                if (rounds == 8) RecognitionRound("改去设置") else RecognitionRound(error = 6)
            },
            waiting = {}, deliver = { commands.add(it) }, log = {}, pause = {},
            rebuild = { rebuilds++ }, taskRunning = { rounds <= 9 }
        )
        assertEquals(15, rounds)
        assertEquals(1, rebuilds)
        assertEquals(listOf("改去设置"), commands)
    }

    @Test fun partialFreezesAndOnlyFinalCommandReplacesGoal() {
        val events = mutableListOf<String>()
        val voice = VoiceCommands({}, { events.add("goal=$it") }, { events.add("hold=$it") })
        assertFalse(voice.partial("去！", true))
        assertFalse(voice.partial("打开", false))
        assertTrue(events.isEmpty())
        assertFalse(voice.partial("去 A", true))
        assertFalse(voice.partial("去 A2", true))
        assertEquals(listOf("hold=true"), events)
        voice.finalResult("去 A2")
        assertEquals(listOf("hold=true", "goal=去 A2", "hold=false"), events)
        assertTrue(voice.partial("停", true))
        assertNull(voice.heldText)
    }

    @Test fun emptyResultOrTimeoutReleasesWithoutReplacingGoal() {
        val changes = mutableListOf<Boolean>()
        val voice = VoiceCommands({}, { fail("unexpected command") }, { changes.add(it) })
        voice.partial("等等", true)
        voice.finalResult(" ")
        voice.partial("换个", true)
        voice.release()
        assertEquals(listOf(true, false, true, false), changes)
    }

    @Test fun allTransientCodesRecoverAndSuccessResetsBackoff() = runBlocking {
        val codes = ArrayDeque(listOf(1, 2, 3, 5, 0, 8, 7, 6, 0))
        val delivered = mutableListOf<String>()
        val waits = mutableListOf<Long>()
        val logs = mutableListOf<String>()
        val job = launch {
            listenContinuously(
                recognize = {
                    val code = codes.removeFirst()
                    if (code == 0) RecognitionRound("继续") else RecognitionRound(error = code)
                },
                waiting = {},
                deliver = { delivered.add(it) },
                log = { logs.add(it) },
                pause = { waits.add(it); if (codes.isEmpty()) cancel() }
            )
        }
        job.join()
        assertEquals(listOf("继续", "继续"), delivered)
        assertEquals(listOf(900L,900L,900L,900L,800L,900L,800L,800L,800L), waits)
        val retries = logs.filter { it.contains("重试") }
        assertEquals(5, retries.size)
        assertTrue(retries.last().contains("(8)") && retries.last().contains("1/4"))
    }

    @Test fun fifthConsecutiveFailureExitsAndFatalErrorDoesNotRetry() = runBlocking {
        for (code in listOf(8, 9)) {
            var attempts = 0
            val delays = mutableListOf<Long>()
            val failure = runCatching {
                listenContinuously({ attempts++; RecognitionRound(error = code) }, {},
                    { fail("unexpected command") }, {}, { delays.add(it) })
            }.exceptionOrNull()
            assertTrue(failure is IOException && failure.message!!.contains("($code)"))
            assertEquals(if (code == 8) 5 else 1, attempts)
            assertEquals(List(attempts - 1) { 900L }, delays)
        }
    }

    @Test fun disableDuringBackoffPreventsAnotherStart() = runBlocking {
        var attempts = 0
        val waiting = CompletableDeferred<Unit>()
        val job = launch {
            listenContinuously({ attempts++; RecognitionRound(error = 5) }, {}, {}, {},
                { waiting.complete(Unit); awaitCancellation() })
        }
        waiting.await()
        job.cancelAndJoin()
        assertEquals(1, attempts)
    }

    @Test fun twoIdleSilentRoundsRebindOnceAndSixthExits() = runBlocking {
        val events = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val codes = ArrayDeque(listOf(6, 7, 6, 7, 6, 7))
        listenContinuously(
            recognize = {
                val code = codes.removeFirst()
                events.add("error=$code")
                RecognitionRound(error = code, rmsPeak = if (code == 7) 0.5f else null)
            },
            waiting = { quiet -> assertTrue(quiet) },
            deliver = { fail("no command expected") },
            log = { logs.add(it) },
            pause = { events.add("wait=$it") },
            rebuild = { events.add("rebuild") }
        )
        assertEquals(listOf("error=6", "wait=800", "error=7", "rebuild", "wait=800", "error=6",
            "wait=800", "error=7", "wait=800", "error=6", "wait=800", "error=7"), events)
        assertTrue(logs.any { "error=7" in it && "rms=0.5" in it && "heardAudio=false" in it })
        assertTrue(logs.last().contains("静默=6/6"))
    }

    @Test fun realSignalOrTextResetsSilenceEvenWhenRmsIsMissing() = runBlocking {
        val silent = RecognitionRound(error = 6)
        val rounds = ArrayDeque(listOf(
            silent, RecognitionRound(error = 7, rmsPeak = 5f),
            silent, RecognitionRound(error = 7, hasPartial = true),
            silent, RecognitionRound("打开设置"),
            silent, silent, silent, silent, silent, silent
        ))
        var rebinds = 0
        val commands = mutableListOf<String>()
        listenContinuously({ rounds.removeFirst() }, {}, { commands.add(it) }, {}, {}, { rebinds++ })
        assertTrue(rounds.isEmpty())
        assertEquals(1, rebinds)
        assertEquals(listOf("打开设置"), commands)
    }

    @Test fun emptySuccessCallbacksCannotSpinForever() = runBlocking {
        var attempts = 0
        listenContinuously({
            check(++attempts <= 6)
            RecognitionRound(" ")
        }, {}, { fail("empty result") }, {}, {})
        assertEquals(6, attempts)
    }
}
