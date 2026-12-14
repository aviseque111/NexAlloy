package io.github.nexalloy.activity

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Puts the patched APK in place without uninstalling the app.
 *
 * The patched APK is signed by NexAlloy, so PackageManager would reject it as an update of the
 * vendor-signed stock app. Instead, the stock package stays installed and its data untouched, and
 * the patched APK is bind-mounted over the stock base APK inside the zygote mount namespaces. Every
 * process Android later forks for the app sees the patched APK, while system_server keeps scanning
 * the stock one.
 *
 * A KernelSU module keeps the mount across boots. Losing the module (no root at boot, app update)
 * only means the app starts on its stock APK again; the selection is not affected and applying it
 * again restores the mount.
 */
internal object CommunityPatchInstaller {
    private const val TAG = "NexAlloyInstaller"
    private const val STAGE_ROOT = "/data/adb/nexalloy"
    private const val MODULES_ROOT = "/data/adb/modules"

    suspend fun hasRoot(cacheDir: File): Boolean = withContext(Dispatchers.IO) {
        val result = runRoot("id", cacheDir)
        result.exitCode == 0 && result.output.contains("uid=0")
    }

    /**
     * Copies the installed stock APK at [sourcePath] into [target] as root reads it.
     *
     * The settings app inherits zygote's mounts, so after a previous run its own view of
     * `sourceDir` is already the patched APK. init's mount namespace always sees the stock one,
     * which this reads through `nsenter`. [target] is created by the app first, so the copy keeps
     * the app's ownership and SELinux label instead of root's.
     */
    suspend fun copyStockApk(
        context: Context,
        packageName: String,
        sourcePath: String,
        target: File,
    ): Boolean = withContext(Dispatchers.IO) {
        target.parentFile?.mkdirs()
        target.writeBytes(ByteArray(0))
        target.setReadable(true, false)
        target.setWritable(true, true)
        val copied = quote(target.absolutePath)
        val script = buildString {
            appendLine("set -e")
            appendLine("src=${quote(sourcePath)}")
            appendLine("[ -f \"\$src\" ] || src=\"\$src/base.apk\"")
            appendLine(
                "[ -f \"\$src\" ] || src=\"\$(find \"\$src\" -maxdepth 1 -name '*.apk' " +
                    "2>/dev/null | head -n 1)\""
            )
            appendLine("[ -n \"\$src\" ] && [ -f \"\$src\" ] || exit 2")
            // init and system_server are the processes whose mount namespace never received the
            // patched APK. The root shell itself may be running in zygote's namespace after a
            // previous run, so read through every namespace that still sees the stock file.
            appendLine("if nsenter -t 1 -m -- cat \"\$src\" > $copied 2>/dev/null; then")
            appendLine("  :")
            appendLine("else")
            appendLine(
                "  server=\"\$(pidof system_server 2>/dev/null | tr ' ' '\\n' | head -n 1)\""
            )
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
        val result = runRoot(script, context.cacheDir)
        if (result.exitCode != 0) {
            Log.w(TAG, "Reading the stock APK of $packageName failed: ${result.output}")
        }
        result.exitCode == 0 && target.isFile && target.length() > 0L
    }

    suspend fun install(
        context: Context,
        result: CommunityPatchResult,
        onProgress: (CommunityPatchProgress) -> Unit,
    ) = withContext(Dispatchers.IO) {
        onProgress(CommunityPatchProgress("Checking root access"))
        validatePatchedApk(context, result)

        val packageInfo = context.packageManager.getPackageInfo(result.packageName, 0)
        val stockApk = packageInfo.applicationInfo?.sourceDir
            ?: error("The installed APK of ${result.packageName} is unavailable")
        if (!File(stockApk).isFile) {
            error("The installed APK of ${result.packageName} is no longer readable")
        }

        val moduleId = moduleIdFor(result.packageName)
        val stageDir = "$STAGE_ROOT/$moduleId"
        val moduleDir = "$MODULES_ROOT/$moduleId"
        val builderDir = File(context.cacheDir, "community-install/$moduleId").apply { mkdirs() }
        @Suppress("DEPRECATION")
        val appVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            packageInfo.versionCode.toLong()
        }

        val moduleProp = File(builderDir, "module.prop").apply {
            writeText(
                buildString {
                    appendLine("id=$moduleId")
                    appendLine("name=NexAlloy patches: ${singleLine(result.appName)}")
                    appendLine("version=${singleLine(result.versionName ?: "1")}")
                    appendLine("versionCode=${appVersionCode.coerceAtLeast(1L)}")
                    appendLine("author=NexAlloy")
                    appendLine(
                        "description=Mounts the NexAlloy-patched APK of " +
                            "${result.packageName} over its stock APK"
                    )
                }
            )
        }
        val serviceScript = File(builderDir, "service.sh").apply {
            writeText(
                serviceScript(
                    packageName = result.packageName,
                    versionName = result.versionName,
                    versionCode = appVersionCode,
                    stageDir = stageDir,
                    moduleDir = moduleDir,
                )
            )
        }

        onProgress(CommunityPatchProgress("Installing patched APK"))
        val script = buildString {
            appendLine("set -e")
            appendLine("mkdir -p ${quote(stageDir)} ${quote(moduleDir)}")
            appendLine("am force-stop ${quote(result.packageName)} >/dev/null 2>&1 || true")
            // The copy is renamed into place only when complete, so a failure leaves the previous
            // patched APK intact and the old mount keeps using its own inode.
            appendLine("cp ${quote(result.outputApk.absolutePath)} ${quote("$stageDir/patched-new.apk")}")
            appendLine("chmod 644 ${quote("$stageDir/patched-new.apk")}")
            appendLine(
                "chcon u:object_r:apk_data_file:s0 ${quote("$stageDir/patched-new.apk")} " +
                    ">/dev/null 2>&1 || true"
            )
            appendLine("mv -f ${quote("$stageDir/patched-new.apk")} ${quote("$stageDir/patched.apk")}")
            // module.prop and service.sh are switched in as pairs, not written in place.
            appendLine("cp ${quote(moduleProp.absolutePath)} ${quote("$moduleDir/module.prop.new")}")
            appendLine("cp ${quote(serviceScript.absolutePath)} ${quote("$moduleDir/service.sh.new")}")
            appendLine("chmod 755 ${quote("$moduleDir/service.sh.new")}")
            appendLine("mv -f ${quote("$moduleDir/module.prop.new")} ${quote("$moduleDir/module.prop")}")
            appendLine("mv -f ${quote("$moduleDir/service.sh.new")} ${quote("$moduleDir/service.sh")}")
            appendLine("rm -f ${quote("$moduleDir/disable")} ${quote("$moduleDir/remove")}")
            appendLine("if sh ${quote("$moduleDir/service.sh")} now; then")
            appendLine("  :")
            appendLine("else")
            appendLine("  code=\$?")
            appendLine("  cat ${quote("$moduleDir/log.txt")} >&2 2>/dev/null || true")
            appendLine("  exit \"\$code\"")
            appendLine("fi")
        }

        val rootResult = runRoot(script, context.cacheDir)
        if (rootResult.exitCode != 0) {
            Log.e(TAG, "Mount script failed (${rootResult.exitCode}): ${rootResult.output}")
            error(
                when (rootResult.exitCode) {
                    2 -> "Android does not report an installed ${result.packageName} APK."
                    3 -> "The installed ${result.packageName} was updated; patch it again."
                    4 -> "Could not mount the patched APK over the stock one."
                    else -> "Root install failed: ${rootResult.output.ifBlank { "exit ${rootResult.exitCode}" }}"
                }
            )
        }
        onProgress(CommunityPatchProgress("Patched APK installed"))
    }

