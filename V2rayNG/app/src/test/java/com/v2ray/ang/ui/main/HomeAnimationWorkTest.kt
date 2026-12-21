package com.v2ray.ang.ui.main

import com.v2ray.ang.ui.mobile.compose.OrbitalState
import com.v2ray.ang.ui.mobile.compose.orbitalAnimationDuration
import com.v2ray.ang.ui.mobile.main.component.collectVisibleSessionSeconds
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class HomeAnimationWorkTest {
    @Test
    fun idleOrHiddenHasNoInfiniteAnimationAndActiveTimingIsPreserved() {
        for (state in OrbitalState.entries) assertNull(orbitalAnimationDuration(state, false))
        assertNull(orbitalAnimationDuration(OrbitalState.IDLE, true))
        assertEquals(2000, orbitalAnimationDuration(OrbitalState.CONNECTING, true))
        assertEquals(7000, orbitalAnimationDuration(OrbitalState.CONNECTED, true))
    }

    @Test
    fun timerCancelsWhileHiddenAndResumesFromMonotonicSessionStart() = runBlocking {
        withTimeout(3000) {
            val visible = MutableStateFlow(true)
            val ticks = Channel<Long>(Channel.UNLIMITED)
            val cancelled = Channel<Unit>(Channel.UNLIMITED)
            var now = 10_000L
            val job = launch {
                collectVisibleSessionSeconds(visible, 5_000L, { now }, {
                    try { awaitCancellation() } finally { cancelled.trySend(Unit) }
                }) { ticks.trySend(it) }
            }
            try {
                assertEquals(5L, ticks.receive())
                visible.value = false
                cancelled.receive()
                now = 35_000L
                assertNull(ticks.tryReceive().getOrNull())
                visible.value = true
                assertEquals(30L, ticks.receive())
            } finally { job.cancel() }
        }
    }
}
