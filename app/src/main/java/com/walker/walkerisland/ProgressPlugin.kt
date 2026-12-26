package com.walker.walkerisland

import android.app.Notification
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Download/upload progress from ongoing notifications (Essentials
 *  progress style): compact 📥 %, expanded bar + detail. Media and call
 *  notifications are excluded (handled by their own items). */
class ProgressPlugin(
    private val settings: IslandSettings,
    private val listenerProvider: () -> IslandNotificationListener?
) : IslandPlugin {
    override val id = "progress"
    private var ctx: PluginContext? = null

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        ctx.scope.launch {
            while (true) {
                publishScan()
                delay(5_000L)
            }
        }
    }

    override fun onStop() {
        ctx = null
    }

    override fun refresh() {
        ctx?.scope?.launch { publishScan() }
    }

    private fun publishScan() {
        val c = ctx ?: return
        if (!settings.showProgress) {
            c.clear("progress")
            return
        }
        val listener = listenerProvider() ?: run {
            c.clear("progress")
            return
        }
        val active = runCatching { listener.activeNotifications?.toList() }
            .getOrNull().orEmpty()
        data class Candidate(
            val pkg: String,
            val title: String,
            val text: String,
            val progress: Int,
            val max: Int,
            val postTime: Long
        )
        val chosen = active.mapNotNull { sbn ->
            val n = sbn.notification
            if (sbn.packageName == "android") return@mapNotNull null
            if (!sbn.isOngoing) return@mapNotNull null
            if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return@mapNotNull null
            if (n.category == Notification.CATEGORY_TRANSPORT ||
                n.category == Notification.CATEGORY_CALL
            ) return@mapNotNull null
            val max = n.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            if (max <= 0) return@mapNotNull null
            val progress = n.extras.getInt(Notification.EXTRA_PROGRESS, 0)
            val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                ?.takeIf { it.isNotBlank() } ?: sbn.packageName
            val text = (n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: n.extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
            Candidate(sbn.packageName, title, text, progress, max, sbn.postTime)
        }.maxByOrNull { it.postTime }
        if (chosen == null) {
            c.clear("progress")
            return
        }
        val pct = (chosen.progress * 100 / chosen.max).coerceIn(0, 100)
        val fraction = (chosen.progress.toFloat() / chosen.max.toFloat()).coerceIn(0f, 1f)
        c.publish(
            IslandItem(
                key = "progress",
                priority = IslandPriority.DEFAULT,
                compact = listOf(
                    CompactCell("progress.cell", iconText = "📥", text = "$pct%")
                ),
                line = LineContent(
                    iconText = "📥", start = chosen.title, end = "$pct%"
                ),
                expanded = ExpandedContent {
                    Column {
                        Text(
                            chosen.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        if (chosen.text.isNotBlank()) {
                            Text(
                                chosen.text,
                                color = Color(0xFFB0B0B0),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        LinearProgressIndicator(progress = { fraction })
                        Text(
                            "$pct% complete",
                            color = Color(0xFFD6D6D6),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                },
                sourcePackage = chosen.pkg
            )
        )
    }
}
