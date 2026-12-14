package io.github.nexalloy.activity

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import app.morphe.patcher.Patcher
import app.morphe.patcher.PatcherConfig
import app.morphe.patcher.PatcherProgress
import app.morphe.patcher.PatcherTask
import app.morphe.patcher.apk.ApkMerger
import app.morphe.patcher.apk.ApkUtils
import app.morphe.patcher.currentPatcherVersion
import app.morphe.patcher.logging.LogLevel
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.PatchBundleManifest
import app.morphe.patcher.patch.appliesTo
import app.morphe.patcher.patch.loadPatchesFromDex
import app.morphe.patcher.patch.narrowingFormFactor
import app.morphe.patcher.patch.supports
import app.morphe.patcher.logging.Logger as MorpheLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import java.io.File
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

internal data class CommunityPatchRequest(
    val packageName: String,
    val appName: String,
    val selection: Map<String, Set<String>>,
)

internal data class CommunityPatchProgress(
    val title: String,
    val detail: String? = null,
    val fraction: Float? = null,
)

internal data class CommunityPatchResult(
    val outputApk: File,
    val packageName: String,
    val appName: String,
    val versionName: String?,
    val bundleCount: Int,
    val patchCount: Int,
)

/**
 * Runs the community bundles selected for one app against its installed APK.
 *
 * The `.mpp` bundle contains the same patch classes Morphe Manager would execute. They are loaded
 * from their dex here and applied with the Morphe patcher, so NexAlloy patches the app itself and
 * no second app or desktop host is needed.
 */
internal object CommunityPatchRunner {
    private const val TAG = "NexAlloyPatcher"
    private val signingLock = Any()

