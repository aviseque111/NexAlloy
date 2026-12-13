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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName
import io.github.nexalloy.BuildConfig
import io.github.nexalloy.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

private const val COMMUNITY_CATALOG_URL = "https://morphe-patches.software/data/catalog.json"
private const val COMMUNITY_CATALOG_CACHE = "community-catalog.json"
private const val COMMUNITY_CATALOG_MAX_AGE_MS = 12 * 60 * 60 * 1000L
private const val COMMUNITY_PROJECT_URL = "https://morphe-patches.software/"
private const val MORPHE_SOURCE_URL = "https://morphe.software/add-source?github="
private const val UNIVERSAL_PACKAGE = "__universal__"

private val communityHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .build()

data class CommunityCatalog(
    @SerializedName("bundles") val bundles: List<CommunityBundle> = emptyList(),
    @SerializedName("store") val store: Map<String, CommunityStoreApp> = emptyMap(),
    @SerializedName("compatibilities") val compatibilities: List<JsonElement> = emptyList(),
    @SerializedName("featured") val featured: List<String> = emptyList(),
)

data class CommunityBundle(
    @SerializedName("source") val source: String = "github",
    @SerializedName("repo") val repo: String = "",
    @SerializedName("name") val name: String = "",
    @SerializedName("author") val author: String? = null,
    @SerializedName("patches") val patches: List<CommunityPatch> = emptyList(),
    @SerializedName("avatarUrl") val avatarUrl: String? = null,
    @SerializedName("deepLink") val deepLink: String? = null,
    @SerializedName("patchCount") val patchCount: Int = 0,
    @SerializedName("stars") val stars: Int = 0,
    @SerializedName("updatedAt") val updatedAt: Long = 0,
    @SerializedName("firstSeen") val firstSeen: Long = 0,
    @SerializedName("hotRank") val hotRank: Int? = null,
)

data class CommunityPatch(
    @SerializedName("name") val name: String = "",
    @SerializedName("description") val description: String? = null,
    @SerializedName("default") val default: Boolean = true,
    @SerializedName("category") val category: String? = null,
    @SerializedName("compatiblePackagesKey") val compatiblePackagesKey: Int? = null,
    @SerializedName("compatiblePackages") val compatiblePackages: JsonElement? = null,
)

data class CommunityStoreApp(
    @SerializedName("name") val name: String? = null,
    @SerializedName("iconUrl") val iconUrl: String? = null,
    @SerializedName("installs") val installs: Long = 0,
    @SerializedName("category") val category: String? = null,
)

private data class CommunityGroup(
    val bundle: CommunityBundle,
    val patches: List<CommunityPatch>,
    val order: Int,
)

private data class CommunityApp(
    val packageName: String,
    val name: String,
    val versionName: String?,
    val icon: ImageBitmap?,
    val bundleCount: Int,
    val patchCount: Int,
    val installs: Long,
)

