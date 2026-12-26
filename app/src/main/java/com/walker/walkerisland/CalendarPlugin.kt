package com.walker.walkerisland

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Locale

/** Next upcoming calendar event for today (from the user's selected
 *  calendars; see TodayEvents): compact 🗓 time cell, expanded = today's
 *  upcoming list. Jumps the priority queue when the next event starts
 *  within 15 minutes (Essentials-style priority override). Publishes
 *  nothing without the READ_CALENDAR grant. */
class CalendarIslandPlugin(private val settings: IslandSettings) : IslandPlugin {
    override val id = "calendar"
    private var ctx: PluginContext? = null

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        ctx.scope.launch {
            while (true) {
                publishNext()
                delay(60_000L)
            }
        }
    }

    override fun onStop() {
        ctx = null
    }

    override fun refresh() {
        ctx?.scope?.launch { publishNext() }
    }

    private fun publishNext() {
        val c = ctx ?: return
        if (!settings.showCalendar) {
            c.clear("calendar")
            return
        }
        val events = TodayEvents.upcomingTodayEvents(c.context)
        val next = events.firstOrNull() ?: run {
            c.clear("calendar")
            return
        }
        val now = System.currentTimeMillis()
        val timeLabel = if (next.allDay) "All day"
            else SimpleDateFormat("h:mm a", Locale.getDefault())
                .format(java.util.Date(next.beginMs))
        val startsSoon = !next.allDay && next.beginMs - now in 0..15 * 60_000L
        val calPkg = listOf("com.google.android.calendar", "com.android.calendar")
            .firstOrNull {
                runCatching { c.context.packageManager.getPackageInfo(it, 0) }.isSuccess
            }
        c.publish(
            IslandItem(
                key = "calendar",
                priority = IslandPriority.DEFAULT,
                priorityOverride = if (startsSoon) IslandPriority.CALENDAR_OVERRIDE else null,
                // All-day events are icon-only in compact (the details
                // live in the expanded today list); timed events keep
                // their start time as the value.
                compact = listOf(
                    CompactCell(
                        "calendar.cell", iconText = "🗓",
                        text = if (next.allDay) null else timeLabel
                    )
                ),
                line = LineContent(iconText = "🗓", start = next.title, end = timeLabel),
                expanded = ExpandedContent {
                    Column {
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
                },
                onOpen = calPkg?.let { pkg ->
                    {
                        runCatching {
                            val intent = c.context.packageManager
                                .getLaunchIntentForPackage(pkg)
                                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            if (intent != null) c.context.startActivity(intent)
                        }
                    }
                },
                sourcePackage = calPkg
            )
        )
    }
}
