package com.walker.walkerisland

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Wires plugins -> controller -> overlay host, and suppression rules
 *  (screen off, keyguard, landscape, inside our own app). Owned by the
 *  accessibility service, which is the island's lifecycle anchor. */
private const val HIDE_WARNING_CHANNEL = "island_status"
private const val HIDE_WARNING_ID = 9902

class IslandCoordinator(context: Context) {
    private val appContext = context.applicationContext
    // Window host context: the AccessibilityService instance itself when
    // created from onServiceConnected — TYPE_ACCESSIBILITY_OVERLAY windows
    // must be added from the service's WindowManager session to supply a
    // valid token (applicationContext gets "token null is not valid").
    private val hostContext: Context = context
    val settings = IslandSettings(appContext)
    val controller = IslandController()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var host: IslandWindowHost? = null
    @Volatile private var notificationListener: IslandNotificationListener? = null
    @Volatile private var foregroundPackage: String? = null
    @Volatile private var shadeOpen = false
    private var shadeResetJob: kotlinx.coroutines.Job? = null
    @Volatile private var started = false

    val notificationReps = MutableStateFlow<List<NotificationRep>>(emptyList())
    val allListFocus = MutableStateFlow<String?>(null)

    private val notificationsPlugin = NotificationsPlugin(
        settings,
        { notificationListener },
        onRepsChanged = { notificationReps.value = it },
        allListFocus = allListFocus,
        clearAllListFocus = { allListFocus.value = null }
    )
    private val mediaPlugin = MediaPlugin(settings) { notificationListener }
    private val timerPlugin = TimerPlugin(settings) { notificationListener }
    private val progressPlugin = ProgressPlugin(settings) { notificationListener }
    private val plugins: List<IslandPlugin> = listOf(
        TimeBatteryPlugin(settings),
        IdleRotationPlugin(settings),
        notificationsPlugin,
        mediaPlugin,
        ConnectivityPlugin(settings),
        TorchPlugin(settings),
        WeatherPlugin(settings),
        HousePlugin(settings),
        CalendarIslandPlugin(settings),
        AlarmPlugin(settings),
        timerPlugin,
        SoundModePlugin(settings),
        progressPlugin,
        NavigationPlugin(settings) { notificationListener },
        DeviceStatePlugin(settings)
    )

