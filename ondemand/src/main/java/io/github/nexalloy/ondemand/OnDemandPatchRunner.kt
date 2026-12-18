package io.github.nexalloy.ondemand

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
import app.morphe.patcher.patch.ApkArchitecture
import app.morphe.patcher.patch.FormFactor
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.PatchBundleManifest
import app.morphe.patcher.patch.appliesTo
import app.morphe.patcher.patch.loadPatchesFromDex
import app.morphe.patcher.patch.narrowingFormFactor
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
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

internal data class ApplyResult(
    val packageName: String,
    val appName: String,
    val versionName: String?,
    val versionCode: Long,
    val patchRelease: String,
    val patchCount: Int,
    val mountedNamespaces: Int,
)

/**
 * Patches the installed stock APK of supported target apps with the official Morphe bundle.
 *
 * Only patches that apply to the selected package, form factor, architecture and installed
 * version are eligible. Automatic mode picks the bundle's default-enabled patches; manual mode
 * applies [requestedPatchNames] plus any patches the bundle requires for a root mount. The list
 * of eligible patches changes with the installed app version. Incompatible app versions are
 * refused before any patching starts. The signed result is mounted until reboot by
 * [RootMountInstaller].
 */
internal object OnDemandPatchRunner {
    private const val TAG = "NexAlloyOnDemand"

