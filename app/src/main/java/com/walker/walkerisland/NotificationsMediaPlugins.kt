package com.walker.walkerisland

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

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

/** Embedded picture from a BigPicture-style notification (e.g. MMS photos), if the post carries one. */
@Suppress("DEPRECATION")
private fun notificationPictureBitmap(extras: Bundle): Bitmap? = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java)
    } else {
        extras.getParcelable<Bitmap>(Notification.EXTRA_PICTURE)
    }
}.getOrNull()

/** The message body of a notification, across big-text, normal text,
 *  inbox lines, and MessagingStyle messages. Blank means the notification
 *  has nothing to say beyond a title (or app name). */
@Suppress("DEPRECATION")
private fun notificationBodyText(extras: Bundle): String {
    for (key in listOf(Notification.EXTRA_BIG_TEXT, Notification.EXTRA_TEXT)) {
        val body = extras.getCharSequence(key)?.toString()?.trim()
        if (!body.isNullOrBlank()) return body
    }
    extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        ?.mapNotNull { it?.toString()?.trim() }
        ?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }
        ?.let { return it.joinToString("\n") }
    val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
    if (messages != null) {
        val texts = messages.mapNotNull {
            (it as? Bundle)?.getCharSequence("text")?.toString()?.trim()
        }.filter { it.isNotEmpty() }
        if (texts.isNotEmpty()) return texts.last()
    }
    return ""
}

/** A calendar the user can include/exclude from popup today-events. */
data class TodayCalendarOption(val id: Long, val name: String, val account: String?)

/** All calendars visible to the app (empty without READ_CALENDAR). */
fun loadTodayCalendars(context: Context): List<TodayCalendarOption> {
    if (androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.READ_CALENDAR
        ) != android.content.pm.PackageManager.PERMISSION_GRANTED
    ) return emptyList()
    return runCatching {
        val proj = arrayOf(
            android.provider.CalendarContract.Calendars._ID,
            android.provider.CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            android.provider.CalendarContract.Calendars.ACCOUNT_NAME
        )
        val out = mutableListOf<TodayCalendarOption>()
        context.contentResolver.query(
            android.provider.CalendarContract.Calendars.CONTENT_URI, proj, null, null,
            "${android.provider.CalendarContract.Calendars.CALENDAR_DISPLAY_NAME} ASC"
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1)?.takeIf { it.isNotBlank() } ?: "Calendar"
                out += TodayCalendarOption(
                    id = cursor.getLong(0),
                    name = name,
                    account = cursor.getString(2)
                )
            }
        }
        out
    }.getOrDefault(emptyList())
}

/** One upcoming calendar event for today. */
data class TodayEvent(val beginMs: Long, val title: String, val allDay: Boolean) {
    fun displayLabel(): String =
        if (allDay) "All day $title"
        else "${SimpleDateFormat("h:mm a", Locale.getDefault()).format(java.util.Date(beginMs))} $title"
}

private val OTP_REGEX = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")

/** First plausible one-time code in the texts (6-digit preferred). */
private fun extractOtpCode(vararg texts: String?): String? {
    val matches = texts.filterNotNull()
        .flatMap { OTP_REGEX.findAll(it).map { m -> m.groupValues[1] } }
    return matches.firstOrNull { it.length == 6 } ?: matches.firstOrNull()
}

/** Live media transport hooks for compact horizontal slide gestures. */
object MediaControlBus {
    @Volatile var hasMedia: Boolean = false
    @Volatile var skipNext: (() -> Unit)? = null
    @Volatile var skipPrevious: (() -> Unit)? = null
    fun reset() {
        hasMedia = false
        skipNext = null
        skipPrevious = null
    }
}

/** Today's upcoming calendar events (capsule popup + calendar island
 *  item): timed events starting from now, plus all-day events.
 *  Empty without the READ_CALENDAR grant; cached for 5 minutes. */
internal object TodayEvents {
    @Volatile private var cachedAtMs = 0L
    @Volatile private var cachedEvents: List<TodayEvent> = emptyList()
    @Volatile private var cachedSelection: String? = null

    fun upcomingTodayLines(context: Context): List<String> =
        upcomingTodayEvents(context).map { it.displayLabel() }

