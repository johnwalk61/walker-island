package com.walker.walkerisland

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.launch

/** Silent / vibrate / Do-not-disturb state (Essentials sound-mode style):
 *  publishes only while the ringer is non-normal or a DND filter is on,
 *  so normal sound stays invisible. */
class SoundModePlugin(private val settings: IslandSettings) : IslandPlugin {
    override val id = "soundmode"
    private var ctx: PluginContext? = null
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            ctx?.scope?.launch { publish() }
        }
    }

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        runCatching {
            val filter = IntentFilter().apply {
                addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
                addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
                addAction(NotificationManager.ACTION_NOTIFICATION_POLICY_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.context.registerReceiver(receiver, filter)
            }
            registered = true
        }
        publish()
    }

    override fun onStop() {
        if (registered) runCatching { ctx?.context?.unregisterReceiver(receiver) }
        registered = false
        ctx = null
    }

    override fun refresh() = publish()

    private fun publish() {
        val c = ctx ?: return
        if (!settings.showSoundMode) {
            c.clear("soundmode")
            return
        }
        val audio = c.context.getSystemService(AudioManager::class.java)
        val nm = c.context.getSystemService(NotificationManager::class.java)
        val ringer = runCatching { audio?.ringerMode }.getOrNull()
            ?: AudioManager.RINGER_MODE_NORMAL
        val filter = runCatching { nm?.currentInterruptionFilter }.getOrNull()
            ?: NotificationManager.INTERRUPTION_FILTER_ALL
        val dnd = filter != NotificationManager.INTERRUPTION_FILTER_ALL
        if (ringer == AudioManager.RINGER_MODE_NORMAL && !dnd) {
            c.clear("soundmode")
            return
        }
        val icon: String
        val modeName: String
        when {
            dnd -> {
                icon = "🔕"; modeName = "Do not disturb"
            }
            ringer == AudioManager.RINGER_MODE_VIBRATE -> {
                icon = "📳"; modeName = "Vibrate"
            }
            ringer == AudioManager.RINGER_MODE_SILENT -> {
                icon = "🔇"; modeName = "Silent"
            }
            else -> {
                c.clear("soundmode")
                return
            }
        }
        val filterName = when (filter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "All notifications"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "Priority only"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "No interruptions"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "Alarms only"
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN -> "Unknown"
            else -> "Custom"
        }
        val ringerName = when (ringer) {
            AudioManager.RINGER_MODE_NORMAL -> "Normal"
            AudioManager.RINGER_MODE_VIBRATE -> "Vibrate"
            AudioManager.RINGER_MODE_SILENT -> "Silent"
            else -> "Unknown"
        }
        c.publish(
            IslandItem(
                key = "soundmode",
                priority = IslandPriority.CONNECTIVITY,
                compact = listOf(CompactCell("soundmode.cell", iconText = icon)),
                line = LineContent(iconText = icon, start = modeName, end = filterName),
                expanded = ExpandedContent {
                    Column {
                        Text(
                            modeName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        Text(
                            "Ringer: $ringerName",
                            color = Color(0xFFD6D6D6),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            "Interruption filter: $filterName",
                            color = Color(0xFFD6D6D6),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                },
                onOpen = {
                    runCatching {
                        c.context.startActivity(
                            Intent(Settings.ACTION_SOUND_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            )
        )
    }
}
