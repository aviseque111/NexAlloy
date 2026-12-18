package io.github.nexalloy.ondemand

import android.content.Context
import android.os.Build
import app.morphe.patcher.patch.ApkArchitecture
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.FormFactor
import app.morphe.patcher.patch.InstallerType
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.PatchAvailability
import app.morphe.patcher.patch.appliesTo
import app.morphe.patcher.patch.compareVersions
import app.morphe.patcher.patch.defaultAvailability
import app.morphe.patcher.patch.loadPatchesFromDex
import app.morphe.patcher.patch.supports
import java.io.File

internal data class CompatibilitySnapshot(
    val supportedVersions: Map<String, List<String>>,
    val compatibleDownloadVersions: Map<String, List<String>>,
    val patchOptions: Map<String, List<PatchOption>>,
)

internal data class PatchOption(
    val name: String,
    val description: String?,
    val availability: PatchAvailability,
) {
    val isRequired: Boolean
        get() = availability == PatchAvailability.REQUIRED

    val isDefaultEnabled: Boolean
        get() = availability == PatchAvailability.ENABLED

    val isDefaultSelected: Boolean
        get() = availability == PatchAvailability.ENABLED ||
            availability == PatchAvailability.REQUIRED
}

internal data class MountPatchCandidate(
    val patch: Patch,
    val option: PatchOption,
)

