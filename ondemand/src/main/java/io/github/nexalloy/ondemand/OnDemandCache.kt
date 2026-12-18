package io.github.nexalloy.ondemand

import android.content.Context
import android.provider.Settings
import android.util.Log
import java.io.File

/**
 * App-private caches are inert across reboots: no mounted APK or active patch state lives here.
 * Whenever the kernel boot ID changes, everything cached by the previous boot is removed.
 */
internal object OnDemandCache {
    private const val TAG = "OnDemandCache"
    private const val PREFS = "on_demand_state"
    private const val KEY_BOOT_ID = "boot_id"
    private val lock = Any()

    /** Returns true when a new boot was detected and the previous boot's caches were cleared. */
    fun clearIfBootChanged(context: Context): Boolean = synchronized(lock) {
        val bootId = readBootId(context) ?: return false

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_BOOT_ID, null) == bootId) return false

        val targets = listOf(
            File(context.filesDir, "patches"),
            File(context.filesDir, "ondemand-signing.p12"),
            File(context.cacheDir, "on-demand-work"),
            File(context.cacheDir, "apk-download"),
        )
        for (target in targets) {
            val deleted = runCatching { target.deleteRecursively() }
                .getOrDefault(!target.exists())
            if (!deleted && target.exists()) {
                Log.w(TAG, "Could not clear stale cache ${target.absolutePath}")
            }
        }
        context.cacheDir.listFiles()
            ?.filter { it.name.startsWith("ondemand-root-") }
            ?.forEach { it.delete() }

        prefs.edit().putString(KEY_BOOT_ID, bootId).commit()
        true
    }

    private fun readBootId(context: Context): String? {
        val kernelBootId = runCatching {
            File("/proc/sys/kernel/random/boot_id").readText().trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        if (kernelBootId != null) return "kernel:$kernelBootId"

        // Fallback for devices where an app cannot read the kernel boot ID.
        val bootCount = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrNull()?.takeIf { it >= 0 }
        return bootCount?.let { "boot_count:$it" }
    }
}