    fun upcomingTodayEvents(context: Context): List<TodayEvent> {
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.READ_CALENDAR
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return emptyList()
        // null selection = all calendars; signature also keys the cache,
        // so picker toggles apply to the next popup immediately.
        val selectedIds = IslandSettings(context).todayCalendarIds
        val selectionSig = selectedIds?.sorted()?.joinToString(",") ?: "ALL"
        val now = System.currentTimeMillis()
        if (cachedAtMs > 0 && cachedSelection == selectionSig &&
            now - cachedAtMs < 5 * 60_000L
        ) return cachedEvents
        val events = runCatching {
            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            val dayBegin = cal.timeInMillis
            cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
            val dayEnd = cal.timeInMillis
            val uri = android.provider.CalendarContract.Instances.CONTENT_URI.buildUpon()
                .appendPath(dayBegin.toString()).appendPath(dayEnd.toString()).build()
            val proj = arrayOf(
                android.provider.CalendarContract.Instances.TITLE,
                android.provider.CalendarContract.Instances.BEGIN,
                android.provider.CalendarContract.Instances.ALL_DAY,
                android.provider.CalendarContract.Instances.CALENDAR_ID
            )
            val out = mutableListOf<TodayEvent>()
            context.contentResolver.query(
                uri, proj, null, null,
                "${android.provider.CalendarContract.Instances.BEGIN} ASC"
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (selectedIds != null && cursor.getLong(3) !in selectedIds) continue
                    val title = cursor.getString(0)?.takeIf { it.isNotBlank() } ?: continue
                    val begin = cursor.getLong(1)
                    val allDay = cursor.getInt(2) != 0
                    if (!allDay && begin < now) continue // upcoming only
                    out += TodayEvent(beginMs = begin, title = title, allDay = allDay)
                }
            }
            out
        }.getOrDefault(emptyList())
        android.util.Log.d(
            "WalkerIsland",
            "capsule upcoming today events (calendars=$selectionSig): ${events.map { it.displayLabel() }}"
        )
        cachedEvents = events
        cachedSelection = selectionSig
        cachedAtMs = now
        return events
    }
}

/** Notifications onto the island: persistent/ongoing ones are hidden
 *  entirely (calls exempt); fresh non-ongoing posts pop in a lower
 *  capsule for a few seconds and disappear (capsule mode, default).
 *  With capsule mode off, the old behaviour applies: a permanent
 *  compact icon item, Line peek for high-importance posts, expanded
 *  shows full text with the notification's own action buttons (reply
 *  actions are skipped — RemoteInput needs a text field). */
