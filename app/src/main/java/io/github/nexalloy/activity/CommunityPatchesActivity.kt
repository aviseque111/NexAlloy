@file:OptIn(ExperimentalMaterial3Api::class)

package io.github.nexalloy.activity

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.nexalloy.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

private enum class CommunitySort(val labelRes: Int) {
    Featured(R.string.community_sort_featured),
    New(R.string.community_sort_new),
    RecentlyUpdated(R.string.community_sort_updated),
    MostPatches(R.string.community_sort_patches),
    MostDownloads(R.string.community_sort_downloads),
    Alphabetical(R.string.community_sort_alphabetical),
}

class CommunityPatchesActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loading by mutableStateOf(true)
    private var error by mutableStateOf<String?>(null)
    private var catalogState by mutableStateOf<CommunityIndex?>(null)

    companion object {
        const val EXTRA_PACKAGE_NAME = "package_name_key"
        const val EXTRA_SCOPE_PACKAGES = "scope_packages_key"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val initialPackage = intent.getStringExtra(EXTRA_PACKAGE_NAME)
        val allowedPackages = intent.getStringArrayExtra(EXTRA_SCOPE_PACKAGES)?.toSet()
        setContent {
            NexAlloyTheme {
                CommunityPatchesScreen(
                    loading = loading,
                    error = error,
                    catalogState = catalogState,
                    initialPackage = initialPackage,
                    allowedPackages = allowedPackages,
                    onRetry = { loadCatalog(forceRefresh = true) },
                    onOpenUrl = ::openUrl,
                    onFinish = ::finish,
                )
            }
        }
        loadCatalog()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun loadCatalog(forceRefresh: Boolean = false) {
        if (loading && catalogState != null) return
        loading = true
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    CommunityCatalogRepository.load(this@CommunityPatchesActivity, forceRefresh)
                }
            }
            loading = false
            result.onSuccess { catalogState = it }
                .onFailure {
                    error = it.message ?: getString(R.string.community_load_error)
                }
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.community_open_failed, Toast.LENGTH_LONG).show()
        }
    }
}

private fun List<CommunityGroup>.sortedFor(sort: CommunitySort): List<CommunityGroup> {
    return when (sort) {
        CommunitySort.Featured -> sortedWith(
            compareBy<CommunityGroup> { it.bundle.hotRank ?: Int.MAX_VALUE }
                .thenByDescending { it.bundle.stars }
                .thenBy { it.bundle.name.lowercase() }
        )

        CommunitySort.Alphabetical -> sortedBy { it.bundle.name.lowercase() }
        CommunitySort.New -> sortedByDescending { it.bundle.firstSeen }
        CommunitySort.RecentlyUpdated -> sortedByDescending { it.bundle.updatedAt }
        CommunitySort.MostPatches -> sortedWith(
            compareByDescending<CommunityGroup> { it.patches.size }
                .thenByDescending { it.bundle.stars }
                .thenBy { it.bundle.name.lowercase() }
        )

        CommunitySort.MostDownloads -> sortedWith(
            compareByDescending<CommunityGroup> { it.bundle.stars }
                .thenByDescending { it.patches.size }
                .thenBy { it.bundle.name.lowercase() }
        )
    }
}

