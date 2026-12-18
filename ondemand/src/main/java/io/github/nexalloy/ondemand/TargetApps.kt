package io.github.nexalloy.ondemand

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build

internal data class TargetApp(
    val packageName: String,
    val label: String,
    val apkMirrorPath: String,
)

internal val TARGET_APPS = listOf(
    TargetApp(
        packageName = "com.google.android.youtube",
        label = "YouTube",
        apkMirrorPath = "google-inc/youtube",
    ),
    TargetApp(
        packageName = "com.reddit.frontpage",
        label = "Reddit",
        apkMirrorPath = "redditinc/reddit",
    ),
)

internal data class InstalledApp(
    val target: TargetApp,
    val versionName: String?,
    val versionCode: Long,
    val baseApkPath: String,
    val splitApkPaths: List<String>,
    val primaryAbi: String?,
)

@Suppress("DEPRECATION")
internal fun PackageInfo.longVersionCodeCompat(): Long =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        longVersionCode
    } else {
        versionCode.toLong()
    }

internal fun installedApp(context: Context, target: TargetApp): InstalledApp? {
    val manager = context.packageManager
    val info = try {
        manager.getPackageInfo(target.packageName, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        return null
    }
    val applicationInfo = info.applicationInfo ?: return null
    return InstalledApp(
        target = target,
        versionName = info.versionName,
        versionCode = info.longVersionCodeCompat(),
        baseApkPath = applicationInfo.sourceDir,
        splitApkPaths = applicationInfo.splitSourceDirs?.toList().orEmpty(),
        primaryAbi = installedAbi(applicationInfo.nativeLibraryDir),
    )
}

private fun installedAbi(nativeLibraryDir: String?): String? {
    val abi = nativeLibraryDir
        ?.trimEnd('/')
        ?.substringAfterLast('/')
        ?.lowercase()
    return when (abi) {
        "arm64" -> "arm64-v8a"
        "arm" -> "armeabi-v7a"
        "x86_64" -> "x86_64"
        "x86" -> "x86"
        else -> Build.SUPPORTED_ABIS.firstOrNull()
    }
}

internal fun installedApps(context: Context): Map<String, InstalledApp?> =
    TARGET_APPS.associate { it.packageName to installedApp(context, it) }