class NotificationsPlugin(
    private val settings: IslandSettings,
    private val listenerProvider: () -> IslandNotificationListener?,
    private val onRepsChanged: (List<NotificationRep>) -> Unit = {},
    private val allListFocus: StateFlow<String?>,
    private val clearAllListFocus: () -> Unit
) : IslandPlugin {
    override val id = "notifications"
    private var ctx: PluginContext? = null
    private val knownKeys = mutableSetOf<String>()

    private data class GroupEntry(
        val sbnKey: String,
        val packageName: String,
        val appLabel: String,
        val title: String,
        val text: String,
        val timeMs: Long,
        val iconBitmap: Bitmap?,
        val pictureBitmap: Bitmap? = null,
        val actions: List<Notification.Action>,
        val replyAction: Notification.Action?,
        val otpCode: String?,
        val contentIntent: android.app.PendingIntent?,
        val isCall: Boolean,
        val isOngoing: Boolean,
        val imp: Int
    )

    private val groupEntries = mutableMapOf<String, MutableMap<String, GroupEntry>>()

    private fun groupKey(pkg: String) = "notif-group/$pkg"

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        refresh()
        ctx.scope.launch {
            while (true) {
                kotlinx.coroutines.delay(15_000L)
                runCatching { clearExpiredEntries() }
            }
        }
    }

    override fun onStop() {
        ctx = null
        onRepsChanged(emptyList())
        knownKeys.clear()
    }

    override fun refresh() {
        val c = ctx ?: return
        val listener = listenerProvider()
        if (listener == null || !settings.showNotifications) {
            for (k in knownKeys.toList()) c.clear("notif/$k")
            for (pkg in groupEntries.keys.toList()) c.clear(groupKey(pkg))
            groupEntries.clear()
            knownKeys.clear()
            syncNotifications(c)
            return
        }
        val active = runCatching { listener.activeNotifications?.toList() }.getOrNull().orEmpty()
        val activeKeys = active.map { it.key }.toSet()
        val affected = mutableSetOf<String>()
        for (k in knownKeys - activeKeys) {
            removeEntry(k)?.let { affected += it }
            c.clear("notif/$k")
        }
        affected.forEach { publishGroup(c, it) }
        knownKeys.clear()
        knownKeys += activeKeys
        active.forEach { publishOne(it, fromPosted = false) }
        syncNotifications(c)
    }

    fun onPosted(sbn: StatusBarNotification, rankingImportance: Int? = null) {
        publishOne(sbn, fromPosted = true, rankingImportance = rankingImportance)
    }

    fun onRemoved(sbnKey: String) {
        knownKeys.remove(sbnKey)
        val c = ctx
        val pkg = removeEntry(sbnKey)
        if (c != null && pkg != null) {
            publishGroup(c, pkg)
        } else {
            c?.clear("notif/$sbnKey")
        }
        IslandServices.coordinator?.dismissNotificationCapsule(sbnKey)
    }

    private fun clearExpiredEntries() {
        val c = ctx ?: return
        val minutes = settings.notifAutoClearMinutes
        if (minutes <= 0) return
        val cutoff = System.currentTimeMillis() - minutes * 60_000L
        val affected = mutableSetOf<String>()
        for ((pkg, byKey) in groupEntries) {
            val expired = byKey.values
                .filter { !it.isCall && !it.isOngoing && it.timeMs < cutoff }
                .map { it.sbnKey }
            expired.forEach { byKey.remove(it); knownKeys.remove(it) }
            if (expired.isNotEmpty()) affected += pkg
        }
        affected.forEach { publishGroup(c, it) }
    }

    private fun removeEntry(c: PluginContext, pkg: String, sbnKey: String) {
        groupEntries[pkg]?.remove(sbnKey)
        c.clear("notif/$sbnKey")
        publishGroup(c, pkg)
    }

    private fun removeEntry(sbnKey: String): String? {
        val pkg = groupEntries.entries.firstOrNull { sbnKey in it.value }?.key ?: return null
        groupEntries[pkg]?.remove(sbnKey)
        return pkg
    }

    private fun cancelEntry(c: PluginContext, pkg: String, sbnKey: String) {
        runCatching { listenerProvider()?.cancelNotification(sbnKey) }
        removeEntry(sbnKey)
        c.clear("notif/$sbnKey")
        publishGroup(c, pkg)
    }

    private fun copyCodeText(context: Context, code: String?) {
        if (code == null) return
        runCatching {
            val cm = context.getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("Verification code", code))
        }
    }

    private fun publishSingle(c: PluginContext, entry: GroupEntry, peek: Boolean) {
        val itemKey = "notif/${entry.sbnKey}"
        c.publish(
            IslandItem(
                key = itemKey,
                priority = if (entry.isCall) IslandPriority.CALL else IslandPriority.NOTIFICATION,
                compact = listOf(
                    CompactCell("$itemKey.cell", iconBitmap = entry.iconBitmap,
                        iconText = if (entry.iconBitmap == null) "🔔" else null)
                ),
                line = LineContent(
                    iconBitmap = entry.iconBitmap,
                    iconText = if (entry.iconBitmap == null) "🔔" else null,
                    start = entry.title,
                    end = entry.text.take(36)
                ),
                expanded = ExpandedContent {
                    NotificationExpanded(
                        appLabel = entry.appLabel,
                        title = entry.title,
                        text = entry.text,
                        timeMs = entry.timeMs,
                        picture = entry.pictureBitmap,
                        otpCode = entry.otpCode,
                        onCopyCode = { copyCodeText(c.context, entry.otpCode) },
                        actions = entry.actions.map { it.title?.toString() to it },
                        replyAction = if (settings.showReply) entry.replyAction else null,
                        onOpen = { runCatching { entry.contentIntent?.send() } },
                        onDismiss = { cancelEntry(c, entry.packageName, entry.sbnKey) }
                    )
                },
                onOpen = { runCatching { entry.contentIntent?.send() } },
                dismissible = !entry.isOngoing,
                onDismiss = {
                    runCatching { listenerProvider()?.cancelNotification(entry.sbnKey) }
                },
                peekOnPublish = peek && entry.imp >= android.app.NotificationManager.IMPORTANCE_HIGH && !entry.isCall,
                sourcePackage = entry.packageName
            )
        )
    }

    private fun publishGroup(c: PluginContext, pkg: String, justPostedKey: String? = null) {
        val entries = groupEntries[pkg]?.values?.sortedBy { it.timeMs }.orEmpty()
        if (entries.isEmpty()) {
            c.clear(groupKey(pkg))
            syncNotifications(c)
            return
        }
        val primary = entries.last()
        if (settings.notificationCapsule) {
            // Capsule mode: regular notifications never become permanent
            // compact items (they pop in the capsule instead), but they
            // stay tracked for the all-notifications list / overflow /
            // side stack. Calls still publish as singles.
            c.clear(groupKey(pkg))
            entries.forEach { c.clear("notif/${it.sbnKey}") }
            entries.filter { it.isCall }.forEach {
                publishSingle(c, it, peek = it.sbnKey == justPostedKey)
            }
            syncNotifications(c)
            return
        }
        if (!settings.groupNotifications || entries.size == 1) {
            c.clear(groupKey(pkg))
            entries.forEach { publishSingle(c, it, peek = it.sbnKey == justPostedKey) }
            syncNotifications(c)
            return
        }
        entries.forEach { c.clear("notif/${it.sbnKey}") }
        c.publish(
            IslandItem(
                key = groupKey(pkg),
                priority = if (entries.any { it.isCall }) IslandPriority.CALL else IslandPriority.NOTIFICATION,
                compact = listOf(
                    CompactCell("${groupKey(pkg)}.cell", iconBitmap = primary.iconBitmap,
                        iconText = if (primary.iconBitmap == null) "🔔" else null,
                        text = "${entries.size}")
                ),
                line = LineContent(
                    iconBitmap = primary.iconBitmap,
                    iconText = if (primary.iconBitmap == null) "🔔" else null,
                    start = primary.title,
                    end = "${entries.size} notifications"
                ),
                expanded = ExpandedContent {
                    Column {
                        Text(
                            "${primary.appLabel} · ${entries.size} notifications",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF9E9E9E)
                        )
                        val shown = entries.takeLast(4)
                        if (entries.size > shown.size) {
                            Text(
                                "+${entries.size - shown.size} earlier",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF888888)
                            )
                        }
                        shown.forEachIndexed { index, entry ->
                            NotificationExpanded(
                                appLabel = if (index == 0) entry.appLabel else "",
                                title = entry.title,
                                text = entry.text,
                                timeMs = entry.timeMs,
                                picture = entry.pictureBitmap,
                                otpCode = entry.otpCode,
                                onCopyCode = { copyCodeText(c.context, entry.otpCode) },
                                actions = entry.actions.map { it.title?.toString() to it },
                                replyAction = if (settings.showReply) entry.replyAction else null,
                                onOpen = { runCatching { entry.contentIntent?.send() } },
                                onDismiss = { cancelEntry(c, pkg, entry.sbnKey) }
                            )
                        }
                    }
                },
                onOpen = { runCatching { primary.contentIntent?.send() } },
                dismissible = !primary.isOngoing,
                onDismiss = {
                    runCatching { listenerProvider()?.cancelNotification(primary.sbnKey) }
                },
                peekOnPublish = primary.sbnKey == justPostedKey &&
                    primary.imp >= android.app.NotificationManager.IMPORTANCE_HIGH && !primary.isCall,
                sourcePackage = pkg
            )
        )
        syncNotifications(c)
    }

    private fun isCallMini(sbn: StatusBarNotification): Boolean =
        sbn.notification.category == Notification.CATEGORY_CALL ||
            sbn.packageName.contains("dialer", ignoreCase = true) ||
            sbn.packageName.contains("telecom", ignoreCase = true)

    private fun publishOne(
        sbn: StatusBarNotification,
        fromPosted: Boolean,
        rankingImportance: Int? = null
    ) {
        val c = ctx ?: return
        val n = sbn.notification
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        // System notices (pkg=android, e.g. "Walker Island is displaying
        // over other apps") are ongoing and would squat a compact slot
        // forever; never mirror them.
        if (sbn.packageName == "android") return
        val itemKey = "notif/${sbn.key}"
        knownKeys += sbn.key
        if (sbn.packageName in settings.mutedPackages) {
            removeEntry(c, sbn.packageName, sbn.key)
            return
        }
        if (settings.notifAutoClearMinutes > 0 && !isCallMini(sbn) && !sbn.isOngoing &&
            sbn.postTime < System.currentTimeMillis() - settings.notifAutoClearMinutes * 60_000L
        ) {
            removeEntry(c, sbn.packageName, sbn.key)
            return
        }
        if (!settings.showNotifications) {
            removeEntry(c, sbn.packageName, sbn.key)
            return
        }
        val isCall = n.category == Notification.CATEGORY_CALL ||
            sbn.packageName.contains("dialer", ignoreCase = true) ||
            sbn.packageName.contains("telecom", ignoreCase = true)
        // Persistent/ongoing notifications (foreground services, sync,
        // charging, media playback, ...) would squat the compact slot
        // forever — hide them entirely. Calls stay: they're live.
        val persistent = !isCall && (sbn.isOngoing ||
            (n.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        if (persistent && settings.hidePersistentNotifications) {
            removeEntry(c, sbn.packageName, sbn.key)
            return
        }
        val extras = n.extras
        val appLabel = runCatching {
            val pm = c.context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName)
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?.takeIf { it.isNotBlank() } ?: appLabel
        val text = notificationBodyText(extras)
        // Notifications with no message body are just noise — e.g. buz's
        // custom-view foreground notification has null title/text and only
        // shows the app name. Calls are exempt (caller name is the point).
        if (text.isBlank() && !isCall) {
            removeEntry(c, sbn.packageName, sbn.key)
            IslandServices.coordinator?.dismissNotificationCapsule(sbn.key)
            android.util.Log.d("WalkerIsland", "suppressed contentless notification from ${sbn.packageName}")
            return
        }
        // Ranking importance (listener-provided) wins; the channel lookup
        // below only knows our own app's channels and reads 0 otherwise.
        val imp = rankingImportance ?: runCatching {
            (c.context.getSystemService(android.app.NotificationManager::class.java)
                ?.getNotificationChannel(n.channelId)?.importance ?: 0)
        }.getOrDefault(0)
        val iconBitmap = notificationIconBitmap(c.context, sbn)
        val pictureBitmap = notificationPictureBitmap(extras)
        val allActions = n.actions?.toList().orEmpty()
        val replyAction = allActions.firstOrNull { !it.remoteInputs.isNullOrEmpty() }
        val actions = allActions.filter { it.remoteInputs.isNullOrEmpty() }.take(3)
        val otpCode = extractOtpCode(title, text)
        val copyOtp: () -> Unit = {
            if (otpCode != null) {
                runCatching {
                    val cm = c.context.getSystemService(android.content.ClipboardManager::class.java)
                    cm?.setPrimaryClip(
                        android.content.ClipData.newPlainText("Verification code", otpCode)
                    )
                    android.util.Log.d("WalkerIsland", "OTP copied to clipboard")
                }
            }
        }
        val entry = GroupEntry(
            sbnKey = sbn.key,
            packageName = sbn.packageName,
            appLabel = appLabel,
            title = title,
            text = text,
            timeMs = sbn.postTime,
            iconBitmap = iconBitmap,
            pictureBitmap = pictureBitmap,
            actions = actions,
            replyAction = replyAction,
            otpCode = otpCode,
            contentIntent = n.contentIntent,
            isCall = isCall,
            isOngoing = sbn.isOngoing,
            imp = imp
        )
        val byKey = groupEntries.getOrPut(sbn.packageName) { mutableMapOf() }
        byKey[sbn.key] = entry
        while (byKey.size > 8) byKey.remove(byKey.keys.first())
        if (settings.notificationCapsule && !isCall) {
            // Tracked for the all-list/overflow/side stack, but no
            // permanent compact item: fresh posts pop in the capsule
            // instead (pre-existing ones don't capsule on refresh).
            publishGroup(c, sbn.packageName)
            if (fromPosted && imp >= android.app.NotificationManager.IMPORTANCE_DEFAULT) {
                IslandServices.coordinator?.showNotificationCapsule(
                    CapsuleNotification(
                        key = sbn.key,
                        iconBitmap = iconBitmap,
                        iconText = if (iconBitmap == null) "🔔" else null,
                        title = title,
                        text = text,
                        todayEvents = TodayEvents.upcomingTodayLines(c.context),
                        otpCode = otpCode,
                        onTap = {
                            if (otpCode != null) copyOtp()
                            else runCatching { n.contentIntent?.send() }
                        }
                    )
                )
            }
            return
        }
        publishGroup(c, sbn.packageName, justPostedKey = if (fromPosted) sbn.key else null)
    }

    /** Rebuilds the overflow/side-stack representations and the
     *  synthetic all-notifications item from the tracked entries.
     *  Called at every publishGroup exit (and on refresh clears) so
     *  the representations always match what is actually tracked.
     *  In capsule mode regular notifications are tracked here without
     *  ever becoming compact items. */
    private fun syncNotifications(c: PluginContext) {
        val reps = mutableListOf<NotificationRep>()
        fun fullKey(local: String) = "$id/$local"
        // Persistent/ongoing notifications never appear in the overflow
        // count, side stack or all-notifications list (calls exempt, as
        // elsewhere) -- they can't be dismissed, so listing them is noise.
        // (The pill's own compact items still follow the Hide-persistent
        // setting; with it on, such entries aren't tracked at all.)
        val visibleByPkg = groupEntries.mapValues { (_, byKey) ->
            byKey.values.filter { !it.isOngoing || it.isCall }
        }
        for ((pkg, visible) in visibleByPkg) {
            if (visible.isEmpty()) continue
            val sorted = visible.sortedBy { it.timeMs }
            val primary = sorted.last()
            if (settings.notificationCapsule ||
                !settings.groupNotifications || sorted.size == 1
            ) {
                // No published group item in these modes: each entry is
                // its own representation (a published single, or tracked
                // only in capsule mode).
                sorted.forEach { entry ->
                    reps += NotificationRep(
                        itemKey = fullKey("notif/${entry.sbnKey}"),
                        primarySbnKey = entry.sbnKey,
                        count = 1,
                        iconBitmap = entry.iconBitmap,
                        timeMs = entry.timeMs
                    )
                }
            } else {
                reps += NotificationRep(
                    itemKey = fullKey(groupKey(pkg)),
                    primarySbnKey = primary.sbnKey,
                    count = sorted.size,
                    iconBitmap = primary.iconBitmap,
                    timeMs = primary.timeMs
                )
            }
        }
        onRepsChanged(reps)
        val all = visibleByPkg.values.flatten()
        if (all.isEmpty()) {
            c.clear("notif/all")
            return
        }
        val newestFirst = all.sortedByDescending { it.timeMs }
        c.publish(
            IslandItem(
                key = "notif/all",
                // Below every real priority: the all-list must never be
                // picked as the top/focused item while real items exist.
                // Its compact list is empty, so it never takes a pill slot.
                priority = 90,
                compact = emptyList(),
                line = LineContent(
                    iconText = "🔔",
                    start = "All notifications",
                    end = "${all.size} active"
                ),
                expanded = ExpandedContent {
                    AllNotificationsExpanded(newestFirst)
                },
                dismissible = false
            )
        )
    }

    /** Expanded "all notifications" list: every tracked (not dismissed,
     *  not muted) notification, newest first; tapping a row expands it
     *  inline with the full notification card. */
    @Composable
    private fun AllNotificationsExpanded(entries: List<GroupEntry>) {
        var expandedKey by remember { mutableStateOf<String?>(null) }
        val focus by allListFocus.collectAsState()
        val listState = rememberLazyListState()
        LaunchedEffect(focus) {
            if (focus != null) {
                expandedKey = focus
                clearAllListFocus()
            }
        }
        LaunchedEffect(expandedKey) {
            val idx = entries.indexOfFirst { it.sbnKey == expandedKey }
            if (idx >= 0) listState.scrollToItem(idx)
        }
        Column {
            Text(
                "All notifications · ${entries.size} active",
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF9E9E9E)
            )
            Spacer(Modifier.height(6.dp))
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp)
            ) {
                items(entries, key = { it.sbnKey }) { entry ->
                    val expanded = entry.sbnKey == expandedKey
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    expandedKey = if (expanded) null else entry.sbnKey
                                }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (entry.iconBitmap != null) {
                                Image(
                                    entry.iconBitmap.asImageBitmap(),
                                    contentDescription = null,
                                    modifier = Modifier.size(24.dp)
                                )
                            } else {
                                Text(
                                    "🔔",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.White
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    entry.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    entry.appLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF888888),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                if (expanded) "▾" else "▸",
                                color = Color(0xFF888888)
                            )
                        }
                        if (!expanded && entry.text.isNotBlank()) {
                            Text(
                                entry.text,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFFD6D6D6),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 38.dp, bottom = 6.dp)
                            )
                        }
                        if (expanded) {
                            NotificationExpanded(
                                appLabel = entry.appLabel,
                                title = entry.title,
                                text = entry.text,
                                timeMs = entry.timeMs,
                                picture = entry.pictureBitmap,
                                otpCode = entry.otpCode,
                                onCopyCode = {
                                    ctx?.let { copyCodeText(it.context, entry.otpCode) }
                                },
                                actions = entry.actions.map { it.title?.toString() to it },
                                replyAction = if (settings.showReply) entry.replyAction else null,
                                onOpen = { runCatching { entry.contentIntent?.send() } },
                                onDismiss = {
                                    ctx?.let { cancelEntry(it, entry.packageName, entry.sbnKey) }
                                }
                            )
                        }
                    }
                }
            }
        }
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
    onDismiss: () -> Unit,
    replyAction: Notification.Action? = null,
    picture: Bitmap? = null,
    otpCode: String? = null,
    onCopyCode: () -> Unit = {}
) {
    Column {
        if (appLabel.isNotBlank()) {
            Text(
                appLabel.uppercase(Locale.getDefault()),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF9E9E9E)
            )
        }
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = Color.White
        )
        if (picture != null) {
            Spacer(Modifier.height(6.dp))
            Image(
                picture.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp)
                    .clip(RoundedCornerShape(10.dp))
            )
            Spacer(Modifier.height(6.dp))
        }
        if (text.isNotBlank()) {
            Text(text, style = MaterialTheme.typography.bodyMedium, color = Color(0xFFD6D6D6))
        }
        Text(
            SimpleDateFormat("h:mm a", Locale.getDefault()).format(java.util.Date(timeMs)),
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF888888)
        )
        Spacer(Modifier.height(8.dp))
        val remoteInput = replyAction?.remoteInputs?.firstOrNull()
        if (remoteInput != null && replyAction != null) {
            val replyContext = LocalContext.current
            var replyText by remember(remoteInput.resultKey, replyAction.title) { mutableStateOf("") }
            if (!remoteInput.choices.isNullOrEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    remoteInput.choices.forEach { choice ->
                        TextButton(onClick = { replyText = choice.toString() }) { Text(choice.toString()) }
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = replyText,
                    onValueChange = { replyText = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(remoteInput.label?.toString() ?: "Reply") },
                    singleLine = true,
                    maxLines = 1
                )
                Spacer(Modifier.width(8.dp))
                TextButton(
                    enabled = replyText.isNotBlank(),
                    onClick = {
                        if (sendReply(replyContext, replyAction, replyText)) replyText = ""
                    }
                ) { Text("Send") }
            }
            Spacer(Modifier.height(8.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onOpen) { Text("Open") }
            actions.forEach { (label, action) ->
                if (!label.isNullOrBlank()) {
                    TextButton(onClick = {
                        runCatching { action.actionIntent?.send() }
                    }) { Text(label) }
                }
            }
            if (otpCode != null) {
                TextButton(onClick = onCopyCode) { Text("Copy code") }
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("Dismiss") }
        }
    }
}