/**
 * Compatibility data is always read from the downloaded Morphe bundle, never from versions
 * hardcoded in this app. Updating the cached bundle immediately changes every supported version,
 * and patch choices are computed for the installed app version, version code and architecture.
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

    /** Bundle-supported versions of [packageName] that can run on [sdkInt], newest first. */
    fun downloadableVersions(
        patches: Collection<Patch>,
        packageName: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
        formFactor: FormFactor = FormFactor.MOBILE,
    ): List<String> =
        supportedTargets(patches, packageName, formFactor)
            .filter { target ->
                val minSdk = target.minSdk
                minSdk == null || minSdk <= sdkInt
            }
            .mapNotNull { it.version }
            .distinct()

    /**
     * Newest bundle-supported version of [packageName] that can run on [sdkInt], or the requested
     * bundle-supported version when [requestedVersion] is not null.
     */
    fun selectDownloadTarget(
        patches: Collection<Patch>,
        packageName: String,
        requestedVersion: String? = null,
        sdkInt: Int = Build.VERSION.SDK_INT,
        formFactor: FormFactor = FormFactor.MOBILE,
    ): AppTarget? =
        supportedTargets(patches, packageName, formFactor)
            .firstOrNull { target ->
                val minSdk = target.minSdk
                (requestedVersion == null ||
                    target.version?.equals(requestedVersion, ignoreCase = true) == true) &&
                    (minSdk == null || minSdk <= sdkInt)
            }

    /** Whether any package-specific patch declares the installed version and form factor. */
    fun supportsInstalledVersion(
        patches: Collection<Patch>,
        packageName: String,
        versionName: String?,
        versionCode: Long,
        formFactor: FormFactor? = FormFactor.MOBILE,
    ): Boolean =
        patches.any { patch ->
            patch.compatibility.orEmpty().any { compatibility ->
                compatibility.packageName == packageName &&
                    (formFactor == null || compatibility.supports(formFactor)) &&
                    compatibility.supports(versionName, versionCode)
            }
        }

    /** Version names declared for [packageName] and [formFactor], newest first. */
    fun supportedVersionLabels(
        patches: Collection<Patch>,
        packageName: String,
        formFactor: FormFactor? = FormFactor.MOBILE,
    ): List<String> =
        patches.asSequence()
            .filter { patch ->
                patch.compatibility.orEmpty().any { it.packageName == packageName }
            }
            .flatMap { it.compatibility.orEmpty().asSequence() }
            .filter { compatibility ->
                compatibility.packageName == packageName &&
                    (formFactor == null || compatibility.supports(formFactor))
            }
            .flatMap { it.targets.asSequence() }
            .mapNotNull { it.version }
            .distinct()
            .sortedWith { a, b -> compareVersions(b, a) }
            .toList()

    /**
     * Morphe patches that apply to [packageName] at the exact installed [versionName],
     * [versionCode] and [formFactor] for a root MOUNT install with [architecture].
     *
     * Patches declare their availability per installer and architecture. UNAVAILABLE patches
     * (such as "GmsCore support" for MOUNT) are omitted; ENABLED and REQUIRED are selected by
     * default, while DISABLED patches can be selected manually. Patches with the same name are
     * collapsed to the one most specific to [packageName].
     */
    fun mountCandidates(
        patches: Collection<Patch>,
        packageName: String,
        versionName: String?,
        versionCode: Long,
        formFactor: FormFactor? = FormFactor.MOBILE,
        architecture: ApkArchitecture = ApkArchitecture.UNIVERSAL,
    ): List<MountPatchCandidate> {
        val candidates = mutableListOf<MountPatchCandidate>()
        for (patch in patches) {
            if (!patch.appliesTo(packageName)) continue
            val name = patch.name?.takeIf { it.isNotBlank() } ?: continue
            if (!patch.appliesTo(packageName, formFactor)) continue
            if (!patch.supports(packageName, versionName, versionCode, formFactor)) continue
            val availability = availabilityForMount(patch, architecture)
            if (availability == PatchAvailability.UNAVAILABLE) continue
            candidates += MountPatchCandidate(
                patch = patch,
                option = PatchOption(
                    name = name,
                    description = patch.description?.trim()?.takeIf { it.isNotEmpty() },
                    availability = availability,
                ),
            )
        }
        return candidates
            .groupBy { it.option.name }
            .values
            .map { sameName ->
                sameName.maxByOrNull { candidate ->
                    candidate.patch.compatibility.orEmpty().count { it.packageName == packageName }
                } ?: sameName.first()
            }
            .sortedBy { it.option.name }
    }

    private fun availabilityForMount(
        patch: Patch,
        architecture: ApkArchitecture,
    ): PatchAvailability {
        val resolver = patch.availability ?: defaultAvailability(patch.default)
        return resolver.resolve(InstallerType.MOUNT, architecture)
    }

    fun architectureOf(primaryAbi: String?): ApkArchitecture =
        when (primaryAbi?.lowercase()) {
            "arm64-v8a" -> ApkArchitecture.ARM64_V8A
            "armeabi-v7a" -> ApkArchitecture.ARMEABI_V7A
            "x86_64" -> ApkArchitecture.X86_64
            "x86" -> ApkArchitecture.X86
            else -> ApkArchitecture.UNIVERSAL
        }

    fun snapshot(
        context: Context,
        release: PatchRelease,
        installed: Map<String, InstalledApp?> = installedApps(context),
    ): CompatibilitySnapshot? {
        val patches = runCatching { loadPatches(bundleFile(context, release)) }.getOrNull()
            ?: return null
        return CompatibilitySnapshot(
            supportedVersions = TARGET_APPS.associate { target ->
                target.packageName to supportedTargets(patches, target.packageName)
                    .mapNotNull { it.version }
                    .distinct()
            },
            compatibleDownloadVersions = TARGET_APPS.associate { target ->
                target.packageName to downloadableVersions(patches, target.packageName)
            },
            patchOptions = TARGET_APPS.associate { target ->
                val app = installed[target.packageName]
                val options = if (app == null) {
                    emptyList()
                } else if (!supportsInstalledVersion(
                        patches = patches,
                        packageName = target.packageName,
                        versionName = app.versionName,
                        versionCode = app.versionCode,
                        formFactor = FormFactor.MOBILE,
                    )
                ) {
                    emptyList()
                } else {
                    mountCandidates(
                        patches = patches,
                        packageName = target.packageName,
                        versionName = app.versionName,
                        versionCode = app.versionCode,
                        formFactor = FormFactor.MOBILE,
                        architecture = architectureOf(app.primaryAbi),
                    ).map { it.option }
                }
                target.packageName to options
            },
        )
    }
}
