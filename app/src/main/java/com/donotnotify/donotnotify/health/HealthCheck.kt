package com.donotnotify.donotnotify.health

import java.util.concurrent.TimeUnit

/** Pure verdict for [HealthCheckWorker], kept separate so it is JVM-testable. */
object HealthCheck {
    val STALE_THRESHOLD_MS: Long = TimeUnit.HOURS.toMillis(24)

    /**
     * Whether the user should be told DoNotNotify isn't running.
     *
     * @param listenerEnabled notification access is granted in system settings
     * @param connected the listener is connected right now (after a rebind attempt, if needed)
     * @param lastAliveMs wall-clock time of the listener's last sign of life, 0 if never
     *
     * A connected listener is always healthy, however quiet it has been. A disconnected one is
     * only reported once it has shown no sign of life for [STALE_THRESHOLD_MS], so a brief gap
     * while the system rebinds it doesn't alert. A listener that never connected isn't reported:
     * that is setup's job, not the watchdog's.
     */
    fun isUnhealthy(
        listenerEnabled: Boolean,
        connected: Boolean,
        lastAliveMs: Long,
        nowMs: Long,
    ): Boolean {
        if (!listenerEnabled) return true
        if (connected) return false
        return lastAliveMs > 0L && nowMs - lastAliveMs > STALE_THRESHOLD_MS
    }
}
