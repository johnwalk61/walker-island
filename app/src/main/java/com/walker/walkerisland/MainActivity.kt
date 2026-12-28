package com.walker.walkerisland

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
            MaterialTheme(
                colorScheme = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            ) {
                Surface(Modifier.fillMaxSize()) {
                    IslandSetupScreen()
                }
            }
        }
    }
}

/** Label of the setting row to scroll to and highlight after a search jump (plain holder, read at composition). */
private object SettingsSearchHighlight {
    @Volatile var label: String? = null
}

private data class SettingsSearchEntry(val title: String, val section: SetupSection, val keywords: String = "")

/** Words that mean the same thing in a search query: a term matches if it or any of its synonyms is in the haystack. */
private val SEARCH_SYNONYM_GROUPS = listOf(
    setOf("clock", "time", "hour"),
    setOf("torch", "flashlight", "light"),
    setOf("weather", "temperature", "temp", "forecast", "climate"),
    setOf("battery", "charge", "charging", "level"),
    setOf("notification", "notifications", "alert", "alerts", "notice"),
    setOf("stack", "stacked", "overflow", "pile"),
    setOf("hide", "hidden", "suppress", "mute", "muted", "block", "invisible"),
    setOf("flip", "rotate", "rotation", "alternating", "alternate", "cycle", "switch", "changing"),
    setOf("media", "music", "song", "player", "playback"),
    setOf("calendar", "event", "events", "meeting", "diary"),
    setOf("house", "home", "checklist"),
    setOf("alarm", "wake", "reminder"),
    setOf("group", "grouping", "grouped", "merge", "combined"),
    setOf("copy", "clipboard", "otp", "code", "codes"),
    setOf("reply", "respond", "answer", "send", "message"),
    setOf("download", "transfer", "progress", "file"),
    setOf("navigation", "nav", "directions", "route", "maps"),
    setOf("wifi", "wi-fi", "wireless", "hotspot", "tethering", "bluetooth", "connectivity", "network"),
    setOf("silent", "dnd", "disturb", "quiet", "vibrate", "sound", "volume"),
    setOf("permission", "permissions", "grant", "access", "allow"),
    setOf("accessibility", "a11y", "binding"),
    setOf("overlay", "floating", "draw", "display"),
    setOf("width", "wide", "narrow"),
    setOf("height", "tall", "short"),
    setOf("opacity", "translucent", "transparent", "fade"),
    setOf("backup", "restore", "export", "import", "save", "saved"),
    setOf("update", "upgrade", "version", "github"),
    setOf("restart", "relaunch", "reboot", "reload"),
    setOf("repair", "fix", "rebind", "reenable", "stale"),
    setOf("timer", "stopwatch", "countdown", "chronometer"),
    setOf("date", "day", "today", "weekday"),
    setOf("clear", "expire", "timeout", "disappear", "remove"),
    setOf("auto", "automatic", "automatically")
)

private fun searchTermMatches(term: String, haystack: String): Boolean {
    if (term in haystack) return true
    val group = SEARCH_SYNONYM_GROUPS.firstOrNull { term in it } ?: return false
    return group.any { it in haystack }
}

private val SETTINGS_INDEX = listOf(
    SettingsSearchEntry("Display over other apps", SetupSection.Permissions, "overlay draw"),
    SettingsSearchEntry("Accessibility service", SetupSection.Permissions, "a11y service binding"),
    SettingsSearchEntry("Notification access", SetupSection.Permissions, "listener"),
    SettingsSearchEntry("Post notifications", SetupSection.Permissions, "permission notify"),
    SettingsSearchEntry("Calendar (today's events in pop-ups)", SetupSection.Permissions, "calendar events permission"),
    SettingsSearchEntry("Location (Wi-Fi network name)", SetupSection.Permissions, "location wifi ssid"),
    SettingsSearchEntry("Battery unrestricted", SetupSection.Permissions, "battery optimization ignore"),
    SettingsSearchEntry("Shizuku (status-bar hiding)", SetupSection.Permissions, "shizuku"),
    SettingsSearchEntry("Grant all island permissions via Shizuku", SetupSection.Permissions, "auto setup grant shizuku one tap"),
    SettingsSearchEntry("Repair accessibility binding", SetupSection.Permissions, "repair accessibility shizuku rebind"),
    SettingsSearchEntry("Restart island (Shizuku)", SetupSection.Permissions, "restart relaunch shizuku"),
    SettingsSearchEntry("🕐 Time next to the camera", SetupSection.WhatToShow, "clock time"),
    SettingsSearchEntry("🔋 Battery", SetupSection.WhatToShow, "battery percent pinned"),
    SettingsSearchEntry("🎵 Now playing media", SetupSection.WhatToShow, "music media player"),
    SettingsSearchEntry("📶 Connectivity & hotspot", SetupSection.WhatToShow, "wifi bluetooth hotspot connectivity"),
    SettingsSearchEntry("🔄 Idle rotation (one alternating entry)", SetupSection.WhatToShow, "rotation alternating idle flip dice cycle"),
    SettingsSearchEntry("🕐 Clock", SetupSection.WhatToShow, "idle clock"),
    SettingsSearchEntry("📅 Date", SetupSection.WhatToShow, "idle date"),
    SettingsSearchEntry("🌡️ Weather", SetupSection.WhatToShow, "idle weather temperature"),
    SettingsSearchEntry("🏠 House checklist", SetupSection.WhatToShow, "idle house walker info checklist"),
    SettingsSearchEntry("⏰ Next alarm", SetupSection.WhatToShow, "idle alarm")
) + SettingsRowEntries()

