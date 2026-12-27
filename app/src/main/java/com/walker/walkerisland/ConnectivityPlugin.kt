package com.walker.walkerisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.net.Inet4Address

/** Connectivity indicators: Wi-Fi (with signal/SSID/IP in the expanded
 *  view), cellular fallback when there's no Wi-Fi, a no-internet warning
 *  state, and a separate hotspot-active item while the AP is on. */
class ConnectivityPlugin(private val settings: IslandSettings) : IslandPlugin {
    override val id = "connectivity"
    private var ctx: PluginContext? = null

    @Volatile private var wifiConnected = false
    @Volatile private var wifiValidated = false
    @Volatile private var wifiSsid: String? = null
    @Volatile private var wifiRssi: Int? = null
    @Volatile private var wifiFrequencyMhz: Int? = null
    @Volatile private var wifiIp: String? = null
    @Volatile private var cellular = false
    @Volatile private var hotspotOn = false

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            wifiConnected = true
            publish()
        }

        override fun onLost(network: Network) {
            wifiConnected = false
            wifiValidated = false
            wifiSsid = null
            wifiRssi = null
            wifiFrequencyMhz = null
            wifiIp = null
            publish()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            wifiConnected = true
            wifiValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            (caps.transportInfo as? WifiInfo)?.let { info ->
                wifiSsid = cleanSsid(info.ssid) ?: wifiManagerSsid()
                wifiRssi = info.rssi
                wifiFrequencyMhz = info.frequency
            }
            wifiIp = linkIp(network)
            publish()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
            wifiIp = linkProperties.linkAddresses.firstOrNull { it.address is Inet4Address }
                ?.address?.hostAddress ?: wifiIp
            publish()
        }
    }

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            updateDefault(network)
        }

        override fun onLost(network: Network) {
            cellular = false
            publish()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            updateDefault(network, caps)
        }
    }

    private fun updateDefault(network: Network, caps: NetworkCapabilities? = null) {
        val c = caps ?: runCatching {
            val cm = ctx?.context?.getSystemService(ConnectivityManager::class.java)
            cm?.getNetworkCapabilities(network)
        }.getOrNull()
        cellular = c?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        publish()
    }

    private fun linkIp(network: Network): String? {
        val cm = ctx?.context?.getSystemService(ConnectivityManager::class.java) ?: return null
        val props = runCatching { cm.getLinkProperties(network) }.getOrNull() ?: return null
        return props.linkAddresses.firstOrNull { it.address is Inet4Address }?.address?.hostAddress
    }

    private val hotspotReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            hotspotOn = isWifiApEnabled(context)
            publish()
        }
    }

    override fun onStart(ctx: PluginContext) {
        this.ctx = ctx
        val context = ctx.context
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val wifiRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm?.registerNetworkCallback(wifiRequest, wifiCallback)
            cm?.registerDefaultNetworkCallback(defaultCallback)
        }
        runCatching {
            val filter = IntentFilter("android.net.wifi.WIFI_AP_STATE_CHANGED")
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(hotspotReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(hotspotReceiver, filter)
            }
        }
        hotspotOn = isWifiApEnabled(context)
        ctx.scope.launch {
            while (true) {
                refreshWifiInfo()
                publish()
                delay(60_000L)
            }
        }
        publish()
    }

    override fun onStop() {
        val context = ctx?.context
        runCatching {
            val cm = context?.getSystemService(ConnectivityManager::class.java)
            cm?.unregisterNetworkCallback(wifiCallback)
            cm?.unregisterNetworkCallback(defaultCallback)
        }
        runCatching { context?.unregisterReceiver(hotspotReceiver) }
        ctx = null
    }

    override fun refresh() = publish()

    private fun cleanSsid(raw: String?): String? =
        raw?.trim('"')?.takeIf { it.isNotBlank() && !it.startsWith("<unknown") }

    /** Android redacts the SSID in WifiInfo from NetworkCapabilities, but
     *  WifiManager.connectionInfo still returns it when location is granted
     *  and location services are on. */
    @Suppress("DEPRECATION")
    private fun wifiManagerSsid(): String? = runCatching {
        val wm = ctx?.context?.getSystemService(WifiManager::class.java) ?: return null
        cleanSsid(wm.connectionInfo?.ssid)
    }.getOrNull()

    /** Re-reads the active Wi-Fi network's info. The SSID only appears once
     *  location is granted, and a capabilities callback won't fire for that
     *  change, so this picks it up on the next minute tick. */
    private fun refreshWifiInfo() {
        val cm = ctx?.context?.getSystemService(ConnectivityManager::class.java) ?: return
        val network = runCatching { cm.activeNetwork }.getOrNull() ?: return
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
        (caps.transportInfo as? WifiInfo)?.let { info ->
            wifiSsid = cleanSsid(info.ssid) ?: wifiManagerSsid()
            wifiRssi = info.rssi
            wifiFrequencyMhz = info.frequency
        }
        if (wifiSsid == null) wifiSsid = wifiManagerSsid()
    }

    private fun hasLocationGrant(context: Context): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun isLocationServiceOn(context: Context): Boolean = runCatching {
        context.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == true
    }.getOrDefault(false)

    private fun isWifiApEnabled(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HiddenApiBypass.addHiddenApiExemptions("Landroid/net/wifi/")
        }
        val wm = context.getSystemService(WifiManager::class.java) ?: return false
        val m = wm.javaClass.getMethod("isWifiApEnabled")
        m.invoke(wm) as? Boolean ?: false
    }.getOrDefault(false)

    private fun signalLabel(): String {
        val rssi = wifiRssi ?: return "—"
        val level = WifiManager.calculateSignalLevel(rssi, 5) // 0..4
        val label = when (level) {
            4 -> "Excellent"
            3 -> "Good"
            2 -> "Fair"
            1 -> "Weak"
            else -> "Very weak"
        }
        return "$label · $rssi dBm"
    }

    @Volatile private var locationGranted = false
    @Volatile private var locationServicesOn = false

    private fun publish() {
        val c = ctx ?: return
        locationGranted = hasLocationGrant(c.context)
        locationServicesOn = isLocationServiceOn(c.context)
        if (!settings.showConnectivity) {
            c.clear("connectivity")
            c.clear("hotspot")
            return
        }
        // Hotspot item (separate key, same priority area as media).
        if (hotspotOn) {
            c.publish(
                IslandItem(
                    key = "hotspot",
                    priority = IslandPriority.CONNECTIVITY,
                    compact = listOf(CompactCell("hotspot.cell", iconText = "📡")),
                    line = LineContent(iconText = "📡", start = "Hotspot active", end = "On"),
                    expanded = ExpandedContent {
                        Column {
                            Text("Hotspot active", style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold, color = Color.White)
                            Text("Devices can connect to this phone's Wi-Fi hotspot.",
                                color = Color(0xFFB0B0B0), style = MaterialTheme.typography.bodyMedium)
                        }
                    },
                    onOpen = {
                        runCatching {
                            val intent = Intent("android.settings.TETHER_SETTINGS")
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            c.context.startActivity(intent)
                        }.onFailure {
                            runCatching {
                                c.context.startActivity(
                                    Intent(Settings.ACTION_WIFI_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    }
                )
            )
        } else {
            c.clear("hotspot")
        }

        // Connectivity item.
        when {
            wifiConnected -> {
                val noInternet = !wifiValidated
                c.publish(
                    IslandItem(
                        key = "connectivity",
                        priority = IslandPriority.CONNECTIVITY,
                        compact = listOf(
                            CompactCell(
                                "connectivity.cell",
                                iconText = if (noInternet) "⚠️" else "📶"
                            )
                        ),
                        line = LineContent(
                            iconText = if (noInternet) "⚠️" else "📶",
                            start = wifiSsid ?: "Wi-Fi",
                            end = if (noInternet) "No internet" else "Connected"
                        ),
                        expanded = ExpandedContent {
                            Column {
                                Text(
                                    wifiSsid ?: "Wi-Fi",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White
                                )
                                DetailLine("Status", if (noInternet) "Connected · no internet" else "Connected · internet OK")
                                if (wifiSsid == null) {
                                    DetailLine(
                                        "Network name",
                                        when {
                                            !locationGranted -> "grant location in Island setup"
                                            !locationServicesOn -> "turn on Location in Android settings"
                                            else -> "hidden by this network"
                                        }
                                    )
                                }
                                wifiRssi?.let { DetailLine("Signal", signalLabel()) }
                                wifiFrequencyMhz?.let { f ->
                                    DetailLine("Band", if (f >= 5200) "5 GHz" else if (f > 0) "2.4 GHz" else "—")
                                }
                                wifiIp?.let { DetailLine("IP address", it) }
                            }
                        },
                        onOpen = {
                            runCatching {
                                c.context.startActivity(
                                    Intent(Settings.ACTION_WIFI_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    )
                )
            }
            cellular -> {
                c.publish(
                    IslandItem(
                        key = "connectivity",
                        priority = IslandPriority.CONNECTIVITY,
                        compact = listOf(CompactCell("connectivity.cell", iconText = "📡")),
                        line = LineContent(iconText = "📡", start = "Mobile data", end = "Connected"),
                        expanded = ExpandedContent {
                            Column {
                                Text("Mobile data", style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold, color = Color.White)
                                DetailLine("Status", "Connected via cellular (no Wi-Fi)")
                            }
                        },
                        onOpen = {
                            runCatching {
                                c.context.startActivity(
                                    Intent(Settings.ACTION_WIRELESS_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    )
                )
            }
            else -> c.clear("connectivity")
        }
    }

    @Composable
    private fun DetailLine(label: String, value: String) {
        Text(
            "$label: $value",
            color = Color(0xFFD6D6D6),
            style = MaterialTheme.typography.bodyMedium
        )
    }
}
