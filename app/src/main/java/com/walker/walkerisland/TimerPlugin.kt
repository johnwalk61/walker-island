package com.walker.walkerisland

import android.app.Notification
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private data class TimerEntry(
    val key: String,
    val pkg: String,
    val title: String,
    val countDown: Boolean,
    val baseMs: Long,
    val totalMs: Long = 0L
) {
    fun displayMs(now: Long): Long =
        if (countDown) (baseMs - now).coerceAtLeast(0L) else (now - baseMs).coerceAtLeast(0L)
}

private fun formatTimerMs(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.ROOT, "%d:%02d", m, s)
}

@Suppress("DEPRECATION")
private fun timerMetricBundles(extras: Bundle): List<Bundle>? = try {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        extras.getParcelableArrayList("android.metrics", Bundle::class.java)
    } else {
        extras.getParcelableArrayList("android.metrics")
    }
} catch (_: Exception) {
    null
}

/** Parses a timer/stopwatch notification: Android 13+ metrics bundles
 *  (ongoing-activity timers) first, then standard chronometer extras.
 *  For countdowns [TimerEntry.baseMs] is the expiry time; for stopwatches
 *  it is the start time. */
private fun parseTimerEntry(sbn: StatusBarNotification): TimerEntry? {
    val n = sbn.notification
    val ex = n.extras
    val baseTitle = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        ?.takeIf { it.isNotBlank() }
    timerMetricBundles(ex)?.let { bundles ->
        val chosen = runCatching {
            bundles.getOrNull(ex.getInt("android.metrics.criticalIndex", 0))
        }.getOrNull() ?: bundles.firstOrNull()
        if (chosen != null) {
            val zero = chosen.getLong("zeroTime", 0L)
            if (zero > 0) {
                val label = chosen.getString("label")?.takeIf { it.isNotBlank() }
                    ?: baseTitle ?: sbn.packageName
                return TimerEntry(
                    sbn.key, sbn.packageName, label,
                    chosen.getBoolean("countDown", false), zero
                )
            }
        }
    }
    if (!ex.containsKey("android.chronometerCountDown")) return null
    val base = n.`when`
    if (base <= 0) return null
    return TimerEntry(
        sbn.key, sbn.packageName, baseTitle ?: sbn.packageName,
        ex.getBoolean("android.chronometerCountDown", false), base,
        ex.getInt(Notification.EXTRA_PROGRESS_MAX, 0).toLong()
    )
}

/** Running timer/stopwatch from chronometer notifications (Essentials-
 *  style): compact ⏱ countdown that ticks every second, priority
 *  override in the final minute. Ongoing timer notifications are hidden
 *  by the notifications plugin's persistent filter, so this is their
 *  island representation. */
class TimerPlugin(
    private val settings: IslandSettings,
    private val listenerProvider: () -> IslandNotificationListener?
) : IslandPlugin {
    override val id = "timer"
    private var ctx: PluginContext? = null
    private val entries = mutableMapOf<String, TimerEntry>()

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        scanActive()
        ctx.scope.launch {
            while (true) {
                publish()
                delay(if (entries.isEmpty()) 5_000L else 1_000L)
            }
        }
    }

    override fun onStop() {
        entries.clear()
        ctx = null
    }

    override fun refresh() {
        ctx?.scope?.launch {
            scanActive()
            publish()
        }
    }

    fun onPosted(sbn: StatusBarNotification) {
        val entry = runCatching { parseTimerEntry(sbn) }.getOrNull()
        if (entry != null) entries[entry.key] = entry else entries.remove(sbn.key)
        ctx?.scope?.launch { publish() }
    }

    fun onRemoved(key: String) {
        entries.remove(key)
        ctx?.scope?.launch { publish() }
    }

    private fun scanActive() {
        val listener = listenerProvider() ?: return
        val active = runCatching { listener.activeNotifications?.toList() }
            .getOrNull().orEmpty()
        val found = active.mapNotNull { sbn ->
            runCatching { parseTimerEntry(sbn) }.getOrNull()
        }
        entries.clear()
        found.forEach { entries[it.key] = it }
    }

    private fun publish() {
        val c = ctx ?: return
        if (!settings.showTimer) {
            c.clear("timer")
            return
        }
        val now = System.currentTimeMillis()
        val live = entries.values.filter { !(it.countDown && now - it.baseMs > 60_000L) }
        entries.clear()
        live.forEach { entries[it.key] = it }
        val focused = live.filter { it.countDown }.minByOrNull { it.baseMs }
            ?: live.firstOrNull()
        if (focused == null) {
            c.clear("timer")
            return
        }
        val remaining = focused.displayMs(now)
        val override = if (focused.countDown && remaining in 0..60_000L) {
            IslandPriority.TIMER_OVERRIDE
        } else null
        c.publish(
            IslandItem(
                key = "timer",
                priority = IslandPriority.MEDIA,
                priorityOverride = override,
                compact = listOf(
                    CompactCell("timer.cell", iconText = "⏱", text = formatTimerMs(remaining))
                ),
                line = LineContent(
                    iconText = "⏱", start = focused.title,
                    end = formatTimerMs(remaining)
                ),
                expanded = ExpandedContent {
                    Column {
                        Text(
                            focused.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        Text(
                            formatTimerMs(focused.displayMs(System.currentTimeMillis())),
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            if (focused.countDown) "Time remaining" else "Elapsed",
                            color = Color(0xFFB0B0B0),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        if (focused.countDown && focused.totalMs > 0) {
                            LinearProgressIndicator(
                                progress = {
                                    1f - (focused.displayMs(System.currentTimeMillis()).toFloat() /
                                        focused.totalMs.toFloat()).coerceIn(0f, 1f)
                                }
                            )
                        }
                    }
                },
                sourcePackage = focused.pkg
            )
        )
    }
}
