package io.github.nexalloy.activity

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.nexalloy.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.zip.ZipFile

/**
 * Resolves and downloads the `.mpp` release asset of a catalog bundle.
 *
 * The community catalog only names a bundle's repository. Morphe releases the bundle itself as
 * an asset on the repository's release page, so the release API is asked for it here. The file is
 * cached by release tag: applying the same selection again does not download the bundle twice.
 */
internal object CommunityPatchBundleRepository {
    private const val USER_AGENT =
        "NexAlloy/${BuildConfig.VERSION_NAME} (${BuildConfig.COMMIT_HASH})"

    private val lock = Any()

    suspend fun download(
        context: Context,
        bundle: CommunityBundle,
        onStatus: (String) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        synchronized(lock) {
            downloadLocked(context, bundle, onStatus)
        }
    }

    private fun downloadLocked(
        context: Context,
        bundle: CommunityBundle,
        onStatus: (String) -> Unit,
    ): File {
        val repo = bundle.repo.trim().trim('/')
        require(repo.isNotBlank()) { "The bundle has no repository" }

        val directory = File(
            context.filesDir,
            "community-bundles/${repo.replace(Regex("[^A-Za-z0-9._-]"), "_")}",
        ).apply { mkdirs() }

        val cachedTag = File(directory, "tag.txt")
            .takeIf { it.isFile }
            ?.readText()
            ?.trim()
        val cachedBundle = directory.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.name.endsWith(".mpp", ignoreCase = true) &&
                    file.length() > 0L &&
                    runCatching { validateBundle(file) }.isSuccess
            }
            ?.maxByOrNull { it.lastModified() }

        onStatus("Checking ${bundle.name}")
        // A second run of an unchanged selection must also work offline, and API rate limits
        // must not take away a bundle that was downloaded before.
        val release = try {
            when (bundle.source.lowercase()) {
                "gitlab" -> gitLabRelease(repo)
                "codeberg" -> codebergRelease(repo)
                else -> gitHubRelease(repo)
            }
        } catch (error: Exception) {
            if (cachedBundle != null) {
                cachedBundle.markReadOnly()
                onStatus("Using cached ${bundle.name}")
                return cachedBundle
            }
            throw error
        }

        if (cachedTag == release.tag && cachedBundle != null) {
            cachedBundle.markReadOnly()
            return cachedBundle
        }

