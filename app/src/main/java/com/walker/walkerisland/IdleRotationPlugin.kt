package com.walker.walkerisland

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** Pure rotation choice: the next available kind after [current] in canonical [ORDER], wrapping around. */
internal object IdleRotationLogic {
    val ORDER = listOf("clock", "date", "battery", "weather", "house", "alarm")

    fun nextKind(available: List<String>, current: String?): String? {
        if (available.isEmpty()) return null
        if (current == null) return available.first()
        val start = ORDER.indexOf(current)
        if (start < 0) return available.first()
        for (step in 1..ORDER.size) {
            val candidate = ORDER[(start + step) % ORDER.size]
            if (candidate in available) return candidate
        }
        return available.first()
    }
}

private data class IdleWeather(
    val tempC: Double,
    val condition: String,
    val icon: String,
    val place: String,
    val highLow: String,
    val detail: String
)

private data class IdleHouse(
    val toCheck: Int,
    val danger: Boolean,
    val lines: List<String>
)

/**
 * One alternating pinned entry while nothing else is on the island: clock, date, battery, weather,
 * house checklist and next alarm take turns every cycle instead of each holding a compact slot.
 * Suppressed entirely while a real card is showing (the stage machine picks by priority; this sits at
 * pinned-time priority with a single cell, and the time/battery/weather/house/alarm plugins stand down
 * while it is on so nothing duplicates).
 */