private data class CommunityCatalogState(
    val groupsByPackage: Map<String, List<CommunityGroup>>,
    val apps: List<CommunityApp>,
)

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
    private var catalogState by mutableStateOf<CommunityCatalogState?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        setContent {
            NexAlloyTheme {
                CommunityPatchesScreen(
                    loading = loading,
                    error = error,
                    catalogState = catalogState,
                    onRetry = ::loadCatalog,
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

    private fun loadCatalog() {
        if (loading && catalogState != null) return
        loading = true
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { loadCommunityCatalog(this@CommunityPatchesActivity) }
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

private fun loadCommunityCatalog(context: Context): CommunityCatalogState {
    val cache = File(context.cacheDir, COMMUNITY_CATALOG_CACHE)
    val freshCache = cache.isFile && System.currentTimeMillis() - cache.lastModified() < COMMUNITY_CATALOG_MAX_AGE_MS

    val json = if (freshCache) {
        runCatching { cache.readText() }.getOrNull()
    } else {
        null
    } ?: fetchCommunityCatalog().also { fetched ->
        runCatching {
            val temp = File(cache.parentFile, "$COMMUNITY_CATALOG_CACHE.part")
            temp.writeText(fetched)
            if (!temp.renameTo(cache)) {
                cache.writeText(fetched)
                temp.delete()
            }
        }
    }

    val catalog = runCatching { Gson().fromJson(json, CommunityCatalog::class.java) }
        .getOrElse {
            // A truncated cache should never make the feature unusable.
            cache.delete()
            throw it
        }
    if (catalog.bundles.isEmpty()) error("The community catalog is empty")

    val packageCache = HashMap<Int, Set<String>>()
    fun packagesForKey(key: Int): Set<String> = packageCache.getOrPut(key) {
        val element = catalog.compatibilities.getOrNull(key) ?: return@getOrPut emptySet()
        when {
            element.isJsonArray -> element.asJsonArray.mapNotNull { item ->
                item.takeIf { it.isJsonObject }
                    ?.asJsonObject
                    ?.get("packageName")
                    ?.takeIf { it.isJsonPrimitive }
                    ?.asString
            }.toSet()

            element.isJsonObject -> element.asJsonObject.keySet()
                .filter { it.contains('.') }
                .toSet()

            else -> emptySet()
        }
    }

    fun CommunityPatch.targetPackages(): Set<String> {
        val packages = linkedSetOf<String>()
        compatiblePackagesKey?.let { packages += packagesForKey(it) }
        compatiblePackages?.let { packages += it.packageNames() }
        return packages
    }

    val groupsByPackage = mutableMapOf<String, MutableList<CommunityGroup>>()
    catalog.bundles.forEachIndexed { order, bundle ->
        val patchesByPackage = mutableMapOf<String, MutableList<CommunityPatch>>()
        bundle.patches.forEach { patch ->
            patch.targetPackages()
                .asSequence()
                .filter { it.isNotBlank() && it != UNIVERSAL_PACKAGE }
                .forEach { pkg ->
                    patchesByPackage.getOrPut(pkg) { mutableListOf() }.add(patch)
                }
        }
        patchesByPackage.forEach { (pkg, patches) ->
            val uniquePatches = patches.distinctBy { it.name }
            if (uniquePatches.isNotEmpty()) {
                groupsByPackage.getOrPut(pkg) { mutableListOf() }
                    .add(CommunityGroup(bundle, uniquePatches, order))
            }
        }
    }

    val packageManager = context.packageManager
    val apps = groupsByPackage.mapNotNull { (pkg, groups) ->
        val packageInfo = runCatching { packageManager.getPackageInfo(pkg, 0) }.getOrNull()
            ?: return@mapNotNull null
        val store = catalog.store[pkg]
        val label = store?.name?.let(::unescapeHtml)
            ?: packageInfo.applicationInfo?.let { info ->
                runCatching { packageManager.getApplicationLabel(info).toString() }.getOrNull()
            }
            ?: pkg
        CommunityApp(
            packageName = pkg,
            name = label,
            versionName = packageInfo.versionName,
            icon = loadAppIcon(context, pkg),
            bundleCount = groups.size,
            patchCount = groups.sumOf { it.patches.size },
            installs = store?.installs ?: 0,
        )
    }.sortedWith(compareByDescending<CommunityApp> { it.bundleCount }.thenBy { it.name.lowercase() })

    return CommunityCatalogState(groupsByPackage, apps)
}

private fun fetchCommunityCatalog(): String {
    val request = Request.Builder()
        .url(COMMUNITY_CATALOG_URL)
        .header("User-Agent", "NexAlloy/${BuildConfig.VERSION_NAME} (${BuildConfig.COMMIT_HASH})")
        .build()
    communityHttpClient.newCall(request).execute().use { response ->
        if (!response.isSuccessful) error("HTTP ${response.code}")
        val body = response.body ?: error("Empty community catalog response")
        return body.string().takeIf { it.isNotBlank() } ?: error("Empty community catalog response")
    }
}

private fun JsonElement.packageNames(): Set<String> = when {
    isJsonNull -> emptySet()
    isJsonPrimitive -> setOf(asString)
    isJsonArray -> asJsonArray.mapNotNull { item ->
        when {
            item.isJsonPrimitive -> item.asString
            item.isJsonObject -> item.asJsonObject.get("packageName")?.asString
                ?: item.asJsonObject.get("pkg")?.asString
            else -> null
        }
    }.toSet()

    isJsonObject -> asJsonObject.keySet().filter { it.contains('.') }.toSet()
    else -> emptySet()
}

private fun unescapeHtml(value: String): String =
    value.replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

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
    catalogState: CommunityCatalogState?,
    onRetry: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onFinish: () -> Unit,
) {
    var selectedPackage by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedApp = catalogState?.apps?.find { it.packageName == selectedPackage }

    BackHandler(enabled = selectedPackage != null) {
        selectedPackage = null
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
                groups = catalogState?.groupsByPackage?.get(selectedApp.packageName).orEmpty(),
                modifier = Modifier.padding(padding),
                onOpenUrl = onOpenUrl,
            )

            else -> CommunityAppsContent(
                apps = catalogState?.apps.orEmpty(),
                loading = loading,
                modifier = Modifier.padding(padding),
                onSelect = { selectedPackage = it.packageName },
            )
        }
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
    apps: List<CommunityApp>,
    loading: Boolean,
    modifier: Modifier = Modifier,
    onSelect: (CommunityApp) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filteredApps = remember(apps, query) {
        val value = query.trim()
        if (value.isEmpty()) apps else apps.filter {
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
                        text = if (apps.isEmpty()) {
                            stringResource(R.string.community_no_apps)
                        } else {
                            stringResource(R.string.community_no_matching_apps)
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
private fun CommunityAppRow(app: CommunityApp, onClick: () -> Unit) {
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
            AppIcon(icon = app.icon, name = app.name)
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
    app: CommunityApp,
    groups: List<CommunityGroup>,
    modifier: Modifier = Modifier,
    onOpenUrl: (String) -> Unit,
) {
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
                    AppIcon(icon = app.icon, name = app.name, size = 52)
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
    onOpenUrl: (String) -> Unit,
) {
    val bundle = group.bundle
    var expanded by rememberSaveable(bundle.repo) { mutableStateOf(false) }
    var showAllPatches by rememberSaveable(bundle.repo) { mutableStateOf(false) }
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
                Icon(
                    imageVector = if (expanded) NexIcons.ExpandLess else NexIcons.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (expanded && visiblePatches.isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                visiblePatches.forEach { patch ->
                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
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
                        val url = bundle.deepLink?.takeIf { it.isNotBlank() }
                            ?: "$MORPHE_SOURCE_URL${bundle.repo}"
                        onOpenUrl(url)
                    },
                ) {
                    Text(stringResource(R.string.community_add_to_morphe))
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