        onStatus("Downloading ${bundle.name} ${release.tag}")
        val target = File(directory, "patches-${safeName(release.tag)}.mpp")
        try {
            downloadFile(release.url, target, onStatus)
            validateBundle(target)
            // Android 14+ refuses to load a dex from a file the app can write to, and the
            // patcher loads the bundle with DexClassLoader.
            target.markReadOnly()
        } catch (error: Exception) {
            target.delete()
            throw error
        }
        directory.listFiles()
            ?.filter { it.isFile && it != target && it.name.endsWith(".mpp", ignoreCase = true) }
            ?.forEach { it.delete() }
        File(directory, "tag.txt").writeText(release.tag)
        return target
    }

    private data class RemoteRelease(
        val tag: String,
        val url: String,
    )

    private fun gitHubRelease(repo: String): RemoteRelease {
        val json = getJson("https://api.github.com/repos/$repo/releases?per_page=10")
        val releases = json as? com.google.gson.JsonArray
            ?: error("Unexpected GitHub response for $repo")
        var fallback: RemoteRelease? = null
        for (element in releases) {
            val release = element.asJsonObject
            if (release.boolean("draft")) continue
            val tag = release.string("tag_name") ?: continue
            val assets = release.array("assets") ?: continue
            val candidate = mppAsset(tag, assets) { it.string("name") to it.string("browser_download_url") }
                ?: continue
            // Prefer a stable release, but a bundle that only ships pre-releases still works.
            if (!release.boolean("prerelease")) return candidate
            if (fallback == null) fallback = candidate
        }
        return fallback ?: error("No .mpp asset found in the latest releases of $repo")
    }

    private fun gitLabRelease(repo: String): RemoteRelease {
        val project = URLEncoder.encode(repo, Charsets.UTF_8.name())
        val json = getJson("https://gitlab.com/api/v4/projects/$project/releases?per_page=10")
        val releases = json as? com.google.gson.JsonArray
            ?: error("Unexpected GitLab response for $repo")
        var fallback: RemoteRelease? = null
        for (element in releases) {
            val release = element.asJsonObject
            val tag = release.string("tag_name") ?: continue
            val links = release.obj("assets")?.array("links") ?: continue
            val candidate = mppAsset(tag, links) { it.string("name") to it.string("url") }
                ?: continue
            if (!release.boolean("upcoming_release")) return candidate
            if (fallback == null) fallback = candidate
        }
        return fallback ?: error("No .mpp asset found in the latest releases of $repo")
    }

    private fun codebergRelease(repo: String): RemoteRelease {
        val json = getJson("https://codeberg.org/api/v1/repos/$repo/releases?per_page=10")
        val releases = json as? com.google.gson.JsonArray
            ?: error("Unexpected Codeberg response for $repo")
        var fallback: RemoteRelease? = null
        for (element in releases) {
            val release = element.asJsonObject
            val tag = release.string("tag_name") ?: continue
            val assets = release.array("assets") ?: continue
            val candidate = mppAsset(tag, assets) { it.string("name") to it.string("browser_download_url") }
                ?: continue
            if (!release.boolean("prerelease")) return candidate
            if (fallback == null) fallback = candidate
        }
        return fallback ?: error("No .mpp asset found in the latest releases of $repo")
    }

    /**
     * The first `.mpp` asset of a release that is an actual bundle. Release workflows also attach
     * `-sources` and `-javadoc` jars, which are not patch bundles.
     */
    private fun mppAsset(
        tag: String,
        assets: Iterable<JsonElement>,
        nameAndUrl: (JsonObject) -> Pair<String?, String?>,
    ): RemoteRelease? {
        for (element in assets) {
            val asset = element.asJsonObject
            val (name, url) = nameAndUrl(asset)
            if (name == null || url == null || !isMppBundleAsset(name)) continue
            return RemoteRelease(tag, url)
        }
        return null
    }

    private fun isMppBundleAsset(name: String): Boolean {
        if (!name.endsWith(".mpp", ignoreCase = true)) return false
        val base = name.dropLast(4).lowercase()
        return !base.contains("sources") &&
            !base.contains("javadoc") &&
            !base.contains("samples")
    }

    private fun getJson(url: String): JsonElement {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build()
        communityHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code} for $url")
            val body = response.body ?: error("Empty response for $url")
            return JsonParser.parseString(body.string())
        }
    }

    private fun downloadFile(url: String, target: File, onStatus: (String) -> Unit) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()
        communityHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code} while downloading the bundle")
            val body = response.body ?: error("Empty bundle response")
            val total = body.contentLength().takeIf { it > 0L }
            val temporary = File(target.parentFile, "${target.name}.part")
            try {
                body.byteStream().use { input ->
                    temporary.outputStream().buffered().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var copied = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            copied += read
                            if (total != null) {
                                onStatus("Downloading ${copied * 100 / total}%")
                            }
                        }
                    }
                }
                if (!temporary.renameTo(target)) {
                    // The previous download is read-only, so it cannot be overwritten in place.
                    target.delete()
                    temporary.copyTo(target, overwrite = true)
                    temporary.delete()
                }
            } finally {
                temporary.delete()
            }
        }
    }

    /**
     * Makes a cached bundle loadable by [dalvik.system.DexClassLoader]. Android 14 and newer
     * throw "Writable dex file is not allowed" for app-owned files with a write bit set.
     */
    private fun File.markReadOnly() {
        if (canWrite()) {
            check(setReadOnly()) { "Could not make $name read-only" }
        }
    }

    private fun validateBundle(file: File) {
        require(file.length() > 0L) { "The downloaded bundle is empty" }
        ZipFile(file).use { zip ->
            val hasDex = zip.entries().asSequence().any { entry ->
                entry.name.matches(Regex("classes(\\d*)\\.dex"))
            }
            require(hasDex) { "The downloaded bundle has no classes.dex" }
            val manifest = zip.getEntry("META-INF/MANIFEST.MF")
            require(manifest != null) { "The downloaded bundle has no manifest" }
        }
    }

    private fun safeName(value: String) =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.boolean(name: String): Boolean =
        get(name)?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

    private fun JsonObject.obj(name: String): JsonObject? =
        get(name)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.array(name: String): com.google.gson.JsonArray? =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray
}