    private fun validatePatchedApk(context: Context, result: CommunityPatchResult) {
        if (!result.outputApk.isFile || result.outputApk.length() == 0L) {
            error("The patched APK was not written")
        }
        val archive = context.packageManager.getPackageArchiveInfo(
            result.outputApk.absolutePath,
            PackageManager.GET_META_DATA,
        ) ?: error("The patched APK could not be read")
        if (archive.packageName != result.packageName) {
            error(
                "The patched APK is for ${archive.packageName}, not ${result.packageName}"
            )
        }
        if (
            result.versionName != null &&
            archive.versionName != null &&
            archive.versionName != result.versionName
        ) {
            error(
                "The patched APK is version ${archive.versionName}, " +
                    "but ${result.versionName} is installed"
            )
        }
    }

    private fun serviceScript(
        packageName: String,
        versionName: String?,
        versionCode: Long,
        stageDir: String,
        moduleDir: String,
    ): String = buildString {
        appendLine("#!/system/bin/sh")
        appendLine("pkg=${quote(packageName)}")
        appendLine("version=${quote(versionName.orEmpty())}")
        appendLine("code=${quote(versionCode.toString())}")
        appendLine("stage=${quote(stageDir)}")
        appendLine("apk=\"\$stage/patched.apk\"")
        appendLine("[ -f \"\$apk\" ] || exit 1")
        // Fixed at install time: the root manager may run the script with a relative $0.
        appendLine("module_dir=${quote(moduleDir)}")
        appendLine("log=\"\$module_dir/log.txt\"")
        appendLine(": > \"\$log\"")
        appendLine("log_msg() { echo \"\$*\" >> \"\$log\"; }")
        // PackageManager can answer only once the framework is up; at boot that takes a moment.
        appendLine("find_stock() {")
        appendLine(
            "  paths=\"\$(pm path \"\$pkg\" 2>/dev/null | sed -n 's/^package://p' " +
                "| tr -d '\\r')\""
        )
        appendLine(
            "  stock=\"\$(printf '%s\\n' \"\$paths\" | grep '/base.apk\$' | head -n 1)\""
        )
        appendLine("  [ -n \"\$stock\" ] || stock=\"\$(printf '%s\\n' \"\$paths\" | head -n 1)\"")
        appendLine("  [ -n \"\$stock\" ] && [ -f \"\$stock\" ]")
        appendLine("}")
        appendLine("stock=")
        appendLine("i=0")
        appendLine("while ! find_stock; do")
        appendLine("  [ \"\$1\" = now ] && break")
        appendLine("  i=\$((i + 1))")
        appendLine("  [ \"\$i\" -ge 180 ] && break")
        appendLine("  sleep 1")
        appendLine("done")
        appendLine("[ -n \"\$stock\" ] && [ -f \"\$stock\" ] || { log_msg 'stock APK not found'; exit 2; }")
        appendLine(
            "current=\"\$(dumpsys package \"\$pkg\" 2>/dev/null | sed -n 's/.*versionName=//p' " +
                "| head -n 1 | tr -d '\\r')\""
        )
        appendLine(
            "current_code=\"\$(dumpsys package \"\$pkg\" 2>/dev/null | sed -n " +
                "'s/.*versionCode=\\([0-9][0-9]*\\).*/\\1/p' | head -n 1 | tr -d '\\r')\""
        )
        appendLine(
            "[ -z \"\$version\" ] || [ \"\$current\" = \"\$version\" ] " +
                "|| { log_msg \"installed \$current is not patched \$version\"; exit 3; }"
        )
        appendLine(
            "[ -z \"\$code\" ] || [ \"\$current_code\" = \"\$code\" ] " +
                "|| { log_msg \"installed versionCode \$current_code is not patched \$code\"; exit 3; }"
        )
        appendLine("chcon u:object_r:apk_data_file:s0 \"\$apk\" >/dev/null 2>&1 || true")
        appendLine("mounted=0")
        appendLine("for zpid in \$(pidof zygote64 zygote 2>/dev/null | tr ' ' '\\n' | sort -u); do")
        appendLine("  i=0")
        appendLine(
            "  while [ \"\$i\" -lt 10 ] && awk -v t=\"\$stock\" " +
                "'\$5 == t { found = 1 } END { exit !found }' \"/proc/\$zpid/mountinfo\" " +
                "2>/dev/null; do"
        )
        appendLine(
            "    nsenter -t \"\$zpid\" -m -- umount -l \"\$stock\" >/dev/null 2>&1 || break"
        )
        appendLine("    i=\$((i + 1))")
        appendLine("  done")
        appendLine(
            "  if nsenter -t \"\$zpid\" -m -- mount -o bind \"\$apk\" \"\$stock\" " +
                ">/dev/null 2>&1; then"
        )
        appendLine("    mounted=\$((mounted + 1))")
        appendLine("    log_msg \"mounted in zygote \$zpid\"")
        appendLine("  else")
        appendLine("    log_msg \"failed to mount in zygote \$zpid\"")
        appendLine("  fi")
        appendLine("done")
        appendLine("[ \"\$mounted\" -gt 0 ] || { log_msg 'no zygote namespace mounted'; exit 4; }")
        // ART compiled the stock APK; reset it so the next launch compiles the patched one.
        appendLine("(pm compile --reset \"\$pkg\" </dev/null >/dev/null 2>&1 &)")
        appendLine("am force-stop \"\$pkg\" >/dev/null 2>&1 || true")
        appendLine("exit 0")
    }