    suspend fun apply(
        context: Context,
        target: TargetApp,
        requestedPatchNames: Set<String>? = null,
        onProgress: (PatchProgress) -> Unit,
    ): ApplyResult = withContext(Dispatchers.IO) {
        val installed = installedApp(context, target)
            ?: error("${target.label} is not installed")
        coroutineContext.ensureActive()

        val release = PatchRepository.ensure(context) { progress -> onProgress(progress) }
        coroutineContext.ensureActive()

        val workParent = File(context.cacheDir, "on-demand-work").apply { mkdirs() }
        workParent.listFiles()?.forEach { it.deleteRecursively() }
        val workRoot = File(
            workParent,
            "${target.packageName}-${System.currentTimeMillis()}",
        ).apply { mkdirs() }
        val temporaryDirectory = File(workRoot, "temporary").apply { mkdirs() }
        val workspaceDirectory = File(workRoot, "workspace").apply { mkdirs() }

        try {
            val stockBase = copyStockBase(
                context = context,
                target = target,
                installed = installed,
                workRoot = workRoot,
                onProgress = onProgress,
            )
            coroutineContext.ensureActive()

            val bundleFile = File(File(context.filesDir, "patches"), release.fileName)
            require(bundleFile.isFile) { "Cached patch bundle is missing" }
            val manifest = PatchBundleManifest.of(bundleFile)
                ?: error("Patch bundle manifest could not be read")
            if (manifest.requiresNewerPatcher()) {
                error(
                    "Patch bundle requires Morphe patcher ${manifest.patcherVersion}; " +
                        "this build supports ${currentPatcherVersion ?: "an older version"}"
                )
            }

            onProgress(
                PatchProgress("Loading Morphe patches", "version ${release.displayVersion}")
            )
            val loaded = runCatching { loadPatchesFromDex(setOf(bundleFile)) }
                .getOrElse { error ->
                    throw IllegalStateException(
                        "Could not load Morphe patches: ${error.message}",
                        error,
                    )
                }
            coroutineContext.ensureActive()

            val selected = selectPatches(
                patches = loaded,
                target = target,
                installed = installed,
                baseApk = stockBase,
                release = release,
                requestedPatchNames = requestedPatchNames,
            )
            onProgress(
                PatchProgress(
                    "Selected ${selected.size} patches",
                    "for ${target.label} ${installed.versionName ?: installed.versionCode}",
                )
            )
            coroutineContext.ensureActive()

            val prepared = mergeSplits(installed, stockBase, workRoot, onProgress)
            coroutineContext.ensureActive()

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
                                PatchProgress(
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
                    patcher += selected.toSet()
                    patcher { patch ->
                        val index = selected.indexOf(patch)
                        onProgress(
                            PatchProgress(
                                title = "Applying ${patch.name ?: "patch"}",
                                detail = if (index >= 0) {
                                    "${index + 1} of ${selected.size}"
                                } else {
                                    null
                                },
                            )
                        )
                    }.collect { result ->
                        result.exception?.let { failure ->
                            throw IllegalStateException(
                                "${result.patch.name ?: "Patch"} failed: ${failure.message}",
                                failure,
                            )
                        }
                    }
                    onProgress(PatchProgress("Writing patched APK"))
                    patcher.writeApk(unsigned)
                }
            } finally {
                rootLogger.removeHandler(logHandler)
            }
            coroutineContext.ensureActive()

            onProgress(PatchProgress("Signing patched APK"))
            val signed = File(workRoot, "patched-signed.apk")
            val keyStore = File(context.filesDir, "ondemand-signing.p12")
            ApkUtils.signApk(
                inputApkFile = unsigned,
                outputApkFile = signed,
                signer = "NexAlloy On-Demand",
                keyStoreDetails = ApkUtils.KeyStoreDetails(
                    keyStore = keyStore,
                    alias = "ondemand",
                    password = "nexalloy-ondemand",
                ),
                minSdkVersion = Build.VERSION.SDK_INT,
            )
            val certificates = ApkUtils.verifiedSigningCertificates(
                signed,
                Build.VERSION.SDK_INT,
            )
            if (certificates.isNullOrEmpty()) {
                error("The patched APK did not verify after signing")
            }
            validatePatchedApk(context, target, installed, signed)
            coroutineContext.ensureActive()

            val mounted = RootMountInstaller.mount(
                context = context,
                target = target,
                installed = installed,
                patchedApk = signed,
                onProgress = onProgress,
            )

            ApplyResult(
                packageName = target.packageName,
                appName = target.label,
                versionName = installed.versionName,
                versionCode = installed.versionCode,
                patchRelease = release.displayVersion,
                patchCount = selected.size,
                mountedNamespaces = mounted,
            )
        } finally {
            workRoot.deleteRecursively()
            context.cacheDir.listFiles()
                ?.filter { it.name.startsWith("tmp_ARSCLib-") }
                ?.forEach { it.deleteRecursively() }
        }
    }

    private data class PreparedInput(
        val apk: File,
        val baseApk: File,
        val obbFiles: Map<String, File>,
    )

    private suspend fun copyStockBase(
        context: Context,
        target: TargetApp,
        installed: InstalledApp,
        workRoot: File,
        onProgress: (PatchProgress) -> Unit,
    ): File {
        onProgress(
            PatchProgress(
                "Reading the installed APK",
                "${target.label} ${installed.versionName ?: installed.versionCode}",
            )
        )
        val stockBase = File(workRoot, "base.apk")
        if (!RootMountInstaller.copyStockApk(
                context = context,
                packageName = target.packageName,
                sourcePath = installed.baseApkPath,
                target = stockBase,
            )
        ) {
            error("Could not read the installed APK of ${target.label} as root")
        }
        if (!isStockApk(context, target.packageName, stockBase, installed)) {
            error(
                "The APK at ${installed.baseApkPath} is not the stock signed build of " +
                    target.label
            )
        }
        return stockBase
    }

    private fun mergeSplits(
        installed: InstalledApp,
        stockBase: File,
        workRoot: File,
        onProgress: (PatchProgress) -> Unit,
    ): PreparedInput {
        val splitPaths = installed.splitApkPaths
        if (splitPaths.isEmpty()) {
            return PreparedInput(stockBase, stockBase, emptyMap())
        }
        val splits = splitPaths.map(::File)
        val missing = splits.firstOrNull { !it.isFile || it.length() == 0L }
        if (missing != null) {
            error("Could not read split APK ${missing.name} of ${installed.target.label}")
        }
        onProgress(PatchProgress("Merging split APKs"))
        val archive = File(workRoot, "${installed.target.packageName}.apks")
        writeApksArchive(stockBase, splits, archive)
        val merger = ApkMerger(AndroidMorpheLogger)
        val merged = merger.mergeBundle(archive, workRoot)
        return PreparedInput(merged.apk, stockBase, merged.obbFiles)
    }

    /**
     * Picks the Morphe patches for the installed version, version code, form factor and
     * architecture that are available for a root MOUNT install. Patches can declare themselves
     * unavailable or required for a given installer and architecture; for example, "GmsCore
     * support" is only for non-root installs and renames the package, so the official bundle
     * marks it unavailable for MOUNT. A package-specific patch must support the installed
     * version, otherwise the app is refused. With [requestedPatchNames] null the bundle defaults
     * are used; otherwise the requested compatible patches plus required patches are used.
     */
    private fun selectPatches(
        patches: Collection<Patch>,
        target: TargetApp,
        installed: InstalledApp,
        baseApk: File,
        release: PatchRelease,
        requestedPatchNames: Set<String>? = null,
        architecture: ApkArchitecture = apkArchitecture(installed, baseApk),
    ): List<Patch> {
        val packageName = target.packageName
        val relevant = patches.filter { it.appliesTo(packageName) }
        val formFactor = runCatching {
            relevant.narrowingFormFactor(packageName, baseApk)
        }.getOrNull()

        val packageSpecific = patches.filter { patch ->
            patch.compatibility.orEmpty().any { it.packageName == packageName }
        }
        if (packageSpecific.isEmpty()) {
            error(
                "Morphe patches ${release.displayVersion} contain no patches for ${target.label}"
            )
        }
        val supportsInstalled = PatchCompatibility.supportsInstalledVersion(
            patches = patches,
            packageName = packageName,
            versionName = installed.versionName,
            versionCode = installed.versionCode,
            formFactor = formFactor,
        )
        if (!supportsInstalled) {
            val supported = PatchCompatibility.supportedVersionLabels(
                patches = patches,
                packageName = packageName,
                formFactor = formFactor,
            )
            val installedLabel = installed.versionName ?: installed.versionCode.toString()
            error(
                "Installed ${target.label} $installedLabel is not supported by " +
                    "Morphe patches ${release.displayVersion}" +
                    if (supported.isEmpty()) {
                        ""
                    } else {
                        ". Supported versions: ${supported.joinToString()}"
                    }
            )
        }

        val candidates = PatchCompatibility.mountCandidates(
            patches = patches,
            packageName = packageName,
            versionName = installed.versionName,
            versionCode = installed.versionCode,
            formFactor = formFactor,
            architecture = architecture,
        )
        if (candidates.isEmpty()) {
            error(
                "No Morphe patches for ${target.label} " +
                    "${installed.versionName ?: installed.versionCode} are available for a root " +
                    "mount with patches ${release.displayVersion}"
            )
        }

        val requested = requestedPatchNames
            ?.filter { it.isNotBlank() }
            ?.toSet()
        val selectedCandidates = if (requested == null) {
            candidates.filter { it.option.isDefaultSelected }
        } else {
            if (requested.isEmpty()) {
                error("Select at least one Morphe patch for ${target.label}")
            }
            val availableNames = candidates.mapTo(mutableSetOf()) { it.option.name }
            val unavailable = requested.filterNot { it in availableNames }.sorted()
            if (unavailable.isNotEmpty()) {
                error(
                    "Selected patches are not available for ${target.label} " +
                        "${installed.versionName ?: installed.versionCode} with patches " +
                        "${release.displayVersion}: ${unavailable.joinToString()}"
                )
            }
            candidates.filter { it.option.isRequired || it.option.name in requested }
        }
        val selected = selectedCandidates.map { it.patch }
        if (selected.isEmpty()) {
            error(
                "No Morphe patches for ${target.label} " +
                    "${installed.versionName ?: installed.versionCode} are enabled for a root " +
                    "mount with patches ${release.displayVersion}"
            )
        }
        return selected
    }

    /**
     * Primary ABI of the installed app that the patched APK will contain. Availability resolvers
     * use [ApkArchitecture]; a bundle without any native libraries is [ApkArchitecture.UNIVERSAL].
     */
    private fun apkArchitecture(
        installed: InstalledApp,
        baseApk: File,
    ): ApkArchitecture {
        val presentAbis = mutableSetOf<String>()
        (listOf(baseApk) + installed.splitApkPaths.map(::File)).forEach { archive ->
            if (!archive.isFile) return@forEach
            runCatching {
                ZipFile(archive).use { zip ->
                    zip.entries().asSequence().forEach { entry ->
                        val name = entry.name
                        if (name.startsWith("lib/")) {
                            val abi = name.removePrefix("lib/").substringBefore('/')
                            if (abi.isNotEmpty() && abi != name) presentAbis += abi
                        }
                    }
                }
            }
        }
        val priority = Build.SUPPORTED_ABIS.toList() +
            listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        val abi = priority.firstOrNull { it in presentAbis }
            ?: return ApkArchitecture.UNIVERSAL
        return when (abi) {
            "arm64-v8a" -> ApkArchitecture.ARM64_V8A
            "armeabi-v7a" -> ApkArchitecture.ARMEABI_V7A
            "x86_64" -> ApkArchitecture.X86_64
            "x86" -> ApkArchitecture.X86
            else -> ApkArchitecture.UNIVERSAL
        }
    }

    /**
     * Whether [file] is the stock build PackageManager has installed, told apart from a patched
     * APK by its signing certificate and version code.
     */
    @Suppress("DEPRECATION")
    private fun isStockApk(
        context: Context,
        packageName: String,
        file: File,
        installed: InstalledApp,
    ): Boolean {
        val manager = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archive = manager.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
        if (archive.packageName != packageName) return false
        val live = runCatching { manager.getPackageInfo(packageName, flags) }.getOrNull()
            ?: return false
        val expected = signaturesOf(live)
        val actual = signaturesOf(archive)
        if (expected.isEmpty() || actual != expected) return false
        return archive.longVersionCodeCompat() == installed.versionCode &&
            live.longVersionCodeCompat() == installed.versionCode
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

    private fun validatePatchedApk(
        context: Context,
        target: TargetApp,
        installed: InstalledApp,
        apk: File,
    ) {
        if (!apk.isFile || apk.length() == 0L) {
            error("The patched APK was not written")
        }
        val archive = context.packageManager.getPackageArchiveInfo(
            apk.absolutePath,
            PackageManager.GET_META_DATA,
        ) ?: error("The patched APK could not be read")
        if (archive.packageName != target.packageName) {
            error(
                "The patched APK is for ${archive.packageName}, not ${target.packageName}"
            )
        }
        if (
            installed.versionName != null &&
            archive.versionName != null &&
            archive.versionName != installed.versionName
        ) {
            error(
                "The patched APK is version ${archive.versionName}, " +
                    "but ${installed.versionName} is installed"
            )
        }
        // A patch may legitimately bump the APK's version code (for example, the default
        // version-code patch), so only package identity and version name are checked here.
        return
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
