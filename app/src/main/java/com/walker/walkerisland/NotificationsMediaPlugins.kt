package com.walker.walkerisland

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Locale

private fun drawableToBitmap(drawable: Drawable, sizePx: Int = 96): Bitmap? = runCatching {
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    drawable.setBounds(0, 0, sizePx, sizePx)
    drawable.draw(canvas)
    bmp
}.getOrNull()

private fun notificationIconBitmap(context: Context, sbn: StatusBarNotification): Bitmap? {
    val drawable = runCatching { sbn.notification.getSmallIcon()?.loadDrawable(context) }.getOrNull()
        ?: return null
    return drawableToBitmap(drawable)
}

/** Mirrors active notifications onto the island: compact icon+app,
 *  line = title/text peek for important ones, expanded shows the full
 *  text with the notification's own action buttons (call answer/end,
 *  reply actions are skipped — RemoteInput needs a text field). */
class NotificationsPlugin(
    private val settings: IslandSettings,
    private val listenerProvider: () -> IslandNotificationListener?
) : IslandPlugin {
    override val id = "notifications"
    private var ctx: PluginContext? = null
    private val knownKeys = mutableSetOf<String>()

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        refresh()
    }

    override fun onStop() {
        ctx = null
        knownKeys.clear()
    }

    override fun refresh() {
        val c = ctx ?: return
        val listener = listenerProvider()
        if (listener == null || !settings.showNotifications) {
            for (k in knownKeys.toList()) c.clear("notif/$k")
            knownKeys.clear()
            return
        }
        val active = runCatching { listener.activeNotifications?.toList() }.getOrNull().orEmpty()
        val activeKeys = active.map { it.key }.toSet()
        for (k in knownKeys - activeKeys) {
            c.clear("notif/$k")
        }
        knownKeys.clear()
        knownKeys += activeKeys
        active.forEach { publishOne(it) }
    }

    fun onPosted(sbn: StatusBarNotification) {
        publishOne(sbn)
    }

    fun onRemoved(sbnKey: String) {
        knownKeys.remove(sbnKey)
        ctx?.clear("notif/$sbnKey")
    }

    private fun publishOne(sbn: StatusBarNotification) {
        val c = ctx ?: return
        val n = sbn.notification
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        // System notices (pkg=android, e.g. "Walker Island is displaying
        // over other apps") are ongoing and would squat a compact slot
        // forever; never mirror them.
        if (sbn.packageName == "android") return
        if (!settings.showNotifications) {
            c.clear("notif/${sbn.key}")
            return
        }
        knownKeys += sbn.key
        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?.takeIf { it.isNotBlank() } ?: sbn.packageName
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        val appLabel = runCatching {
            val pm = c.context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName)
        val isCall = n.category == Notification.CATEGORY_CALL ||
            sbn.packageName.contains("dialer", ignoreCase = true) ||
            sbn.packageName.contains("telecom", ignoreCase = true)
        val imp = runCatching {
            (c.context.getSystemService(android.app.NotificationManager::class.java)
                ?.getNotificationChannel(n.channelId)?.importance ?: 0)
        }.getOrDefault(0)
        val iconBitmap = notificationIconBitmap(c.context, sbn)
        val actions = n.actions?.toList().orEmpty()
            .filter { it.remoteInputs.isNullOrEmpty() }
            .take(3)
        val itemKey = "notif/${sbn.key}"
        c.publish(
            IslandItem(
                key = itemKey,
                priority = if (isCall) IslandPriority.CALL else IslandPriority.NOTIFICATION,
                // Icon-only compact cell: a text cell here hogged the width
                // budget and squeezed weather/Wi-Fi out of compact (and a
                // post-time value cell earlier read as a second clock).
                // Full title/text show in the Line peek and expanded view.
                compact = listOf(
                    CompactCell("$itemKey.cell", iconBitmap = iconBitmap,
                        iconText = if (iconBitmap == null) "🔔" else null)
                ),
                line = LineContent(
                    iconBitmap = iconBitmap,
                    iconText = if (iconBitmap == null) "🔔" else null,
                    start = title,
                    end = text.take(36)
                ),
                expanded = ExpandedContent {
                    NotificationExpanded(
                        appLabel = appLabel,
                        title = title,
                        text = text,
                        timeMs = sbn.postTime,
                        actions = actions.map { it.title?.toString() to it },
                        onOpen = {
                            runCatching { n.contentIntent?.send() }
                        },
                        onDismiss = {
                            runCatching { listenerProvider()?.cancelNotification(sbn.key) }
                            c.clear(itemKey)
                        }
                    )
                },
                onOpen = {
                    runCatching { n.contentIntent?.send() }
                },
                dismissible = !sbn.isOngoing,
                onDismiss = {
                    runCatching { listenerProvider()?.cancelNotification(sbn.key) }
                },
                peekOnPublish = imp >= android.app.NotificationManager.IMPORTANCE_HIGH && !isCall,
                sourcePackage = sbn.packageName
            )
        )
    }
}