/** Sends [text] through a notification's inline-reply action, filling the RemoteInput results into its intent. */
private fun sendReply(context: Context, action: Notification.Action, text: String): Boolean {
    val input = action.remoteInputs?.firstOrNull() ?: return false
    val pendingIntent = action.actionIntent ?: return false
    val results = Bundle().apply { putCharSequence(input.resultKey, text) }
    return runCatching {
        // Fill-in intent: the system merges these results into the reply action's base intent on delivery.
        val fillIn = Intent().also { RemoteInput.addResultsToIntent(arrayOf(input), it, results) }
        pendingIntent.send(context, 0, fillIn)
        true
    }.getOrDefault(false)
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
    private var lyricsFetchedFor: String? = null
    private var lyricsLines: List<LyricLine> = emptyList()

    private data class LyricLine(val timeMs: Long, val text: String)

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
        MediaControlBus.reset()
        ctx = null
    }

    override fun refresh() {
        val c = ctx ?: return
        if (!settings.showMedia) {
            c.clear("media")
            MediaControlBus.reset()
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
            MediaControlBus.reset()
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
        val positionMs = active.playbackState?.position ?: 0L
        maybeFetchLyrics(c, title, artist)
        // Slide gestures treat only *playing* media as live (a paused
        // session shouldn't swallow volume slides as track skips).
        MediaControlBus.hasMedia = playing
        MediaControlBus.skipNext = { runCatching { controls.skipToNext() } }
        MediaControlBus.skipPrevious = { runCatching { controls.skipToPrevious() } }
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
                            var artworkExpanded by remember { mutableStateOf(false) }
                            Image(
                                artwork.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.size(if (artworkExpanded) 200.dp else 72.dp)
                                    .clickable { artworkExpanded = !artworkExpanded }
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
                        if (lyricsLines.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            val currentLine = lyricsLines.indexOfLast { it.timeMs <= positionMs }.coerceAtLeast(0)
                            val from = (currentLine - 2).coerceAtLeast(0)
                            lyricsLines.subList(from, minOf(lyricsLines.size, from + 6))
                                .forEachIndexed { offset, line ->
                                    val isCurrent = from + offset == currentLine
                                    Text(
                                        text = line.text,
                                        style = if (isCurrent) {
                                            MaterialTheme.typography.bodyMedium
                                        } else {
                                            MaterialTheme.typography.bodySmall
                                        },
                                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isCurrent) Color.White else Color(0xFFB0B0B0),
                                        maxLines = 1,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                    )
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

    private fun maybeFetchLyrics(c: PluginContext, title: String, artist: String) {
        val trackKey = "$title|$artist"
        if (trackKey == lyricsFetchedFor || title.isBlank()) return
        lyricsFetchedFor = trackKey
        lyricsLines = emptyList()
        c.scope.launch(Dispatchers.IO) {
            val lines = fetchLyrics(title, artist)
            if (lines.isNotEmpty() && lyricsFetchedFor == trackKey) {
                lyricsLines = lines
                refresh()
            }
        }
    }

    private fun fetchLyrics(title: String, artist: String): List<LyricLine> = runCatching {
        val query = listOf("track_name" to title, "artist_name" to artist)
            .joinToString("&") { (k, v) -> "$k=${android.net.Uri.encode(v)}" }
        val conn = (URL("https://lrclib.net/api/get?$query").openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", "WalkerIsland/1.35")
        }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        val root = JSONObject(body)
        val synced = root.optString("syncedLyrics")
        if (synced.isNotBlank()) {
            val parsed = synced.lines().mapNotNull { line ->
                val m = Regex("^\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?\\]\\s*(.*)$").find(line.trim())
                    ?: return@mapNotNull null
                val text = m.groupValues[4]
                if (text.isBlank()) return@mapNotNull null
                val mins = m.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                val secs = m.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                val fracMs = m.groupValues[3].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                LyricLine(mins * 60_000L + secs * 1000L + fracMs, text)
            }
            if (parsed.isNotEmpty()) return@runCatching parsed.take(80)
        }
        root.optString("plainLyrics").lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .take(8)
            .mapIndexed { index, line -> LyricLine(index * 4_000L, line) }
    }.getOrDefault(emptyList())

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
