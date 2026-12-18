@file:OptIn(ExperimentalMaterial3Api::class)

package io.github.nexalloy.ondemand

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

private enum class RootStatus { CHECKING, GRANTED, DENIED }

private data class ManualPatchSelection(
    val fingerprint: String,
    val names: Set<String>,
)

/**
 * Manual patch choices belong to one installed app build and one cached patch bundle.
 * Installing another app version, changing its ABI or updating the bundle changes the
 * fingerprint, so stale choices are never applied to the new version.
 */
private fun patchSelectionFingerprint(
    packageName: String,
    installed: InstalledApp?,
    release: PatchRelease?,
): String? {
    if (installed == null || release == null) return null
    return listOf(
        packageName,
        installed.versionName.orEmpty(),
        installed.versionCode.toString(),
        installed.primaryAbi.orEmpty(),
        release.fileName,
        release.sha256,
    ).joinToString("|")
}

private fun toggleSelection(selected: Set<String>, name: String, enable: Boolean): Set<String> =
    if (enable) selected + name else selected - name

class MainActivity : ComponentActivity() {
    private var resumeTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OnDemandTheme {
                OnDemandScreen(resumeTick = resumeTick)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
    }
}

@Composable
private fun OnDemandScreen(resumeTick: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by OnDemandController.state.collectAsState()
    var rootStatus by remember { mutableStateOf<RootStatus?>(null) }
    var cachedRelease by remember { mutableStateOf<PatchRelease?>(null) }
    var installed by remember { mutableStateOf<Map<String, InstalledApp?>?>(null) }
    var compatibility by remember { mutableStateOf<CompatibilitySnapshot?>(null) }
    var selectedPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var manualPatchSelections by remember {
        mutableStateOf<Map<String, ManualPatchSelection>>(emptyMap())
    }
    var manualDownloadVersions by remember {
        mutableStateOf<Map<String, String>>(emptyMap())
    }
    var showPatchPicker by remember { mutableStateOf(false) }
    var showVersionPicker by remember { mutableStateOf(false) }
    var pendingDownloadPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDownloadVersion by rememberSaveable { mutableStateOf<String?>(null) }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}
    val storagePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val packageName = pendingDownloadPackage
        val version = pendingDownloadVersion
        pendingDownloadPackage = null
        pendingDownloadVersion = null
        if (packageName != null) {
            val target = TARGET_APPS.firstOrNull { it.packageName == packageName }
            if (target != null) {
                if (granted) {
                    OnDemandService.downloadApk(context, target, version)
                } else {
                    OnDemandController.fail(
                        context.getString(R.string.result_failed),
                        context.getString(R.string.error_storage_permission),
                    )
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LaunchedEffect(uiState.cacheRevision) {
        cachedRelease = withContext(Dispatchers.IO) { PatchRepository.cached(context) }
    }

    LaunchedEffect(cachedRelease, installed) {
        val release = cachedRelease
        val apps = installed
        if (release == null || apps == null) {
            compatibility = null
            return@LaunchedEffect
        }
        compatibility = null
        compatibility = withContext(Dispatchers.IO) {
            runCatching {
                PatchCompatibility.snapshot(context, release, apps)
            }.getOrNull()
        }
    }

    // Drop manual choices that no longer match the installed version, bundle or device list.
    LaunchedEffect(compatibility, installed, cachedRelease) {
        val apps = installed
        val release = cachedRelease
        val snapshot = compatibility
        if (apps != null && release != null) {
            val fingerprints = TARGET_APPS.associate { target ->
                target.packageName to patchSelectionFingerprint(
                    packageName = target.packageName,
                    installed = apps[target.packageName],
                    release = release,
                )
            }
            val filteredPatches = manualPatchSelections.filter { (packageName, selection) ->
                fingerprints[packageName]?.let { it == selection.fingerprint } == true
            }
            if (filteredPatches.size != manualPatchSelections.size) {
                manualPatchSelections = filteredPatches
            }
        }
        if (snapshot != null) {
            val filteredDownloads = manualDownloadVersions.filter { (packageName, version) ->
                version in snapshot.compatibleDownloadVersions[packageName].orEmpty()
            }
            if (filteredDownloads.size != manualDownloadVersions.size) {
                manualDownloadVersions = filteredDownloads
            }
        }
    }

    LaunchedEffect(resumeTick) {
        if (resumeTick == 0) return@LaunchedEffect
        cachedRelease = withContext(Dispatchers.IO) { PatchRepository.cached(context) }
        installed = withContext(Dispatchers.IO) { installedApps(context) }
        if (rootStatus != RootStatus.GRANTED) {
            rootStatus = RootStatus.CHECKING
            val granted = withContext(Dispatchers.IO) { RootShell.hasRoot(context.cacheDir) }
            rootStatus = if (granted) RootStatus.GRANTED else RootStatus.DENIED
        }
    }

    fun checkRoot() {
        if (rootStatus == RootStatus.CHECKING) return
        rootStatus = RootStatus.CHECKING
        scope.launch {
            val granted = withContext(Dispatchers.IO) { RootShell.hasRoot(context.cacheDir) }
            rootStatus = if (granted) RootStatus.GRANTED else RootStatus.DENIED
        }
    }

    fun startDownload(app: TargetApp, requestedVersion: String?) {
        if (uiState.running) return
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownloadPackage = app.packageName
            pendingDownloadVersion = requestedVersion
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            OnDemandService.downloadApk(context, app, requestedVersion)
        }
    }

    val selectedApp = TARGET_APPS.firstOrNull { it.packageName == selectedPackage }
    val selectedInstalled = installed?.get(selectedPackage)
    val selectedRelease = cachedRelease
    val selectedOptions = selectedApp
        ?.let { compatibility?.patchOptions?.get(it.packageName) }
        .orEmpty()
    val selectionFingerprint = selectedApp?.let { app ->
        patchSelectionFingerprint(app.packageName, selectedInstalled, selectedRelease)
    }
    val selectedManualSelection = selectedApp?.let { app ->
        manualPatchSelections[app.packageName]?.takeIf {
            it.fingerprint == selectionFingerprint
        }
    }
    val optionNames = selectedOptions.map { it.name }.toSet()
    val requiredOptionNames = selectedOptions
        .filter { it.isRequired }
        .map { it.name }
        .toSet()
    val defaultOptionNames = selectedOptions
        .filter { it.isDefaultSelected }
        .map { it.name }
        .toSet()
    val activeManualNames: Set<String>? = if (compatibility != null) {
        selectedManualSelection?.let { selection ->
            (selection.names + requiredOptionNames)
                .filter { it in optionNames }
                .toSet()
        }
    } else {
        null
    }
    val autoPatchCount = defaultOptionNames.size
    val selectedVersions = selectedApp
        ?.let { compatibility?.compatibleDownloadVersions?.get(it.packageName) }
        .orEmpty()
    val selectedNewestVersion = selectedVersions.firstOrNull()
    val selectedManualDownloadVersion = selectedApp?.let { app ->
        manualDownloadVersions[app.packageName]?.takeIf { it in selectedVersions }
    }
    val selectedDownloadVersion = selectedManualDownloadVersion ?: selectedNewestVersion

    val patchSelectionReady = when {
        selectedApp == null || selectedInstalled == null -> false
        compatibility == null -> true
        selectedOptions.isEmpty() -> false
        activeManualNames != null -> activeManualNames.isNotEmpty()
        else -> autoPatchCount > 0
    }
    val canApply = rootStatus == RootStatus.GRANTED &&
        selectedApp != null &&
        selectedInstalled != null &&
        !uiState.running &&
        patchSelectionReady

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.app_name),
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            SectionCard(title = stringResource(R.string.section_root)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when (rootStatus) {
                        null, RootStatus.CHECKING -> {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = stringResource(R.string.root_checking),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }

                        RootStatus.GRANTED -> {
                            Text(
                                text = stringResource(R.string.root_granted),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }

                        RootStatus.DENIED -> {
                            Text(
                                text = stringResource(R.string.root_denied),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.root_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = ::checkRoot,
                    enabled = rootStatus != RootStatus.CHECKING && !uiState.running,
                ) {
                    Text(stringResource(R.string.action_check_root))
                }
            }

            SectionCard(title = stringResource(R.string.section_patches)) {
                val release = cachedRelease
                Text(
                    text = if (release == null) {
                        stringResource(R.string.patches_none)
                    } else {
                        stringResource(R.string.patches_cached, release.displayVersion)
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                if (release != null) {
                    val sizeMb = release.size?.let {
                        String.format(Locale.US, "%.1f", it / 1048576.0)
                    } ?: "?"
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.patches_details,
                            release.assetName,
                            sizeMb,
                            release.sha256.take(12),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.patches_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = { OnDemandService.update(context) },
                    enabled = !uiState.running,
                ) {
                    Text(stringResource(R.string.action_update_patches))
                }
            }

            SectionCard(title = stringResource(R.string.section_choose_app)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (app in TARGET_APPS) {
                        val appInstalled = installed?.get(app.packageName)
                        val isSelected = selectedPackage == app.packageName
                        val enabled = !uiState.running
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = enabled) {
                                    selectedPackage = app.packageName
                                },
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surface
                                },
                            ),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = null,
                                    enabled = enabled,
                                )
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 8.dp),
                                ) {
                                    Text(
                                        text = app.label,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                    Text(
                                        text = when {
                                            installed == null ->
                                                stringResource(R.string.app_checking)

                                            appInstalled == null ->
                                                stringResource(R.string.app_not_installed)

                                            else -> stringResource(
                                                R.string.app_installed,
                                                appInstalled.versionName
                                                    ?: appInstalled.versionCode.toString(),
                                            )
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                                .copy(alpha = 0.8f)
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            SectionCard(title = stringResource(R.string.section_download)) {
                val app = selectedApp
                if (app == null) {
                    Text(
                        text = stringResource(R.string.download_select_app),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val versions = selectedVersions
                    if (compatibility == null) {
                        Text(
                            text = stringResource(R.string.download_versions_unknown),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (versions.isEmpty()) {
                        Text(
                            text = stringResource(
                                R.string.download_no_compatible_version,
                                app.label,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        val shown = versions.take(8).joinToString(", ")
                        val suffix = if (versions.size > 8) {
                            ", +${versions.size - 8} more"
                        } else {
                            ""
                        }
                        Text(
                            text = stringResource(
                                R.string.download_supported_versions,
                                shown + suffix,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val activeVersion = selectedDownloadVersion
                    if (compatibility != null && versions.isNotEmpty() && activeVersion != null) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val versionText = if (selectedManualDownloadVersion != null) {
                                stringResource(
                                    R.string.download_version_manual,
                                    selectedManualDownloadVersion,
                                )
                            } else {
                                stringResource(R.string.download_version_automatic, activeVersion)
                            }
                            Text(
                                text = stringResource(R.string.download_target_version, versionText),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = { showVersionPicker = true },
                                enabled = !uiState.running,
                            ) {
                                Text(stringResource(R.string.action_change_version))
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.download_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    val downloadEnabled = !uiState.running &&
                        (compatibility == null || versions.isNotEmpty())
                    Button(
                        onClick = { startDownload(app, selectedManualDownloadVersion) },
                        enabled = downloadEnabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                    ) {
                        Text(
                            text = if (activeVersion != null) {
                                stringResource(
                                    R.string.action_download_for_version,
                                    app.label,
                                    activeVersion,
                                )
                            } else {
                                stringResource(R.string.action_download_for, app.label)
                            },
                        )
                    }
                }
            }

            SectionCard(title = stringResource(R.string.section_apply)) {
                val app = selectedApp
                if (app == null) {
                    Text(
                        text = stringResource(R.string.action_select_app),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val installedApp = selectedInstalled
                    when {
                        installed == null -> Text(
                            text = stringResource(R.string.app_checking),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        installedApp == null -> Text(
                            text = stringResource(R.string.app_not_installed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        compatibility == null -> Text(
                            text = stringResource(
                                if (cachedRelease == null) {
                                    R.string.apply_no_bundle_cached
                                } else {
                                    R.string.apply_compatibility_loading
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        selectedOptions.isEmpty() -> {
                            val installedLabel =
                                installedApp.versionName ?: installedApp.versionCode.toString()
                            Text(
                                text = stringResource(
                                    R.string.apply_no_compatible_patches,
                                    app.label,
                                    installedLabel,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                            val supported = compatibility
                                ?.supportedVersions
                                ?.get(app.packageName)
                                .orEmpty()
                            if (supported.isNotEmpty()) {
                                val shown = supported.take(8).joinToString(", ")
                                val suffix = if (supported.size > 8) {
                                    ", +${supported.size - 8} more"
                                } else {
                                    ""
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = stringResource(
                                        R.string.apply_supported_versions,
                                        shown + suffix,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        else -> {
                            val manualMode = activeManualNames != null
                            val selectedCount = activeManualNames?.size ?: autoPatchCount
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                RadioChoiceCard(
                                    selected = !manualMode,
                                    enabled = !uiState.running,
                                    title = stringResource(R.string.apply_mode_automatic),
                                    summary = stringResource(
                                        R.string.apply_auto_summary,
                                        autoPatchCount,
                                    ),
                                    onClick = {
                                        manualPatchSelections =
                                            manualPatchSelections - app.packageName
                                    },
                                )
                                RadioChoiceCard(
                                    selected = manualMode,
                                    enabled = !uiState.running,
                                    title = stringResource(R.string.apply_mode_manual),
                                    summary = if (manualMode) {
                                        stringResource(
                                            R.string.apply_manual_summary,
                                            activeManualNames?.size ?: 0,
                                            selectedOptions.size,
                                        )
                                    } else {
                                        stringResource(R.string.apply_manual_mode_summary)
                                    },
                                    onClick = {
                                        if (!manualMode) {
                                            val fingerprint = selectionFingerprint
                                            if (fingerprint != null) {
                                                val selection = ManualPatchSelection(
                                                    fingerprint = fingerprint,
                                                    names = defaultOptionNames,
                                                )
                                                manualPatchSelections =
                                                    manualPatchSelections +
                                                        (app.packageName to selection)
                                            }
                                        }
                                    },
                                )
                                OutlinedButton(
                                    onClick = { showPatchPicker = true },
                                    enabled = !uiState.running,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        stringResource(
                                            R.string.apply_choose_patches,
                                            selectedCount,
                                            selectedOptions.size,
                                        ),
                                    )
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = stringResource(
                                    R.string.apply_patch_selection_note,
                                    cachedRelease?.displayVersion.orEmpty(),
                                    app.label,
                                    installedApp.versionName
                                        ?: installedApp.versionCode.toString(),
                                    installedApp.versionCode,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (manualMode && activeManualNames != null &&
                                activeManualNames.isEmpty()
                            ) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.apply_no_patches_selected),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            } else if (!manualMode && autoPatchCount == 0) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.apply_no_default_patches),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = {
                        selectedApp?.let { app ->
                            OnDemandService.apply(context, app, activeManualNames)
                        }
                    },
                    enabled = canApply,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                ) {
                    Text(
                        text = if (selectedApp == null) {
                            stringResource(R.string.action_select_app)
                        } else {
                            stringResource(R.string.action_apply_to, selectedApp.label)
                        },
                    )
                }
                if (rootStatus != RootStatus.GRANTED) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.apply_root_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.apply_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(8.dp))
        }
    }

    val patchApp = selectedApp
    val patchInstalled = selectedInstalled
    if (showPatchPicker && patchApp != null && patchInstalled != null &&
        selectedOptions.isNotEmpty()
    ) {
        PatchPickerDialog(
            appLabel = patchApp.label,
            versionLabel = patchInstalled.versionName ?: patchInstalled.versionCode.toString(),
            options = selectedOptions,
            initialSelection = activeManualNames ?: defaultOptionNames,
            onDismiss = { showPatchPicker = false },
            onConfirm = { chosen ->
                val fingerprint = selectionFingerprint
                if (fingerprint != null) {
                    val selection = ManualPatchSelection(
                        fingerprint = fingerprint,
                        names = chosen,
                    )
                    manualPatchSelections =
                        manualPatchSelections + (patchApp.packageName to selection)
                }
                showPatchPicker = false
            },
        )
    }

    val versionApp = selectedApp
    if (showVersionPicker && versionApp != null && selectedVersions.isNotEmpty()) {
        VersionPickerDialog(
            appLabel = versionApp.label,
            versions = selectedVersions,
            newest = selectedNewestVersion,
            selectedVersion = selectedManualDownloadVersion,
            onDismiss = { showVersionPicker = false },
            onConfirm = { version ->
                manualDownloadVersions = if (version == null) {
                    manualDownloadVersions - versionApp.packageName
                } else {
                    manualDownloadVersions + (versionApp.packageName to version)
                }
                showVersionPicker = false
            },
        )
    }

    if (uiState.running) {
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
            ),
            title = {
                Text(uiState.title.ifBlank { stringResource(R.string.progress_working) })
            },
            text = {
                Column {
                    val detail = uiState.detail
                    if (!detail.isNullOrBlank()) {
                        Text(detail, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(16.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 3.dp,
                        )
                        val fraction = uiState.fraction
                        if (fraction != null) {
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = "${(fraction * 100).roundToInt()}%",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            },
            confirmButton = {},
        )
    }

    uiState.message?.let { message ->
        AlertDialog(
            onDismissRequest = { OnDemandController.dismissMessage() },
            title = { Text(message.title) },
            text = { Text(message.text) },
            confirmButton = {
                TextButton(onClick = { OnDemandController.dismissMessage() }) {
                    Text(stringResource(R.string.action_ok))
                }
            },
        )
    }
}

@Composable
private fun RadioChoiceCard(
    selected: Boolean,
    enabled: Boolean,
    title: String,
    summary: String,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 8.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

@Composable
private fun PatchPickerDialog(
    appLabel: String,
    versionLabel: String,
    options: List<PatchOption>,
    initialSelection: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit,
) {
    val required = remember(options) {
        options.filter { it.isRequired }.map { it.name }.toSet()
    }
    val optionNames = remember(options) { options.map { it.name }.toSet() }
    var selected by remember(options, initialSelection, required) {
        mutableStateOf((initialSelection + required).filter { it in optionNames }.toSet())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.choose_patches_title, appLabel, versionLabel))
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(
                        R.string.choose_patches_count,
                        selected.size,
                        options.size,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (option in options) {
                        val requiredOption = option.isRequired
                        val checked = requiredOption || option.name in selected
                        val enabled = !requiredOption
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(enabled = enabled) {
                                    selected = toggleSelection(
                                        selected = selected,
                                        name = option.name,
                                        enable = !checked,
                                    )
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = if (requiredOption) {
                                    null
                                } else {
                                    { value: Boolean ->
                                        selected = toggleSelection(
                                            selected = selected,
                                            name = option.name,
                                            enable = value,
                                        )
                                    }
                                },
                                enabled = enabled,
                            )
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 8.dp),
                            ) {
                                Text(
                                    text = option.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                option.description?.let { description ->
                                    Text(
                                        text = description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                                val status = when {
                                    requiredOption ->
                                        stringResource(R.string.patch_status_required)

                                    option.isDefaultEnabled ->
                                        stringResource(R.string.patch_status_default)

                                    else ->
                                        stringResource(R.string.patch_status_optional)
                                }
                                Text(
                                    text = status,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (requiredOption) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                        }
                    }
                }
                if (selected.isEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.apply_no_patches_selected),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm((selected + required).filter { it in optionNames }.toSet())
                },
                enabled = selected.isNotEmpty(),
            ) {
                Text(stringResource(R.string.action_done))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = {
                        selected = options
                            .filter { it.isDefaultSelected }
                            .map { it.name }
                            .toSet()
                    },
                ) {
                    Text(stringResource(R.string.action_defaults))
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        },
    )
}

@Composable
private fun VersionPickerDialog(
    appLabel: String,
    versions: List<String>,
    newest: String?,
    selectedVersion: String?,
    onDismiss: () -> Unit,
    onConfirm: (String?) -> Unit,
) {
    var choice by remember(versions, selectedVersion) {
        mutableStateOf(selectedVersion?.takeIf { it in versions })
    }
    val autoDetail = if (newest != null) {
        stringResource(R.string.download_version_auto_detail, newest)
    } else {
        null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.download_version_dialog_title, appLabel))
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                RadioChoiceRow(
                    selected = choice == null,
                    title = stringResource(R.string.download_version_auto_option),
                    summary = autoDetail,
                    onClick = { choice = null },
                )
                for (version in versions) {
                    RadioChoiceRow(
                        selected = choice == version,
                        title = version,
                        summary = null,
                        onClick = { choice = version },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(choice) }) {
                Text(stringResource(R.string.action_done))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun RadioChoiceRow(
    selected: Boolean,
    title: String,
    summary: String?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
            if (summary != null) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                content = content,
            )
        }
    }
}
