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
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.runtime.getValue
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

private data class PermStatus(val overlay: Boolean, val accessibility: Boolean, val notifListener: Boolean,
                              val batteryOk: Boolean, val climateFound: Boolean, val infoFound: Boolean,
                              val shizukuInstalled: Boolean, val shizukuRunning: Boolean, val shizukuGranted: Boolean)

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
        shizukuGranted = StatusBarHider.hasPermission()
    )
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
    var capsuleStyle by remember { mutableIntStateOf(settings.capsuleStyle) }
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
    var selectedCalendarIds by remember { mutableStateOf(settings.todayCalendarIds) }
    val todayCalendars = remember(calendarGranted, status) {
        if (calendarGranted) loadTodayCalendars(context) else emptyList()
    }
    var showMedia by remember { mutableStateOf(settings.showMedia) }
    var showTorch by remember { mutableStateOf(settings.showTorch) }
    var showWeather by remember { mutableStateOf(settings.showWeather) }
    var hideInOwnApp by remember { mutableStateOf(settings.hideInOwnApp) }
    var hideIcons by remember { mutableStateOf(settings.hideStatusIcons) }
    var pillHeight by remember { mutableIntStateOf(settings.compactHeightDp) }
    var showConnectivity by remember { mutableStateOf(settings.showConnectivity) }
    var cellWidth by remember { mutableIntStateOf(settings.compactCellDp) }
    var opacity by remember { mutableIntStateOf(settings.islandOpacityPct) }
    var offsetX by remember { mutableIntStateOf(settings.camOffsetXDp) }
    var offsetY by remember { mutableIntStateOf(settings.camOffsetYDp) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                status = readStatus(context)
                calendarGranted =
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        context, android.Manifest.permission.READ_CALENDAR
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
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
            TopAppBar(title = { Text("Walker Island") })
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "A Dynamic Island for Android: a pill around your camera showing time, battery, notifications, media, flashlight, Walker Climate weather and Walker Info house status. Tap the pill to expand, swipe down to expand, swipe up inside expanded to collapse.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text("Setup", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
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
                        else -> runCatching { rikka.shizuku.Shizuku.requestPermission(0) }
                    }
                }
            )

            Text("What to show", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            ToggleRow("🕐 Time next to the camera", showTime) {
                showTime = it; settings.showTime = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("🔋 Battery", showBattery) {
                showBattery = it; settings.showBattery = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("🔔 Notifications", showNotifications) {
                showNotifications = it; settings.showNotifications = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("🙈 Hide persistent notifications", hidePersistent) {
                hidePersistent = it; settings.hidePersistentNotifications = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("📩 New-notification pop-up capsule", notifCapsule) {
                notifCapsule = it; settings.notificationCapsule = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("🔇 Suppress system heads-up pop-ups", suppressHeadsUp) {
                suppressHeadsUp = it; settings.suppressSystemHeadsUp = it
                val ok = IslandServices.coordinator?.applyHeadsUpSuppression() ?: false
                headsUpApplied = ok || !it
            }
            if (suppressHeadsUp && !headsUpApplied) {
                Text(
                    "Needs one-time grant: adb shell pm grant com.walker.walkerisland android.permission.WRITE_SECURE_SETTINGS",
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
            ToggleRow("🎵 Now playing media", showMedia) {
                showMedia = it; settings.showMedia = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("📶 Connectivity & hotspot", showConnectivity) {
                showConnectivity = it; settings.showConnectivity = it; IslandServices.coordinator?.refreshAll()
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
            ToggleRow("🗓 Next calendar event", showCalendar) {
                showCalendar = it; settings.showCalendar = it; IslandServices.coordinator?.refreshAll()
            }
            ToggleRow("⏰ Next alarm", showAlarm) {
                showAlarm = it; settings.showAlarm = it; IslandServices.coordinator?.refreshAll()
            }
            Text(
                "Compact order (when space is tight)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                "Items higher up win a compact slot first; clock and battery always hug the camera.",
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

            Text("Camera position", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                "Nudge the pill if it doesn't centre on your camera. Changes apply immediately.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OffsetRow("Cell width (pill length per item)", cellWidth, 40, 76) { v ->
                cellWidth = v; settings.compactCellDp = v; IslandServices.coordinator?.refreshSpec()
            }
            OffsetRow("Pill height offset (0 = auto)", pillHeight, -60, 80) { v ->
                pillHeight = v; settings.compactHeightDp = v; IslandServices.coordinator?.refreshSpec()
            }
            OffsetRow("Pill opacity (translucent)", opacity, 40, 100, suffix = " %") { v ->
                opacity = v; settings.islandOpacityPct = v; IslandServices.coordinator?.refreshSpec()
            }
            OffsetRow("Horizontal", offsetX, -60, 60) { v ->
                offsetX = v; settings.camOffsetXDp = v; IslandServices.coordinator?.refreshSpec()
            }
            OffsetRow("Vertical", offsetY, -20, 40) { v ->
                offsetY = v; settings.camOffsetYDp = v; IslandServices.coordinator?.refreshSpec()
            }

            Text("Test", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { IslandServices.coordinator?.testPeek() }) {
                    Text("Peek test island")
                }
                OutlinedButton(onClick = { sendTestNotification(context) }) {
                    Text("Send test notification")
                }
            }
            Text(
                "Walker Info data is read through its shared provider when installed" +
                    if (status.infoFound) " ✓" else " (Walker Info not installed).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun PermRow(title: String, subtitle: String, granted: Boolean, buttonText: String = "Open", onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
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
    else -> cat
}

@Composable
private fun ToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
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
        .setContentTitle("Hello from Walker Island 👋")
        .setContentText("This notification should mirror onto the island.")
        .setContentIntent(pi)
        .setAutoCancel(true)
        .build()
    runCatching { NotificationManagerCompat.from(context).notify(9901, notif) }
}