@Composable
private fun CommunityPatchesScreen(
    loading: Boolean,
    error: String?,
    catalogState: CommunityIndex?,
    initialPackage: String?,
    allowedPackages: Set<String>?,
    onRetry: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onFinish: () -> Unit,
) {
    val context = LocalContext.current
    var selectedPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var selection by remember { mutableStateOf<Map<String, Set<String>>>(emptyMap()) }
    val patchState by CommunityPatchController.state.collectAsState()
    var showProgressDialog by remember { mutableStateOf(true) }

    LaunchedEffect(patchState.running) {
        if (patchState.running) showProgressDialog = true
    }

    val availableApps = remember(catalogState, allowedPackages) {
        val apps = catalogState?.apps.orEmpty()
        // Without a scope snapshot no app is known to be enabled, as its patches could not run.
        if (allowedPackages == null) emptyMap() else apps.filterKeys { it in allowedPackages }
    }

    LaunchedEffect(availableApps, initialPackage) {
        if (selectedPackage == null &&
            initialPackage != null &&
            availableApps.containsKey(initialPackage)
        ) {
            selectedPackage = initialPackage
        }
    }
    LaunchedEffect(selectedPackage) {
        selection = selectedPackage?.let { CommunitySelectionStore.read(context, it) } ?: emptyMap()
    }

    val selectedApp = selectedPackage?.let { availableApps[it] }
    val groups = selectedApp?.let { catalogState?.groupsByPackage?.get(it.packageName) }.orEmpty()
    val selectedCount = selection.values.sumOf { it.size }

    BackHandler(enabled = selectedPackage != null) {
        selectedPackage = null
    }

    fun applySelection() {
        val app = selectedApp ?: return
        val selectedGroups = groups.filter { selection[it.key]?.isNotEmpty() == true }
        if (selectedGroups.isEmpty()) {
            Toast.makeText(context, R.string.community_no_selection, Toast.LENGTH_SHORT).show()
            return
        }

        // Saved before the run starts, so a failed or interrupted patch can be repeated later.
        CommunitySelectionStore.write(context, app.packageName, selection)
        CommunityPatchController.clearResult()
        CommunityPatchService.start(context, app.packageName, app.name)
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = selectedApp?.name
                            ?: stringResource(R.string.community_title),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (selectedPackage != null) selectedPackage = null else onFinish()
                        },
                    ) {
                        Icon(
                            imageVector = NexIcons.ArrowBack,
                            contentDescription = stringResource(R.string.settings_back),
                        )
                    }
                },
                actions = {
                    if (selectedPackage == null) {
                        IconButton(onClick = { onOpenUrl(COMMUNITY_PROJECT_URL) }) {
                            Icon(
                                imageVector = NexIcons.OpenInNew,
                                contentDescription = stringResource(R.string.community_open_website),
                            )
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        bottomBar = {
            if (selectedApp != null) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(
                        modifier = Modifier
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(
                                    R.string.community_selected_count,
                                    selectedCount,
                                    groups.sumOf { it.patches.size },
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                selection = groups.mapNotNull { group ->
                                    val names = group.patches
                                        .filter { it.default }
                                        .mapTo(linkedSetOf()) { it.name }
                                    if (names.isEmpty()) null else group.key to names
                                }.toMap()
                                CommunitySelectionStore.write(
                                    context,
                                    selectedApp.packageName,
                                    selection,
                                )
                            }) {
                                Text(stringResource(R.string.community_recommended))
                            }
                            TextButton(onClick = {
                                selection = emptyMap()
                                CommunitySelectionStore.clear(context, selectedApp.packageName)
                            }) {
                                Text(stringResource(R.string.community_clear))
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { applySelection() },
                                enabled = !patchState.running && selectedCount > 0,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = stringResource(R.string.community_reapply),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Button(
                                onClick = { applySelection() },
                                enabled = !patchState.running && selectedCount > 0,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = stringResource(R.string.community_update_patches),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
    ) { padding ->
        when {
            loading && catalogState == null -> LoadingContent(Modifier.padding(padding))
            error != null && catalogState == null -> ErrorContent(
                message = error,
                onRetry = onRetry,
                modifier = Modifier.padding(padding),
            )

            selectedApp != null -> CommunityGroupsContent(
                app = selectedApp,
                groups = groups,
                selection = selection,
                modifier = Modifier.padding(padding),
                onToggleGroup = { group, checked ->
                    selection = selection.toMutableMap().apply {
                        if (checked) {
                            put(group.key, group.patches.mapTo(linkedSetOf()) { it.name })
                        } else {
                            remove(group.key)
                        }
                    }
                    CommunitySelectionStore.write(context, selectedApp.packageName, selection)
                },
                onTogglePatch = { group, patch, checked ->
                    val current = selection[group.key].orEmpty().toMutableSet()
                    if (checked) current.add(patch.name) else current.remove(patch.name)
                    selection = selection.toMutableMap().apply {
                        if (current.isEmpty()) remove(group.key) else put(group.key, current)
                    }
                    CommunitySelectionStore.write(context, selectedApp.packageName, selection)
                },
                onOpenUrl = onOpenUrl,
            )

            else -> CommunityAppsContent(
                apps = availableApps.values.toList(),
                loading = loading,
                scopeUnavailable = allowedPackages == null,
                modifier = Modifier.padding(padding),
                onSelect = { selectedPackage = it.packageName },
            )
        }
    }

    if (patchState.running && showProgressDialog) {
        AlertDialog(
            onDismissRequest = { showProgressDialog = false },
            title = {
                Text(
                    patchState.title.ifBlank {
                        stringResource(R.string.community_patch_progress_title)
                    }
                )
            },
            text = {
                Column {
                    val detail = listOfNotNull(patchState.appName, patchState.detail)
                        .joinToString(" · ")
                    if (detail.isNotBlank()) {
                        Text(detail, style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(Modifier.height(16.dp))
                    CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                }
            },
            confirmButton = {
                TextButton(onClick = { showProgressDialog = false }) {
                    Text(stringResource(R.string.community_patch_background))
                }
            },
        )
    }

    patchState.error?.let { message ->
        AlertDialog(
            onDismissRequest = { CommunityPatchController.clearResult() },
            title = { Text(stringResource(R.string.community_patch_failed_title)) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { CommunityPatchController.clearResult() }) {
                    Text(stringResource(R.string.community_patch_done))
                }
            },
        )
    }

    patchState.success?.let { success ->
        AlertDialog(
            onDismissRequest = { CommunityPatchController.clearResult() },
            title = { Text(stringResource(R.string.community_patch_success_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.community_patch_success_message,
                        success.appName,
                        success.patchCount,
                        success.bundleCount,
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        CommunityPatchController.clearResult()
                        launchApp(context, success.packageName)
                    },
                ) {
                    Text(stringResource(R.string.community_patch_open_app))
                }
            },
            dismissButton = {
                TextButton(onClick = { CommunityPatchController.clearResult() }) {
                    Text(stringResource(R.string.community_patch_done))
                }
            },
        )
    }
}

private fun launchApp(context: Context, packageName: String) {
    val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return
    runCatching {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@Composable
private fun LoadingContent(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(Modifier.height(14.dp))
            Text(
                text = stringResource(R.string.community_loading),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ErrorContent(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(R.string.community_load_error),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            TextButton(onClick = onRetry) {
                Text(stringResource(R.string.community_retry))
            }
        }
    }
}

@Composable
private fun CommunityAppsContent(
    apps: List<CommunityAppInfo>,
    loading: Boolean,
    scopeUnavailable: Boolean,
    modifier: Modifier = Modifier,
    onSelect: (CommunityAppInfo) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val sortedApps = remember(apps) {
        apps.sortedWith(
            compareByDescending<CommunityAppInfo> { it.bundleCount }
                .thenBy { it.name.lowercase() }
        )
    }
    val filteredApps = remember(sortedApps, query) {
        val value = query.trim()
        if (value.isEmpty()) sortedApps else sortedApps.filter {
            it.name.contains(value, ignoreCase = true) ||
                it.packageName.contains(value, ignoreCase = true)
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "community_intro") {
            Column(horizontalAlignment = Alignment.Start) {
                Text(
                    text = stringResource(R.string.community_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item(key = "community_search") {
            TextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.community_search)) },
                leadingIcon = {
                    Icon(NexIcons.Search, contentDescription = null)
                },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { query = "" }) {
                            Icon(
                                NexIcons.Close,
                                contentDescription = stringResource(R.string.settings_clear_search),
                            )
                        }
                    }
                } else {
                    null
                },
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    focusedIndicatorColor = MaterialTheme.colorScheme.primary,
                    unfocusedIndicatorColor = MaterialTheme.colorScheme.outlineVariant,
                ),
                shape = RoundedCornerShape(16.dp),
            )
        }

        if (loading) {
            item(key = "community_refreshing") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.community_refreshing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (filteredApps.isEmpty() && !loading) {
            item(key = "community_no_apps") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = when {
                            scopeUnavailable -> stringResource(R.string.settings_scope_unavailable)
                            sortedApps.isEmpty() -> stringResource(R.string.community_no_apps)
                            else -> stringResource(R.string.community_no_matching_apps)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        items(filteredApps, key = { it.packageName }) { app ->
            CommunityAppRow(app = app, onClick = { onSelect(app) })
        }

        item(key = "community_bottom_space") {
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun CommunityAppRow(app: CommunityAppInfo, onClick: () -> Unit) {
    val context = LocalContext.current
    val icon = remember(app.packageName) { loadAppIcon(context, app.packageName) }
    val appMeta = stringResource(
        R.string.community_app_meta,
        app.bundleCount,
        app.patchCount,
    )
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(icon = icon, name = app.name)
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = app.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        if (!app.versionName.isNullOrBlank()) append("v${app.versionName} · ")
                        append(appMeta)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = NexIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CommunityGroupsContent(
    app: CommunityAppInfo,
    groups: List<CommunityGroup>,
    selection: Map<String, Set<String>>,
    modifier: Modifier = Modifier,
    onToggleGroup: (CommunityGroup, Boolean) -> Unit,
    onTogglePatch: (CommunityGroup, CommunityPatch, Boolean) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val context = LocalContext.current
    val icon = remember(app.packageName) { loadAppIcon(context, app.packageName) }
    var sort by rememberSaveable(app.packageName) { mutableStateOf(CommunitySort.Featured) }
    var sortExpanded by remember { mutableStateOf(false) }
    val sortedGroups = remember(groups, sort) { groups.sortedFor(sort) }
    val appMeta = stringResource(
        R.string.community_app_meta,
        app.bundleCount,
        app.patchCount,
    )

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "community_app_header") {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(icon = icon, name = app.name, size = 52)
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = app.name,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = buildString {
                                if (!app.versionName.isNullOrBlank()) append("v${app.versionName} · ")
                                append(appMeta)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        item(key = "community_groups_intro") {
            Text(
                text = stringResource(R.string.community_groups_intro, app.name),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        item(key = "community_sort") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.community_groups_title, sortedGroups.size),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Box {
                    TextButton(onClick = { sortExpanded = true }) {
                        Icon(
                            imageVector = NexIcons.Sort,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(sort.labelRes))
                        Icon(
                            imageVector = NexIcons.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = sortExpanded,
                        onDismissRequest = { sortExpanded = false },
                    ) {
                        CommunitySort.entries.forEach { option ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(option.labelRes),
                                        color = if (option == sort) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                },
                                onClick = {
                                    sort = option
                                    sortExpanded = false
                                },
                            )
                        }
                    }
                }
            }
        }

        items(
            sortedGroups,
            key = { "${it.bundle.repo.ifBlank { it.bundle.name }}-${it.order}" },
        ) { group ->
            CommunityBundleCard(
                group = group,
                appName = app.name,
                isFeatured = sort == CommunitySort.Featured && sortedGroups.indexOf(group) < 3,
                selection = selection[group.key].orEmpty(),
                onToggleGroup = { checked -> onToggleGroup(group, checked) },
                onTogglePatch = { patch, checked -> onTogglePatch(group, patch, checked) },
                onOpenUrl = onOpenUrl,
            )
        }

        item(key = "community_footer_note") {
            Text(
                text = stringResource(R.string.community_apply_note, app.name),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
            )
        }

        item(key = "community_bottom_space_groups") {
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun CommunityBundleCard(
    group: CommunityGroup,
    appName: String,
    isFeatured: Boolean,
    selection: Set<String>,
    onToggleGroup: (Boolean) -> Unit,
    onTogglePatch: (CommunityPatch, Boolean) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val bundle = group.bundle
    val groupState = when {
        selection.isEmpty() -> ToggleableState.Off
        selection.size == group.patches.size -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }
    var expanded by rememberSaveable(group.key) { mutableStateOf(false) }
    var showAllPatches by rememberSaveable(group.key) { mutableStateOf(false) }
    val visiblePatches = if (expanded) {
        if (showAllPatches) group.patches else group.patches.take(6)
    } else {
        emptyList()
    }
    val updated = bundle.updatedAt.takeIf { it > 0 }?.let {
        DateUtils.getRelativeTimeSpanString(it).toString()
    }
    val patchMeta = stringResource(
        R.string.community_bundle_patches,
        group.patches.size,
        appName,
    )
    val starsText = if (bundle.stars > 0) {
        stringResource(R.string.community_stars, bundle.stars)
    } else {
        ""
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable { expanded = !expanded },
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RemoteAvatar(
                    url = bundle.avatarUrl,
                    name = bundle.name,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(12.dp)),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = bundle.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isFeatured) {
                            Spacer(Modifier.width(8.dp))
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Text(
                                    text = stringResource(R.string.community_featured),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Text(
                        text = buildString {
                            bundle.author?.takeIf { it.isNotBlank() }?.let {
                                append("@")
                                append(it)
                            }
                            if (bundle.patches.isNotEmpty()) {
                                if (isNotEmpty()) append(" · ")
                                append(patchMeta)
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = buildString {
                            if (starsText.isNotEmpty()) {
                                append(starsText)
                            }
                            if (updated != null) {
                                if (isNotEmpty()) append(" · ")
                                append(updated)
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TriStateCheckbox(
                    state = groupState,
                    onClick = { onToggleGroup(selection.size != group.patches.size) },
                )
                Icon(
                    imageVector = if (expanded) NexIcons.ExpandLess else NexIcons.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (expanded && visiblePatches.isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                visiblePatches.forEach { patch ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onTogglePatch(patch, patch.name !in selection) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = patch.name in selection,
                            onCheckedChange = { checked -> onTogglePatch(patch, checked) },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = patch.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            patch.description?.takeIf { it.isNotBlank() }?.let { description ->
                                Text(
                                    text = description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (group.patches.size > 6) {
                    TextButton(
                        onClick = { showAllPatches = !showAllPatches },
                        contentPadding = PaddingValues(horizontal = 0.dp),
                    ) {
                        Text(
                            if (showAllPatches) {
                                stringResource(R.string.community_show_less)
                            } else {
                                stringResource(R.string.community_show_all_patches, group.patches.size)
                            }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = {
                        onOpenUrl(communityBundleUrl(bundle))
                    },
                ) {
                    Text(stringResource(R.string.community_view_source))
                }
            }
        }
    }
}

@Composable
private fun AppIcon(icon: ImageBitmap?, name: String, size: Int = 42) {
    if (icon != null) {
        Image(
            bitmap = icon,
            contentDescription = null,
            modifier = Modifier
                .size(size.dp)
                .clip(RoundedCornerShape(12.dp)),
        )
    } else {
        Box(
            modifier = Modifier
                .size(size.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = name.take(1).uppercase(),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

@Composable
private fun RemoteAvatar(url: String?, name: String, modifier: Modifier = Modifier) {
    val image by produceState<ImageBitmap?>(initialValue = null, url) {
        if (url.isNullOrBlank()) return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder().url(url).build()
                communityHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    BitmapFactory.decodeStream(response.body?.byteStream())?.asImageBitmap()
                }
            }.getOrNull()
        }
    }

    if (image != null) {
        Image(
            bitmap = image!!,
            contentDescription = null,
            modifier = modifier,
        )
    } else {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = name.take(1).uppercase(),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}
