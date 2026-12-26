package com.walker.walkerisland

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.service.notification.StatusBarNotification
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private val NAV_DISTANCE_REGEX =
    Regex("^\\s*([0-9][0-9.,]*\\s*(?:m|km|ft|mi|yd))\\b", RegexOption.IGNORE_CASE)

private fun navDirectionIcon(text: String): String? {
    val t = text.lowercase(Locale.getDefault())
    return when {
        "u-turn" in t || "uturn" in t -> "↩️"
        "turn left" in t || t.startsWith("left") -> "⬅️"
        "turn right" in t || t.startsWith("right") -> "➡️"
        "straight" in t || "continue" in t || "merge" in t -> "⬆️"
        else -> null
    }
}

private fun navDrawableToBitmap(drawable: Drawable, sizePx: Int = 96): Bitmap? = runCatching {
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    drawable.setBounds(0, 0, sizePx, sizePx)
    drawable.draw(canvas)
    bmp
}.getOrNull()

private fun navSmallIcon(context: Context, sbn: StatusBarNotification): Bitmap? {
    val drawable = runCatching { sbn.notification.getSmallIcon()?.loadDrawable(context) }
        .getOrNull() ?: return null
    return navDrawableToBitmap(drawable)
}

/** Turn-by-turn navigation from ongoing navigation notifications
 *  (Essentials navigation style). These are persistent notifications, so
 *  the notifications plugin hides them — this plugin is their island
 *  representation: direction/distance compact cell, full instruction in
 *  the expanded view. */
class NavigationPlugin(
    private val settings: IslandSettings,
    private val listenerProvider: () -> IslandNotificationListener?
) : IslandPlugin {
    override val id = "navigation"
    private var ctx: PluginContext? = null

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        ctx.scope.launch {
            while (true) {
                runCatching { publishScan() }.onFailure {
                    android.util.Log.e("WalkerIsland", "navigation scan failed", it)
                }
                delay(5_000L)
            }
        }
    }

    override fun onStop() {
        ctx = null
    }

    override fun refresh() {
        ctx?.scope?.launch {
            runCatching { publishScan() }.onFailure {
                android.util.Log.e("WalkerIsland", "navigation scan failed", it)
            }
        }
    }

    private fun publishScan() {
        val c = ctx ?: return
        if (!settings.showNavigation) {
            c.clear("navigation")
            return
        }
        val listener = listenerProvider() ?: run {
            c.clear("navigation")
            return
        }
        val active = runCatching { listener.activeNotifications?.toList() }
            .getOrNull().orEmpty()
        val chosen = active.firstOrNull {
            it.notification.category == Notification.CATEGORY_NAVIGATION
        } ?: active.firstOrNull {
            it.packageName in NAV_PACKAGES && it.isOngoing
        }
        if (chosen == null) {
            c.clear("navigation")
            return
        }
        val n = chosen.notification
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?.takeIf { it.isNotBlank() } ?: "Navigating"
        val text = (n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: n.extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        val combined = "$title $text"
        val distance = NAV_DISTANCE_REGEX.find(title)?.groupValues?.get(1)
            ?: NAV_DISTANCE_REGEX.find(text)?.groupValues?.get(1)
        val directionIcon = navDirectionIcon(combined)
        val iconBitmap = if (directionIcon == null) navSmallIcon(c.context, chosen) else null
        val appLabel = runCatching {
            val pm = c.context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(chosen.packageName, 0)).toString()
        }.getOrDefault(chosen.packageName)
        c.publish(
            IslandItem(
                key = "navigation",
                priority = IslandPriority.NOTIFICATION,
                compact = listOf(
                    CompactCell(
                        "navigation.cell",
                        iconBitmap = iconBitmap,
                        iconText = directionIcon
                            ?: if (iconBitmap == null) "🧭" else null,
                        text = distance
                    )
                ),
                line = LineContent(
                    iconBitmap = iconBitmap,
                    iconText = directionIcon
                        ?: if (iconBitmap == null) "🧭" else null,
                    start = title,
                    end = text.take(36)
                ),
                expanded = ExpandedContent {
                    Column {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        if (text.isNotBlank()) {
                            Text(
                                text,
                                color = Color(0xFFD6D6D6),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        Text(
                            "via $appLabel",
                            color = Color(0xFF888888),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                },
                sourcePackage = chosen.packageName
            )
        )
    }

    private companion object {
        val NAV_PACKAGES = setOf("com.google.android.apps.maps", "com.waze")
    }
}
