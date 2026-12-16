package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v2.0.1 keep-alive policy: watchdog restart gating + status line. */
class KeepAliveTest {

    @Test fun restartsWhenEnabledConfiguredDeadAndNotSuppressed() {
        assertTrue(KeepAlivePolicy.shouldRestart(
            serviceEnabled = true, configured = true, running = false,
            nowMs = 1_000_000L, suppressUntilMs = 0L))
    }

    @Test fun explicitStopIsRespected() {
        // Toggle off -> enabled=false -> never revived.
        assertFalse(KeepAlivePolicy.shouldRestart(
            serviceEnabled = false, configured = true, running = false,
            nowMs = 1_000_000L, suppressUntilMs = 0L))
        // Pairing/stop suppression window -> quiet until it passes.
        assertFalse(KeepAlivePolicy.shouldRestart(
            serviceEnabled = true, configured = true, running = false,
            nowMs = 1_000_000L, suppressUntilMs = 1_600_000L))
        assertTrue(KeepAlivePolicy.shouldRestart(
            serviceEnabled = true, configured = true, running = false,
            nowMs = 1_600_000L, suppressUntilMs = 1_600_000L))
    }

    @Test fun noRestartWhenRunningOrUnconfigured() {
        assertFalse(KeepAlivePolicy.shouldRestart(
            true, true, running = true, nowMs = 10L, suppressUntilMs = 0L))
        assertFalse(KeepAlivePolicy.shouldRestart(
            true, configured = false, running = false,
            nowMs = 10L, suppressUntilMs = 0L))
    }

    @Test fun wakeLockRenewalBeatsTimeout() {
        assertTrue(KeepAlivePolicy.WAKE_LOCK_RENEW_MS <
            KeepAlivePolicy.WAKE_LOCK_TIMEOUT_MS)
    }

    @Test fun nextDelayWaitsOutSuppression() {
        assertEquals(KeepAlivePolicy.WATCHDOG_PERIOD_MS,
            KeepAlivePolicy.nextDelayMs(1_000L, 0L))
        assertEquals(65_000L,
            KeepAlivePolicy.nextDelayMs(1_000L, 61_000L))
    }

    @Test fun statusLineIsHonest() {
        val line = KeepAlivePolicy.statusLine(
            wakeLockHeld = true, batteryExempt = false,
            lastRestartReason = "task removed",
            lastRestartAtMs = 1_000_000L, nowMs = 1_000_000L + 5 * 60_000L)
        assertTrue(line.contains("wake lock held"))
        assertTrue(line.contains("battery exempt NO"))
        assertTrue(line.contains("5m ago (task removed)"))
        val never = KeepAlivePolicy.statusLine(
            false, true, "", 0L, 1_000L)
        assertTrue(never.contains("NOT held"))
        assertTrue(never.contains("never"))
    }
}
