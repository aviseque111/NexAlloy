package io.github.nexalloy.ondemand

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Applies an already patched APK without installing it or creating a module.
 *
 * The signed APK is staged temporarily under /data/local/tmp with the apk_data_file SELinux
 * label, bind-mounted over the stock base APK inside each zygote mount namespace, and then
 * unlinked. The mount keeps the inode alive until reboot; PackageManager and system_server keep
 * seeing the stock APK. No file outside /data/local/tmp is written by root.
 */
internal object RootMountInstaller {
    private const val TAG = "OnDemandInstaller"

    /**
     * Copies the installed stock APK at [sourcePath] into [target] through init's mount namespace,
     * so a previous bind mount in zygote's namespace can never become the input of another run.
     */
    fun copyStockApk(
        context: Context,
        packageName: String,
        sourcePath: String,
        target: File,
    ): Boolean {
        target.parentFile?.mkdirs()
        target.writeBytes(ByteArray(0))
        target.setReadable(true, false)
        target.setWritable(true, true)
        val copied = RootShell.quote(target.absolutePath)
        val script = buildString {
            appendLine("set -e")
            appendLine("src=${RootShell.quote(sourcePath)}")
            appendLine("[ -f \"\$src\" ] || src=\"\$src/base.apk\"")
            appendLine("[ -n \"\$src\" ] && [ -f \"\$src\" ] || exit 2")
            appendLine("if nsenter -t 1 -m -- cat \"\$src\" > $copied 2>/dev/null; then")
            appendLine("  :")
            appendLine("else")
            appendLine("  server=\"\$(pidof system_server 2>/dev/null | tr ' ' '\\n' | head -n 1)\"")
            appendLine(
                "  if [ -n \"\$server\" ] && " +
                    "nsenter -t \"\$server\" -m -- cat \"\$src\" > $copied 2>/dev/null; then"
            )
            appendLine("    :")
            appendLine(
                "  elif [ -f \"/proc/1/root\$src\" ] && " +
                    "cat \"/proc/1/root\$src\" > $copied 2>/dev/null; then"
            )
            appendLine("    :")
            appendLine("  else")
            appendLine("    cat \"\$src\" > $copied")
            appendLine("  fi")
            appendLine("fi")
            appendLine("chmod 644 $copied")
        }
        val result = RootShell.run(script, context.cacheDir, timeoutSeconds = 120)
        if (result.exitCode != 0) {
            Log.w(
                TAG,
                "Reading the stock APK of $packageName failed (${result.exitCode}): ${result.output}",
            )
        }
        return result.exitCode == 0 && target.isFile && target.length() > 0L
    }

