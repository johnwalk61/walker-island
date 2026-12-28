package com.walker.walkerisland

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.util.concurrent.CompletableFuture

/**
 * Shizuku permission flow: ask for Shizuku access, then grant everything the island needs in one tap
 * (accessibility + notification listener + appops + battery whitelist) through a Shizuku shell.
 * Adapted from Smarter Island's ShizukuManager to Walker Island's component names.
 */
object ShizukuGrants {
    private const val TAG = "WalkerIsland"
    private const val REQUEST_CODE = 1001

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var listenerRegistered = false

    private val newProcessMethod by lazy {
        Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        ).apply { isAccessible = true }
    }

    /** Registers the grant-result listener once; on grant it runs the full setup and the secure-settings grant. */
    fun ensureListener(context: Context) {
        if (listenerRegistered) return
        synchronized(this) {
            if (listenerRegistered) return
            listenerRegistered = true
        }
        val app = context.applicationContext
        runCatching {
            Shizuku.addRequestPermissionResultListener { _, grantResult ->
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    scope.launch {
                        runCatching { autoGrantSetup(app) }
                        runCatching { grantWriteSecureSettings(app) }
                    }
                }
            }
        }.onFailure { Log.w(TAG, "could not register Shizuku permission listener: ${it.message}") }
    }

    fun requestPermission(context: Context) {
        ensureListener(context)
        if (!StatusBarHider.isRunning()) return
        runCatching { Shizuku.requestPermission(REQUEST_CODE) }
            .onFailure { Log.w(TAG, "Shizuku permission request failed: ${it.message}") }
    }

    suspend fun runShell(command: String): Result<String> = withContext(Dispatchers.IO) {
        if (!StatusBarHider.hasPermission()) {
            return@withContext Result.failure(IllegalStateException("Shizuku permission not granted"))
        }
        runCatching {
            val process = newProcessMethod.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
            val stdout = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().use { it.readText() } }
            val stderr = CompletableFuture.supplyAsync { process.errorStream.bufferedReader().use { it.readText() } }
            val exit = process.waitFor()
            val out = stdout.get().trim()
            val err = stderr.get().trim()
            if (exit != 0) throw RuntimeException("shell exit $exit: $err $out".trim())
            out
        }
    }

    /** Grants WRITE_SECURE_SETTINGS through Shizuku when possible, so secure-setting writes need no manual adb step. */
    suspend fun grantWriteSecureSettings(context: Context): Boolean {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        ) return true
        if (!StatusBarHider.hasPermission()) return false
        val granted = runShell("pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS").isSuccess &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) Log.d(TAG, "WRITE_SECURE_SETTINGS granted via Shizuku")
        return granted
    }

    /** Grants sensitive-notification access (permission + appop) so marked notifications are not redacted. */
    suspend fun grantSensitiveNotifications(context: Context): Boolean {
        if (!StatusBarHider.hasPermission()) return false
        val pkg = context.packageName
        return runShell(
            "pm grant $pkg android.permission.RECEIVE_SENSITIVE_NOTIFICATIONS; " +
                "appops set $pkg RECEIVE_SENSITIVE_NOTIFICATIONS allow"
        ).isSuccess
    }

    fun grantSensitiveNotificationsAsync(context: Context) {
        val app = context.applicationContext
        scope.launch { runCatching { grantSensitiveNotifications(app) } }
    }

    /**
     * Repairs a stale accessibility binding by switching the service off and back on through secure settings,
     * keeping every other enabled service. Useful after updates that revoke or wedge the binding.
     */
    suspend fun repairAccessibility(context: Context): Result<String> = withContext(Dispatchers.IO) {
        if (!StatusBarHider.hasPermission()) {
            return@withContext Result.failure(IllegalStateException("Shizuku permission not granted"))
        }
        val pkg = context.packageName
        val full = "$pkg/com.walker.walkerisland.IslandAccessibilityService"
        val short = ComponentName(pkg, IslandAccessibilityService::class.java.name).flattenToShortString()
        val current = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull().orEmpty()
        val without = current.split(':')
            .filter { it.isNotBlank() && it != "null" && it != full && it != short }
            .joinToString(":")
        val withOurs = mergeColonSeparated(without, full)
        val commands = listOf(
            "settings put secure accessibility_enabled 0",
            "sleep 2",
            if (without.isEmpty()) {
                "settings delete secure enabled_accessibility_services"
            } else {
                "settings put secure enabled_accessibility_services $without"
            },
            "settings put secure enabled_accessibility_services $withOurs",
            "settings put secure accessibility_enabled 1"
        )
        runShell(commands.joinToString("; "))
    }

    fun grantWriteSecureSettingsAsync(context: Context) {
        val app = context.applicationContext
        scope.launch { runCatching { grantWriteSecureSettings(app) } }
    }

    internal fun mergeColonSeparated(current: String?, entry: String): String {
        val parts = current.orEmpty().split(':').filter { it.isNotBlank() && it != "null" }.toMutableList()
        if (entry !in parts) parts += entry
        return parts.joinToString(":")
    }

    /** The one-tap setup: appops, accessibility + notification listener switches, standby/battery, runtime grants. */
    /**
     * Force-stops and relaunches the island through the Shizuku shell, restoring its accessibility and
     * notification-listener enables first so the relaunch rebinds cleanly.
     */
    suspend fun restartIsland(context: Context): Result<String> = withContext(Dispatchers.IO) {
        if (!StatusBarHider.hasPermission()) {
            return@withContext Result.failure(IllegalStateException("Shizuku permission not granted"))
        }
        val pkg = context.packageName
        val accessibility = "$pkg/com.walker.walkerisland.IslandAccessibilityService"
        val listener = "$pkg/com.walker.walkerisland.IslandNotificationListener"
        val a11yEnabled = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull().orEmpty().split(':').contains(accessibility)
        val listenerEnabled = runCatching {
            android.app.NotificationManager::class.java
            context.packageName
        }.isSuccess && runCatching {
            androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(pkg)
        }.getOrDefault(false)
        val mergedA11y = mergeColonSeparated(
            runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull(),
            accessibility
        )
        val commands = buildList {
            add("am force-stop $pkg")
            if (a11yEnabled) {
                add("settings put secure enabled_accessibility_services $mergedA11y")
                add("settings put secure accessibility_enabled 1")
            }
            if (listenerEnabled) add("cmd notification allow_listener $listener")
            add("sleep 1")
            add("am start -n $pkg/com.walker.walkerisland.MainActivity")
        }
        runShell(commands.joinToString("; "))
    }

    suspend fun autoGrantSetup(context: Context): Result<String> = withContext(Dispatchers.IO) {
        if (!StatusBarHider.hasPermission()) {
            return@withContext Result.failure(IllegalStateException("Shizuku permission not granted"))
        }
        val pkg = context.packageName
        val accessibility = "$pkg/com.walker.walkerisland.IslandAccessibilityService"
        val listener = "$pkg/com.walker.walkerisland.IslandNotificationListener"
        val mergedAccessibility = mergeColonSeparated(
            runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull(),
            accessibility
        )
        val mergedListeners = mergeColonSeparated(
            runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull(),
            listener
        )
        val commands = listOf(
            "appops set $pkg ACCESS_RESTRICTED_SETTINGS allow",
            "appops set $pkg SYSTEM_ALERT_WINDOW allow",
            "appops set $pkg WRITE_SETTINGS allow",
            "appops set $pkg BIND_ACCESSIBILITY_SERVICE allow",
            "appops set $pkg POST_NOTIFICATION allow",
            "appops set $pkg AUTO_START allow",
            "appops set $pkg RUN_IN_BACKGROUND allow",
            "appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "settings put secure enabled_accessibility_services $mergedAccessibility",
            "settings put secure accessibility_enabled 1",
            "cmd notification allow_listener $listener",
            "settings put secure enabled_notification_listeners $mergedListeners",
            "am set-standby-bucket $pkg active",
            "dumpsys deviceidle whitelist +$pkg",
            "pm grant $pkg android.permission.POST_NOTIFICATIONS",
            "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS",
            "pm grant $pkg android.permission.RECEIVE_SENSITIVE_NOTIFICATIONS",
            "appops set $pkg RECEIVE_SENSITIVE_NOTIFICATIONS allow"
        )
        runShell(commands.joinToString("; "))
    }
}
