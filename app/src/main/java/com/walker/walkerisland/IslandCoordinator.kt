package com.walker.walkerisland

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.res.Configuration
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Wires plugins -> controller -> overlay host, and suppression rules
 *  (screen off, keyguard, landscape, inside our own app). Owned by the
 *  accessibility service, which is the island's lifecycle anchor. */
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
    @Volatile private var started = false

    private val notificationsPlugin = NotificationsPlugin(settings) { notificationListener }
    private val mediaPlugin = MediaPlugin(settings) { notificationListener }
    private val timerPlugin = TimerPlugin(settings) { notificationListener }
    private val progressPlugin = ProgressPlugin(settings) { notificationListener }
    private val plugins: List<IslandPlugin> = listOf(
        TimeBatteryPlugin(settings),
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
        controller.compactOrder = settings.compactOrder
        StatusBarHider.forceClear()
        if (settings.suppressSystemHeadsUp) applyHeadsUpSuppression()
        host = IslandWindowHost(hostContext, controller, settings).also { it.start() }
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
                if (settings.hideStatusIcons && stage == IslandStage.Expanded) {
                    StatusBarHider.hide()
                } else {
                    StatusBarHider.show()
                }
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

    fun onHideIconsSettingChanged() {
        if (settings.hideStatusIcons && controller.stage.value == IslandStage.Expanded) {
            StatusBarHider.hide()
        } else {
            StatusBarHider.show()
        }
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
        notificationsPlugin.onPosted(sbn, rankingImportance)
        timerPlugin.onPosted(sbn)
    }

    fun onNotificationRemoved(key: String) {
        notificationsPlugin.onRemoved(key)
        timerPlugin.onRemoved(key)
    }

    /** Transient lower-capsule display for fresh notifications (see
     *  NotificationsPlugin); the window host queues and times them. */
    fun showNotificationCapsule(capsule: CapsuleNotification) {
        host?.showCapsule(capsule)
    }

    fun dismissNotificationCapsule(key: String) {
        host?.dismissCapsule(key)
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
        controller.setSuppressed(!screenInteractive || locked || landscape || inOwnApp)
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
