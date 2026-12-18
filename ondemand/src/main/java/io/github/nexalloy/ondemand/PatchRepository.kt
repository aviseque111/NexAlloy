package io.github.nexalloy.ondemand

import android.content.Context
import android.util.Log
import app.morphe.patcher.currentPatcherVersion
import app.morphe.patcher.patch.PatchBundleManifest
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

internal data class PatchRelease(
    val tag: String = "",
    val version: String? = null,
    val assetName: String = "",
    val downloadUrl: String = "",
    val digest: String? = null,
    val size: Long? = null,
    val publishedAt: String? = null,
    val patcherVersion: String? = null,
    val sha256: String = "",
    val fileName: String = "",
) {
    val displayVersion: String
        get() = version?.takeIf { it.isNotBlank() } ?: tag.removePrefix("v")
}

internal data class UpdateResult(
    val release: PatchRelease,
    val updated: Boolean,
)

/**
 * Resolves the official Morphe patch bundle from GitHub releases and caches it app-privately.
 *
 * Applying a patch reuses the cached bundle. [update] asks GitHub for the latest official release
 * and downloads an asset only when it is newer (or the same tag was republished with a different
 * digest). The cached bundle is made read-only before DexClassLoader loads it.
 */
internal object PatchRepository {
    const val REPO = "MorpheApp/morphe-patches"
    private const val TAG = "OnDemandPatches"
    private const val USER_AGENT =
        "NexAlloy-OnDemand/${BuildConfig.VERSION_NAME} (${BuildConfig.COMMIT_HASH})"
    private const val RELEASES_LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private const val METADATA_NAME = "release.json"

    private val gson = Gson()
    private val lock = Any()
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    fun cached(context: Context): PatchRelease? = synchronized(lock) {
        readCachedLocked(context)
    }

    suspend fun ensure(
        context: Context,
        onProgress: (PatchProgress) -> Unit,
    ): PatchRelease = withContext(Dispatchers.IO) {
        synchronized(lock) {
            readCachedLocked(context) ?: run {
                onProgress(PatchProgress("Fetching Morphe patches", "github.com/$REPO"))
                val remote = fetchLatestRemote()
                downloadReleaseLocked(context, remote, onProgress)
            }
        }
    }