class IdleRotationPlugin(private val settings: IslandSettings) : IslandPlugin {
    override val id = "idle"
    private var ctx: PluginContext? = null
    private var batteryPct: Int? = null
    private var charging = false
    private var battStatus = -1
    private var battPlugged = 0
    private var weatherCache: IdleWeather? = null
    private var weatherFetchedAt = 0L
    private var houseCache: IdleHouse? = null
    private var houseFetchedAt = 0L
    private var currentKind: String? = null
    private var cycleStartMs = 0L
    private var lastSignature: String? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            applyBatteryIntent(intent)
        }
    }

    private fun applyBatteryIntent(intent: Intent) {
        val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
        if (level >= 0 && scale > 0) batteryPct = level * 100 / scale
        battStatus = intent.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
        charging = battStatus == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            battStatus == android.os.BatteryManager.BATTERY_STATUS_FULL
        battPlugged = intent.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0)
    }

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        runCatching { ctx.context.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }
        runCatching {
            val sticky = ctx.context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) applyBatteryIntent(sticky)
        }
        ctx.scope.launch {
            while (true) {
                runCatching { tick() }
                delay(1_000L)
            }
        }
    }

    override fun onStop() {
        runCatching { ctx?.context?.unregisterReceiver(batteryReceiver) }
        ctx = null
        currentKind = null
        lastSignature = null
    }

    override fun refresh() {
        ctx?.scope?.launch { runCatching { tick(force = true) } }
    }

    private fun tick(force: Boolean = false) {
        val c = ctx ?: return
        if (!settings.idleRotation) {
            if (currentKind != null) {
                c.clear("idle")
                currentKind = null
                lastSignature = null
            }
            return
        }
        val now = System.currentTimeMillis()
        refreshCaches(c.context, now)
        val available = IdleRotationLogic.ORDER.filter { it in settings.idleKinds && isAvailable(it, c.context) }
        if (available.isEmpty()) {
            if (currentKind != null) {
                c.clear("idle")
                currentKind = null
                lastSignature = null
            }
            return
        }
        var kind = currentKind
        if (kind == null || kind !in available) {
            kind = IdleRotationLogic.nextKind(available, kind)
            cycleStartMs = now
        } else if (now - cycleStartMs >= settings.idleCycleSeconds * 1000L) {
            kind = IdleRotationLogic.nextKind(available, kind)
            cycleStartMs = now
        }
        currentKind = kind
        val item = buildItem(c, kind ?: return, now) ?: return
        val signature = kind + "|" + item.line?.start + "|" + item.line?.end
        if (!force && signature == lastSignature) return
        lastSignature = signature
        c.publish(item)
    }

    private fun isAvailable(kind: String, context: Context): Boolean = when (kind) {
        "battery" -> batteryPct != null
        "weather" -> weatherCache != null
        "house" -> houseCache != null
        "alarm" -> nextAlarmMs(context) > 0
        else -> true // clock, date
    }

    private fun nextAlarmMs(context: Context): Long = runCatching {
        context.getSystemService(AlarmManager::class.java)?.nextAlarmClock?.triggerTime ?: 0L
    }.getOrDefault(0L)

    private fun refreshCaches(context: Context, now: Long) {
        if (now - weatherFetchedAt > 60_000L) {
            weatherFetchedAt = now
            weatherCache = fetchWeather(context) ?: weatherCache
        }
        if (now - houseFetchedAt > 60_000L) {
            houseFetchedAt = now
            houseCache = fetchHouse(context) ?: houseCache
        }
    }

    private fun fetchWeather(context: Context): IdleWeather? = runCatching {
        val bundle = context.contentResolver.call(
            Uri.parse("content://com.walker.walkerclimate.weather"), "weather_json", null, null
        ) ?: return@runCatching null
        val text = bundle.getString("json") ?: return@runCatching null
        val root = JSONObject(text).takeIf { it.length() > 0 } ?: return@runCatching null
        val cur = root.optJSONObject("currently") ?: return@runCatching null
        val temp = cur.optString("temperature").toDoubleOrNull() ?: return@runCatching null
        val daily0 = root.optJSONArray("daily")?.optJSONObject(0)
        val hl = daily0?.let { d ->
            val hi = if (d.isNull("tempHigh")) "—" else d.optDouble("tempHigh").roundToInt().toString()
            val lo = if (d.isNull("tempLow")) "—" else d.optDouble("tempLow").roundToInt().toString()
            "H $hi° L $lo°"
        } ?: ""
        val parts = mutableListOf<String>()
        cur.optString("apparentTemperature").toDoubleOrNull()?.let { parts += "feels ${it.roundToInt()}°" }
        cur.optString("humidity").toDoubleOrNull()?.let { parts += "💧${(it * 100).toInt()}%" }
        if (cur.has("uvIndex") && !cur.isNull("uvIndex")) parts += "UV ${cur.optDouble("uvIndex").roundToInt()}"
        cur.optString("windSpeed").toDoubleOrNull()?.let { parts += "💨${(it * 3.6).roundToInt()} km/h" }
        IdleWeather(
            tempC = temp,
            condition = cur.optString("summary").ifBlank { cur.optString("icon") },
            icon = cur.optString("icon"),
            place = root.optString("placeName"),
            highLow = hl,
            detail = parts.joinToString(" · ")
        )
    }.getOrNull()

    private fun fetchHouse(context: Context): IdleHouse? = runCatching {
        val bundle = context.contentResolver.call(
            Uri.parse("content://com.walker.walkerinfo.data"), "house_json", null, null
        ) ?: return@runCatching null
        val text = bundle.getString("json") ?: return@runCatching null
        val root = JSONObject(text).takeIf { it.length() > 0 } ?: return@runCatching null
        val arr = root.optJSONArray("house") ?: return@runCatching null
        if (arr.length() == 0) return@runCatching null
        val groups = listOf(
            "Smoke & CO (X-Sense)" to "Smoke & CO",
            "Doors & locks" to "Doors & locks",
            "Water & leaks" to "Water & leaks"
        )
        var toCheck = 0
        var danger = false
        val lines = mutableListOf<String>()
        for ((key, label) in groups) {
            var badName: String? = null
            var badState = ""
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("group") != key) continue
                val entity = item.optString("entity_id")
                val state = item.optString("state")
                val bad = when (key) {
                    "Smoke & CO (X-Sense)" ->
                        (entity.contains("alarm_status") || entity.contains("life_end")) && state == "on"
                    "Doors & locks" ->
                        (entity.startsWith("binary_sensor.") && state == "on") ||
                            (entity.startsWith("lock.") && state.equals("jammed", ignoreCase = true))
                    else -> state == "on"
                }
                if (bad) {
                    badName = item.optString("name").ifBlank { entity }
                    badState = state
                    if (key != "Doors & locks" && state == "on") danger = true
                    if (state.equals("jammed", ignoreCase = true)) danger = true
                    break
                }
            }
            if (badName != null) {
                toCheck++
                lines += "⚠ $label: $badName ($badState)"
            } else {
                lines += "✓ $label: OK"
            }
        }
        IdleHouse(toCheck, danger, lines)
    }.getOrNull()

    private fun buildItem(c: PluginContext, kind: String, now: Long): IslandItem? {
        val (emoji, value, label, detailLines) = when (kind) {
            "date" -> {
                val longDate = SimpleDateFormat("EEEE, MMM d", Locale.getDefault()).format(Date(now))
                Quad("📅", SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(now)), "Date",
                    listOf(longDate))
            }
            "battery" -> {
                val pct = batteryPct ?: return null
                val status = when (battStatus) {
                    android.os.BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
                    android.os.BatteryManager.BATTERY_STATUS_FULL -> "Full"
                    android.os.BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
                    else -> "Not charging"
                }
                val plugged = when {
                    battPlugged and android.os.BatteryManager.BATTERY_PLUGGED_USB != 0 -> "USB"
                    battPlugged and android.os.BatteryManager.BATTERY_PLUGGED_AC != 0 -> "AC adapter"
                    battPlugged and android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS != 0 -> "Wireless"
                    else -> "Battery only"
                }
                Quad(if (charging) "🔌" else "🔋", "$pct%", "Battery", listOf("$pct% · $status · $plugged"))
            }
            "weather" -> {
                val w = weatherCache ?: return null
                Quad(conditionEmoji(w.icon), "${w.tempC.roundToInt()}°", w.condition.ifBlank { "Weather" },
                    listOfNotNull(
                        listOf(w.place, w.condition).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { null },
                        w.highLow.ifBlank { null },
                        w.detail.ifBlank { null }
                    ))
            }
            "house" -> {
                val h = houseCache ?: return null
                Quad(
                    if (h.danger) "⚠️" else "🏠",
                    if (h.toCheck == 0) "Secured" else "${h.toCheck} to check",
                    "House checklist",
                    h.lines
                )
            }
            "alarm" -> {
                val at = nextAlarmMs(c.context)
                if (at <= 0) return null
                val timeLabel = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(at))
                val inText = formatUntil(at - now)
                Quad("⏰", timeLabel, "Next alarm", listOf("Alarm $timeLabel · $inText"))
            }
            else -> { // clock
                val time = SimpleDateFormat("h:mm", Locale.getDefault()).format(Date(now))
                val date = SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date(now))
                Quad("🕐", time, date, listOf(time, date))
            }
        }
        return IslandItem(
            key = "idle",
            priority = IslandPriority.PINNED_TIME,
            pinned = true,
            compact = listOf(CompactCell("idle.cell", iconText = emoji, text = value)),
            line = LineContent(iconText = emoji, start = label, end = value),
            expanded = ExpandedContent {
                Column {
                    Text(
                        label,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    detailLines.forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodyMedium, color = Color(0xFFD6D6D6))
                    }
                }
            },
            onOpen = null
        )
    }

    /** Emoji for Climate's pirate-style icon names, so the temp turn shows the actual condition. */
    private fun conditionEmoji(icon: String): String = when (icon) {
        "clear-day" -> "☀️"
        "clear-night" -> "🌙"
        "partly-cloudy-day" -> "⛅"
        "partly-cloudy-night" -> "☁️"
        "cloudy", "overcast" -> "☁️"
        "rain", "drizzle" -> "🌧️"
        "snow", "sleet" -> "❄️"
        "thunderstorm" -> "⛈️"
        "fog" -> "🌫️"
        "wind" -> "💨"
        else -> "🌡️"
    }

    private fun formatUntil(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1000)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        return if (h > 0) "${h}h ${m}m" else "${m}m"
    }

    private data class Quad(val emoji: String, val value: String, val label: String, val detail: List<String>)
}
