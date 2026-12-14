package com.donotnotify.donotnotify

object RuleMatcher {
    private const val MAX_CACHE_SIZE = 512

    private val regexCache = object : LinkedHashMap<String, Regex>(MAX_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>?): Boolean =
            size > MAX_CACHE_SIZE
    }

    @Synchronized
    private fun getCachedRegex(pattern: String): Regex =
        regexCache.getOrPut(pattern) { pattern.toRegex() }

    // Google apps wrap notification strings in invisible bidi/format chars
    // (U+2066–U+2069 isolates, U+200E/F marks, zero-width chars). They survive
    // toString() but never render, so rules must match the visible text only.
    internal fun stripInvisibleFormatting(s: String?): String? =
        s?.filterNot { it.category == CharCategory.FORMAT }

    /**
     * Where one filter matches one field: the matched range within the field's visible text
     * ([stripInvisibleFormatting]), an empty range for a blank filter (it matches anything),
     * or null for no match. [matches] is built on this, so the rule wizard's preview, which
     * highlights these ranges, always agrees with what a rule actually does.
     */
    fun findMatch(filter: String?, matchType: MatchType, value: String?): IntRange? {
        if (filter.isNullOrBlank()) return IntRange.EMPTY
        val clean = stripInvisibleFormatting(value) ?: return null
        return try {
            when (matchType) {
                MatchType.REGEX -> getCachedRegex(filter).find(clean)?.range
                // Filters are stripped too: CONTAINS filters are often pasted from
                // notification text and can carry the same invisible chars.
                MatchType.CONTAINS -> {
                    val needle = stripInvisibleFormatting(filter)!!
                    clean.indexOf(needle, ignoreCase = true).takeIf { it >= 0 }
                        ?.let { it until it + needle.length }
                }
            }
        } catch (e: Exception) {
            // In case of invalid regex or other errors, we assume no match
            null
        }
    }

    fun matches(
        rule: BlockerRule,
        packageName: String?,
        title: String?,
        text: String?,
        matchContext: MatchContext = MatchContext.now()
    ): Boolean {
        // Conditions (time window, …) gate the rule before any filter is evaluated.
        if (!RuleConditions.isActive(rule.advancedConfig, matchContext)) return false

        // A rule for one app must be that app's; an all-apps rule covers every package.
        // Note: The caller usually filters by package name, but we check here to be safe.
        if (!rule.appliesTo(packageName)) return false

        return findMatch(rule.titleFilter, rule.titleMatchType, title) != null &&
                findMatch(rule.textFilter, rule.textMatchType, text) != null
    }

    /**
     * The rules that may apply to a notification from [packageName], app-specific ones first.
     * Where the first match wins (DENYLIST, STACK), a rule written for this app thereby takes
     * precedence over an all-apps rule, whatever order the user created them in. Each rule
     * keeps its index into [rules], for hitCount increments. Stable, so rules of one kind
     * stay in list order. An all-apps rule of a type the UI never offers for all apps
     * ([RuleType.isAllowedForAllApps]: an ALLOWLIST, which would gate every app on the phone)
     * is ignored rather than trusted.
     */
    private fun candidatesFor(rules: List<BlockerRule>, packageName: String): List<IndexedValue<BlockerRule>> =
        rules.withIndex()
            .filter { (_, rule) ->
                rule.isEnabled && rule.appliesTo(packageName) &&
                        (!rule.isAllApps || rule.ruleType.isAllowedForAllApps)
            }
            .sortedBy { (_, rule) -> rule.isAllApps }

    /**
     * Determines if a notification should be blocked based on the provided rules.
     * Logic:
     * 1. If there are active allowlist rules for the package (its own, or all-apps ones), the
     *    notification MUST match at least one of them.
     * 2. If the notification matches any denylist rule, it IS blocked (even if it matched an allowlist rule).
     * A rule whose conditions don't hold right now is skipped entirely.
     */
    fun shouldBlock(
        packageName: String,
        title: String?,
        text: String?,
        rules: List<BlockerRule>,
        matchContext: MatchContext = MatchContext.now()
    ): Boolean {
        var hasAllowlistRules = false
        var matchesAllowlist = false
        var matchesDenylist = false

        for ((_, rule) in candidatesFor(rules, packageName)) {
            if (!RuleConditions.isActive(rule.advancedConfig, matchContext)) continue
            when (rule.ruleType) {
                RuleType.ALLOWLIST -> {
                    hasAllowlistRules = true
                    if (!matchesAllowlist && matches(rule, packageName, title, text, matchContext)) {
                        matchesAllowlist = true
                    }
                }
                RuleType.DENYLIST -> {
                    if (!matchesDenylist && matches(rule, packageName, title, text, matchContext)) {
                        matchesDenylist = true
                    }
                }
                RuleType.DELAY, RuleType.STACK, RuleType.THROTTLE -> {
                    // Action types: they never block outright or gate like allowlist.
                }
            }
        }

        // Block if:
        // (It has allowlist rules AND it didn't match any) OR (It matched a denylist rule)
        return (hasAllowlistRules && !matchesAllowlist) || matchesDenylist
    }

    /**
     * Pure, Android-free block/stack precedence resolution. Single source of truth for
     * [NotificationBlockerService]'s decision, extracted so the full precedence matrix
     * is unit-testable on plain JVM (no Robolectric needed).
     *
     * Precedence is DENYLIST/allowlist gating, then the first matching DELAY rule, then STACK,
     * then THROTTLE. DELAY is returned on its own so the service can hold the source notification
     * before it considers stack or rate limiting. A notification that stacks is not rate limited:
     * THROTTLE is the final action stage. A rule whose conditions don't hold is skipped entirely,
     * so an inactive ALLOWLIST rule doesn't gate the app's other notifications. First enabled
     * match wins for DENYLIST, DELAY, and STACK, with the app's own rules judged before all-apps
     * rules ([candidatesFor]). Every matching THROTTLE rule is returned only when the notification
     * did not match a higher-priority DELAY or STACK action. Only applied rules' indices are
     * returned (for hitCount increments). [matchContext] is snapshotted once so every rule is
     * judged against the same time/device state.
     */
    fun planNotificationDecision(
        rules: List<BlockerRule>,
        packageName: String,
        title: String?,
        text: String?,
        wasOngoing: Boolean,
        matchContext: MatchContext = MatchContext.now(),
        excludedDelayRuleIds: Set<String> = emptySet()
    ): NotificationDecision {
        val candidates = candidatesFor(rules, packageName)
        var hasAllowlistRules = false
        var matchesAllowlist = false
        var matchesDenylist = false
        var matchedDenylistRule: BlockerRule? = null
        var matchesStack = false
        var matchedStackRule: BlockerRule? = null
        var matchedStackIndex: Int? = null
        var matchedDelayRule: BlockerRule? = null
        var matchedDelayIndex: Int? = null
        val matchedThrottleRules = mutableListOf<BlockerRule>()
        val matchedBlockingRuleIndices = mutableListOf<Int>()
        val matchedThrottleIndices = mutableListOf<Int>()

        for ((index, rule) in candidates) {
            if (!RuleConditions.isActive(rule.advancedConfig, matchContext)) continue
            when (rule.ruleType) {
                RuleType.ALLOWLIST -> {
                    hasAllowlistRules = true
                    if (!matchesAllowlist && matches(rule, packageName, title, text, matchContext)) {
                        matchesAllowlist = true
                        matchedBlockingRuleIndices.add(index)
                    }
                }
                RuleType.DENYLIST -> {
                    if (!matchesDenylist && matches(rule, packageName, title, text, matchContext)) {
                        matchesDenylist = true
                        matchedDenylistRule = rule
                        matchedBlockingRuleIndices.add(index)
                    }
                }
                RuleType.DELAY -> {
                    if (!wasOngoing && matchedDelayRule == null &&
                        rule.id !in excludedDelayRuleIds &&
                        matches(rule, packageName, title, text, matchContext)
                    ) {
                        matchedDelayRule = rule
                        matchedDelayIndex = index
                    }
                }
                RuleType.STACK -> {
                    if (!matchesStack && matches(rule, packageName, title, text, matchContext)) {
                        matchesStack = true
                        matchedStackRule = rule
                        matchedStackIndex = index
                    }
                }
                RuleType.THROTTLE -> {
                    if (matches(rule, packageName, title, text, matchContext)) {
                        matchedThrottleRules.add(rule)
                        matchedThrottleIndices.add(index)
                    }
                }
            }
        }

        val isBlocked = (hasAllowlistRules && !matchesAllowlist) || matchesDenylist
        val delayApplies = !isBlocked && matchedDelayRule != null && !wasOngoing
        val stackApplies = !isBlocked && !delayApplies && matchesStack && !wasOngoing
        val throttleApplies = !isBlocked && !delayApplies && !stackApplies && !wasOngoing
        val appliedRuleIndices = when {
            isBlocked -> matchedBlockingRuleIndices
            delayApplies -> listOfNotNull(matchedDelayIndex)
            stackApplies -> matchedBlockingRuleIndices + listOfNotNull(matchedStackIndex)
            throttleApplies -> matchedBlockingRuleIndices + matchedThrottleIndices
            else -> matchedBlockingRuleIndices
        }
        val shouldStack = stackApplies
        return NotificationDecision(
            isBlocked = isBlocked,
            matchedDenylistRule = if (matchesDenylist) matchedDenylistRule else null,
            shouldStack = shouldStack,
            // Only meaningful when the notification will actually be stacked.
            matchedStackRule = if (shouldStack) matchedStackRule else null,
            // A blocked notification is gone anyway, and an ongoing one can't reliably be cancelled.
            throttleRules = if (throttleApplies) matchedThrottleRules else emptyList(),
            matchedRuleIndices = appliedRuleIndices,
            matchedDelayRule = if (delayApplies) matchedDelayRule else null
        )
    }
}

/**
 * Outcome of [RuleMatcher.planNotificationDecision]. Plain data, no Android types.
 *
 * @param matchedDenylistRule the first matched DENYLIST rule, or null.
 * @param matchedStackRule the first matched STACK rule (only meaningful when
 *   [shouldStack] is true), or null.
 * @param matchedDelayRule the first matched DELAY rule, returned before STACK/THROTTLE.
 * @param throttleRules every applicable THROTTLE rule; empty when a higher-priority action
 *   applies, the notification is blocked, or it is ongoing. STACK takes precedence over THROTTLE.
 * @param matchedRuleIndices indices (into the input list) of every rule that matched
 *   and should have its hitCount incremented.
 */
data class NotificationDecision(
    val isBlocked: Boolean,
    val matchedDenylistRule: BlockerRule?,
    val shouldStack: Boolean,
    val matchedStackRule: BlockerRule?,
    val throttleRules: List<BlockerRule> = emptyList(),
    val matchedRuleIndices: List<Int>,
    val matchedDelayRule: BlockerRule? = null
)
