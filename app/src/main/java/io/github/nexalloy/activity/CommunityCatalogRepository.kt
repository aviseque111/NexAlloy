package io.github.nexalloy.activity

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import io.github.nexalloy.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

internal const val COMMUNITY_CATALOG_URL = "https://morphe-patches.software/data/catalog.json"
internal const val COMMUNITY_PROJECT_URL = "https://morphe-patches.software/"
internal const val MORPHE_SOURCE_URL = "https://morphe.software/add-source?github="
internal const val MORPHE_MANAGER_PACKAGE = "app.morphe.manager"
internal const val MORPHE_MANAGER_RELEASES_URL =
    "https://github.com/MorpheApp/morphe-manager/releases/latest"

private const val COMMUNITY_CATALOG_CACHE = "community-catalog.json"
private const val COMMUNITY_CATALOG_MAX_AGE_MS = 12 * 60 * 60 * 1000L
private const val UNIVERSAL_PACKAGE = "__universal__"

internal val communityHttpClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .build()

internal data class CommunityCatalog(
    @SerializedName("bundles") val bundles: List<CommunityBundle> = emptyList(),
    @SerializedName("store") val store: Map<String, CommunityStoreApp> = emptyMap(),
    @SerializedName("compatibilities") val compatibilities: List<JsonElement> = emptyList(),
    @SerializedName("featured") val featured: List<String> = emptyList(),
)

internal data class CommunityBundle(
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

internal data class CommunityPatch(
    @SerializedName("name") val name: String = "",
    @SerializedName("description") val description: String? = null,
    @SerializedName("default") val default: Boolean = true,
    @SerializedName("category") val category: String? = null,
    @SerializedName("compatiblePackagesKey") val compatiblePackagesKey: Int? = null,
    @SerializedName("compatiblePackages") val compatiblePackages: JsonElement? = null,
)

internal data class CommunityStoreApp(
    @SerializedName("name") val name: String? = null,
    @SerializedName("iconUrl") val iconUrl: String? = null,
    @SerializedName("installs") val installs: Long = 0,
    @SerializedName("category") val category: String? = null,
)

internal data class CommunityGroup(
    val bundle: CommunityBundle,
    val patches: List<CommunityPatch>,
    val order: Int,
) {
    /** Stable key for a bundle, even when the catalog entry has no GitHub repo. */
    val key: String get() = bundle.repo.ifBlank { bundle.name }
}

internal data class CommunityAppInfo(
    val packageName: String,
    val name: String,
    val versionName: String?,
    val bundleCount: Int,
    val patchCount: Int,
    val installs: Long,
)

internal data class CommunityIndex(
    val catalog: CommunityCatalog,
    val groupsByPackage: Map<String, List<CommunityGroup>>,
    val apps: Map<String, CommunityAppInfo>,
)

internal object CommunityCatalogRepository {
    private val gson = Gson()
    private val lock = Any()

    @Volatile
    private var cached: CommunityIndex? = null

    @Volatile
    private var cachedAt: Long = 0

    suspend fun load(
        context: Context,
        forceRefresh: Boolean = false,
    ): CommunityIndex = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            cached?.let { index ->
                if (!forceRefresh && now - cachedAt < COMMUNITY_CATALOG_MAX_AGE_MS) return@withContext index
            }

            val cache = File(context.cacheDir, COMMUNITY_CATALOG_CACHE)
            val freshCache = !forceRefresh && cache.isFile &&
                now - cache.lastModified() < COMMUNITY_CATALOG_MAX_AGE_MS
            val cachedJson = if (freshCache) runCatching { cache.readText() }.getOrNull() else null
            val json = cachedJson ?: fetchCommunityCatalog().also { fetched ->
                runCatching {
                    val temp = File(cache.parentFile, "$COMMUNITY_CATALOG_CACHE.part")
                    temp.writeText(fetched)
                    if (!temp.renameTo(cache)) {
                        cache.writeText(fetched)
                        temp.delete()
                    }
                }
            }

            val catalog = runCatching { gson.fromJson(json, CommunityCatalog::class.java) }
                .getOrElse {
                    // A truncated cache should never make the feature unusable.
                    cache.delete()
                    throw it
                }
            if (catalog.bundles.isEmpty()) error("The community catalog is empty")

            val index = buildIndex(context, catalog)
            cached = index
            cachedAt = now
            index
        }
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
}

