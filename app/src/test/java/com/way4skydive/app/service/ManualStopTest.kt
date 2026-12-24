package com.way4skydive.app.service

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test

class ManualStopTest {
    private val state = MutableStateFlow(AgentUiState())
    private val actions = mutableListOf<String>()
    private val manualStop = manualStopHandler(state) {
        actions.add("stopTask")
        state.value = AgentUiState()
    }

    @Test fun idleVolumeKeysLeaveListeningAlone() {
        repeat(3) { manualStop() }
        assertEquals(emptyList<String>(), actions)
    }

    @Test fun runningTaskReceivesOnlyOneStopAndNoMicAction() {
        state.value = AgentUiState(running = true)
        manualStop()
        manualStop()
        assertEquals(listOf("stopTask"), actions)
    }
}