    fun start() {
        if (started) return
        started = true
        // Adopt an already-connected notification listener: after installs/
        // toggles the listener often binds BEFORE this coordinator, and
        // onListenerConnected won't fire again for the existing binding —
        // without this, listener-fed plugins (notifications, media,
        // timer, progress, navigation) see a null listener forever.
        IslandServices.notificationListener?.let { notificationListener = it }
        controller.compactOrder = settings.compactOrder
        controller.isQuietNow = { settings.isQuietNow() }
        StatusBarHider.registerShizukuListeners()
        ShizukuGrants.ensureListener(appContext)
        ShizukuGrants.grantWriteSecureSettingsAsync(appContext)
        ShizukuGrants.grantSensitiveNotificationsAsync(appContext)
        StatusBarHider.forceClear()
        // SystemUI occasionally resets the icon masks; re-apply the wanted state periodically.
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(30_000L)
                runCatching { updateStatusBarIcons() }
            }
        }
        if (settings.suppressSystemHeadsUp) applyHeadsUpSuppression()
        host = IslandWindowHost(hostContext, controller, settings, notificationReps, allListFocus)
            .also { it.start() }
        for (plugin in plugins) {
            val pctx = PluginContext(appContext, scope) { key, item ->
                controller.upsert("${plugin.id}/$key", item)
            }
            runCatching { plugin.onStart(pctx) }
        }
        updateSuppression()
        // Status-bar icon hiding follows the stage: hide while Expanded
        // (when the toggle is on), restore on any other stage.
        scope.launch {
            var prevStage = IslandStage.Hidden
            controller.stage.collect { stage ->
                if (stage == IslandStage.Expanded && prevStage != IslandStage.Expanded) {
                    buzz(12)
                } else if (prevStage == IslandStage.Expanded && stage != IslandStage.Expanded) {
                    buzz(6)
                }
                prevStage = stage
                updateStatusBarIcons(stage)
            }
        }
    }

    /** Subtle haptic ticks for stage changes (Essentials-style), when enabled. */
    private fun buzz(ms: Long) {
        if (!settings.hapticsEnabled) return
        runCatching {
            val vm = appContext.getSystemService(VibratorManager::class.java)
            vm?.defaultVibrator?.vibrate(
                VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        }
    }

    /** Suppress/restore system heads-up pop-ups per the toggle, so the
     *  island capsule is the only popup. Returns true if the secure
     *  setting was actually written (needs WRITE_SECURE_SETTINGS). */
    fun applyHeadsUpSuppression(): Boolean {
        val target = if (settings.suppressSystemHeadsUp) 0 else 1
        val result = runCatching {
            android.provider.Settings.Global.putInt(
                appContext.contentResolver,
                "heads_up_notifications_enabled",
                target
            )
        }
        android.util.Log.d("WalkerIsland", "heads-up apply target=$target result=$result")
        return result.getOrDefault(false)
    }

    /** Status-bar icon hiding: always-mode wins over expanded-only;
     *  either way icons restore while the shade is open (and whenever
     *  the island itself is hidden). */
    private fun updateStatusBarIcons(stage: IslandStage = controller.stage.value) {
        val shouldHide = !shadeOpen && stage != IslandStage.Hidden &&
            (settings.hideStatusIconsAlways ||
                (settings.hideStatusIcons && stage == IslandStage.Expanded))
        if (shouldHide) {
            if (StatusBarHider.hide()) clearHideWarning() else postHideWarning()
        } else {
            StatusBarHider.show()
        }
    }

    private var hideWarningShown = false

    /** Status-bar hiding is enabled but Shizuku can't apply it: say so in the
     *  shade once, instead of failing silently. */
    private fun postHideWarning() {
        if (hideWarningShown) return
        hideWarningShown = true
        val nm = appContext.getSystemService(android.app.NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(HIDE_WARNING_CHANNEL) == null) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    HIDE_WARNING_CHANNEL, "Walker Island status", android.app.NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val pi = android.app.PendingIntent.getActivity(
            appContext, 0, Intent(appContext, MainActivity::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val notif = androidx.core.app.NotificationCompat.Builder(appContext, HIDE_WARNING_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Status-bar hiding is off")
            .setContentText("Shizuku isn't running or lost permission. Open Walker Island to fix it.")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching {
            androidx.core.app.NotificationManagerCompat.from(appContext).notify(HIDE_WARNING_ID, notif)
        }
    }

    private fun clearHideWarning() {
        if (!hideWarningShown) return
        hideWarningShown = false
        runCatching {
            androidx.core.app.NotificationManagerCompat.from(appContext).cancel(HIDE_WARNING_ID)
        }
    }

    /** Notification shade pulled down/up (from accessibility window
     *  events): hide the island while the shade is open, restore the
     *  previous stage (including Expanded) when it closes. */
    fun onShadeVisibilityChanged(open: Boolean) {
        if (shadeOpen == open) return
        shadeOpen = open
        android.util.Log.d("WalkerIsland", "shadeOpen=$open")
        shadeResetJob?.cancel()
        if (open) {
            // Failsafe: never stay hidden forever if a close event is missed.
            shadeResetJob = scope.launch {
                kotlinx.coroutines.delay(60_000L)
                if (shadeOpen) onShadeVisibilityChanged(false)
            }
        }
        updateSuppression()
        updateStatusBarIcons()
    }

    fun shadeIsOpen(): Boolean = shadeOpen

    fun onHideIconsSettingChanged() {
        updateStatusBarIcons()
    }

    fun stop() {
        StatusBarHider.show()
        if (!started) return
        started = false
        for (plugin in plugins) runCatching { plugin.onStop() }
        host?.stop()
        host = null
        scope.cancel()
    }

    fun onNotificationListenerConnected(listener: IslandNotificationListener) {
        notificationListener = listener
        IslandServices.notificationListener = listener
        plugins.forEach { runCatching { it.refresh() } }
    }

    fun onNotificationListenerDisconnected() {
        notificationListener = null
        plugins.forEach { runCatching { it.refresh() } }
    }

    fun onNotificationPosted(sbn: StatusBarNotification, rankingImportance: Int?) {
        maybeAutoCopyCode(sbn)
        notificationsPlugin.onPosted(sbn, rankingImportance)
        timerPlugin.onPosted(sbn)
        progressPlugin.onPosted(sbn)
    }

    /** Copies a detected sign-in code from a text/MMS/email notification straight to the clipboard. */
    private fun maybeAutoCopyCode(sbn: StatusBarNotification) {
        if (!settings.autoCopyCodes) return
        val extras = sbn.notification.extras ?: return
        val title = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val hasCopyAction = sbn.notification.actions?.any { action ->
            action.title?.toString()?.lowercase()?.contains("copy") == true && action.actionIntent != null
        } == true
        MessageCodeAutoCopy.maybeCopy(appContext, sbn.packageName, sbn.key, title, text, bigText, hasCopyAction)
    }

    fun onNotificationRemoved(key: String) {
        notificationsPlugin.onRemoved(key)
        timerPlugin.onRemoved(key)
        progressPlugin.onRemoved(key)
    }

    /** Transient lower-capsule display for fresh notifications (see
     *  NotificationsPlugin); the window host queues and times them. */
    fun showNotificationCapsule(capsule: CapsuleNotification) {
        host?.showCapsule(capsule)
    }

    fun dismissNotificationCapsule(key: String) {
        host?.dismissCapsule(key)
    }

    fun showProgressPill(ui: ProgressPillUi) {
        host?.showProgressPill(ui)
    }

    fun hideProgressPill() {
        host?.hideProgressPill()
    }

    fun onForegroundPackage(pkg: String?) {
        foregroundPackage = pkg
        updateSuppression()
    }

    fun onConfigChanged() {
        host?.refreshSpec()
        updateSuppression()
    }

    fun refreshAll() {
        updateSuppression()
        plugins.forEach { runCatching { it.refresh() } }
    }

    fun refreshSpec() {
        controller.compactOrder = settings.compactOrder
        host?.refreshSpec()
    }

    /**Publishes a throwaway item (setup-screen test buttons). */
    fun testPeek() {
        val item = IslandItem(
            key = "demo",
            priority = 8,
            compact = listOf(
                CompactCell("demo.icon", iconText = "👋"),
                CompactCell("demo.text", text = "Hello!")
            ),
            line = LineContent(iconText = "👋", start = "Walker Island", end = "It works!"),
            expanded = ExpandedContent {
                androidx.compose.material3.Text(
                    "👋 Walker Island is alive — this expanded view came from a test item.",
                    color = androidx.compose.ui.graphics.Color.White,
                    style = androidx.compose.material3.MaterialTheme.typography.bodyLarge
                )
            },
            peekOnPublish = true
        )
        controller.upsert("test/demo", item)
        scope.launch {
            delay(20_000L)
            controller.upsert("test/demo", null)
        }
    }

    private fun updateSuppression() {
        val pm = appContext.getSystemService(PowerManager::class.java)
        val screenInteractive = pm?.isInteractive ?: true
        val km = appContext.getSystemService(KeyguardManager::class.java)
        val locked = km?.isKeyguardLocked ?: false
        val landscape = appContext.resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
        val inOwnApp = settings.hideInOwnApp && foregroundPackage == appContext.packageName
        controller.setSuppressed(!screenInteractive || locked || landscape || inOwnApp || shadeOpen)
    }
}

/** Lifecycle anchor: an accessibility service (no window-content access —
 *  see the config XML) that owns the coordinator for as long as the user
 *  keeps Walker Island enabled in Accessibility settings. */
class IslandAccessibilityService : AccessibilityService() {
    private var coordinator: IslandCoordinator? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        val c = IslandCoordinator(this)
        coordinator = c
        IslandServices.coordinator = c
        c.start()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (pkg != null) coordinator?.onForegroundPackage(pkg)
        val c = coordinator ?: return
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // SystemUI window-state changes also fire for transient
                // surfaces (status-bar relayouts, volume, ...), all with
                // FrameLayout roots, so class alone false-fires. The shade
                // only counts as open when its notification content is
                // actually on screen (see isShadeOpenNow).
                val open = pkg == "com.android.systemui" && isShadeOpenNow()
                c.onShadeVisibilityChanged(open)
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                // Re-check during the pull/close animation (and for a shade that opens
                // without any notification card, e.g. Quick Settings only).
                c.onShadeVisibilityChanged(isShadeOpenNow())
            }
        }
    }

    /**
     * Shade open when a notification card is visible in the panel, or (fallback) when a tall SystemUI
     * shade/quick-settings window is on screen — the latter covers Quick Settings pulled down with no
     * notification cards showing. Only structure/bounds/titles are read, never content.
     */
    private fun isShadeOpenNow(): Boolean = shadeContentVisible() || isShadeOpenByWindow()

    /** True only when the shade window's ScrollView has a child (a notification card) visible on screen. */
    private fun shadeContentVisible(): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return false
        val obtained = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        try {
            if (root.packageName?.toString() != "com.android.systemui") return false
            val screenH = resources.displayMetrics.heightPixels
            fun search(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int): Boolean {
                val cls = node.className?.toString().orEmpty()
                if (cls.contains("ScrollView")) {
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i) ?: continue
                        obtained += child
                        val b = android.graphics.Rect()
                        child.getBoundsInScreen(b)
                        if (child.isVisibleToUser && b.bottom > 0 && b.top < screenH) return true
                    }
                    return false
                }
                if (depth >= 3) return false
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    obtained += child
                    if (search(child, depth + 1)) return true
                }
                return false
            }
            return search(root, 0)
        } finally {
            obtained.forEach { runCatching { it.recycle() } }
            runCatching { root.recycle() }
        }
    }

    private fun isShadeOpenByWindow(): Boolean {
        val wins = runCatching { windows }.getOrNull().orEmpty()
        if (wins.isEmpty()) return false
        val locked = (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
        val (shadeTitles, lockTitles) = shadeTitles()
        val mapped = wins.map { w ->
            val b = android.graphics.Rect()
            w.getBoundsInScreen(b)
            ShadeWin(
                packageName = windowPackage(w),
                title = w.title?.toString(),
                isSystemType = w.type == AccessibilityWindowInfo.TYPE_SYSTEM,
                isActive = w.isActive,
                isFocused = w.isFocused,
                heightPx = b.height()
            )
        }
        return ShadeDetection.isOpen(mapped, resources.displayMetrics.heightPixels, locked, shadeTitles, lockTitles)
    }

    private val windowPackageCache = mutableMapOf<Int, String>()

    private fun windowPackage(w: AccessibilityWindowInfo): String? {
        windowPackageCache[w.id]?.let { return it }
        val root = runCatching { w.root }.getOrNull() ?: return null
        val pkg = try {
            root.packageName?.toString()
        } finally {
            runCatching { root.recycle() }
        }
        if (pkg != null) {
            if (windowPackageCache.size >= 64) windowPackageCache.clear()
            windowPackageCache[w.id] = pkg
        }
        return pkg
    }

    private var shadeTitlesLocale: String? = null
    private var cachedShadeTitles: Pair<List<String>, List<String>> =
        listOf("Notification shade", "Quick settings") to listOf("Lock screen")

    /** Shade/quick-settings/lock-screen window titles in the device locale, read from SystemUI's own strings. */
    private fun shadeTitles(): Pair<List<String>, List<String>> {
        val locale = Locale.getDefault().toLanguageTag()
        if (locale == shadeTitlesLocale) return cachedShadeTitles
        val pkg = ShadeDetection.SYSTEM_UI
        val res = runCatching { packageManager.getResourcesForApplication(pkg) }.getOrNull()
        fun read(name: String): String? {
            if (res == null) return null
            val id = res.getIdentifier(name, "string", pkg)
            if (id == 0) return null
            return runCatching { res.getString(id) }.getOrNull()
                ?.trim { it == '.' || it.isWhitespace() }
                ?.takeIf { it.isNotBlank() }
        }
        val english = cachedShadeTitles
        val titles = (
            listOfNotNull(
                read("accessibility_desc_notification_shade"),
                read("accessibility_desc_quick_settings")
            ) + english.first
            ) to (listOfNotNull(read("accessibility_desc_lock_screen")) + english.second)
        shadeTitlesLocale = locale
        cachedShadeTitles = titles
        return titles
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        coordinator?.onConfigChanged()
    }

    override fun onDestroy() {
        coordinator?.stop()
        if (IslandServices.coordinator == coordinator) IslandServices.coordinator = null
        coordinator = null
        super.onDestroy()
    }
}

/** Feeds notifications into the coordinator's notification plugin and
 *  enables media-session access for the media plugin. */
class IslandNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        IslandServices.notificationListener = this
        IslandServices.coordinator?.onNotificationListenerConnected(this)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (IslandServices.notificationListener == this) IslandServices.notificationListener = null
        IslandServices.coordinator?.onNotificationListenerDisconnected()
    }

    override fun onNotificationPosted(
        sbn: StatusBarNotification?,
        rankingMap: NotificationListenerService.RankingMap?
    ) {
        if (sbn == null) return
        // RankingMap importance is authoritative for other apps' channels
        // (NotificationManager.getNotificationChannel only knows our own).
        val imp = runCatching {
            val ranking = NotificationListenerService.Ranking()
            if (rankingMap?.getRanking(sbn.key, ranking) == true) ranking.importance else null
        }.getOrNull()
        IslandServices.coordinator?.onNotificationPosted(sbn, imp)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn?.let { IslandServices.coordinator?.onNotificationPosted(it, null) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn?.let { IslandServices.coordinator?.onNotificationRemoved(it.key) }
    }
}