    suspend fun update(
        context: Context,
        onProgress: (PatchProgress) -> Unit,
    ): UpdateResult = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val cached = readCachedLocked(context)
            onProgress(PatchProgress("Checking Morphe patches", "github.com/$REPO"))
            val remote = fetchLatestRemote()
            if (cached != null && !shouldDownload(cached, remote)) {
                return@synchronized UpdateResult(cached, updated = false)
            }
            val release = downloadReleaseLocked(context, remote, onProgress)
            UpdateResult(release, updated = true)
        }
    }

    private data class RemoteRelease(
        val tag: String,
        val assetName: String,
        val downloadUrl: String,
        val digest: String?,
        val size: Long?,
        val publishedAt: String?,
    )

    private fun patchDir(context: Context): File =
        File(context.filesDir, "patches").apply { mkdirs() }

    private fun readCachedLocked(context: Context): PatchRelease? {
        val directory = patchDir(context)
        val metadata = File(directory, METADATA_NAME)
        if (!metadata.isFile) return null
        val release = runCatching {
            gson.fromJson(metadata.readText(), PatchRelease::class.java)
        }.getOrNull() ?: return null
        if (release.tag.isBlank() || release.fileName.isBlank()) return null
        val bundle = File(directory, release.fileName)
        if (!bundle.isFile || bundle.length() == 0L) return null
        if (runCatching { validateBundle(bundle) }.isFailure) return null
        if (bundle.canWrite()) runCatching { bundle.setReadOnly() }
        return release
    }

    private fun shouldDownload(cached: PatchRelease, remote: RemoteRelease): Boolean {
        if (cached.tag == remote.tag && cached.assetName == remote.assetName) {
            val cachedDigest = cached.digest
            val remoteDigest = remote.digest
            return cachedDigest != null && remoteDigest != null &&
                !cachedDigest.equals(remoteDigest, ignoreCase = true)
        }
        val remoteParts = versionParts(remote.tag)
        val cachedParts = versionParts(cached.tag)
        if (remoteParts != null && cachedParts != null) {
            val size = maxOf(remoteParts.size, cachedParts.size)
            for (index in 0 until size) {
                val comparison = remoteParts.getOrElse(index) { 0 }
                    .compareTo(cachedParts.getOrElse(index) { 0 })
                if (comparison != 0) return comparison > 0
            }
            // Same numeric version under a different tag text; GitHub's latest tag wins.
            return remote.tag != cached.tag
        }
        return true
    }

    private fun versionParts(tag: String): List<Int>? =
        Regex("\\d+").findAll(tag)
            .mapNotNull { it.value.toIntOrNull() }
            .toList()
            .takeIf { it.isNotEmpty() }

    private fun fetchLatestRemote(): RemoteRelease {
        val api = runCatching { fetchLatestRemoteFromApi() }
        api.getOrNull()?.let { return it }
        val apiError = api.exceptionOrNull()
        Log.w(
            TAG,
            "GitHub API release lookup failed, using the public release page: ${apiError?.message}",
        )
        return runCatching { fetchLatestRemoteFromWeb() }.getOrElse { webError ->
            throw IllegalStateException(
                "Could not resolve the latest Morphe patch release: " +
                    "${apiError?.message ?: "GitHub API failed"}; " +
                    "release page fallback: ${webError.message}",
                webError,
            )
        }
    }

    private fun fetchLatestRemoteFromApi(): RemoteRelease {
        val request = Request.Builder()
            .url(RELEASES_LATEST)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val hint = when (response.code) {
                    403 -> " (GitHub API rate limit or access denied)"
                    404 -> " (no published release found)"
                    else -> ""
                }
                error("GitHub releases request failed: HTTP ${response.code}$hint")
            }
            val body = response.body ?: error("GitHub returned an empty response")
            val json = runCatching { JsonParser.parseString(body.string()).asJsonObject }
                .getOrElse { error("Unexpected GitHub releases response") }
            if (json.get("draft")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) {
                error("The latest GitHub release is a draft")
            }
            val tag = json.string("tag_name") ?: error("GitHub release has no tag")
            val assets = json.getAsJsonArray("assets")
                ?: error("GitHub release $tag has no assets")
            for (element in assets) {
                val asset = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val name = asset.string("name") ?: continue
                if (!isBundleAsset(name)) continue
                val url = asset.string("browser_download_url")
                    ?: asset.string("url")
                    ?: continue
                val digest = asset.string("digest")
                val size = asset.get("size")
                    ?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asLong }.getOrNull() }
                    ?.takeIf { it > 0L }
                return RemoteRelease(
                    tag = tag,
                    assetName = name,
                    downloadUrl = url,
                    digest = digest,
                    size = size,
                    publishedAt = json.string("published_at"),
                )
            }
            error("GitHub release $tag has no .mpp patch bundle asset")
        }
    }

    /**
     * GitHub's unauthenticated API allows only 60 requests per hour per address, which mobile
     * networks and shared IPs can exhaust. The public release pages expose the same tag, asset
     * names, download links and SHA-256 digests without that quota.
     */
    private fun fetchLatestRemoteFromWeb(): RemoteRelease {
        val latestUrl = "https://github.com/$REPO/releases/latest"
        val latestRequest = Request.Builder()
            .url(latestUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html")
            .build()
        val tag = http.newCall(latestRequest).execute().use { response ->
            if (!response.isSuccessful) {
                error("GitHub release page request failed: HTTP ${response.code}")
            }
            val path = response.request.url.encodedPath
            val encodedTag = path.substringAfter("/releases/tag/", "")
            if (encodedTag.isBlank() || encodedTag == path) {
                error("GitHub release page did not resolve to a release tag")
            }
            java.net.URLDecoder.decode(encodedTag, "UTF-8")
        }
        val expandedUrl = "https://github.com".toHttpUrl().newBuilder()
            .addPathSegment(REPO.substringBefore('/'))
            .addPathSegment(REPO.substringAfter('/'))
            .addPathSegment("releases")
            .addPathSegment("expanded_assets")
            .addPathSegment(tag)
            .build()
        val assetsRequest = Request.Builder()
            .url(expandedUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html")
            .build()
        http.newCall(assetsRequest).execute().use { response ->
            if (!response.isSuccessful) {
                error("GitHub release assets page request failed: HTTP ${response.code}")
            }
            val body = response.body ?: error("GitHub returned an empty response")
            val html = body.string()
            val links = Regex(
                """href="([^"]*/releases/download/[^"]+)"[^>]*>\s*<span[^>]*>([^<]+)</span>"""
            ).findAll(html).toList()
            for ((index, link) in links.withIndex()) {
                val href = link.groupValues[1].replace("&amp;", "&")
                val name = link.groupValues[2].trim()
                    .takeIf { it.isNotEmpty() }
                    ?: href.substringAfterLast('/')
                if (!isBundleAsset(name)) continue
                val segmentEnd = links.getOrNull(index + 1)?.range?.first
                    ?: minOf(html.length, link.range.last + 4096)
                val segment = html.substring(
                    link.range.last + 1,
                    minOf(segmentEnd, link.range.last + 4096),
                )
                val digest = Regex("""sha256:[0-9a-fA-F]{64}""").find(segment)?.value
                val downloadUrl = if (href.startsWith("http://") || href.startsWith("https://")) {
                    href
                } else {
                    "https://github.com/${href.removePrefix("/")}"
                }
                return RemoteRelease(
                    tag = tag,
                    assetName = name,
                    downloadUrl = downloadUrl,
                    digest = digest,
                    size = null,
                    publishedAt = null,
                )
            }
            error("GitHub release $tag has no .mpp patch bundle asset")
        }
    }

    private fun downloadReleaseLocked(
        context: Context,
        remote: RemoteRelease,
        onProgress: (PatchProgress) -> Unit,
    ): PatchRelease {
        require(isBundleAsset(remote.assetName)) {
            "Release asset ${remote.assetName} is not a patch bundle"
        }
        val directory = patchDir(context)
        val safeTag = remote.tag
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(80)
            .ifBlank { "latest" }
        val fileName = "patches-$safeTag.mpp"
        val target = File(directory, fileName)
        val partial = File(directory, "$fileName.part")
        partial.delete()

        onProgress(PatchProgress("Downloading Morphe patches", "${remote.tag} · 0%", 0f))
        val sha256 = try {
            val request = Request.Builder()
                .url(remote.downloadUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/octet-stream")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    error("Downloading ${remote.assetName} failed: HTTP ${response.code}")
                }
                val body = response.body ?: error("GitHub returned an empty response")
                val total = body.contentLength().takeIf { it > 0L } ?: remote.size
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                var lastPercent = -1
                body.byteStream().use { input ->
                    partial.outputStream().buffered().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            copied += read
                            if (total != null && total > 0L) {
                                val percent = ((copied * 100L) / total)
                                    .coerceIn(0L, 100L)
                                    .toInt()
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(
                                        PatchProgress(
                                            title = "Downloading Morphe patches",
                                            detail = "${remote.tag} · $percent%",
                                            fraction = (copied.toFloat() / total)
                                                .coerceIn(0f, 1f),
                                        )
                                    )
                                }
                            } else {
                                onProgress(
                                    PatchProgress(
                                        title = "Downloading Morphe patches",
                                        detail = "${remote.tag} · ${copied / 1024} KB",
                                    )
                                )
                            }
                        }
                    }
                }
                if (total != null && total > 0L && copied != total) {
                    error("Downloaded $copied of $total bytes for ${remote.assetName}")
                }
                digest.digest().joinToString("") { byte ->
                    (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
                }
            }
        } catch (error: Throwable) {
            partial.delete()
            throw error
        }

        val expectedDigest = remote.digest
            ?.removePrefix("sha256:")
            ?.removePrefix("SHA256:")
            ?.trim()
        if (!expectedDigest.isNullOrEmpty() && !expectedDigest.equals(sha256, ignoreCase = true)) {
            partial.delete()
            error("SHA-256 mismatch for ${remote.assetName}")
        }

        val manifest = try {
            validateBundle(partial)
            PatchBundleManifest.of(partial) ?: error("Patch bundle manifest could not be read")
        } catch (error: Throwable) {
            partial.delete()
            throw error
        }

        partial.setReadOnly()
        if (partial.canWrite()) {
            partial.delete()
            error("Could not make the downloaded patch bundle read-only")
        }
        if (!partial.renameTo(target)) {
            target.delete()
            if (!partial.renameTo(target)) {
                partial.delete()
                error("Could not save the downloaded patch bundle")
            }
        }
        target.setReadOnly()

        val release = PatchRelease(
            tag = remote.tag,
            version = manifest.version,
            assetName = remote.assetName,
            downloadUrl = remote.downloadUrl,
            digest = remote.digest ?: "sha256:$sha256",
            size = target.length(),
            publishedAt = remote.publishedAt,
            patcherVersion = manifest.patcherVersion,
            sha256 = sha256,
            fileName = fileName,
        )

        val metadata = File(directory, METADATA_NAME)
        val metadataPartial = File(directory, "$METADATA_NAME.part")
        metadataPartial.writeText(gson.toJson(release))
        if (!metadataPartial.renameTo(metadata)) {
            metadata.delete()
            metadataPartial.copyTo(metadata, overwrite = true)
            metadataPartial.delete()
        }
        directory.listFiles()?.forEach { file ->
            if (file.isFile &&
                file != target &&
                (file.name.endsWith(".mpp", ignoreCase = true) ||
                    file.name.endsWith(".mpp.part", ignoreCase = true))
            ) {
                file.delete()
            }
        }
        return release
    }

    private fun validateBundle(file: File) {
        require(file.isFile && file.length() > 0L) { "Patch bundle is missing or empty" }
        ZipFile(file).use { zip ->
            val hasDex = zip.entries().asSequence().any { entry ->
                entry.name.matches(Regex("classes\\d*\\.dex"))
            }
            require(hasDex) { "Patch bundle has no classes.dex" }
            require(zip.getEntry("META-INF/MANIFEST.MF") != null) {
                "Patch bundle has no manifest"
            }
        }
        val manifest = PatchBundleManifest.of(file)
            ?: error("Patch bundle manifest could not be read")
        if (manifest.requiresNewerPatcher()) {
            error(
                "Patch bundle requires Morphe patcher ${manifest.patcherVersion}; " +
                    "this build supports ${currentPatcherVersion ?: "an older version"}"
            )
        }
    }

    private fun isBundleAsset(name: String): Boolean {
        if (!name.endsWith(".mpp", ignoreCase = true)) return false
        val base = name.dropLast(4).lowercase()
        return "sources" !in base && "javadoc" !in base && "samples" !in base
    }

    private fun JsonObject.string(name: String): String? =
        get(name)
            ?.takeIf { it.isJsonPrimitive }
            ?.let { runCatching { it.asString }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
}
