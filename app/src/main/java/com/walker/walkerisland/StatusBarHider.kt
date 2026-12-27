package com.walker.walkerisland

import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

/** Hides status-bar clock/system/notification icons while the island is
 *  expanded, via Shizuku: primary path is the hidden IStatusBarService
 *  disable() binder API (per-token masks, cleared by passing mask 0 with
 *  the same token); fallback is `cmd statusbar send-disable-flag`.
 *  No-ops gracefully when Shizuku isn't running or permission is denied. */
object StatusBarHider {
    private const val TAG = "StatusBarHider"

    // IStatusBarService disable() primary flags (StatusBarManager constants).
    private const val DISABLE_NOTIFICATION_ICONS = 0x00020000
    private const val DISABLE_SYSTEM_INFO = 0x00100000
    private const val DISABLE_CLOCK = 0x00800000
    private const val HIDE_MASK = DISABLE_NOTIFICATION_ICONS or DISABLE_SYSTEM_INFO or DISABLE_CLOCK

    private val token = Binder()
    private val lock = Any()

    @Volatile private var appliedMask = 0
    @Volatile private var wantHidden = false
    private var listenersRegistered = false

    /** Re-applies the hide when Shizuku (re)connects, and forgets applied
     *  masks when it dies (its server takes them with it). */
    fun registerShizukuListeners() {
        synchronized(lock) {
            if (listenersRegistered) return
            listenersRegistered = true
        }
        runCatching {
            Shizuku.addBinderReceivedListenerSticky {
                synchronized(lock) {
                    appliedMask = 0
                    if (wantHidden) hide()
                }
            }
            Shizuku.addBinderDeadListener {
                synchronized(lock) { appliedMask = 0 }
            }
        }.onFailure { Log.w(TAG, "could not register Shizuku listeners: ${it.message}") }
    }

    fun isInstalled(context: android.content.Context): Boolean =
        runCatching {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        }.getOrDefault(false)

    fun isRunning(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean =
        isRunning() && runCatching {
            Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    /** Returns true when icons are hidden (or already were). A false return
     *  means Shizuku isn't running or permission is missing. */
    fun hide(): Boolean {
        synchronized(lock) {
            wantHidden = true
            if (appliedMask == HIDE_MASK) return true
            if (applyMask(HIDE_MASK)) {
                appliedMask = HIDE_MASK
                Log.d(TAG, "status bar icons hidden via binder")
                return true
            }
            Log.w(TAG, "could not hide status bar icons (no Shizuku permission?)")
            return false
        }
    }

    fun show() {
        synchronized(lock) {
            wantHidden = false
            if (appliedMask == 0) return
            appliedMask = 0
            // Clearing with our own token removes only our masks, leaving
            // any other app's (e.g. Essentials') untouched. Retry once in
            // case the first binder call raced a Shizuku reconnect.
            var binderOk = applyMask(0)
            if (!binderOk) binderOk = applyMask(0)
            Log.d(TAG, "status bar icons restored (binder=$binderOk)")
        }
    }

    /** Clears any masks a previous process instance may have left applied
     *  (our in-memory appliedMask resets on process death but SystemUI
     *  state can lag). Called at coordinator start. */
    fun forceClear() {
        synchronized(lock) { appliedMask = HIDE_MASK }
        show()
    }

    private fun applyMask(mask: Int): Boolean {
        if (!hasPermission()) return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.addHiddenApiExemptions("Lcom/android/internal/statusbar/")
            }
            val raw = SystemServiceHelper.getSystemService("statusbar") ?: return false
            val stubClass = Class.forName("com.android.internal.statusbar.IStatusBarService\$Stub")
            val service = stubClass.getMethod("asInterface", IBinder::class.java)
                .invoke(null, ShizukuBinderWrapper(raw)) ?: return false
            val serviceClass = Class.forName("com.android.internal.statusbar.IStatusBarService")
            val callerPkg = if (runCatching { Shizuku.getUid() }.getOrDefault(2000) == 0) "root" else "com.android.shell"
            val userId = Process.myUid() / 100000
            try {
                serviceClass
                    .getMethod(
                        "disable",
                        Int::class.javaPrimitiveType, IBinder::class.java, String::class.java
                    )
                    .invoke(service, mask, token, callerPkg)
            } catch (_: NoSuchMethodException) {
                serviceClass
                    .getMethod(
                        "disableForUser",
                        Int::class.javaPrimitiveType, IBinder::class.java, String::class.java, Int::class.javaPrimitiveType
                    )
                    .invoke(service, mask, token, callerPkg, userId)
            }
            true
        }.onFailure {
            Log.w(TAG, "binder disable(mask=$mask) failed: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }

}
