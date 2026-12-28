package com.walker.walkerisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.roundToInt

private fun clockText(): String =
    SimpleDateFormat("h:mm", Locale.getDefault()).format(java.util.Date())

private fun dateText(): String =
    SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(java.util.Date())

private fun weatherEmoji(icon: String): String = when (icon) {
    "clear-day" -> "☀️"
    "clear-night" -> "🌙"
    "partly-cloudy-day" -> "⛅"
    "partly-cloudy-night" -> "☁️"
    "cloudy", "overcast" -> "☁️"
    "rain", "drizzle" -> "🌧️"
    "snow", "sleet", "hail" -> "❄️"
    "thunderstorm" -> "⛈️"
    "fog" -> "🌫️"
    "wind" -> "💨"
    else -> "🌡️"
}

/** Pinned clock + battery cells next to the camera. */
class TimeBatteryPlugin(private val settings: IslandSettings) : IslandPlugin {
    override val id = "timebattery"
    private var ctx: PluginContext? = null
    private var batteryPct: Int? = null
    private var charging = false
    private var battStatus = -1
    private var battPlugged = 0
    private var battHealth = -1
    private var battTempTenths = 0
    private var battVoltageMv = 0
    private var battCycles = -1

    private fun applyBatteryIntent(intent: Intent) {
        val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
        if (level >= 0 && scale > 0) batteryPct = (level * 100 / scale)
        battStatus = intent.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
        charging = battStatus == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            battStatus == android.os.BatteryManager.BATTERY_STATUS_FULL
        battPlugged = intent.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0)
        battHealth = intent.getIntExtra(android.os.BatteryManager.EXTRA_HEALTH, -1)
        battTempTenths = intent.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0)
        battVoltageMv = intent.getIntExtra(android.os.BatteryManager.EXTRA_VOLTAGE, 0)
        battCycles = intent.getIntExtra("android.os.extra.CYCLE_COUNT", -1)
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            applyBatteryIntent(intent)
            publishBattery()
        }
    }

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        runCatching {
            ctx.context.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
        runCatching {
            val sticky = ctx.context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) applyBatteryIntent(sticky)
        }
        ctx.scope.launch {
            while (true) {
                refresh()
                delay(20_000L)
            }
        }
    }

    override fun onStop() {
        runCatching { ctx?.context?.unregisterReceiver(batteryReceiver) }
        ctx = null
    }

    override fun refresh() {
        publishTime()
        publishBattery()
    }

    private fun publishTime() {
        val c = ctx ?: return
        if (settings.idleRotation) {
            c.clear("time")
            return
        }
        if (!settings.showTime) {
            c.clear("time")
            return
        }
        c.publish(
            IslandItem(
                key = "time",
                priority = IslandPriority.PINNED_TIME,
                pinned = true,
                // One combined cell: pinned items must leave compact slots
                // for dynamic content (weather/notifications/media).
                // No clock icon in compact: the value alone reads clearly
                // and saves width at the cutout.
                compact = listOf(
                    CompactCell("time.cell", text = clockText())
                ),
                line = LineContent(iconText = "🕐", start = clockText(), end = dateText()),
                // Tap the clock: time/date pop-up with today's upcoming
                // events (the "touch popup with the time").
                expanded = ExpandedContent {
                    Column {
                        Text(
                            clockText(),
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            dateText(),
                            color = Color(0xFFB0B0B0),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        val events = TodayEvents.upcomingTodayEvents(c.context)
                        if (events.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "Today",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White
                            )
                            events.take(6).forEach { ev ->
                                Text(
                                    ev.displayLabel(),
                                    color = Color(0xFFD6D6D6),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                            if (events.size > 6) {
                                Text(
                                    "+${events.size - 6} more today",
                                    color = Color(0xFF888888),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                },
                onOpen = null
            )
        )
    }

    private fun publishBattery() {
        val c = ctx ?: return
        val pct = batteryPct
        if (settings.idleRotation) {
            c.clear("battery")
            return
        }
        if (!settings.showBattery || pct == null) {
            c.clear("battery")
            return
        }
        val icon = when {
            charging -> "🔌"
            pct >= 80 -> "🔋"
            pct >= 40 -> "🪫"
            else -> "🔴"
        }
        val statusLabel = when (battStatus) {
            android.os.BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
            android.os.BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
            android.os.BatteryManager.BATTERY_STATUS_FULL -> "Full"
            android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
            else -> "Unknown"
        }
        val pluggedLabel = when {
            battPlugged and android.os.BatteryManager.BATTERY_PLUGGED_USB != 0 -> "USB"
            battPlugged and android.os.BatteryManager.BATTERY_PLUGGED_AC != 0 -> "AC adapter"
            battPlugged and android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS != 0 -> "Wireless"
            battPlugged and android.os.BatteryManager.BATTERY_PLUGGED_DOCK != 0 -> "Dock"
            else -> "Battery only"
        }
        val healthLabel = when (battHealth) {
            android.os.BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
            android.os.BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheating"
            android.os.BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
            android.os.BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over voltage"
            android.os.BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "Failed"
            android.os.BatteryManager.BATTERY_HEALTH_COLD -> "Too cold"
            else -> "Unknown"
        }
        c.publish(
            IslandItem(
                key = "battery",
                priority = IslandPriority.PINNED_BATTERY,
                // Battery stays pinned even while charging: un-pinning
                // made every tap land on the battery popup and steal
                // expansion from house/calendar/weather. With an explicit
                // user compact order ranking battery first, tap-to-expand
                // still reaches it (see IslandController.rankOf).
                pinned = true,
                // No battery icon in compact either: just the percentage.
                compact = listOf(
                    CompactCell("battery.cell", text = "$pct%")
                ),
                line = LineContent(iconText = icon, start = "Battery", end = "$pct%" + if (charging) " · charging" else ""),
                expanded = ExpandedContent {
                    Column {
                        Text(
                            "$pct%",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            statusLabel + " · " + pluggedLabel,
                            color = Color(0xFFB0B0B0),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        BatteryDetailLine("Health", healthLabel)
                        if (battTempTenths != 0) {
                            BatteryDetailLine("Temperature", String.format(Locale.ROOT, "%.1f°C", battTempTenths / 10.0))
                        }
                        if (battVoltageMv > 0) {
                            BatteryDetailLine("Voltage", String.format(Locale.ROOT, "%.2f V", battVoltageMv / 1000.0))
                        }
                        if (battCycles >= 0) {
                            BatteryDetailLine("Charge cycles", "$battCycles")
                        }
                    }
                }
            )
        )
    }
}

@Composable
private fun BatteryDetailLine(label: String, value: String) {
    Text(
        "$label: $value",
        color = Color(0xFFD6D6D6),
        style = MaterialTheme.typography.bodyMedium
    )
}

/** Flashlight state from CameraManager torch callbacks. */
class TorchPlugin(private val settings: IslandSettings) : IslandPlugin {
    override val id = "torch"
    private var ctx: PluginContext? = null
    private val torchStates = mutableMapOf<String, Boolean>()
    private var cameraId: String? = null

    private val callback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            torchStates[cameraId] = enabled
            this@TorchPlugin.cameraId = cameraId
            publish()
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            torchStates[cameraId] = false
            publish()
        }
    }

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        runCatching {
            val cm = ctx.context.getSystemService(CameraManager::class.java)
            cm?.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
            cameraId = cm?.cameraIdList?.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }
        refresh()
    }

    override fun onStop() {
        runCatching {
            val cm = ctx?.context?.getSystemService(CameraManager::class.java)
            cm?.unregisterTorchCallback(callback)
        }
        ctx = null
    }

    override fun refresh() = publish()

    private fun publish() {
        val c = ctx ?: return
        if (!settings.showTorch || torchStates.values.none { it }) {
            c.clear("torch")
            return
        }
        c.publish(
            IslandItem(
                key = "torch",
                priority = IslandPriority.TORCH,
                compact = listOf(
                    CompactCell("torch.cell", iconText = "🔦")
                ),
                line = LineContent(iconText = "🔦", start = "Flashlight", end = "On"),
                onOpen = {
                    val cm = c.context.getSystemService(CameraManager::class.java)
                    val id = cameraId ?: return@IslandItem
                    val currentlyOn = torchStates[id] == true
                    runCatching { cm?.setTorchMode(id, !currentlyOn) }
                }
            )
        )
    }
}

/** Next scheduled alarm (AlarmManager.getNextAlarmClock): compact
 *  ⏰ time cell, expanded shows the alarm label and time. */
class AlarmPlugin(private val settings: IslandSettings) : IslandPlugin {
    override val id = "alarm"
    private var ctx: PluginContext? = null

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        ctx.scope.launch {
            while (true) {
                publishAlarm()
                delay(30_000L)
            }
        }
    }

    override fun onStop() {
        ctx = null
    }

    override fun refresh() {
        ctx?.scope?.launch { publishAlarm() }
    }

    private fun publishAlarm() {
        val c = ctx ?: return
        if (settings.idleRotation) {
            c.clear("alarm")
            return
        }
        if (!settings.showAlarm) {
            c.clear("alarm")
            return
        }
        val info = runCatching {
            c.context.getSystemService(android.app.AlarmManager::class.java)?.nextAlarmClock
        }.getOrNull() ?: run {
            c.clear("alarm")
            return
        }
        val trigger = info.triggerTime
        if (trigger <= 0) {
            c.clear("alarm")
            return
        }
        val timeLabel = SimpleDateFormat("h:mm a", Locale.getDefault())
            .format(java.util.Date(trigger))
        // AlarmClockInfo only exposes trigger time + show intent publicly.
        val label = "Alarm"
        val pkg = runCatching { info.showIntent?.creatorPackage }
            .getOrNull()?.takeIf { it.isNotBlank() }
        c.publish(
            IslandItem(
                key = "alarm",
                priority = IslandPriority.DEFAULT,
                compact = listOf(
                    CompactCell("alarm.cell", iconText = "⏰", text = timeLabel)
                ),
                line = LineContent(iconText = "⏰", start = label, end = timeLabel),
                expanded = ExpandedContent {
                    Column {
                        Text(
                            "Next alarm",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        Text(
                            "$timeLabel — $label",
                            color = Color(0xFFD6D6D6),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                },
                onOpen = {
                    runCatching { info.showIntent?.send() }
                },
                sourcePackage = pkg
            )
        )
    }
}

/** Weather from Walker Climate's shared provider (weather_json). */
class WeatherPlugin(private val settings: IslandSettings) : IslandPlugin {
    override val id = "weather"
    private var ctx: PluginContext? = null

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        ctx.scope.launch {
            while (true) {
                publishWeather()
                delay(15 * 60_000L)
            }
        }
    }

    override fun onStop() {
        ctx = null
    }

    override fun refresh() {
        ctx?.scope?.launch { publishWeather() }
    }

    private fun loadClimateJson(context: Context): JSONObject? = runCatching {
        val bundle = context.contentResolver.call(
            Uri.parse("content://com.walker.walkerclimate.weather"), "weather_json", null, null
        ) ?: return null
        val text = bundle.getString("json") ?: return null
        JSONObject(text).takeIf { it.length() > 0 }
    }.getOrNull()

    private fun publishWeather() {
        val c = ctx ?: return
        if (settings.idleRotation) {
            c.clear("weather")
            return
        }
        if (!settings.showWeather) {
            c.clear("weather")
            return
        }
        val root = loadClimateJson(c.context) ?: run {
            c.clear("weather")
            return
        }
        val cur = root.optJSONObject("currently") ?: run {
            c.clear("weather")
            return
        }
        val temp = cur.optString("temperature").toDoubleOrNull()
        val summary = cur.optString("summary").ifBlank { cur.optString("icon") }
        val icon = cur.optString("icon")
        val emoji = weatherEmoji(icon)
        val tempText = temp?.let { "${it.roundToInt()}°" } ?: "—"
        val place = root.optString("placeName")
        val daily0 = root.optJSONArray("daily")?.optJSONObject(0)
        val hl = daily0?.let { d ->
            val hi = if (d.isNull("tempHigh")) "—" else d.optDouble("tempHigh").roundToInt().toString()
            val lo = if (d.isNull("tempLow")) "—" else d.optDouble("tempLow").roundToInt().toString()
            "H $hi° L $lo°"
        } ?: ""
        val feels = cur.optString("apparentTemperature").toDoubleOrNull()
        val humidity = cur.optString("humidity").toDoubleOrNull()
        val hourlyLines = mutableListOf<String>()
        root.optJSONArray("hourly")?.let { arr ->
            for (i in 0 until minOf(arr.length(), 6)) {
                val h = arr.optJSONObject(i) ?: continue
                val epoch = h.optLong("epoch")
                val t = SimpleDateFormat("h a", Locale.getDefault())
                    .format(java.util.Date(epoch * 1000))
                val ht = if (h.isNull("temperature")) "—" else "${h.optDouble("temperature").roundToInt()}°"
                val hRain = h.optString("precipProbability").toDoubleOrNull()
                    ?.let { " · 🌧${(it * 100).roundToInt()}%" } ?: ""
                hourlyLines += "$t  ${weatherEmoji(h.optString("icon"))} $ht$hRain"
            }
        }
        val detailParts = mutableListOf<String>()
        if (cur.has("uvIndex") && !cur.isNull("uvIndex")) {
            detailParts += "UV ${cur.optDouble("uvIndex").roundToInt()}"
        }
        cur.optString("windSpeed").toDoubleOrNull()?.let { detailParts += "💨${(it * 3.6).roundToInt()} km/h" }
        cur.optString("precipProbability").toDoubleOrNull()?.let { detailParts += "🌧 ${(it * 100).roundToInt()}%" }
        val sunFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
        daily0?.optLong("sunriseEpoch")?.takeIf { it > 0 }?.let { epoch ->
            detailParts += "↑ ${sunFormat.format(java.util.Date(epoch * 1000))}"
        }
        daily0?.optLong("sunsetEpoch")?.takeIf { it > 0 }?.let { epoch ->
            detailParts += "↓ ${sunFormat.format(java.util.Date(epoch * 1000))}"
        }
        val detailLine = detailParts.joinToString(" · ")
        val alerts = mutableListOf<String>()
        root.optJSONArray("alerts")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.optString("title")?.takeIf { it.isNotBlank() }?.let { alerts += it }
            }
        }
        c.publish(
            IslandItem(
                key = "weather",
                priority = IslandPriority.WEATHER,
                compact = listOf(
                    CompactCell("weather.cell", iconText = emoji, text = tempText)
                ),
                line = LineContent(
                    iconText = emoji,
                    start = listOf(place, summary).filter { it.isNotBlank() }.joinToString(" · "),
                    end = hl
                ),
                expanded = ExpandedContent {
                    Column {
                        Text(
                            listOf(place, summary).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "Weather" },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = androidx.compose.ui.graphics.Color.White
                        )
                        Text(
                            "$tempText" + (feels?.let { " · feels ${it.roundToInt()}°" } ?: "") +
                                (humidity?.let { " · 💧${(it * 100).toInt()}%" } ?: ""),
                            color = Color(0xFFB0B0B0),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        if (detailLine.isNotBlank()) {
                            Text(
                                text = detailLine,
                                color = Color(0xFFB0B0B0),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        if (alerts.isNotEmpty()) {
                            Spacer(Modifier.height(6.dp))
                            alerts.forEach {
                                Text("⚠️ $it", color = Color(0xFFFF8A80),
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        if (hourlyLines.isNotEmpty()) {
                            Spacer(Modifier.height(6.dp))
                            hourlyLines.forEach {
                                Text(it, color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                },
                onOpen = {
                    runCatching {
                        val intent = c.context.packageManager
                            .getLaunchIntentForPackage("com.walker.walkerclimate")
                            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (intent != null) c.context.startActivity(intent)
                    }
                },
                sourcePackage = "com.walker.walkerclimate"
            )
        )
    }
}

/** House status from Walker Info's shared provider (house_json snapshot):
 *  attention items (doors open, smoke/water alerts, low batteries),
 *  who's home, and the next waste pickup. */
class HousePlugin(private val settings: IslandSettings) : IslandPlugin {
    override val id = "house"
    private var ctx: PluginContext? = null
    private var prevAttentionCount = 0

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        ctx.scope.launch {
            while (true) {
                publishHouse()
                delay(5 * 60_000L)
            }
        }
    }

    override fun onStop() {
        ctx = null
    }

    override fun refresh() {
        ctx?.scope?.launch { publishHouse() }
    }

    private fun loadHouseJson(context: Context): JSONObject? = runCatching {
        val bundle = context.contentResolver.call(
            Uri.parse("content://com.walker.walkerinfo.data"), "house_json", null, null
        ) ?: return null
        val text = bundle.getString("json") ?: return null
        JSONObject(text).takeIf { it.length() > 0 }
    }.getOrNull()

    /** Mirrors Walker Info's houseStatusLabel severities (0 ok, 1 warning,
     *  2 danger, 3 info): only severities 1-2 count as attention. This
     *  avoids false positives like "Smoke Alarm Connected: on" (healthy)
     *  or "Door locked: on" (= locked, secure). */
    private fun attentionLabel(group: String, name: String, item: JSONObject): String? {
        val state = item.optString("state")
        val entity = item.optString("entity_id")
        if (state.isBlank() || state == "unknown" || state == "unavailable") return null
        fun batteryLabel(): Pair<String, Int> {
            val level = state.toDoubleOrNull() ?: return state to 3
            val text = if (level % 1.0 == 0.0) level.toInt().toString()
                       else String.format(Locale.ROOT, "%.1f", level)
            return when {
                level < 20 -> "Low · $text%" to 2
                level < 35 -> "$text% · getting low" to 1
                else -> "$text%" to 0
            }
        }
        val (label, severity) = when (group) {
            "Smoke & CO (X-Sense)" -> when {
                entity.contains("alarm_status") ->
                    if (state == "on") "Alarm detected!" to 2 else "No alarm" to 0
                entity.contains("connected") ->
                    if (state == "on") "Connected" to 0 else "Disconnected" to 1
                entity.contains("mute") || entity.contains("silenced") ->
                    if (state == "on") "Silenced / muted" to 1 else "Not muted" to 0
                entity.contains("life_end") ->
                    if (state == "on") "End-of-life warning" to 2 else "OK" to 0
                entity.endsWith("battery") -> batteryLabel()
                else -> state to 0
            }
            "Doors & locks" -> when {
                entity.startsWith("lock.") -> when (state.lowercase()) {
                    "locked" -> "Locked" to 0
                    "unlocked" -> "Unlocked" to 3
                    "jammed" -> "Jammed!" to 2
                    else -> state to 3
                }
                entity.contains("door_lock_status") ->
                    if (state == "on") "Locked" to 0 else "Unlocked" to 3
                entity.startsWith("binary_sensor.") ->
                    if (state == "on") "Open" to 1 else "Closed" to 0
                else -> state to if (state.contains("open", ignoreCase = true)) 1 else 0
            }
            "Water & leaks" ->
                if (state == "on") "Water detected!" to 2 else "Dry" to 0
            "Batteries" -> when {
                entity.endsWith("battery_low") ->
                    if (state == "on") "Low battery" to 2 else "OK" to 0
                else -> batteryLabel()
            }
            else -> state to 3
        }
        if (severity != 1 && severity != 2) return null
        return "$name: ${label.lowercase(Locale.ROOT)}"
    }

    private fun publishHouse() {
        val c = ctx ?: return
        if (settings.idleRotation) {
            c.clear("house")
            return
        }
        if (!settings.showWalkerInfo) {
            c.clear("house")
            return
        }
        val root = loadHouseJson(c.context) ?: run {
            c.clear("house")
            return
        }
        val people = mutableListOf<Pair<String, String>>()
        root.optJSONArray("people")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val name = p.optString("friendly_name").ifBlank { p.optString("entity_id") }
                val state = p.optString("state")
                if (name.isNotBlank()) people += name to state
            }
        }
        val homeNames = people.filter { it.second == "home" }.map { it.first }
        val attention = mutableListOf<String>()
        val houseLines = mutableListOf<String>()
        root.optJSONArray("house")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val name = item.optString("name").ifBlank { item.optString("entity_id") }
                val group = item.optString("group")
                attentionLabel(group, name, item)?.let { attention += it }
                val extra = item.optString("extra_info")
                val stateText = item.optString("state")
                val unit = item.optString("unit")
                houseLines += listOfNotNull(
                    name.takeIf { it.isNotBlank() },
                    listOf(stateText, unit, extra).filter { it.isNotBlank() }.joinToString(" ").takeIf { it.isNotBlank() }
                ).joinToString(" · ")
            }
        }
        var wasteLine = ""
        root.optJSONArray("waste")?.let { arr ->
            val pickups = (0 until arr.length()).mapNotNull { idx ->
                val w = arr.optJSONObject(idx) ?: return@mapNotNull null
                Triple(w.optString("label"), w.optString("kind"), w.optString("date"))
            }.filter { it.third.isNotBlank() }.sortedBy { it.third }.firstOrNull()
            if (pickups != null) {
                val date = runCatching { java.time.LocalDate.parse(pickups.third) }.getOrNull()
                val fmt = date?.let {
                    SimpleDateFormat("EEE MMM d", Locale.getDefault())
                        .format(java.util.Date.from(it.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant()))
                } ?: pickups.third
                wasteLine = "${pickups.second.ifBlank { pickups.first }}: $fmt"
            }
        }
        val weatherNote = root.optJSONObject("weather")?.let { w ->
            if (w.optBoolean("available")) w.optString("condition").takeIf { it.isNotBlank() } else null
        } ?: ""
        val savedAt = root.optLong("savedAt")
        val savedText = if (savedAt > 0) {
            SimpleDateFormat("h:mm a", Locale.getDefault()).format(java.util.Date(savedAt))
        } else ""

        if (people.isEmpty() && attention.isEmpty() && houseLines.isEmpty() && wasteLine.isBlank()) {
            c.clear("house")
            return
        }
        val peekNow = attention.size > prevAttentionCount
        prevAttentionCount = attention.size

        val compactIcon = if (attention.isNotEmpty()) "⚠️" else "🏠"
        val lineStart = attention.firstOrNull()
            ?: if (homeNames.isNotEmpty()) "Home: ${homeNames.joinToString(", ")}" else "House status"
        val lineEnd = attention.firstOrNull()?.let { "" }
            ?: listOfNotNull(wasteLine.takeIf { it.isNotBlank() }, savedText.takeIf { it.isNotBlank() })
                .joinToString(" · ")

        c.publish(
            IslandItem(
                key = "house",
                priority = if (attention.isNotEmpty()) IslandPriority.CALL else 9,
                // No compact cell: the ⚠️ attention count squatted a slot
                // forever (chronic low batteries) and crowded the pill.
                // House still peeks via Line on new attention and expands
                // on tap.
                compact = emptyList(),
                line = LineContent(iconText = compactIcon, start = lineStart, end = lineEnd),
                expanded = ExpandedContent {
                    Column {
                        Text(
                            "House status",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        if (attention.isNotEmpty()) {
                            attention.forEach {
                                Text("⚠️ $it", color = Color(0xFFFF8A80),
                                    style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(4.dp))
                        } else {
                            Text("All secure ✓", color = Color(0xFFA5D6A7),
                                style = MaterialTheme.typography.bodyMedium)
                        }
                        people.forEach { (name, state) ->
                            val where = if (state == "home") "🏠 $name · home" else "🚶 $name · $state"
                            Text(where, color = Color.LightGray, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (wasteLine.isNotBlank()) {
                            Text("🗑️ Next: $wasteLine", color = Color.LightGray,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                        if (weatherNote.isNotBlank()) {
                            Text("🌤️ $weatherNote", color = Color.LightGray,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                        if (savedText.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text("Updated $savedText", color = Color(0xFF888888),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                onOpen = {
                    runCatching {
                        val intent = c.context.packageManager
                            .getLaunchIntentForPackage("com.walker.walkerinfo")
                            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (intent != null) c.context.startActivity(intent)
                    }
                },
                peekOnPublish = peekNow,
                sourcePackage = "com.walker.walkerinfo"
            )
        )
    }
}
