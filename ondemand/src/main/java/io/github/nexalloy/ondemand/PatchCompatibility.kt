package io.github.nexalloy.ondemand

import android.content.Context
import android.os.Build
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.FormFactor
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.appliesTo
import app.morphe.patcher.patch.compareVersions
import app.morphe.patcher.patch.loadPatchesFromDex
import app.morphe.patcher.patch.supports
import java.io.File

internal data class CompatibilitySnapshot(
    val supportedVersions: Map<String, List<String>>,
    val downloadVersions: Map<String, String?>,
)

/**
 * Compatibility data is always read from the downloaded Morphe bundle, never from versions
 * hardcoded in this app. Updating the cached bundle immediately changes every supported version.
 */
internal object PatchCompatibility {
    fun bundleFile(context: Context, release: PatchRelease): File =
        File(File(context.filesDir, "patches"), release.fileName)

    fun loadPatches(bundleFile: File): Set<Patch> {
        require(bundleFile.isFile) { "Cached patch bundle is missing" }
        return loadPatchesFromDex(setOf(bundleFile))
    }

    fun supportedTargets(
        patches: Collection<Patch>,
        packageName: String,
        formFactor: FormFactor = FormFactor.MOBILE,
    ): List<AppTarget> =
        patches.asSequence()
            .filter { it.appliesTo(packageName) }
            .flatMap { it.compatibility.orEmpty().asSequence() }
            .filter { compatibility ->
                compatibility.packageName == packageName &&
                    compatibility.supports(formFactor)
            }
            .flatMap { it.targets.asSequence() }
            .filter { it.version != null }
            .distinctBy { target ->
                target.version to target.versionCodes?.values?.sorted().orEmpty()
            }
            .sortedWith { a, b -> compareVersions(b.version, a.version) }
            .toList()

    /** Newest bundle-supported version of [packageName] that can run on [sdkInt]. */
    fun selectDownloadTarget(
        patches: Collection<Patch>,
        packageName: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
        formFactor: FormFactor = FormFactor.MOBILE,
    ): AppTarget? =
        supportedTargets(patches, packageName, formFactor)
            .firstOrNull { target ->
                val minSdk = target.minSdk
                minSdk == null || minSdk <= sdkInt
            }

    fun snapshot(context: Context, release: PatchRelease): CompatibilitySnapshot? {
        val patches = runCatching { loadPatches(bundleFile(context, release)) }.getOrNull()
            ?: return null
        return CompatibilitySnapshot(
            supportedVersions = TARGET_APPS.associate { target ->
                target.packageName to supportedTargets(patches, target.packageName)
                    .mapNotNull { it.version }
            },
            downloadVersions = TARGET_APPS.associate { target ->
                target.packageName to selectDownloadTarget(patches, target.packageName)
                    ?.version
            },
        )
    }
}
