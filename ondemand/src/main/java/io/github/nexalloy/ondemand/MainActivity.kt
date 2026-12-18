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
    var pendingDownloadPackage by rememberSaveable { mutableStateOf<String?>(null) }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}
    val storagePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val packageName = pendingDownloadPackage
        pendingDownloadPackage = null
        if (packageName != null) {
            val target = TARGET_APPS.firstOrNull { it.packageName == packageName }
            if (target != null) {
                if (granted) {
                    OnDemandService.downloadApk(context, target)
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

    LaunchedEffect(cachedRelease) {
        val release = cachedRelease
        compatibility = if (release == null) {
            null
        } else {
            withContext(Dispatchers.IO) { PatchCompatibility.snapshot(context, release) }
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

    fun startDownload(app: TargetApp) {
        if (uiState.running) return
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownloadPackage = app.packageName
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            OnDemandService.downloadApk(context, app)
        }
    }

    val selectedApp = TARGET_APPS.firstOrNull { it.packageName == selectedPackage }
    val selectedInstalled = installed?.get(selectedPackage)
    val canApply = rootStatus == RootStatus.GRANTED &&
        selectedApp != null &&
        selectedInstalled != null &&
        !uiState.running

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
                    val supported =
                        compatibility?.supportedVersions?.get(app.packageName).orEmpty()
                    val downloadVersion = compatibility?.downloadVersions?.get(app.packageName)
                    Text(
                        text = if (supported.isEmpty()) {
                            stringResource(R.string.download_versions_unknown)
                        } else {
                            val shown = supported.take(8).joinToString(", ")
                            val suffix = if (supported.size > 8) {
                                ", +${supported.size - 8} more"
                            } else {
                                ""
                            }
                            stringResource(
                                R.string.download_supported_versions,
                                shown + suffix,
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (downloadVersion != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = stringResource(
                                R.string.download_target_version,
                                downloadVersion,
                            ),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.download_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = { startDownload(app) },
                        enabled = !uiState.running,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                    ) {
                        Text(
                            text = if (downloadVersion != null) {
                                stringResource(
                                    R.string.action_download_for_version,
                                    app.label,
                                    downloadVersion,
                                )
                            } else {
                                stringResource(R.string.action_download_for, app.label)
                            },
                        )
                    }
                }
            }

            SectionCard(title = stringResource(R.string.section_apply)) {
                Button(
                    onClick = {
                        selectedApp?.let { app -> OnDemandService.apply(context, app) }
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