private fun buildIndex(context: Context, catalog: CommunityCatalog): CommunityIndex {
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
    val installed = installedPackages(packageManager)
    val apps = groupsByPackage.mapNotNull { (pkg, groups) ->
        val packageInfo = installed[pkg] ?: return@mapNotNull null
        val store = catalog.store[pkg]
        val label = store?.name?.let(::unescapeHtml)
            ?: packageInfo.applicationInfo?.let { info ->
                runCatching { packageManager.getApplicationLabel(info).toString() }.getOrNull()
            }
            ?: pkg
        pkg to CommunityAppInfo(
            packageName = pkg,
            name = label,
            versionName = packageInfo.versionName,
            bundleCount = groups.size,
            patchCount = groups.sumOf { it.patches.size },
            installs = store?.installs ?: 0,
        )
    }.toMap()

    return CommunityIndex(
        catalog = catalog,
        groupsByPackage = groupsByPackage,
        apps = apps,
    )
}

@Suppress("DEPRECATION")
private fun installedPackages(packageManager: PackageManager) =
    runCatching { packageManager.getInstalledPackages(0).associateBy { it.packageName } }
        .getOrDefault(emptyMap())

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

internal object CommunitySelectionStore {
    private const val PREFS = "community_patch_selection"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun read(context: Context, packageName: String): Map<String, Set<String>> {
        val raw = prefs(context).getString("selection:$packageName", null) ?: return emptyMap()
        return runCatching {
            JsonParser.parseString(raw).asJsonObject.entrySet().associate { (repo, value) ->
                repo to value.asJsonArray.mapTo(linkedSetOf()) { it.asString }
            }
        }.getOrDefault(emptyMap())
    }

    fun write(context: Context, packageName: String, selection: Map<String, Set<String>>) {
        val normalized = selection
            .filterValues { it.isNotEmpty() }
            .mapValues { (_, patches) -> patches.toList() }
        prefs(context).edit()
            .putString("selection:$packageName", Gson().toJson(normalized))
            .apply()
    }

    fun clear(context: Context, packageName: String) {
        prefs(context).edit().remove("selection:$packageName").apply()
    }

    fun count(context: Context, packageName: String): Int =
        read(context, packageName).values.sumOf { it.size }
}

internal fun isMorpheManagerInstalled(context: Context): Boolean =
    runCatching { context.packageManager.getPackageInfo(MORPHE_MANAGER_PACKAGE, 0) }.isSuccess

internal fun morpheSourceIntent(
    context: Context,
    bundle: CommunityBundle,
    app: CommunityAppInfo,
): Intent {
    val raw = bundle.deepLink?.takeIf { it.isNotBlank() } ?: "$MORPHE_SOURCE_URL${bundle.repo}"
    val uri = Uri.parse(raw).buildUpon()
        .appendQueryParameter("app", app.packageName)
        .appendQueryParameter("appName", app.name)
        .build()
    return Intent(Intent.ACTION_VIEW, uri)
        .setPackage(MORPHE_MANAGER_PACKAGE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/**
 * Asks Morphe Manager's batch queue to re-patch [packageName]. Morphe re-applies its own saved
 * selection, so this is the path that still works after a reboot or a temporary-root loss.
 */
internal fun morpheBatchPatchIntent(packageName: String): Intent =
    Intent("app.morphe.manager.action.BATCH_PATCH")
        .setPackage(MORPHE_MANAGER_PACKAGE)
        .putExtra("packages", arrayOf(packageName))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