private fun SettingsRowEntries(): List<SettingsSearchEntry> = listOf(
    SettingsSearchEntry("🔦 Flashlight indicator", SetupSection.WhatToShow, "torch flashlight"),
    SettingsSearchEntry("🗓 Next calendar event", SetupSection.WhatToShow, "calendar event"),
    SettingsSearchEntry("⏱ Timer / stopwatch", SetupSection.WhatToShow, "timer stopwatch countdown"),
    SettingsSearchEntry("🔕 Silent / vibrate / DND", SetupSection.WhatToShow, "sound mode do not disturb"),
    SettingsSearchEntry("📥 Download progress", SetupSection.WhatToShow, "download progress transfer"),
    SettingsSearchEntry("🧭 Navigation", SetupSection.WhatToShow, "navigation directions"),
    SettingsSearchEntry("✈️ Airplane / saver state", SetupSection.WhatToShow, "airplane battery saver device state"),
    SettingsSearchEntry("📳 Haptic feedback", SetupSection.WhatToShow, "vibration buzz haptics"),
    SettingsSearchEntry("Hide island inside Walker Island app", SetupSection.WhatToShow, "hide own app"),
    SettingsSearchEntry("🔔 Notifications", SetupSection.Notifications, "notifications mirror"),
    SettingsSearchEntry("🙈 Hide persistent notifications", SetupSection.Notifications, "persistent ongoing hide"),
    SettingsSearchEntry("📩 New-notification pop-up capsule", SetupSection.Notifications, "capsule popup pop-up lower"),
    SettingsSearchEntry("🔑 Auto-copy codes from texts & email", SetupSection.Notifications, "otp auto copy clipboard codes sms email"),
    SettingsSearchEntry("💬 Inline reply in expanded notifications", SetupSection.Notifications, "reply inline send message"),
    SettingsSearchEntry("👥 Group notifications by app", SetupSection.Notifications, "group notifications app siblings"),
    SettingsSearchEntry("📚 Side stack of hidden notifications", SetupSection.Notifications, "side stack overflow hidden stacked icons all notifications list pile"),
    SettingsSearchEntry("Auto-clear notifications after", SetupSection.Notifications, "auto clear expire minutes timeout"),
    SettingsSearchEntry("Muted apps", SetupSection.Notifications, "mute block apps packages"),
    SettingsSearchEntry("Capsule duration", SetupSection.Notifications, "capsule seconds duration"),
    SettingsSearchEntry("🌙 Quiet hours (no pop-ups)", SetupSection.Notifications, "quiet hours dnd night"),
    SettingsSearchEntry("🔇 Suppress system heads-up pop-ups", SetupSection.Notifications, "heads-up suppress heads up"),
    SettingsSearchEntry("Compact order", SetupSection.CompactOrder, "order priority compact cells"),
    SettingsSearchEntry("↔️ Fat finger mode (spread icons across pill)", SetupSection.PillCamera, "fat finger spread icons wide touch"),
    SettingsSearchEntry("Pill width (fixed)", SetupSection.PillCamera, "width fixed pill size"),
    SettingsSearchEntry("Pill height offset (0 = auto)", SetupSection.PillCamera, "height offset pill"),
    SettingsSearchEntry("Pill opacity (translucent)", SetupSection.PillCamera, "opacity translucent transparent"),
    SettingsSearchEntry("Horizontal", SetupSection.PillCamera, "horizontal camera offset x"),
    SettingsSearchEntry("Vertical", SetupSection.PillCamera, "vertical camera offset y"),
    SettingsSearchEntry("Check for updates", SetupSection.UpdatesBackup, "update github version"),
    SettingsSearchEntry("Export settings", SetupSection.UpdatesBackup, "backup export"),
    SettingsSearchEntry("Restore settings", SetupSection.UpdatesBackup, "backup restore import"),
    SettingsSearchEntry("Peek test island", SetupSection.Test, "test peek"),
    SettingsSearchEntry("Send test notification", SetupSection.Test, "test notification send"),
    SettingsSearchEntry("Test progress notification", SetupSection.Test, "test progress download")
)

private data class PermStatus(val overlay: Boolean, val accessibility: Boolean, val notifListener: Boolean,
                              val batteryOk: Boolean, val climateFound: Boolean, val infoFound: Boolean,
                              val shizukuInstalled: Boolean, val shizukuRunning: Boolean, val shizukuGranted: Boolean,
                              val locationGranted: Boolean)

private fun readStatus(context: Context): PermStatus {
    val overlay = Settings.canDrawOverlays(context)
    val enabledServices = runCatching {
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
    }.getOrDefault("")
    val mine = ComponentName(context, IslandAccessibilityService::class.java).flattenToString()
    val accessibility = enabledServices.split(':').contains(mine)
    val notifListener = NotificationManagerCompat.getEnabledListenerPackages(context)
        .contains(context.packageName)
    val pm = context.getSystemService(PowerManager::class.java)
    val batteryOk = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    fun installed(pkg: String) = runCatching {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)
    return PermStatus(
        overlay = overlay,
        accessibility = accessibility,
        notifListener = notifListener,
        batteryOk = batteryOk,
        climateFound = installed("com.walker.walkerclimate"),
        infoFound = installed("com.walker.walkerinfo"),
        shizukuInstalled = StatusBarHider.isInstalled(context),
        shizukuRunning = StatusBarHider.isRunning(),
        shizukuGranted = StatusBarHider.hasPermission(),
        locationGranted = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    )
}

