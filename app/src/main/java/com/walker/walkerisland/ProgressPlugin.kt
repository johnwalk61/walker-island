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

private val PROGRESS_PCT_REGEX = Regex("(\\d{1,3})\\s*%")

private data class ProgressCandidate(
    val pkg: String,
    val title: String,
    val text: String,
    val progress: Int,
    val max: Int,
    val textPct: Int?,
    val indeterminate: Boolean,
    val postTime: Long
)

/** Parses one notification into a progress candidate, or null. Callers
 *  wrap this in runCatching: one odd notification (type-mismatched
 *  extras) must never kill the scan loop for all the others. */
private fun progressCandidate(
    sbn: android.service.notification.StatusBarNotification
): ProgressCandidate? {
    val n = sbn.notification
    if (sbn.packageName == "android") return null
    // Upstream accepts non-ongoing progress notifications too (many
    // exporters don't set ongoing); guard stale shade entries by age.
    if (!sbn.isOngoing && System.currentTimeMillis() - sbn.postTime > 10 * 60_000L) return null
    if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return null
    if (n.category == Notification.CATEGORY_TRANSPORT ||
        n.category == Notification.CATEGORY_CALL
    ) return null
    val max = n.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
    val progress = n.extras.getInt(Notification.EXTRA_PROGRESS, 0)
    val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        ?.takeIf { it.isNotBlank() } ?: sbn.packageName
    val text = (n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
        ?: n.extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
    // Some downloaders (Syncthing, some browsers) only put the
    // percentage in the text instead of setProgress extras.
    val textPct = PROGRESS_PCT_REGEX.find("$title $text")
        ?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)
    val indeterminate = n.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
    if (max <= 0 && textPct == null && !indeterminate) return null
    return ProgressCandidate(sbn.packageName, title, text, progress, max, textPct, indeterminate, sbn.postTime)
}

/** Download/upload progress from ongoing notifications (Essentials
 *  progress style): compact 📥 %, expanded bar + detail. Media and call
 *  notifications are excluded (handled by their own items). */
class ProgressPlugin(
    private val settings: IslandSettings,
    private val listenerProvider: () -> IslandNotificationListener?
) : IslandPlugin {
    override val id = "progress"
    private var ctx: PluginContext? = null
    @Volatile private var lastLogSig: String? = null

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

    /** Immediate scan on new notifications, so even short downloads
     *  (few seconds) surface instead of waiting for the next poll. */
    fun onPosted(sbn: android.service.notification.StatusBarNotification) {
        ctx?.scope?.launch { publishScan() }
    }

    fun onRemoved(key: String) {
        ctx?.scope?.launch { publishScan() }
    }

    private fun publishScan() {
        runCatching { publishScanInner() }.onFailure {
            android.util.Log.e("WalkerIsland", "progress scan failed", it)
        }
    }

    private fun publishScanInner() {
        val c = ctx ?: return
        if (!settings.showProgress) {
            c.clear("progress")
            IslandServices.coordinator?.hideProgressPill()
            return
        }
        val listener = listenerProvider() ?: run {
            c.clear("progress")
            IslandServices.coordinator?.hideProgressPill()
            return
        }
        val active = runCatching { listener.activeNotifications?.toList() }
            .getOrNull().orEmpty()
        val candidates = active.mapNotNull { sbn ->
            runCatching { progressCandidate(sbn) }.getOrNull()
        }
        if (candidates.isNotEmpty()) {
            val seenNow = candidates.map { it.pkg }.toSet()
            val known = settings.progressSeenPkgs
            if (!known.containsAll(seenNow)) {
                settings.progressSeenPkgs = known + seenNow
            }
        }
        val ignored = settings.progressIgnoredPkgs
        val chosen = candidates.filter { it.pkg !in ignored }.maxByOrNull { it.postTime }
        if (chosen == null) {
            c.clear("progress")
            IslandServices.coordinator?.hideProgressPill()
            return
        }
        val pct = if (chosen.max > 0) {
            (chosen.progress * 100 / chosen.max).coerceIn(0, 100)
        } else {
            chosen.textPct ?: 0
        }
        val logSig = "${chosen.pkg}|$pct"
        if (logSig != lastLogSig) {
            lastLogSig = logSig
            android.util.Log.d("WalkerIsland", "progress chosen: $logSig")
        }
        val fraction = if (chosen.max > 0) {
            (chosen.progress.toFloat() / chosen.max.toFloat()).coerceIn(0f, 1f)
        } else {
            pct / 100f
        }
        IslandServices.coordinator?.showProgressPill(
            ProgressPillUi(
                title = chosen.title,
                pct = if (chosen.indeterminate) null else pct,
                fraction = fraction,
                indeterminate = chosen.indeterminate
            )
        )
        c.publish(
            IslandItem(
                key = "progress",
                // Media-level priority: downloads are transient, so the
                // cell should surface over ambient items while running
                // (and yield again as soon as the download finishes).
                priority = IslandPriority.MEDIA,
                // No compact cell: downloads get their own second pill
                // below the island (see showProgressPill) so the main
                // pill's cells are never displaced or clipped.
                compact = emptyList(),
                line = LineContent(
                    iconText = "📥", start = chosen.title,
                    end = if (chosen.indeterminate) "" else "$pct%"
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
                        if (chosen.indeterminate) {
                            LinearProgressIndicator()
                        } else {
                            LinearProgressIndicator(progress = { fraction })
                        }
                        Text(
                            if (chosen.indeterminate) "In progress" else "$pct% complete",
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