    suspend fun patch(
        context: Context,
        request: CommunityPatchRequest,
        onProgress: (CommunityPatchProgress) -> Unit,
    ): CommunityPatchResult = withContext(Dispatchers.IO) {
        val catalog = CommunityCatalogRepository.load(context)
        val app = catalog.apps[request.packageName]
            ?: error("${request.appName} is not in the community catalog")
        val groups = catalog.groupsByPackage[request.packageName].orEmpty()
        val selectedGroups = groups.mapNotNull { group ->
            val patchNames = request.selection[group.key].orEmpty()
            if (patchNames.isEmpty()) null else group to patchNames
        }
        if (selectedGroups.isEmpty()) error("No patches are selected")

        val packageInfo = context.packageManager.getPackageInfo(
            request.packageName,
            PackageManager.GET_META_DATA,
        )
        val applicationInfo = packageInfo.applicationInfo
            ?: error("Package information for ${request.packageName} is unavailable")

        val workRoot = File(
            context.cacheDir,
            "community-patch-work/${request.packageName}-${System.currentTimeMillis()}",
        ).apply { mkdirs() }
        val temporaryDirectory = File(workRoot, "temporary").apply { mkdirs() }
        val workspaceDirectory = File(workRoot, "workspace").apply { mkdirs() }

        try {
            onProgress(CommunityPatchProgress("Preparing installed app"))
            val prepared = prepareInputApk(
                context = context,
                packageName = request.packageName,
                applicationInfo = applicationInfo,
                workRoot = workRoot,
                onProgress = onProgress,
            )

            val selectedPatches = mutableListOf<Patch>()
            var bundleCount = 0
            for ((group, names) in selectedGroups) {
                coroutineContext.ensureActive()
                val bundleFile = CommunityPatchBundleRepository.download(
                    context = context,
                    bundle = group.bundle,
                    onStatus = { status ->
                        onProgress(CommunityPatchProgress("Preparing patches", status))
                    },
                )
                val manifest = PatchBundleManifest.of(bundleFile)
                if (manifest?.requiresNewerPatcher() == true) {
                    error(
                        "${group.bundle.name} requires a newer Morphe patcher " +
                            "(${manifest?.patcherVersion}); this build supports " +
                            "${currentPatcherVersion ?: "this version"}"
                    )
                }

                onProgress(
                    CommunityPatchProgress(
                        "Loading ${group.bundle.name}",
                        manifest?.version?.let { "version $it" },
                    )
                )
                val loaded = runCatching { loadPatchesFromDex(setOf(bundleFile)) }
                    .getOrElse { error ->
                        throw IllegalStateException(
                            "Could not load ${group.bundle.name}: ${error.message}",
                            error,
                        )
                    }
                val byName = selectablePatches(
                    patches = loaded,
                    packageName = request.packageName,
                    versionName = packageInfo.versionName,
                    versionCode = packageInfo.versionCodeCompat(),
                    appApk = prepared.baseApk,
                )
                val missing = names.filter { it !in byName }
                if (missing.isNotEmpty()) {
                    error(
                        "${group.bundle.name} does not contain " +
                            missing.joinToString(", ")
                    )
                }
                val chosen = names.map { byName.getValue(it) }
                val unsupported = unsupportedPatches(
                    patches = loaded,
                    selected = chosen,
                    packageName = request.packageName,
                    versionName = packageInfo.versionName,
                    versionCode = packageInfo.versionCodeCompat(),
                    appApk = prepared.baseApk,
                )
                if (unsupported.isNotEmpty()) {
                    val supported = unsupported
                        .flatMap { it.supportedVersions(request.packageName) }
                        .distinct()
                        .sorted()
                    error(
                        "${group.bundle.name} does not support ${app.name} " +
                            "${packageInfo.versionName ?: "version " + packageInfo.versionCodeCompat()}" +
                            ": " + unsupported.joinToString { it.name ?: "unnamed patch" } +
                            if (supported.isEmpty()) {
                                " has no app version listed"
                            } else {
                                " supports ${supported.joinToString()}"
                            }
                    )
                }
                selectedPatches += chosen
                bundleCount++
            }

            if (selectedPatches.isEmpty()) error("No patches were found in the selected bundles")

            val unsigned = File(workRoot, "patched-unsigned.apk")
            val logHandler = AndroidLogHandler()
            val rootLogger = java.util.logging.Logger.getLogger("")
            rootLogger.addHandler(logHandler)
            try {
                Patcher(
                    PatcherConfig(
                        apkFile = prepared.apk,
                        temporaryFilesPath = temporaryDirectory,
                        fileWorkspacePath = workspaceDirectory,
                        progress = PatcherProgress { task, done, total ->
                            onProgress(
                                CommunityPatchProgress(
                                    title = task.label(),
                                    fraction = if (total > 0L) {
                                        (done.toFloat() / total).coerceIn(0f, 1f)
                                    } else {
                                        null
                                    },
                                )
                            )
                        },
                        obbFiles = prepared.obbFiles,
                    )
                ).use { patcher ->
                    patcher += selectedPatches.toSet()
                    patcher { patch ->
                        onProgress(
                            CommunityPatchProgress(
                                "Applying ${patch.name ?: "patch"}",
                                selectedPatches.indexOf(patch)
                                    .takeIf { it >= 0 }
                                    ?.let { "${it + 1} of ${selectedPatches.size}" },
                            )
                        )
                    }.collect { result ->
                        result.exception?.let { failure ->
                            throw IllegalStateException(
                                "${result.patch.name} failed: ${failure.message}",
                                failure,
                            )
                        }
                    }
                    onProgress(CommunityPatchProgress("Writing patched APK"))
                    patcher.writeApk(unsigned)
                }
            } finally {
                rootLogger.removeHandler(logHandler)
            }

            onProgress(CommunityPatchProgress("Signing patched APK"))
            val outputDirectory = File(context.filesDir, "community-patches").apply { mkdirs() }
            val output = File(outputDirectory, "${request.packageName}.apk")
            output.delete()
            synchronized(signingLock) {
                val keyStore = File(context.filesDir, "community-signing.p12")
                ApkUtils.signApk(
                    inputApkFile = unsigned,
                    outputApkFile = output,
                    signer = "NexAlloy",
                    keyStoreDetails = ApkUtils.KeyStoreDetails(
                        keyStore = keyStore,
                        alias = "nexalloy",
                        password = "nexalloy",
                    ),
                    minSdkVersion = Build.VERSION.SDK_INT,
                )
            }
            val certificates = ApkUtils.verifiedSigningCertificates(output, Build.VERSION.SDK_INT)
            if (certificates.isNullOrEmpty()) {
                error("The patched APK did not verify after signing")
            }

            CommunityPatchResult(
                outputApk = output,
                packageName = app.packageName,
                appName = app.name,
                versionName = packageInfo.versionName,
                bundleCount = bundleCount,
                patchCount = selectedPatches.size,
            )
        } finally {
            workRoot.deleteRecursively()
        }
    }

