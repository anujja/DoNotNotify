package com.donotnotify.donotnotify.health

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthCheckTest {

    private val now = 1_000_000_000_000L
    private val day = HealthCheck.STALE_THRESHOLD_MS

    private fun unhealthy(enabled: Boolean, connected: Boolean, lastAliveMs: Long) =
        HealthCheck.isUnhealthy(enabled, connected, lastAliveMs, now)

    @Test
    fun `notification access off is unhealthy even with a recent sign of life`() {
        assertTrue(unhealthy(enabled = false, connected = false, lastAliveMs = now))
        assertTrue(unhealthy(enabled = false, connected = false, lastAliveMs = 0L))
    }

    @Test
    fun `a connected listener is healthy however long it has been quiet`() {
        // Issue #34: a working listener on a mostly-asleep phone was reported as dead.
        assertFalse(unhealthy(enabled = true, connected = true, lastAliveMs = now - 10 * day))
        assertFalse(unhealthy(enabled = true, connected = true, lastAliveMs = 0L))
    }

    @Test
    fun `a disconnected listener gets a day of grace`() {
        assertFalse(unhealthy(enabled = true, connected = false, lastAliveMs = now - 1))
        assertFalse(unhealthy(enabled = true, connected = false, lastAliveMs = now - day))
        assertTrue(unhealthy(enabled = true, connected = false, lastAliveMs = now - day - 1))
    }

    @Test
    fun `a listener that never connected is left to setup`() {
        assertFalse(unhealthy(enabled = true, connected = false, lastAliveMs = 0L))
    }

    @Test
    fun `a clock set backwards does not look stale`() {
        assertFalse(unhealthy(enabled = true, connected = false, lastAliveMs = now + 5 * day))
    }
}
