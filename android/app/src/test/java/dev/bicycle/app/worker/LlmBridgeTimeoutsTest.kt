package dev.bicycle.app.worker

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmBridgeTimeoutsTest {
    @Test
    fun generateIdleTimeoutOnlyTriggersAfterThreshold() {
        assertFalse(LlmBridgeTimeouts.idleExpired(lastActivityMs = 1_000L, nowMs = 60_000L))
        assertFalse(
            LlmBridgeTimeouts.idleExpired(
                lastActivityMs = 1_000L,
                nowMs = 1_000L + LlmBridgeTimeouts.GENERATE_IDLE_MS - 1L,
            ),
        )
        assertTrue(
            LlmBridgeTimeouts.idleExpired(
                lastActivityMs = 1_000L,
                nowMs = 1_000L + LlmBridgeTimeouts.GENERATE_IDLE_MS,
            ),
        )
    }
}