    /**
     * The patches of a bundle by the name the catalog and the stored selection use.
     *
     * A bundle can hold a patch for each build it supports, such as mobile and TV. Only those for
     * this app and this APK's form factor are kept, and of same-named ones the one for the
     * installed version wins, as the catalog lists a name only once.
     */
    private fun selectablePatches(
        patches: Collection<Patch>,
        packageName: String,
        versionName: String?,
        versionCode: Long?,
        appApk: File,
    ): Map<String, Patch> {
        val relevant = patches.filter { it.appliesTo(packageName) }
        val formFactor = runCatching {
            relevant.narrowingFormFactor(packageName, appApk)
        }.getOrNull()
        return relevant
            .filter { it.appliesTo(packageName, formFactor) }
            .filter { !it.name.isNullOrBlank() }
            .groupBy { it.name.orEmpty() }
            .mapValues { (_, sameName) ->
                // A bundle can carry a patch for each supported release under one name.
                // Prefer the one that names the installed version; the caller reports the
                // patch as unsupported when none of them does.
                val supported = sameName.filter { patch ->
                    runCatching {
                        patch.supports(packageName, versionName, versionCode, formFactor)
                    }.getOrDefault(true)
                }
                (supported.ifEmpty { sameName }).maxByOrNull { patch ->
                    patch.compatibility
                        ?.mapNotNull { it.packageName }
                        ?.toSortedSet()
                        ?.joinToString()
                        .orEmpty()
                } ?: sameName.first()
            }
    }

    private fun unsupportedPatches(
        patches: Collection<Patch>,
        selected: List<Patch>,
        packageName: String,
        versionName: String?,
        versionCode: Long?,
        appApk: File,
    ): List<Patch> {
        val relevant = patches.filter { it.appliesTo(packageName) }
        val formFactor = runCatching {
            relevant.narrowingFormFactor(packageName, appApk)
        }.getOrNull()
        return selected.filterNot { patch ->
            runCatching {
                patch.supports(packageName, versionName, versionCode, formFactor)
            }.getOrDefault(true)
        }
    }

    private fun Patch.supportedVersions(packageName: String): List<String> =
        compatibility.orEmpty()
            .filter { it.packageName == null || it.packageName == packageName }
            .flatMap { it.targets }
            .mapNotNull { it.version }

    private class PreparedInput(
        val apk: File,
        val baseApk: File,
        val obbFiles: Map<String, File>,
    )

    private suspend fun prepareInputApk(
        context: Context,
        packageName: String,
        applicationInfo: android.content.pm.ApplicationInfo,
        workRoot: File,
        onProgress: (CommunityPatchProgress) -> Unit,
    ): PreparedInput {
        onProgress(CommunityPatchProgress("Reading the installed APK"))
        // Read the stock APK from init's namespace. This app inherits zygote's bind mounts, so
        // after a previous run its own view of sourceDir is the patched APK already.
        val stockBase = File(workRoot, "base.apk")
        if (!CommunityPatchInstaller.copyStockApk(
                context = context,
                packageName = packageName,
                sourcePath = applicationInfo.sourceDir,
                target = stockBase,
            )
        ) {
            error("Could not read the installed APK of $packageName as root")
        }
        if (!isStockApk(context, packageName, stockBase)) {
            error(
                "The APK at ${applicationInfo.sourceDir} is not the stock signed build of " +
                    packageName
            )
        }

        val splits = applicationInfo.splitSourceDirs
            .orEmpty()
            .map(::File)
            .filter { it.isFile }
        if (splits.isEmpty()) {
            return PreparedInput(stockBase, stockBase, emptyMap())
        }

        onProgress(CommunityPatchProgress("Merging split APKs"))
        val archive = File(workRoot, "$packageName.apks")
        writeApksArchive(stockBase, splits, archive)
        val merger = ApkMerger(AndroidMorpheLogger)
        val merged = merger.mergeBundle(archive, workRoot)
        return PreparedInput(merged.apk, stockBase, merged.obbFiles)
    }