    suspend fun mount(
        context: Context,
        target: TargetApp,
        installed: InstalledApp,
        patchedApk: File,
        onProgress: (PatchProgress) -> Unit,
    ): Int = withContext(Dispatchers.IO) {
        if (!patchedApk.isFile || patchedApk.length() == 0L) {
            error("The patched APK is missing")
        }
        onProgress(PatchProgress("Mounting patched APK", "until the next reboot"))
        val safePackage = target.packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val stagePath =
            "/data/local/tmp/nexalloy-ondemand-$safePackage-${System.currentTimeMillis()}.apk"
        val script = buildString {
            appendLine("set -e")
            appendLine("pkg=${RootShell.quote(target.packageName)}")
            appendLine("stock=${RootShell.quote(installed.baseApkPath)}")
            appendLine("expected_name=${RootShell.quote(installed.versionName.orEmpty())}")
            appendLine("expected_code=${RootShell.quote(installed.versionCode.toString())}")
            appendLine("stage=${RootShell.quote(stagePath)}")
            appendLine("patched=${RootShell.quote(patchedApk.absolutePath)}")
            appendLine("cleanup() { rm -f \"\$stage\"; }")
            appendLine("trap cleanup EXIT")
            appendLine(
                "current_name=\"\$(dumpsys package \"\$pkg\" 2>/dev/null | " +
                    "grep -m1 'versionName=' | sed 's/.*versionName=//' | " +
                    "tr -d '\\r' || true)\""
            )
            appendLine(
                "current_code=\"\$(dumpsys package \"\$pkg\" 2>/dev/null | " +
                    "grep -m1 'versionCode=' | sed 's/.*versionCode=//' | " +
                    "sed 's/[^0-9].*//' | tr -d '\\r' || true)\""
            )
            appendLine(
                "[ -z \"\$expected_name\" ] || [ \"\$current_name\" = \"\$expected_name\" ] || " +
                    "{ echo 'installed version changed' >&2; exit 3; }"
            )
            appendLine(
                "[ -n \"\$current_code\" ] && [ \"\$current_code\" = \"\$expected_code\" ] || " +
                    "{ echo 'installed version code changed' >&2; exit 3; }"
            )
            appendLine(
                "[ -n \"\$stock\" ] && [ \"\$stock\" != / ] || " +
                    "{ echo 'stock APK path unavailable' >&2; exit 2; }"
            )
            appendLine("am force-stop \"\$pkg\" >/dev/null 2>&1 || true")
            // Remove any staged APK left by an interrupted earlier run. Only this app's
            // uniquely named staging files are matched.
            appendLine("rm -f /data/local/tmp/nexalloy-ondemand-*.apk 2>/dev/null || true")
            appendLine("cp \"\$patched\" \"\$stage\"")
            appendLine("chmod 644 \"\$stage\"")
            appendLine(
                "chcon u:object_r:apk_data_file:s0 \"\$stage\" || " +
                    "{ echo 'chcon failed' >&2; exit 5; }"
            )
            appendLine(
                "case \"\$(ls -Z \"\$stage\" 2>/dev/null)\" in " +
                    "*u:object_r:apk_data_file:s0*) ;; " +
                    "*) echo 'apk_data_file label missing' >&2; exit 5;; esac"
            )
            appendLine("zygotes=\"\$(pidof zygote64 zygote 2>/dev/null | tr ' ' '\\n' | sort -u)\"")
            appendLine("[ -n \"\$zygotes\" ] || { echo 'no zygote process found' >&2; exit 4; }")
            appendLine("mounted=0")
            appendLine("for zpid in \$zygotes; do")
            appendLine("  i=0")
            appendLine(
                "  while [ \"\$i\" -lt 10 ] && awk -v t=\"\$stock\" " +
                    "'\$5 == t { found = 1 } END { exit !found }' " +
                    "\"/proc/\$zpid/mountinfo\" 2>/dev/null; do"
            )
            appendLine(
                "    nsenter -t \"\$zpid\" -m -- umount -l \"\$stock\" >/dev/null 2>&1 || break"
            )
            appendLine("    i=\$((i + 1))")
            appendLine("  done")
            appendLine(
                "  if nsenter -t \"\$zpid\" -m -- mount -o bind \"\$stage\" \"\$stock\" " +
                    ">/dev/null 2>&1; then"
            )
            appendLine("    mounted=\$((mounted + 1))")
            appendLine("  fi")
            appendLine("done")
            appendLine(
                "[ \"\$mounted\" -gt 0 ] || " +
                    "{ echo 'could not bind mount in zygote namespace' >&2; exit 4; }"
            )
            appendLine("rm -f \"\$stage\"")
            appendLine(
                "[ ! -e \"\$stage\" ] || { echo 'staged APK still exists' >&2; exit 6; }"
            )
            appendLine("(pm compile --reset \"\$pkg\" </dev/null >/dev/null 2>&1 &)")
            appendLine("am force-stop \"\$pkg\" >/dev/null 2>&1 || true")
            appendLine("echo \"mounted=\$mounted\"")
        }
        val result = RootShell.run(script, context.cacheDir, timeoutSeconds = 120)
        if (result.exitCode != 0) {
            Log.e(TAG, "Mount script failed (${result.exitCode}): ${result.output}")
            val message = when (result.exitCode) {
                2 -> "The installed APK of ${target.label} is unavailable"
                3 -> "${target.label} was updated while patching. Apply patches again."
                4 -> "Could not mount the patched APK in zygote's mount namespace"
                5 -> "Could not label the staged APK as apk_data_file"
                6 -> "The temporary staged APK could not be removed"
                else -> "Root mount failed (exit ${result.exitCode})"
            }
            error(message)
        }
        val mounted = Regex("mounted=(\\d+)")
            .find(result.output)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
            ?: error("Root mount finished without reporting mounted namespaces")
        if (mounted <= 0) error("No zygote mount namespace was patched")
        onProgress(PatchProgress("Patched APK mounted", "active until reboot"))
        mounted
    }
}
