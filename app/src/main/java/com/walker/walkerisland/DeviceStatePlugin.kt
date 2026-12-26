package com.walker.walkerisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.launch

/** Airplane mode / battery-saver glance item: publishes only while one
 *  of them is active, mirroring Essentials' device-state plugin. */
class DeviceStatePlugin(private val settings: IslandSettings) : IslandPlugin {
    override val id = "devicestate"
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
                addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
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
        if (!settings.showDeviceState) {
            c.clear("devicestate")
            return
        }
        val airplane = runCatching {
            Settings.Global.getInt(c.context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
        }.getOrDefault(false)
        val powerSaver = runCatching {
            c.context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        }.getOrDefault(false)
        if (!airplane && !powerSaver) {
            c.clear("devicestate")
            return
        }
        val icon = if (airplane) "✈️" else "🍃"
        val name = if (airplane) "Airplane mode" else "Battery saver"
        c.publish(
            IslandItem(
                key = "devicestate",
                priority = IslandPriority.DEFAULT,
                compact = listOf(CompactCell("devicestate.cell", iconText = icon)),
                line = LineContent(iconText = icon, start = name, end = "On"),
                expanded = ExpandedContent {
                    Column {
                        Text(
                            name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        Text(
                            "Airplane mode: ${if (airplane) "On" else "Off"}",
                            color = Color(0xFFD6D6D6),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            "Battery saver: ${if (powerSaver) "On" else "Off"}",
                            color = Color(0xFFD6D6D6),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            )
        )
    }
}
