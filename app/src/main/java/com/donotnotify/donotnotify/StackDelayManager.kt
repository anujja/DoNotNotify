package com.donotnotify.donotnotify

/** Duration helpers for the optional pre-stack delay. */
object StackDelayManager {
    const val DEFAULT_SECONDS = 30
    const val MAX_SECONDS = 24 * 60 * 60

    fun secondsFor(config: AdvancedRuleConfig?): Int =
        config?.stackDelaySeconds?.takeIf { it > 0 }?.coerceAtMost(MAX_SECONDS) ?: DEFAULT_SECONDS
}
