package com.donotnotify.donotnotify

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.donotnotify.donotnotify.setup.SetupState
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NotificationBlockerService : NotificationListenerService() {

    private val TAG = "NotificationBlockerService"
    private lateinit var ruleStorage: RuleStorage
    private lateinit var notificationHistoryStorage: NotificationHistoryStorage
    private lateinit var blockedNotificationHistoryStorage: BlockedNotificationHistoryStorage
    private lateinit var statsStorage: StatsStorage
    private lateinit var unmonitoredAppsStorage: UnmonitoredAppsStorage
    private lateinit var appInfoStorage: AppInfoStorage
    private lateinit var throttleStorage: ThrottleStorage
    private lateinit var powerManager: PowerManager
    private lateinit var keyguardManager: KeyguardManager

    companion object {
        const val ACTION_HISTORY_UPDATED = "com.donotnotify.donotnotify.HISTORY_UPDATED"
        private const val DELAY_CHANNEL_ID = "delayed_notifications"
        private const val DEBOUNCE_PERIOD_MS = 5000L
        private val ALIVE_RECORD_INTERVAL_MS = TimeUnit.MINUTES.toMillis(15)

        /**
         * True while the system has this listener bound and connected. The health check runs in
         * this same process, so it reads this directly instead of inferring liveness from a timer.
         */
        @Volatile
        var isConnected: Boolean = false
            private set
    }

    /** `elapsedRealtime` of the last persisted sign of life; keeps the write off the hot path. */
    private var lastAliveRecordedAt = 0L

    /** Handling a notification proves the listener is alive; persist that at most every 15 min. */
    private fun recordAliveThrottled() {
        val now = SystemClock.elapsedRealtime()
        if (lastAliveRecordedAt != 0L && now - lastAliveRecordedAt < ALIVE_RECORD_INTERVAL_MS) return
        lastAliveRecordedAt = now
        SetupState.recordListenerAlive(this)
    }

    private val recentlyBlocked = mutableMapOf<String, Long>()
    private val delayHandler = Handler(Looper.getMainLooper())
    private data class PendingDelay(
        val ruleId: String,
        val sbn: StatusBarNotification,
        val callback: Runnable
    )
    private val pendingDelays = mutableMapOf<String, PendingDelay>()
    private val delayRuleExemptions = mutableMapOf<String, String>()
    private val delayedReleaseKeys = mutableSetOf<String>()
    private val delayStartTimes = mutableMapOf<String, Long>()
    private val delayedPostIdsBySource = mutableMapOf<String, Int>()
    private val delayedNotificationIdCounter = AtomicInteger(200_000)
    private val historyExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "history-writer").apply { isDaemon = true }
    }

    private val stackPoster: StackedNotificationManager.StackPoster by lazy {
        StackedNotificationManager.AndroidStackPoster(
            context = this,
            activeProvider = {
                try {
                    (activeNotifications ?: emptyArray()).asList()
                        .filter { it.packageName == BuildConfig.APPLICATION_ID }
                        .map {
                            StackedNotificationManager.ActiveStackNote(
                                listenerKey = it.key,
                                groupKey = it.notification.group ?: ""
                            )
                        }
                } catch (e: Exception) {
                    Log.w(TAG, "activeNotifications unavailable", e)
                    emptyList()
                }
            },
            keyCanceller = { key -> cancelNotification(key) }
        )
    }

    override fun onCreate() {
        super.onCreate()
        ruleStorage = RuleStorage(this)
        notificationHistoryStorage = NotificationHistoryStorage(this)
        blockedNotificationHistoryStorage = BlockedNotificationHistoryStorage(this)
        statsStorage = StatsStorage(this)
        unmonitoredAppsStorage = UnmonitoredAppsStorage(this)
        appInfoStorage = AppInfoStorage(this)
        throttleStorage = ThrottleStorage(this)
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        ensureDelayNotificationChannel()
    }

    /**
     * In use = screen on and past the lock screen. Read at the moment of each notification rather
     * than tracked via screen broadcasts, so there is no cached state to go stale. Always-on
     * display counts as not interactive.
     */
    private fun isDeviceInUse(): Boolean =
        powerManager.isInteractive && !keyguardManager.isKeyguardLocked

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        recordAliveThrottled()
        if (sbn == null) return

        val packageName = sbn.packageName

        // Reentrancy guard (FIRST): our own stack and delayed-release notifications must never
        // re-enter rule/history processing.
        if (packageName == BuildConfig.APPLICATION_ID) return

        // A source update replaces the held content without restarting its Delay window.
        // The originating Delay is skipped during matching; later stages run at the original
        // deadline, after the recognition window has elapsed.
        val pendingDelay = pendingDelays[sbn.key]
        val delayRuleIdsToSkip = buildSet {
            pendingDelay?.ruleId?.let { add(it) }
            delayRuleExemptions.remove(sbn.key)?.let { add(it) }
        }
        val isDelayedRelease = delayedReleaseKeys.remove(sbn.key)
        val callbackTime = System.currentTimeMillis()
        val currentTime = if (isDelayedRelease) {
            delayStartTimes.remove(sbn.key) ?: callbackTime
        } else {
            delayStartTimes.remove(sbn.key)
            callbackTime
        }
        delayedPostIdsBySource.remove(sbn.key)?.let { id ->
            NotificationManagerCompat.from(this).cancel(id)
        }

        val notification = sbn.notification
        val title = notification.extras.getCharSequence("android.title")?.toString()
        val text = notification.extras.getCharSequence("android.text")?.toString()

        if (title.isNullOrBlank() && text.isNullOrBlank()) {
            Log.i(TAG, "Ignoring notification with no title and text from ${sbn.packageName}")
            return
        }

        var appLabel = resolveAppName(this, sbn).toString()
        val savedAppName = appInfoStorage.isAppInfoSaved(packageName)

        // Save App Info if not exists
        if (savedAppName == null || savedAppName == packageName) {
            try {
                // Extract app name from notification extras or fallback to package name
                val appName = appLabel

                // Extract app icon from notification
                val iconDrawable = notification.smallIcon?.loadDrawable(this)

                if (iconDrawable != null) {
                    appInfoStorage.saveAppInfo(packageName, appName, iconDrawable)
                } else {
                    Log.w(TAG, "Could not load icon for $packageName")
                }

                if (savedAppName == packageName) {
                    historyExecutor.execute {
                        notificationHistoryStorage.updateAppLabelForPackage(packageName, appLabel)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save app info for $packageName", e)
            }
        } else {
            appLabel = savedAppName
        }

        // Authoritative guard: the listener process can survive a device-language change while
        // staying connected, so reconcile stale fail-closed prebuilt allowlists here, before
        // rules are read, regardless of whether the UI ever ran. Cheap + idempotent (no-op when
        // the locale is unchanged).
        PrebuiltRuleReconciler.reconcileIfLocaleChanged(this)

        // Pure precedence resolution: DENY/ALLOWLIST first, then DELAY, then STACK, then THROTTLE.
        // A paused rule set behaves like an empty one: nothing is blocked, delayed, stacked or
        // throttled, history is still recorded, and each rule keeps its own enabled flag.
        val rules = if (RulesPause.isPaused(this)) emptyList() else ruleStorage.getRules()
        val wasOngoing = (sbn.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val matchContext = MatchContext.now(deviceInUse = isDeviceInUse())
        var decision = RuleMatcher.planNotificationDecision(
            rules, packageName, title, text, wasOngoing, matchContext,
            excludedDelayRuleIds = delayRuleIdsToSkip
        )
        if (pendingDelay != null) {
            if (decision.isBlocked) {
                // DENY/allowlist gating stays first and can terminate a pending delay immediately.
                pendingDelays.remove(sbn.key)
                delayHandler.removeCallbacks(pendingDelay.callback)
                delayStartTimes.remove(sbn.key)
            } else {
                // Source apps such as Eufy may update the same notification key during recognition.
                // Keep the newest content, but do not let that update surface before the original
                // Delay deadline. The callback will process it through the remaining rule stages.
                pendingDelays[sbn.key] = pendingDelay.copy(sbn = sbn)
                cancelNotification(sbn.key)
                Log.i(TAG, "Holding updated notification from $packageName until delay expires")
                return
            }
        }
        if (!decision.isBlocked && decision.matchedDelayRule != null) {
            val delayRule = decision.matchedDelayRule
            if (canPostDelayedNotification()) {
                val callback = Runnable {
                    val pending = pendingDelays.remove(sbn.key) ?: return@Runnable
                    delayRuleExemptions[sbn.key] = pending.ruleId
                    delayedReleaseKeys.add(sbn.key)
                    onNotificationPosted(pending.sbn)
                }
                pendingDelays[sbn.key] = PendingDelay(delayRule.id, sbn, callback)
                delayStartTimes[sbn.key] = currentTime
                cancelNotification(sbn.key)
                delayHandler.postDelayed(
                    callback,
                    StackDelayManager.secondsFor(delayRule.advancedConfig) * 1000L
                )
                val delayHitRuleIds = decision.matchedRuleIndices.map { rules[it].id }
                historyExecutor.execute {
                    try {
                        ruleStorage.incrementHitCounts(delayHitRuleIds)
                        sendBroadcast(Intent(ACTION_HISTORY_UPDATED))
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to save delayed rule hit count", e)
                    }
                }
                Log.i(
                    TAG,
                    "Delaying notification from " + packageName + " for " +
                        StackDelayManager.secondsFor(delayRule.advancedConfig) + " seconds"
                )
                return
            }

            // Fail open if DoNotNotify cannot repost the notification after holding it.
            decision = RuleMatcher.planNotificationDecision(
                rules, packageName, title, text, wasOngoing, matchContext,
                excludedDelayRuleIds = delayRuleIdsToSkip + delayRule.id
            )
        }
        val isBlocked = decision.isBlocked
        val matchedRule: BlockerRule? = decision.matchedDenylistRule
        val matchedRuleIndices = decision.matchedRuleIndices

        if (isBlocked && matchedRule == null) {
            Log.i(TAG, "Blocking notification from $packageName because it did not match any allowlist rule.")
        }

        // THROTTLE is the final action stage. The matcher omits it when a higher-priority STACK
        // rule applies; a pass records each matched rule's window.
        val throttleBlocked = if (decision.throttleRules.isNotEmpty()) {
            val windows = ThrottleManager.windowsFor(decision.throttleRules)
            val outcome = ThrottleManager.evaluate(windows, throttleStorage::lastPassAt, currentTime)
            outcome.windowsToRecord.forEach { throttleStorage.recordPass(it, currentTime) }
            if (outcome.suppress) {
                Log.i(TAG, "Throttling notification from $packageName (${windows.joinToString { it.key }})")
            }
            outcome.suppress
        } else {
            false
        }

        if (isBlocked) {
            // Cancel immediately on binder thread
            if (wasOngoing) {
                Log.w(TAG, "Attempting to block an ongoing notification. Cancellation may not be possible.")
            }
            Log.i(TAG, "Blocking notification from $packageName")
            cancelNotification(sbn.key)
        } else if (throttleBlocked) {
            cancelNotification(sbn.key)
        } else if (decision.shouldStack) {
            // STACK: post the replacement FIRST; only cancel the source if the
            // re-post succeeded (post-then-cancel — never lose a notification).
            val stackRule = decision.matchedStackRule!!
            val groupKey = StackedNotificationManager.groupKeyFor(packageName, stackRule)
            // Defence in depth: if a channel sync was missed (or the rule arrived from a path we
            // don't hook), create it now rather than silently dropping the stack.
            StackChannelsAndroid.ensure(this, stackRule)
            val channelId = StackChannelsAndroid.channelIdFor(stackRule)
            // Resolve the large-icon bitmap from cached storage before the lock
            // (no PackageManager call on the binder thread).
            val largeIcon = appInfoStorage.getAppIcon(packageName)
            val entry = StackedNotificationManager.Entry(
                sbnKey = sbn.key,
                title = title,
                text = text,
                timestamp = currentTime,
                contentIntent = sbn.notification.contentIntent,
                sourceVisibility = sbn.notification.visibility,
                childId = 0
            )
            val posted = StackedNotificationManager.absorbAndPost(
                stackPoster, groupKey, channelId, appLabel, entry, largeIcon
            )
            if (posted) {
                cancelNotification(sbn.key)
            } else {
                Log.w(TAG, "Stack post failed/blocked; leaving source intact: $packageName")
                if (isDelayedRelease) postDelayedNotification(sbn, title, text, appLabel)
            }
            // Stacked notifications are NOT "blocked": they fall through to the
            // normal-history branch below (blocked count is not incremented).
        } else if (isDelayedRelease) {
            postDelayedNotification(sbn, title, text, appLabel)
        }

        // Carry the matched rule *ids*, not a whole-list snapshot: storage re-reads current
        // state and bumps only these, so a hit-count write can never resurrect a rule the UI
        // deleted (or clobber an edit) in the window before the executor runs.
        val hitRuleIds: List<String> = matchedRuleIndices.map { rules[it].id }

        // Debounce check on binder thread
        val notificationKey = sbn.key
        val isDuplicate = recentlyBlocked.containsKey(notificationKey) && currentTime - (recentlyBlocked[notificationKey] ?: 0) < DEBOUNCE_PERIOD_MS

        if (isDuplicate) {
            Log.i(TAG, "Ignoring duplicate for history/stats")
            // Still persist hitCount updates asynchronously
            if (hitRuleIds.isNotEmpty()) {
                historyExecutor.execute {
                    try {
                        ruleStorage.incrementHitCounts(hitRuleIds)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to save rules", e)
                    }
                }
            }
        } else {
            val simpleNotification = SimpleNotification(appLabel, packageName, title, text, currentTime, wasOngoing = wasOngoing)

            sbn.notification.contentIntent?.let { intent ->
                simpleNotification.id?.let { id ->
                    NotificationActionRepository.saveAction(id, intent)
                }
            }

            if (isBlocked || throttleBlocked) {
                recentlyBlocked[notificationKey] = currentTime
            }

            // Move all I/O to background executor
            historyExecutor.execute {
                try {
                    ruleStorage.incrementHitCounts(hitRuleIds)
                    if (isBlocked || throttleBlocked) {
                        val isNew = blockedNotificationHistoryStorage.saveNotification(simpleNotification)
                        if (isNew) {
                            statsStorage.incrementBlockedNotificationsCount()
                        }
                    } else {
                        if (!unmonitoredAppsStorage.isAppUnmonitored(packageName)) {
                            notificationHistoryStorage.saveNotification(simpleNotification)
                        }
                    }
                    sendBroadcast(Intent(ACTION_HISTORY_UPDATED))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to save notification data", e)
                }
            }
        }

        // Clean up old entries from the debounce map
        recentlyBlocked.entries.removeIf { (_, timestamp) -> currentTime - timestamp > DEBOUNCE_PERIOD_MS }
    }

    private fun ensureDelayNotificationChannel() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(DELAY_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    DELAY_CHANNEL_ID,
                    getString(R.string.delay_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = getString(R.string.delay_channel_description)
                }
            )
        }
    }

    private fun canPostDelayedNotification(): Boolean {
        val manager = NotificationManagerCompat.from(this)
        if (!manager.areNotificationsEnabled()) return false
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(DELAY_CHANNEL_ID) ?: return false
            return channel.importance != NotificationManager.IMPORTANCE_NONE
        }
        return true
    }

    /** Reposts a released delayed notification under our package, preserving its tap action. */
    private fun postDelayedNotification(
        sbn: StatusBarNotification,
        title: String?,
        text: String?,
        appLabel: String
    ) {
        if (!canPostDelayedNotification()) {
            Log.w(TAG, "Cannot release delayed notification because the delay channel is disabled")
            return
        }
        val id = delayedNotificationIdCounter.getAndIncrement()
        val launchIntent = packageManager.getLaunchIntentForPackage(sbn.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            ?.let {
                PendingIntent.getActivity(
                    this,
                    id,
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
        val visibility = when (sbn.notification.visibility) {
            Notification.VISIBILITY_PUBLIC,
            Notification.VISIBILITY_PRIVATE,
            Notification.VISIBILITY_SECRET -> sbn.notification.visibility
            else -> Notification.VISIBILITY_PRIVATE
        }
        val builder = NotificationCompat.Builder(this, DELAY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_stack)
            .setContentTitle(title?.takeIf { it.isNotBlank() } ?: appLabel)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.orEmpty()))
            .setContentIntent(sbn.notification.contentIntent ?: launchIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setVisibility(visibility)
        try {
            NotificationManagerCompat.from(this).notify(id, builder.build())
            delayedPostIdsBySource[sbn.key] = id
        } catch (e: Exception) {
            Log.e(TAG, "Failed to release delayed notification from " + sbn.packageName, e)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // A live device-language change: reconcile stale fail-closed prebuilt allowlists promptly.
        PrebuiltRuleReconciler.reconcileIfLocaleChanged(this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        lastAliveRecordedAt = SystemClock.elapsedRealtime()
        SetupState.recordListenerAlive(this)
        PrebuiltRuleReconciler.reconcileIfLocaleChanged(this)
        Log.i(TAG, "Listener connected")
        // Restart-safety: cancel any of our own stacks that survived a process
        // restart and clear the in-memory registry (no orphans / no id reuse).
        try {
            StackedNotificationManager.reconcileOnConnect(stackPoster)
        } catch (e: Exception) {
            Log.w(TAG, "reconcileOnConnect failed", e)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        if (sbn == null || sbn.packageName != BuildConfig.APPLICATION_ID) return
        delayedPostIdsBySource.entries.firstOrNull { it.value == sbn.id }?.key?.let {
            delayedPostIdsBySource.remove(it)
        }
        // One of our own stack notifications was dismissed — keep the registry in sync.
        try {
            StackedNotificationManager.onOurNotificationRemoved(
                stackPoster, sbn.id, getString(R.string.app_name)
            )
        } catch (e: Exception) {
            Log.w(TAG, "onOurNotificationRemoved failed", e)
        }
    }

    override fun onListenerDisconnected() {
        isConnected = false
        super.onListenerDisconnected()
        Log.w(TAG, "Listener disconnected — requesting rebind")
        try {
            requestRebind(ComponentName(this, NotificationBlockerService::class.java))
        } catch (e: Exception) {
            Log.e(TAG, "requestRebind failed", e)
        }
    }

    override fun onDestroy() {
        isConnected = false
        super.onDestroy()
        historyExecutor.shutdown()
        try {
            if (!historyExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                historyExecutor.shutdownNow()
            }
        } catch (e: InterruptedException) {
            historyExecutor.shutdownNow()
        }
    }

    fun resolveAppName(context: Context, sbn: StatusBarNotification): CharSequence {
        val extras = sbn.notification.extras

        // 1. System-resolved app label (best)
        extras.getCharSequence("android.substituteAppName")?.let { return it }

        // 2. Same-profile PackageManager fallback
        val pkg = sbn.opPkg
        return try {
            val ai = context.packageManager.getApplicationInfo(pkg, 0)
            context.packageManager.getApplicationLabel(ai)
        } catch (_: Exception) {
            // 3. Honest last resort
            pkg
        }
    }

}