    private data class RootResult(val exitCode: Int, val output: String)

    private fun runRoot(script: String, cacheDir: File): RootResult {
        var outputFile: File? = null
        return try {
            outputFile = File.createTempFile("nexalloy-root-", ".log", cacheDir)
            val process = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .redirectOutput(outputFile)
                .start()
            val finished = process.waitFor(5, TimeUnit.MINUTES)
            if (!finished) {
                process.destroyForcibly()
                process.waitFor(10, TimeUnit.SECONDS)
                RootResult(-1, "Root command timed out")
            } else {
                RootResult(
                    process.exitValue(),
                    outputFile.takeIf { it.isFile }?.readText()?.takeLast(4000).orEmpty(),
                )
            }
        } catch (error: Exception) {
            RootResult(-1, error.message ?: error.javaClass.simpleName)
        } finally {
            outputFile?.delete()
        }
    }

    /**
     * A module directory name that is unique to a package. Every character outside the safe set
     * is escaped, so two packages cannot map to the same module by a dot being read as an
     * underscore.
     */
    private fun moduleIdFor(packageName: String): String = buildString {
        append("nexalloy")
        for (character in packageName) {
            if (character in 'a'..'z' || character in 'A'..'Z' ||
                character in '0'..'9' || character == '_'
            ) {
                append('_').append(character)
            } else {
                append('_').append(character.code.toString(16))
            }
        }
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun singleLine(value: String): String =
        value.replace('\n', ' ').replace('\r', ' ').trim()
}