private enum class SetupSection(val label: String) {
    Permissions("Permissions"),
    WhatToShow("What to show"),
    Notifications("Notifications"),
    CompactOrder("Compact order"),
    PillCamera("Pill & camera"),
    UpdatesBackup("Updates & backup"),
    Test("Test")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IslandSetupScreen() {
    val context = LocalContext.current
    val settings = remember { IslandSettings(context) }
    var status by remember { mutableStateOf(readStatus(context)) }
    var showTime by remember { mutableStateOf(settings.showTime) }
    var showBattery by remember { mutableStateOf(settings.showBattery) }
    var showNotifications by remember { mutableStateOf(settings.showNotifications) }
    var hidePersistent by remember { mutableStateOf(settings.hidePersistentNotifications) }
    var notifCapsule by remember { mutableStateOf(settings.notificationCapsule) }
    var autoCopyCodes by remember { mutableStateOf(settings.autoCopyCodes) }
    var showReply by remember { mutableStateOf(settings.showReply) }
    var lightGlow by remember { mutableStateOf(settings.lightGlow) }
    var groupNotifs by remember { mutableStateOf(settings.groupNotifications) }
    var sideStack by remember { mutableStateOf(settings.sideNotificationStack) }
    var idleRotation by remember { mutableStateOf(settings.idleRotation) }
    var idleKinds by remember { mutableStateOf(settings.idleKinds) }
    var idleCycle by remember { mutableStateOf(settings.idleCycleSeconds) }
    var searchQuery by remember { mutableStateOf("") }
    var notifAutoClear by remember { mutableStateOf(settings.notifAutoClearMinutes) }
    var mutedPkgs by remember { mutableStateOf(settings.mutedPackages) }
    val knownNotifPkgs by remember {
        mutableStateOf(
            runCatching {
                IslandServices.notificationListener?.activeNotifications
                    ?.map { it.packageName }?.toSortedSet().orEmpty()
            }.getOrDefault(emptySet())
        )
    }
    var quietOn by remember { mutableStateOf(settings.quietHoursOn) }
    var quietStart by remember { mutableStateOf(settings.quietStartHour) }
    var quietEnd by remember { mutableStateOf(settings.quietEndHour) }
    var capsuleStyle by remember { mutableIntStateOf(settings.capsuleStyle) }
    var capsuleDurationSec by remember { mutableIntStateOf(settings.capsuleDurationMs / 1000) }
    var suppressHeadsUp by remember { mutableStateOf(settings.suppressSystemHeadsUp) }
    var headsUpApplied by remember {
        mutableStateOf(
            Settings.Global.getInt(
                context.contentResolver, "heads_up_notifications_enabled", 1
            ) == 0
        )
    }
    var showCalendar by remember { mutableStateOf(settings.showCalendar) }
    var showAlarm by remember { mutableStateOf(settings.showAlarm) }
    var showTimer by remember { mutableStateOf(settings.showTimer) }
    var showSoundMode by remember { mutableStateOf(settings.showSoundMode) }
    var showProgress by remember { mutableStateOf(settings.showProgress) }
    var progressSeen by remember { mutableStateOf(settings.progressSeenPkgs) }
    var progressIgnored by remember { mutableStateOf(settings.progressIgnoredPkgs) }
    var showNavigation by remember { mutableStateOf(settings.showNavigation) }
    var showDeviceState by remember { mutableStateOf(settings.showDeviceState) }
    var hapticsEnabled by remember { mutableStateOf(settings.hapticsEnabled) }
    val scope = rememberCoroutineScope()
    var checkingUpdate by remember { mutableStateOf(false) }
    var updateStatus by remember { mutableStateOf("") }
    var availableUpdate by remember { mutableStateOf<AppUpdate?>(null) }
    var showUpdateDialog by remember { mutableStateOf(false) }
    var backupMessage by remember { mutableStateOf("") }
    var testProgressPct by remember { mutableIntStateOf(0) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(exportPrefsJson(context).toByteArray())
                        } ?: error("Could not open output stream")
                    }.isSuccess
                }
                backupMessage = if (ok) "Backup saved." else "Backup failed."
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val message = withContext(Dispatchers.IO) {
                    runCatching {
                        val text = context.contentResolver.openInputStream(uri)
                            ?.bufferedReader()?.readText() ?: error("Empty file")
                        importPrefsJson(context, text)
                    }.fold(
                        onSuccess = { it },
                        onFailure = { "Import failed: ${it.message ?: it.javaClass.simpleName}" }
                    )
                }
                backupMessage = message
                if (message.startsWith("Imported")) {
                    IslandServices.coordinator?.refreshAll()
                    IslandServices.coordinator?.refreshSpec()
                    IslandServices.coordinator?.applyHeadsUpSuppression()
                    (context as? ComponentActivity)?.recreate()
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        val found = UpdateChecker.check(context, "walker-island")
        if (found != null) {
            availableUpdate = found
            updateStatus = "Update available: v${found.versionName}"
        }
    }
    var compactOrder by remember { mutableStateOf(settings.compactOrder ?: DEFAULT_COMPACT_ORDER) }
    var calendarGranted by remember {
        mutableStateOf(
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.READ_CALENDAR
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        )
    }
    val calendarLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> calendarGranted = granted }
    var notifPermGranted by remember {
        mutableStateOf(
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        )
    }
    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> notifPermGranted = granted }
    LaunchedEffect(Unit) {
        if (!notifPermGranted) {
            notifPermLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    var selectedCalendarIds by remember { mutableStateOf(settings.todayCalendarIds) }
    val todayCalendars = remember(calendarGranted, status) {
        if (calendarGranted) loadTodayCalendars(context) else emptyList()
    }
    var showMedia by remember { mutableStateOf(settings.showMedia) }
    var showTorch by remember { mutableStateOf(settings.showTorch) }
    var showWeather by remember { mutableStateOf(settings.showWeather) }
    var showWalkerInfo by remember { mutableStateOf(settings.showWalkerInfo) }
    var hideInOwnApp by remember { mutableStateOf(settings.hideInOwnApp) }
    var hideIcons by remember { mutableStateOf(settings.hideStatusIcons) }
    var hideIconsAlways by remember { mutableStateOf(settings.hideStatusIconsAlways) }
    var pillHeight by remember { mutableIntStateOf(settings.compactHeightDp) }
    var showConnectivity by remember { mutableStateOf(settings.showConnectivity) }
    var spreadIcons by remember { mutableStateOf(settings.spreadCompactIcons) }
    var pillWidth by remember { mutableIntStateOf(settings.compactWidthDp) }
    var opacity by remember { mutableIntStateOf(settings.islandOpacityPct) }
    var offsetX by remember { mutableIntStateOf(settings.camOffsetXDp) }
    var offsetY by remember { mutableIntStateOf(settings.camOffsetYDp) }
    var section by remember { mutableStateOf<SetupSection?>(null) }
    BackHandler(enabled = section != null) { section = null }
    // Land on Permissions once per launch when something the island needs is
    // missing (e.g. Android revokes Accessibility after an update).
    var autoOpenedPerms by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!autoOpenedPerms) {
            autoOpenedPerms = true
            if (!status.overlay || !status.accessibility || !status.notifListener) {
                section = SetupSection.Permissions
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                status = readStatus(context)
                calendarGranted =
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        context, android.Manifest.permission.READ_CALENDAR
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                notifPermGranted =
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        context, android.Manifest.permission.POST_NOTIFICATIONS
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                progressSeen = settings.progressSeenPkgs
                progressIgnored = settings.progressIgnoredPkgs
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun openIntent(intent: Intent) {
        runCatching { context.startActivity(intent) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(section?.label ?: "Walker Island") },
                navigationIcon = {
                    if (section != null) {
                        TextButton(onClick = { section = null; SettingsSearchHighlight.label = null }) { Text("←") }
                    }
                }
            )
        }
    ) { padding ->
        key(section) {
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (section == null) {
                Text(
                    "A Dynamic Island for Android: a pill around your camera showing time, battery, notifications, media, flashlight, Walker Climate weather and Walker Info house status. Tap the pill to expand, swipe down to expand, swipe up inside expanded to collapse.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (section == null) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Search settings") },
                    singleLine = true,
                    trailingIcon = {
                        if (searchQuery.isNotBlank()) {
                            TextButton(onClick = { searchQuery = "" }) { Text("✕") }
                        }
                    }
                )
                if (searchQuery.isNotBlank()) {
                    val terms = searchQuery.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
                    val results = SETTINGS_INDEX.filter { entry ->
                        val haystack = (entry.title + " " + entry.keywords).lowercase()
                        terms.all { searchTermMatches(it, haystack) }
                    }
                    if (results.isEmpty()) {
                        Text(
                            "No settings match “$searchQuery”",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    results.forEach { entry ->
                        Card(
                            Modifier.fillMaxWidth().clickable {
                                SettingsSearchHighlight.label = entry.title
                                section = entry.section
                                searchQuery = ""
                            }
                        ) {
                            Row(
                                Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        entry.title,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        entry.section.label,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text("›", style = MaterialTheme.typography.titleLarge)
                            }
                        }
                    }
                }
            }
            when (section) {
                null -> {
                    val sectionRows = listOf(
                        SetupSection.Permissions to if (!status.overlay || !status.accessibility || !status.notifListener)
                            "Action needed — a required permission is missing" else "Grants, calendar access and calendar picker",
                        SetupSection.WhatToShow to "Items shown on the pill",
                        SetupSection.Notifications to "Capsule, heads-up suppression and pop-up timing",
                        SetupSection.CompactOrder to "Priority order when space is tight",
                        SetupSection.PillCamera to "Width, height, position and opacity",
                        SetupSection.UpdatesBackup to "GitHub updates and settings backup",
                        SetupSection.Test to "Peek and notification tests"
                    )
                    val visibleSections = if (searchQuery.isBlank()) sectionRows else emptyList()
                    visibleSections.forEach { (sec, subtitle) ->
                        Card(
                            Modifier.fillMaxWidth().clickable {
                                SettingsSearchHighlight.label = null
                                section = sec
                            }
                        ) {
                            Row(
                                Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        sec.label,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text("›", style = MaterialTheme.typography.titleLarge)
                            }
                        }
                    }
                }
                SetupSection.Permissions -> {
            val missingRequired = buildList {
                if (!status.overlay) add("Display over other apps")
                if (!status.accessibility) add("Accessibility service")
                if (!status.notifListener) add("Notification access")
            }
            if (missingRequired.isNotEmpty()) {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "Permissions missing",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Text(
                            missingRequired.joinToString(", "),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        if (!status.accessibility) {
                            Text(
                                "Android can turn Accessibility off after an app update. Re-enable Walker Island below. " +
                                    "If the toggle is blocked, open App info → ⋮ → Allow restricted settings first.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            }
            PermRow(
                title = "Display over other apps",
                subtitle = if (status.overlay) "Granted ✓" else "Required for the island overlay",
                granted = status.overlay,
                onClick = {
                    openIntent(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                }
            )
            PermRow(
                title = "Accessibility service",
                subtitle = if (status.accessibility) "Enabled ✓ — island is running" else "Keeps the island alive in the background (no screen content is read)",
                granted = status.accessibility,
                onClick = { openIntent(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            )
            PermRow(
                title = "Notification access",
                subtitle = if (status.notifListener) "Granted ✓ — notifications & media appear on the island" else "Shows notifications and now-playing media",
                granted = status.notifListener,
                onClick = { openIntent(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            )
            PermRow(
                title = "Post notifications",
                subtitle = if (notifPermGranted) "Granted ✓ — Walker Island's own test notifications can post" else "Optional — only affects Walker Island's own posts (island items use notification access above)",
                granted = notifPermGranted,
                onClick = {
                    if (!notifPermGranted) {
                        notifPermLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            )
            PermRow(
                title = "Calendar (today's events in pop-ups)",
                subtitle = if (calendarGranted) "Granted ✓ — upcoming events for today appear in notification pop-ups" else "Optional — adds today's upcoming events to notification pop-ups",
                granted = calendarGranted,
                onClick = {
                    if (!calendarGranted) {
                        calendarLauncher.launch(android.Manifest.permission.READ_CALENDAR)
                    }
                }
            )
            if (calendarGranted) {
                Text(
                    "Calendars in pop-ups",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (todayCalendars.isEmpty()) {
                    Text(
                        "No calendars found on this device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    val allIds = todayCalendars.map { it.id }.toSet()
                    val effectiveSelected = selectedCalendarIds ?: allIds
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            selectedCalendarIds = null; settings.todayCalendarIds = null
                        }) { Text("All calendars") }
                        TextButton(onClick = {
                            selectedCalendarIds = emptySet(); settings.todayCalendarIds = emptySet()
                        }) { Text("None") }
                    }
                    todayCalendars.forEach { cal ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(cal.name, style = MaterialTheme.typography.bodyLarge)
                                cal.account?.takeIf { it.isNotBlank() }?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Switch(
                                checked = cal.id in effectiveSelected,
                                onCheckedChange = { checked ->
                                    val updated = if (checked) {
                                        effectiveSelected + cal.id
                                    } else {
                                        effectiveSelected - cal.id
                                    }
                                    selectedCalendarIds = updated
                                    settings.todayCalendarIds = updated
                                }
                            )
                        }
                    }
                }
            }
            PermRow(
                title = "Location (Wi-Fi network name)",
                subtitle = if (status.locationGranted) "Granted ✓ — the Wi-Fi popup shows the network name"
                    else "Android hides the Wi-Fi name without location access; Island never uses your location",
                granted = status.locationGranted,
                onClick = {
                    openIntent(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                }
            )
            PermRow(
                title = "Battery unrestricted",
                subtitle = if (status.batteryOk) "Unrestricted ✓" else "Recommended so Android doesn't kill the island",
                granted = status.batteryOk,
                onClick = {
                    openIntent(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                }
            )

            PermRow(
                title = "Shizuku (status-bar hiding)",
                subtitle = when {
                    status.shizukuGranted -> "Granted ✓ — icons hide while the island is expanded"
                    !status.shizukuInstalled -> "Install Shizuku to hide status-bar icons while expanded (optional)"
                    !status.shizukuRunning -> "Installed but not running — open Shizuku and start it (wireless debugging)"
                    else -> "Running — grant Walker Island access"
                },
                granted = status.shizukuGranted,
                buttonText = when {
                    !status.shizukuInstalled -> "Install"
                    !status.shizukuRunning -> "Open Shizuku"
                    else -> "Grant"
                },
                onClick = {
                    when {
                        !status.shizukuInstalled -> openIntent(
                            Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("market://details?id=moe.shizuku.privileged.api")
                            )
                        )
                        !status.shizukuRunning -> {
                            val launch = context.packageManager
                                .getLaunchIntentForPackage("moe.shizuku.privileged.api")
                            if (launch != null) openIntent(launch)
                        }
                        else -> ShizukuGrants.requestPermission(context)
                    }
                }
            )

            if (status.shizukuGranted) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val result = ShizukuGrants.autoGrantSetup(context)
                            android.widget.Toast.makeText(
                                context,
                                if (result.isSuccess) "Permissions granted via Shizuku" else "Shizuku setup failed",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                            status = readStatus(context)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Grant all island permissions via Shizuku") }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val result = ShizukuGrants.repairAccessibility(context)
                            android.widget.Toast.makeText(
                                context,
                                if (result.isSuccess) "Accessibility binding repaired" else "Repair failed",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                            status = readStatus(context)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Repair accessibility binding") }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val result = ShizukuGrants.restartIsland(context)
                            android.widget.Toast.makeText(
                                context,
                                if (result.isSuccess) "Island restarting" else "Restart failed",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Restart island (Shizuku)") }
            }

            }
            SetupSection.WhatToShow -> {
            ToggleRow("🕐 Time next to the camera", showTime) {
                showTime = it; settings.showTime = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("🔋 Battery", showBattery) {
                showBattery = it; settings.showBattery = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("🎵 Now playing media", showMedia) {
                showMedia = it; settings.showMedia = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("📶 Connectivity & hotspot", showConnectivity) {
                showConnectivity = it; settings.showConnectivity = it; IslandServices.coordinator?.refreshAll()
            }

            ToggleRow("🔄 Idle rotation (one alternating entry)", idleRotation) {
                idleRotation = it; settings.idleRotation = it; IslandServices.coordinator?.refreshAll()
            }
            if (idleRotation) {
                ToggleRow("🕐 Clock", "clock" in idleKinds) { checked ->
                    idleKinds = if (checked) idleKinds + "clock" else idleKinds - "clock"
                    settings.idleKinds = idleKinds; IslandServices.coordinator?.refreshAll()
                }
                ToggleRow("📅 Date", "date" in idleKinds) { checked ->
                    idleKinds = if (checked) idleKinds + "date" else idleKinds - "date"
                    settings.idleKinds = idleKinds; IslandServices.coordinator?.refreshAll()
                }
                ToggleRow("🔋 Battery", "battery" in idleKinds) { checked ->
                    idleKinds = if (checked) idleKinds + "battery" else idleKinds - "battery"
                    settings.idleKinds = idleKinds; IslandServices.coordinator?.refreshAll()
                }
                ToggleRow("🌡️ Weather", "weather" in idleKinds) { checked ->
                    idleKinds = if (checked) idleKinds + "weather" else idleKinds - "weather"
                    settings.idleKinds = idleKinds; IslandServices.coordinator?.refreshAll()
                }
                ToggleRow("🏠 House checklist", "house" in idleKinds) { checked ->
                    idleKinds = if (checked) idleKinds + "house" else idleKinds - "house"
                    settings.idleKinds = idleKinds; IslandServices.coordinator?.refreshAll()
                }
                ToggleRow("⏰ Next alarm", "alarm" in idleKinds) { checked ->
                    idleKinds = if (checked) idleKinds + "alarm" else idleKinds - "alarm"
                    settings.idleKinds = idleKinds; IslandServices.coordinator?.refreshAll()
                }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Switch every ${idleCycle}s",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = {
                        idleCycle = (idleCycle - 1).coerceAtLeast(3); settings.idleCycleSeconds = idleCycle
                    }) { Text("−") }
                    TextButton(onClick = {
                        idleCycle = (idleCycle + 1).coerceAtMost(30); settings.idleCycleSeconds = idleCycle
                    }) { Text("+") }
                }
            }
            ToggleRow("🔦 Flashlight indicator", showTorch) {
                showTorch = it; settings.showTorch = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow(
                "🌡️ Weather from Walker Climate" + if (status.climateFound) "" else " (Climate not installed)",
                showWeather
            ) {
                showWeather = it; settings.showWeather = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow(
                "🏠 Walker Info house status" +
                    if (status.infoFound) " (needs Home Assistant in Walker Info)"
                    else " (Walker Info not installed)",
                showWalkerInfo
            ) {
                showWalkerInfo = it; settings.showWalkerInfo = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("🗓 Next calendar event", showCalendar) {
                showCalendar = it; settings.showCalendar = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("⏰ Next alarm", showAlarm) {
                showAlarm = it; settings.showAlarm = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("⏱ Timer / stopwatch", showTimer) {
                showTimer = it; settings.showTimer = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("🔕 Silent / vibrate / DND", showSoundMode) {
                showSoundMode = it; settings.showSoundMode = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("📥 Download progress", showProgress) {
                showProgress = it; settings.showProgress = it; IslandServices.coordinator?.refreshAll()
            }
            if (showProgress) {
                Text("Progress apps", style = MaterialTheme.typography.bodyLarge)
                if (progressSeen.isEmpty()) {
                    Text(
                        "Apps that post progress notifications will appear here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    progressSeen.sorted().forEach { pkg ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    appLabelFor(context, pkg),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    pkg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = pkg !in progressIgnored,
                                onCheckedChange = { checked ->
                                    val updated = if (checked) {
                                        progressIgnored - pkg
                                    } else {
                                        progressIgnored + pkg
                                    }
                                    progressIgnored = updated
                                    settings.progressIgnoredPkgs = updated
                                    IslandServices.coordinator?.refreshAll()
                                }
                            )
                        }
                    }
                }
            }
            ToggleRow("🧭 Navigation", showNavigation) {
                showNavigation = it; settings.showNavigation = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("✈️ Airplane / saver state", showDeviceState) {
                showDeviceState = it; settings.showDeviceState = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("📳 Haptic feedback", hapticsEnabled) {
                hapticsEnabled = it; settings.hapticsEnabled = it
            }
            ToggleRow("Hide island inside Walker Island app", hideInOwnApp) {
                hideInOwnApp = it; settings.hideInOwnApp = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow(
                "Hide status-bar icons while expanded" +
                    if (status.shizukuGranted) "" else " (needs Shizuku permission)",
                hideIcons
            ) {
                hideIcons = it; settings.hideStatusIcons = it
                IslandServices.coordinator?.onHideIconsSettingChanged()
            }
            ToggleRow(
                "Hide status-bar icons always (back in shade)" +
                    if (status.shizukuGranted) "" else " (needs Shizuku permission)",
                hideIconsAlways
            ) {
                hideIconsAlways = it; settings.hideStatusIconsAlways = it
                IslandServices.coordinator?.onHideIconsSettingChanged()
            }
            }
            SetupSection.Notifications -> {
            ToggleRow("🔔 Notifications", showNotifications) {
                showNotifications = it; settings.showNotifications = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("🙈 Hide persistent notifications", hidePersistent) {
                hidePersistent = it; settings.hidePersistentNotifications = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("📩 New-notification pop-up capsule", notifCapsule) {
                notifCapsule = it; settings.notificationCapsule = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("🔑 Auto-copy codes from texts & email", autoCopyCodes) {
                autoCopyCodes = it; settings.autoCopyCodes = it
            }
            ToggleRow("💬 Inline reply in expanded notifications", showReply) {
                showReply = it; settings.showReply = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("👥 Group notifications by app", groupNotifs) {
                groupNotifs = it; settings.groupNotifications = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("📚 Side stack of hidden notifications", sideStack) {
                sideStack = it; settings.sideNotificationStack = it; IslandServices.coordinator?.refreshSpec()
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Auto-clear notifications after",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    notifAutoClear = (notifAutoClear - 5).coerceAtLeast(0)
                    settings.notifAutoClearMinutes = notifAutoClear
                }) { Text("−") }
                Text(if (notifAutoClear <= 0) "Off" else "$notifAutoClear min")
                TextButton(onClick = {
                    notifAutoClear = (notifAutoClear + 5).coerceAtMost(120)
                    settings.notifAutoClearMinutes = notifAutoClear
                    IslandServices.coordinator?.refreshAll()
                }) { Text("+") }
            }
            Text("Muted apps", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            if (knownNotifPkgs.isEmpty() && mutedPkgs.isEmpty()) {
                Text(
                    "No active notification apps right now.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            (knownNotifPkgs + mutedPkgs).sorted().forEach { pkg ->
                val label = remember(pkg) {
                    runCatching {
                        context.packageManager.getApplicationLabel(
                            context.packageManager.getApplicationInfo(pkg, 0)
                        ).toString()
                    }.getOrDefault(pkg)
                }
                ToggleRow(if (label == pkg) pkg else "$label ($pkg)", pkg !in mutedPkgs) { checked ->
                    mutedPkgs = if (checked) mutedPkgs - pkg else mutedPkgs + pkg
                    settings.mutedPackages = mutedPkgs
                    IslandServices.coordinator?.refreshAll()
                }
            }
            ToggleRow("🌙 Quiet hours (no pop-ups)", quietOn) {
                quietOn = it; settings.quietHoursOn = it
            }
            if (quietOn) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("From ${"%02d:00".format(quietStart)} to ${"%02d:00".format(quietEnd)}", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = { quietStart = (quietStart + 23) % 24; settings.quietStartHour = quietStart }) { Text("start −") }
                    TextButton(onClick = { quietStart = (quietStart + 1) % 24; settings.quietStartHour = quietStart }) { Text("start +") }
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { quietEnd = (quietEnd + 23) % 24; settings.quietEndHour = quietEnd }) { Text("end −") }
                    TextButton(onClick = { quietEnd = (quietEnd + 1) % 24; settings.quietEndHour = quietEnd }) { Text("end +") }
                }
            }
            ToggleRow("🔇 Suppress system heads-up pop-ups", suppressHeadsUp) {
                suppressHeadsUp = it; settings.suppressSystemHeadsUp = it
                val ok = IslandServices.coordinator?.applyHeadsUpSuppression() ?: false
                headsUpApplied = ok || !it
            }
            if (suppressHeadsUp && !headsUpApplied) {
                Text(
                    "Granted automatically via Shizuku (Grant in Permissions above), or: adb shell pm grant com.walker.walkerisland android.permission.WRITE_SECURE_SETTINGS",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text("Pop-up capsule style", style = MaterialTheme.typography.bodyLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Full", 1 to "Condensed", 2 to "Minimal").forEach { (value, label) ->
                    TextButton(onClick = {
                        capsuleStyle = value; settings.capsuleStyle = value
                        IslandServices.coordinator?.refreshSpec()
                    }) {
                        Text(
                            if (capsuleStyle == value) "● $label" else label,
                            fontWeight = if (capsuleStyle == value) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Pop-up visible time",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    enabled = capsuleDurationSec > 1,
                    onClick = {
                        capsuleDurationSec -= 1
                        settings.capsuleDurationMs = capsuleDurationSec * 1000
                    }
                ) { Text("−1s") }
                Text("${capsuleDurationSec}s", style = MaterialTheme.typography.bodyMedium)
                TextButton(
                    enabled = capsuleDurationSec < 30,
                    onClick = {
                        capsuleDurationSec += 1
                        settings.capsuleDurationMs = capsuleDurationSec * 1000
                    }
                ) { Text("+1s") }
            }
            }
            SetupSection.CompactOrder -> {
            Text(
                "Items higher up win a compact slot first; clock and battery always get a slot.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            compactOrder.forEachIndexed { index, cat ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        compactCategoryLabel(cat),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        enabled = index > 0,
                        onClick = {
                            val updated = compactOrder.toMutableList()
                                .apply { add(index - 1, removeAt(index)) }
                            compactOrder = updated; settings.compactOrder = updated
                            IslandServices.coordinator?.refreshSpec()
                        }
                    ) { Text("↑") }
                    TextButton(
                        enabled = index < compactOrder.lastIndex,
                        onClick = {
                            val updated = compactOrder.toMutableList()
                                .apply { add(index + 1, removeAt(index)) }
                            compactOrder = updated; settings.compactOrder = updated
                            IslandServices.coordinator?.refreshSpec()
                        }
                    ) { Text("↓") }
                }
            }
            TextButton(onClick = {
                compactOrder = DEFAULT_COMPACT_ORDER; settings.compactOrder = null
                IslandServices.coordinator?.refreshSpec()
            }) { Text("Reset order") }

            }
            SetupSection.PillCamera -> {
            Text(
                "Nudge the pill if it doesn't centre on your camera. Changes apply immediately.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OffsetRow("Pill width (fixed)", pillWidth, 280, 400) { v ->
                pillWidth = v; settings.compactWidthDp = v; IslandServices.coordinator?.refreshSpec()
            }
            OffsetRow("Pill height offset (0 = auto)", pillHeight, -60, 80) { v ->
                pillHeight = v; settings.compactHeightDp = v; IslandServices.coordinator?.refreshSpec()
            }
            OffsetRow("Pill opacity (translucent)", opacity, 40, 100, suffix = " %") { v ->
                opacity = v; settings.islandOpacityPct = v; IslandServices.coordinator?.refreshSpec()
            }
            ToggleRow("✨ Light glow around island", lightGlow) {
                lightGlow = it; settings.lightGlow = it; IslandServices.coordinator?.refreshSpec()
            }
            ToggleRow("↔️ Fat finger mode (spread icons across pill)", spreadIcons) {
                spreadIcons = it; settings.spreadCompactIcons = it
                IslandServices.coordinator?.refreshSpec()
            }
            Text(
                if (spreadIcons) "Icons are spaced evenly across each side of the camera — easier to tap."
                else "Icons are clustered next to the camera.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OffsetRow("Horizontal", offsetX, -60, 60) { v ->
                offsetX = v; settings.camOffsetXDp = v; IslandServices.coordinator?.refreshSpec()
            }
            OffsetRow("Vertical", offsetY, -20, 40) { v ->
                offsetY = v; settings.camOffsetYDp = v; IslandServices.coordinator?.refreshSpec()
            }

            }
            SetupSection.Test -> {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { IslandServices.coordinator?.testPeek() }) {
                    Text("Peek test island")
                }
                OutlinedButton(onClick = { sendTestNotification(context) }) {
                    Text("Send test notification")
                }
            }
            OutlinedButton(onClick = {
                if (testProgressPct <= 0) {
                    testProgressPct = 42
                    sendTestProgressNotification(context, testProgressPct)
                } else {
                    testProgressPct += 27
                    if (testProgressPct > 100) {
                        testProgressPct = 0
                        sendTestProgressNotification(context, 0)
                    } else {
                        sendTestProgressNotification(context, testProgressPct)
                    }
                }
            }) { Text("Test progress notification") }
            Text(
                "Walker Info data is read through its shared provider when installed" +
                    if (status.infoFound) " ✓" else " (Walker Info not installed).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            }
            SetupSection.UpdatesBackup -> {
            Text(
                "Installed v${UpdateChecker.installedVersion(context)}" +
                    if (updateStatus.isNotBlank()) " — $updateStatus" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    enabled = !checkingUpdate,
                    onClick = {
                        checkingUpdate = true
                        scope.launch {
                            when (val outcome = UpdateChecker.checkVerbose(context, "walker-island")) {
                                is UpdateChecker.UpdateCheckOutcome.Found -> {
                                    availableUpdate = outcome.update
                                    showUpdateDialog = true
                                    updateStatus = "Update available: v${outcome.update.versionName}"
                                }
                                is UpdateChecker.UpdateCheckOutcome.UpToDate ->
                                    updateStatus = "You're up to date (latest v${outcome.latestTag})"
                                is UpdateChecker.UpdateCheckOutcome.Failed ->
                                    updateStatus = outcome.message
                            }
                            checkingUpdate = false
                        }
                    }
                ) { Text(if (checkingUpdate) "Checking…" else "Check for updates") }
                if (availableUpdate != null) {
                    OutlinedButton(onClick = { showUpdateDialog = true }) { Text("View update") }
                }
            }

            Text("Backup", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { exportLauncher.launch("walker-island-backup.json") }) {
                    Text("Export settings")
                }
                OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/json")) }) {
                    Text("Restore settings")
                }
            }
            if (backupMessage.isNotBlank()) {
                Text(
                    backupMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (availableUpdate != null && showUpdateDialog) {
                UpdateAvailableDialog(availableUpdate!!) { showUpdateDialog = false }
            }
            }
            }
            Spacer(Modifier.height(24.dp))
        }
        }
    }
}

@Composable
private fun PermRow(title: String, subtitle: String, granted: Boolean, buttonText: String = "Open", onClick: () -> Unit) {
    val highlighted = SettingsSearchHighlight.label == title
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(highlighted) {
        if (highlighted) runCatching { bringIntoView.bringIntoView() }
    }
    Card(
        Modifier.fillMaxWidth().bringIntoViewRequester(bringIntoView),
        colors = if (highlighted) {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f))
        } else {
            CardDefaults.cardColors()
        }
    ) {
        Row(
            Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!granted) {
                Button(onClick = onClick) { Text(buttonText) }
            } else {
                Text("✓", style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

private fun appLabelFor(context: Context, pkg: String): String = runCatching {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
}.getOrDefault(pkg)

private fun compactCategoryLabel(cat: String): String = when (cat) {
    "time" -> "🕐 Clock"
    "battery" -> "🔋 Battery"
    "house" -> "🏠 House"
    "notifications" -> "🔔 Notifications"
    "weather" -> "🌡️ Weather"
    "media" -> "🎵 Media"
    "connectivity" -> "📶 Wi-Fi / mobile"
    "hotspot" -> "📡 Hotspot"
    "torch" -> "🔦 Flashlight"
    "calendar" -> "🗓 Calendar"
    "alarm" -> "⏰ Alarm"
    "timer" -> "⏱ Timer"
    "soundmode" -> "🔕 Sound mode"
    "progress" -> "📥 Progress"
    "navigation" -> "🧭 Navigation"
    "devicestate" -> "✈️ Device state"
    else -> cat
}

/** Collapsible settings section: tap the header to expand/collapse. */
// Settings sections are separate screens now (see SetupSection + when below).

@Composable
private fun ToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val highlighted = SettingsSearchHighlight.label == title
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(highlighted) {
        if (highlighted) runCatching { bringIntoView.bringIntoView() }
    }
    Row(
        Modifier.fillMaxWidth()
            .bringIntoViewRequester(bringIntoView)
            .background(
                if (highlighted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                else androidx.compose.ui.graphics.Color.Transparent
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun OffsetRow(
    label: String,
    value: Int,
    min: Int,
    max: Int,
    suffix: String = " dp",
    onChange: (Int) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        TextButton(onClick = { onChange((value - 5).coerceIn(min, max)) }) { Text("−5") }
        Text("$value$suffix", style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = { onChange((value + 5).coerceIn(min, max)) }) { Text("+5") }
    }
}

@Composable
private fun UpdateAvailableDialog(update: AppUpdate, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val dialogScope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var busyProgress by remember { mutableIntStateOf(-1) }
    var downloadError by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Update available: v${update.versionName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (update.notes.isNotBlank()) {
                    Text(update.notes.take(900), style = MaterialTheme.typography.bodySmall)
                }
                if (busy) {
                    if (busyProgress >= 0) {
                        LinearProgressIndicator(
                            progress = { busyProgress / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text("Downloading… $busyProgress%", style = MaterialTheme.typography.bodySmall)
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Downloading…", style = MaterialTheme.typography.bodySmall)
                    }
                }
                downloadError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                onClick = {
                    busy = true
                    busyProgress = -1
                    downloadError = null
                    dialogScope.launch {
                        try {
                            val file = UpdateChecker.download(context, update) { pct ->
                                busyProgress = pct
                            }
                            val opened = UpdateChecker.openInstaller(context, file)
                            if (!opened) {
                                downloadError =
                                    "Allow installs from this app in system settings, then tap Download & install again."
                                busy = false
                            } else {
                                onDismiss()
                            }
                        } catch (e: Exception) {
                            downloadError = "Download failed: ${e.message}"
                            busy = false
                        }
                    }
                }
            ) { Text(if (busy) "Downloading…" else "Download & install") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Later") } }
    )
}

private fun exportPrefsJson(context: Context): String {
    val prefs = context.getSharedPreferences("walker_island_prefs", Context.MODE_PRIVATE)
    val settingsObj = JSONObject()
    for ((key, value) in prefs.all) {
        when (value) {
            is Boolean -> settingsObj.put(key, value)
            is Int -> settingsObj.put(key, value)
            is Long -> settingsObj.put(key, value)
            is Float -> settingsObj.put(key, value.toDouble())
            is String -> settingsObj.put(key, value)
            is Set<*> -> settingsObj.put(key, JSONArray(value.toList()))
            else -> Unit
        }
    }
    val root = JSONObject()
    root.put("app", "walker-island")
    root.put("backupVersion", 1)
    root.put("exportedAt", System.currentTimeMillis())
    root.put("versionName", UpdateChecker.installedVersion(context))
    root.put("settings", settingsObj)
    return root.toString(2)
}

private fun importPrefsJson(context: Context, text: String): String {
    val root = JSONObject(text)
    val obj = root.optJSONObject("settings")
        ?: error("Not a Walker Island backup (missing settings)")
    val prefs = context.getSharedPreferences("walker_island_prefs", Context.MODE_PRIVATE)
    val editor = prefs.edit()
    editor.clear()
    var count = 0
    for (key in obj.keys()) {
        when (val v = obj.get(key)) {
            is Boolean -> editor.putBoolean(key, v)
            is Int -> editor.putInt(key, v)
            is Long -> editor.putLong(key, v)
            is Double -> editor.putFloat(key, v.toFloat())
            is String -> editor.putString(key, v)
            is JSONArray -> editor.putStringSet(
                key, (0 until v.length()).map { v.optString(it) }.toSet()
            )
            else -> continue
        }
        count++
    }
    editor.apply()
    return "Imported $count settings."
}

private fun sendTestProgressNotification(context: Context, percent: Int) {
    val nm = context.getSystemService(NotificationManager::class.java) ?: return
    if (percent <= 0) {
        NotificationManagerCompat.from(context).cancel(9902)
        return
    }
    if (nm.getNotificationChannel("island_test") == null) {
        nm.createNotificationChannel(
            NotificationChannel("island_test", "Walker Island tests", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }
    val notif = NotificationCompat.Builder(context, "island_test")
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle("Downloading update.zip")
        .setContentText("$percent% · test progress")
        .setOngoing(true)
        .setProgress(100, percent, false)
        .setCategory(android.app.Notification.CATEGORY_SERVICE)
        .build()
    runCatching { NotificationManagerCompat.from(context).notify(9902, notif) }
}

private fun sendTestNotification(context: Context) {
    val nm = context.getSystemService(NotificationManager::class.java) ?: return
    if (nm.getNotificationChannel("island_test") == null) {
        nm.createNotificationChannel(
            NotificationChannel("island_test", "Walker Island tests", NotificationManager.IMPORTANCE_HIGH)
        )
    }
    val intent = Intent(context, MainActivity::class.java)
    val pi = android.app.PendingIntent.getActivity(
        context, 0, intent,
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
    )
    val notif = NotificationCompat.Builder(context, "island_test")
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle("Hello from Walker Island 👋 — this title is intentionally long so you can see it wrap in the capsule")
        .setContentText("This notification should mirror onto the island. It also carries a longer message body with enough words to fill several lines at capsule width, so the multi-line rendering and the extended reading time can be checked properly before it dismisses itself.")
        .setContentIntent(pi)
        .setAutoCancel(true)
        .build()
    runCatching { NotificationManagerCompat.from(context).notify(9901, notif) }
}