@Composable
private fun NotificationExpanded(
    appLabel: String,
    title: String,
    text: String,
    timeMs: Long,
    actions: List<Pair<String?, Notification.Action>>,
    onOpen: () -> Unit,
    onDismiss: () -> Unit
) {
    Column {
        Text(
            appLabel.uppercase(Locale.getDefault()),
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFF9E9E9E)
        )
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = Color.White
        )
        if (text.isNotBlank()) {
            Text(text, style = MaterialTheme.typography.bodyMedium, color = Color(0xFFD6D6D6))
        }
        Text(
            SimpleDateFormat("h:mm a", Locale.getDefault()).format(java.util.Date(timeMs)),
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF888888)
        )
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onOpen) { Text("Open") }
            actions.forEach { (label, action) ->
                if (!label.isNullOrBlank()) {
                    TextButton(onClick = {
                        runCatching { action.actionIntent?.send() }
                    }) { Text(label) }
                }
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("Dismiss") }
        }
    }
}

/** Now-playing media session: artwork/title compact, line peek, expanded
 *  transport controls. */
class MediaPlugin(
    private val settings: IslandSettings,
    private val listenerProvider: () -> IslandNotificationListener?
) : IslandPlugin {
    override val id = "media"
    private var ctx: PluginContext? = null
    private var registered = false
    private var controller: MediaController? = null

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener {
        refresh()
    }
    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = refresh()
        override fun onMetadataChanged(metadata: android.media.MediaMetadata?) = refresh()
    }

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        refresh()
    }

    override fun onStop() {
        unregisterSessions()
        controller?.unregisterCallback(controllerCallback)
        controller = null
        ctx = null
    }

    override fun refresh() {
        val c = ctx ?: return
        if (!settings.showMedia) {
            c.clear("media")
            return
        }
        val listener = listenerProvider()
        if (listener != null && !registered) registerSessions(listener)
        val sessions = activeSessions()
        val active = sessions.firstOrNull {
            val st = it.playbackState?.state
            st != null && st != PlaybackState.STATE_STOPPED && st != PlaybackState.STATE_NONE
        } ?: sessions.firstOrNull()
        if (active == null) {
            c.clear("media")
            return
        }
        if (controller !== active) {
            controller?.unregisterCallback(controllerCallback)
            controller = active
            runCatching { active.registerCallback(controllerCallback) }
        }
        val meta = active.metadata
        val title = meta?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)
            ?: meta?.getString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: "Now playing"
        val artist = meta?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        val artwork = meta?.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART)
        val state = active.playbackState?.state
        val playing = state == PlaybackState.STATE_PLAYING
        val pkg = active.packageName
        val controls = active.transportControls
        c.publish(
            IslandItem(
                key = "media",
                priority = IslandPriority.MEDIA,
                compact = listOf(
                    CompactCell("media.cell", iconBitmap = artwork,
                        iconText = if (artwork == null) "🎵" else null)
                ),
                line = LineContent(
                    iconBitmap = artwork,
                    iconText = if (artwork == null) "🎵" else null,
                    start = title,
                    end = artist
                ),
                expanded = ExpandedContent {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (artwork != null) {
                            Image(
                                artwork.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.size(72.dp)
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                        Text(title, style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold, color = Color.White,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (artist.isNotBlank()) {
                            Text(artist, style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFFB0B0B0), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { runCatching { controls.skipToPrevious() } }) {
                                Text("⏮", fontSize = androidx.compose.ui.unit.TextUnit(20f, androidx.compose.ui.unit.TextUnitType.Sp))
                            }
                            Spacer(Modifier.width(12.dp))
                            TextButton(onClick = {
                                runCatching { if (playing) controls.pause() else controls.play() }
                            }) {
                                Text(if (playing) "⏸" else "▶", fontSize = androidx.compose.ui.unit.TextUnit(24f, androidx.compose.ui.unit.TextUnitType.Sp))
                            }
                            Spacer(Modifier.width(12.dp))
                            TextButton(onClick = { runCatching { controls.skipToNext() } }) {
                                Text("⏭", fontSize = androidx.compose.ui.unit.TextUnit(20f, androidx.compose.ui.unit.TextUnitType.Sp))
                            }
                        }
                    }
                },
                onOpen = {
                    runCatching {
                        val intent = c.context.packageManager.getLaunchIntentForPackage(pkg)
                            ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (intent != null) c.context.startActivity(intent)
                    }
                },
                sourcePackage = pkg
            )
        )
    }

    private fun activeSessions(): List<MediaController> {
        val c = ctx ?: return emptyList()
        val listener = listenerProvider() ?: return emptyList()
        val manager = c.context.getSystemService(MediaSessionManager::class.java) ?: return emptyList()
        return runCatching {
            manager.getActiveSessions(ComponentName(c.context, listener.javaClass))
        }.getOrDefault(emptyList())
    }

    private fun registerSessions(listener: IslandNotificationListener) {
        val c = ctx ?: return
        val manager = c.context.getSystemService(MediaSessionManager::class.java) ?: return
        runCatching {
            manager.addOnActiveSessionsChangedListener(
                sessionsListener,
                ComponentName(c.context, listener.javaClass),
                Handler(Looper.getMainLooper())
            )
            registered = true
        }
    }

    private fun unregisterSessions() {
        val c = ctx ?: return
        if (!registered) return
        val manager = c.context.getSystemService(MediaSessionManager::class.java) ?: return
        runCatching { manager.removeOnActiveSessionsChangedListener(sessionsListener) }
        registered = false
    }
}