    /**
     * Whether [file] is the stock build PackageManager has installed, told apart from a patched
     * APK by its signing certificate. A patched APK must never become the input of another run.
     */
    @Suppress("DEPRECATION")
    private fun isStockApk(context: Context, packageName: String, file: File): Boolean {
        val manager = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archive = manager.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
        if (archive.packageName != packageName) return false
        val installed = runCatching { manager.getPackageInfo(packageName, flags) }.getOrNull()
            ?: return false
        val expected = signaturesOf(installed)
        val actual = signaturesOf(archive)
        if (expected.isEmpty() || actual != expected) return false
        // A saved copy or an old path can hold the same app at an older version. Patching that
        // would mount code from the previous release over the version that is installed now.
        return archive.versionCodeCompat() == installed.versionCodeCompat()
    }

    @Suppress("DEPRECATION")
    private fun android.content.pm.PackageInfo.versionCodeCompat(): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            longVersionCode
        } else {
            versionCode.toLong()
        }

    @Suppress("DEPRECATION")
    private fun signaturesOf(info: android.content.pm.PackageInfo): Set<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
                ?.mapTo(mutableSetOf()) { it.toCharsString() }
                .orEmpty()
        } else {
            info.signatures?.mapTo(mutableSetOf()) { it.toCharsString() }.orEmpty()
        }

    /** Packs the installed base and split APKs so the patcher can merge them into one. */
    private fun writeApksArchive(base: File, splits: List<File>, output: File) {
        ZipOutputStream(output.outputStream().buffered()).use { zip ->
            (listOf(base) + splits).forEach { file ->
                val crc = CRC32()
                val buffer = ByteArray(64 * 1024)
                file.inputStream().use { input ->
                    var read: Int
                    while (input.read(buffer).also { read = it } >= 0) {
                        crc.update(buffer, 0, read)
                    }
                }
                zip.putNextEntry(
                    ZipEntry(file.name).apply {
                        method = ZipEntry.STORED
                        size = file.length()
                        compressedSize = file.length()
                        this.crc = crc.value
                    }
                )
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun PatcherTask.label(): String = when (this) {
        PatcherTask.DECODING_DEX -> "Reading dex files"
        PatcherTask.EXTRACTING_RESOURCES -> "Reading resources"
        PatcherTask.DECODING_RESOURCES -> "Decoding resources"
        PatcherTask.INDEXING_CLASSES -> "Indexing classes"
        PatcherTask.COMPILING_DEX -> "Compiling dex files"
        PatcherTask.COMPILING_RESOURCES -> "Compiling resources"
        PatcherTask.WRITING_APK -> "Writing APK"
    }

    private class AndroidLogHandler : Handler() {
        override fun publish(record: LogRecord) {
            val message = record.message ?: return
            Log.println(record.level.toAndroidPriority(), TAG, message)
        }

        override fun flush() = Unit
        override fun close() = Unit
    }

    private fun java.util.logging.Level.toAndroidPriority(): Int = when {
        intValue() >= java.util.logging.Level.SEVERE.intValue() -> Log.ERROR
        intValue() >= java.util.logging.Level.WARNING.intValue() -> Log.WARN
        intValue() >= java.util.logging.Level.INFO.intValue() -> Log.INFO
        else -> Log.DEBUG
    }

    private object AndroidMorpheLogger : MorpheLogger() {
        override fun log(level: LogLevel, message: String) {
            Log.println(
                when (level) {
                    LogLevel.TRACE -> Log.DEBUG
                    LogLevel.INFO -> Log.INFO
                    LogLevel.WARN -> Log.WARN
                    LogLevel.ERROR -> Log.ERROR
                },
                TAG,
                message,
            )
        }
    }
}
