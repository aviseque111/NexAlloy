package io.github.nexalloy.ondemand

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

internal data class DownloadResult(
    val versionName: String,
    val versionCode: Long,
    val formatLabel: String,
    val savedLocation: String,
    val sizeBytes: Long,
)

/**
 * Resolves a bundle-supported app version for this device from APKMirror.com, downloads the
 * matching artifact, verifies its package identity and saves it to the public Download folder.
 * When [requestedVersion] is null the newest compatible version is used; otherwise that exact
 * bundle-supported and device-compatible version is required.
 *
 * APKMirror is only a file host: version, version code constraints and minimum SDK come from the
 * downloaded Morphe patch bundle's compatibility metadata.
 */
internal object ApkMirrorDownloader {
    private const val TAG = "OnDemandApkMirror"
    private const val BASE_URL = "https://www.apkmirror.com"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val ACCEPT_HTML =
        "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    private const val MAX_PAGE_CHARS = 5 * 1024 * 1024
    private const val MAX_REDIRECTS = 6

    private val http = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val downloadHttp = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private enum class VariantFormat(
        val label: String,
        val extension: String,
        val mimeType: String,
    ) {
        APK("APK", "apk", "application/vnd.android.package-archive"),
        // Android's MediaStore appends ".zip" to a ".apkm" name when the MIME type is
        // application/zip. An unregistered type keeps the requested .apkm display name intact.
        BUNDLE("APKM bundle", "apkm", "application/x-apkm"),
    }

    private data class Page(val url: String, val html: String)

    private data class Variant(
        val url: String,
        val format: VariantFormat,
        val versionName: String,
        val versionCode: Long,
        val archText: String,
        val minAndroidText: String,
        val minSdk: Int?,
        val dpiText: String,
        val dpiRange: IntRange?,
    )

    private val rowStartRegex = Regex("<div\\s+class=\"table-row[^\"]*\">")
    private val cellRegex = Regex(
        "<div\\s+class=\"table-cell[^\"]*\">(.*?)</div>",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val variantHrefRegex = Regex("href=\"([^\"]+android-apk-download/)\"")
    private val variantVersionRegex = Regex(
        "<a[^>]*class=\"accent_color\"[^>]*>(.*?)</a>",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val badgeRegex = Regex(
        "<span[^>]*class=\"apkm-badge[^\"]*\"[^>]*>\\s*(APK|BUNDLE)\\s*</span>",
    )
    private val versionCodeRegex = Regex("class=\"colorLightBlack\"[^>]*>\\s*(\\d+)\\s*</span>")
    private val keyLinkRegex = Regex("href=\"([^\"]*/download/\\?key=[^\"]+)\"")
    private val downloadPhpRegex = Regex("href=\"([^\"]*download\\.php\\?[^\"]+)\"")
    private val downloadLinkAnchorRegex = Regex("<a[^>]*id=\"download-link\"[^>]*>")
    private val anchorHrefRegex = Regex("href=\"([^\"]+)\"")
    private val scriptRegex = Regex("(?is)<script[^>]*>.*?</script>")
    private val styleRegex = Regex("(?is)<style[^>]*>.*?</style>")
    private val tagRegex = Regex("<[^>]+>")
    private val whitespaceRegex = Regex("\\s+")
    private val numericEntityRegex = Regex("&#(?:x([0-9A-Fa-f]+)|(\\d+));")

    suspend fun download(
        context: Context,
        target: TargetApp,
        requestedVersion: String? = null,
        onProgress: (PatchProgress) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            error(context.getString(R.string.error_storage_permission))
        }
        coroutineContext.ensureActive()

        val release = PatchRepository.ensure(context) { progress -> onProgress(progress) }
        coroutineContext.ensureActive()
        onProgress(
            PatchProgress(
                "Reading Morphe compatibility",
                "patches ${release.displayVersion}",
            )
        )
        val patches = PatchCompatibility.loadPatches(PatchCompatibility.bundleFile(context, release))
        val compatible = PatchCompatibility.supportedTargets(patches, target.packageName)
        if (compatible.isEmpty()) {
            error(
                "Morphe patches ${release.displayVersion} declare no supported " +
                    "${target.label} versions"
            )
        }
        val appTarget = PatchCompatibility.selectDownloadTarget(
            patches = patches,
            packageName = target.packageName,
            requestedVersion = requestedVersion,
        ) ?: if (requestedVersion == null) {
            error(
                "Morphe patches ${release.displayVersion} support ${target.label} only on " +
                    "newer Android versions"
            )
        } else {
            error(
                "Morphe patches ${release.displayVersion} do not support ${target.label} " +
                    "$requestedVersion on this device"
            )
        }
        val versionName = appTarget.version
            ?: error("Morphe patches declare no version for ${target.label}")
        val allowedVersionCodes = appTarget.versionCodes
            ?.values
            ?.takeIf { it.isNotEmpty() }
            ?.map { it.toLong() }
            ?.toSet()
        coroutineContext.ensureActive()

        onProgress(
            PatchProgress(
                "Locating APKMirror release",
                "${target.label} $versionName",
            )
        )
        val releasePage = fetchPage(releasePageUrl(target, versionName))
        val variants = parseReleaseVariants(releasePage.html, target, versionName)
        val abis = supportedAbis()
        val primaryAbi = abis.firstOrNull()
        val density = deviceDensity(context)
        val candidates = variants.filter { variant ->
            (allowedVersionCodes == null || allowedVersionCodes.contains(variant.versionCode)) &&
                (variant.minSdk == null || variant.minSdk <= Build.VERSION.SDK_INT) &&
                isArchCompatible(variant.archText, abis) &&
                isDpiCompatible(variant.dpiRange, density)
        }
        if (candidates.isEmpty()) {
            val codeHint = allowedVersionCodes?.let { " (versionCodes ${it.joinToString()})" }
                .orEmpty()
            error(
                "APKMirror has no compatible ${target.label} $versionName variant for this " +
                    "device$codeHint"
            )
        }
        val selected = candidates.sortedWith(
            compareBy<Variant> { it.format.ordinal }
                .thenBy { archRank(it.archText, primaryAbi) }
                .thenBy { dpiWidth(it.dpiRange) }
                .thenByDescending { it.versionCode }
                .thenBy { it.url }
        ).first()
        Log.i(
            TAG,
            "Selected ${selected.format.label} ${selected.versionName} " +
                "(${selected.versionCode}) ${selected.archText} ${selected.dpiText} " +
                selected.minAndroidText,
        )
        coroutineContext.ensureActive()

        onProgress(
            PatchProgress(
                "Preparing APKMirror download",
                "${selected.format.label} · ${selected.versionCode}",
            )
        )
        val variantPage = fetchPage(selected.url, referer = releasePage.url)
        verifyVariantPage(variantPage.html, target, selected)
        val keyUrl = extractDownloadKeyUrl(variantPage)
        val keyPage = fetchPage(keyUrl, referer = variantPage.url)
        val downloadUrl = extractDownloadPhpUrl(keyPage)
        coroutineContext.ensureActive()

        val tempDir = File(context.cacheDir, "apk-download")
        tempDir.mkdirs()
        tempDir.listFiles()?.forEach { it.deleteRecursively() }
        val partial = File(tempDir, "download-${System.currentTimeMillis()}.part")
        try {
            val formatDescription =
                "${selected.format.label} (${selected.archText}, ${selected.dpiText}, " +
                    "${selected.minAndroidText})"
            onProgress(
                PatchProgress(
                    title = "Downloading ${target.label} ${selected.format.label}",
                    detail = "$versionName · ${selected.versionCode}",
                )
            )
            streamArtifact(
                url = downloadUrl,
                referer = keyPage.url,
                partial = partial,
                label = "${target.label} ${selected.format.label}",
                versionCode = selected.versionCode,
                onProgress = onProgress,
            )
            coroutineContext.ensureActive()

            onProgress(
                PatchProgress(
                    "Verifying download",
                    "$versionName (${selected.versionCode})",
                )
            )
            verifyDownloadedFile(context, target, selected, partial)
            coroutineContext.ensureActive()

            val displayName =
                "${target.packageName}_${versionName}-${selected.versionCode}." +
                    selected.format.extension
            onProgress(
                PatchProgress(
                    "Saving to Download",
                    displayName,
                )
            )
            val savedLocation =
                saveToDownloads(context, partial, displayName, selected.format.mimeType)
            DownloadResult(
                versionName = versionName,
                versionCode = selected.versionCode,
                formatLabel = formatDescription,
                savedLocation = savedLocation,
                sizeBytes = partial.length(),
            )
        } finally {
            partial.delete()
            tempDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    private fun releasePageUrl(target: TargetApp, versionName: String): String {
        val path = target.apkMirrorPath.trim('/')
        val appSlug = path.substringAfterLast('/')
        return "$BASE_URL/apk/$path/$appSlug-${slug(versionName)}-release/"
    }

    private fun slug(value: String): String =
        value.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

    private fun fetchPage(url: String, referer: String? = null): Page {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", ACCEPT_HTML)
            .header("Accept-Language", "en-US,en;q=0.9")
        if (!referer.isNullOrBlank()) builder.header("Referer", referer)
        http.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                error("APKMirror request failed (HTTP ${response.code}): ${response.request.url}")
            }
            val body = response.body ?: error("APKMirror returned an empty response")
            val declaredLength = body.contentLength()
            if (declaredLength > MAX_PAGE_CHARS) {
                error("APKMirror page is too large")
            }
            val html = body.string()
            if (html.length > MAX_PAGE_CHARS) {
                error("APKMirror page is too large")
            }
            return Page(response.request.url.toString(), html)
        }
    }

    private fun parseReleaseVariants(
        html: String,
        target: TargetApp,
        expectedVersion: String,
    ): List<Variant> {
        val path = target.apkMirrorPath.trim('/')
        val appSlug = path.substringAfterLast('/')
        val releasePath = "/apk/$path/$appSlug-${slug(expectedVersion)}-release/"
        val starts = rowStartRegex.findAll(html).map { it.range.first }.toList()
        if (starts.isEmpty()) return emptyList()
        val variants = mutableListOf<Variant>()
        for (index in starts.indices) {
            val end = starts.getOrNull(index + 1) ?: html.length
            val row = html.substring(starts[index], end)
            if ("android-apk-download/" !in row) continue
            val href = variantHrefRegex.find(row)?.groupValues?.get(1)
                ?.let(::decodeHtmlEntities)
                ?: continue
            val absoluteUrl = when {
                href.startsWith("http://") || href.startsWith("https://") -> href
                href.startsWith("/") -> BASE_URL + href
                else -> "$BASE_URL/$href"
            }
            val parsedPath = runCatching { java.net.URI(absoluteUrl).path }.getOrNull()
                ?: continue
            if (!parsedPath.startsWith(releasePath)) continue
            val cells = cellRegex.findAll(row)
                .map { stripHtml(it.groupValues[1]) }
                .toList()
            if (cells.size < 4) continue
            val rawVersion = variantVersionRegex.find(row)
                ?.groupValues
                ?.get(1)
                ?.let(::stripHtml)
                ?.takeIf { it.isNotBlank() }
                ?: continue
            if (!rawVersion.equals(expectedVersion, ignoreCase = true)) continue
            val versionCode = versionCodeRegex.find(row)
                ?.groupValues
                ?.get(1)
                ?.toLongOrNull()
                ?: continue
            val badge = badgeRegex.find(row)?.groupValues?.get(1)
            val format = when {
                badge == "BUNDLE" -> VariantFormat.BUNDLE
                badge == "APK" -> VariantFormat.APK
                cells.first().contains(" BUNDLE", ignoreCase = true) -> VariantFormat.BUNDLE
                else -> VariantFormat.APK
            }
            val archText = cells[1].trim()
            val minAndroidText = cells[2].trim()
            val dpiText = cells[3].trim()
            variants += Variant(
                url = absoluteUrl,
                format = format,
                versionName = rawVersion,
                versionCode = versionCode,
                archText = archText,
                minAndroidText = minAndroidText,
                minSdk = parseAndroidMinSdk(minAndroidText),
                dpiText = dpiText,
                dpiRange = parseDpiRange(dpiText),
            )
        }
        return variants
    }

    private fun parseAndroidMinSdk(text: String): Int? {
        val match = Regex("Android\\s+([0-9]+)(?:\\.([0-9]+))?([A-Za-z]*)", RegexOption.IGNORE_CASE)
            .find(text)
            ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: 0
        val suffix = match.groupValues[3].uppercase()
        return when (major) {
            4 -> when (minor) {
                0 -> 14
                1 -> 16
                2 -> 17
                3 -> 18
                else -> if (suffix.startsWith("W")) 20 else 19
            }
            5 -> if (minor >= 1) 22 else 21
            6 -> 23
            7 -> if (minor >= 1) 25 else 24
            8 -> if (minor >= 1) 27 else 26
            9 -> 28
            10 -> 29
            11 -> 30
            12 -> if (suffix.startsWith("L")) 32 else 31
            in 13..40 -> major + 20
            else -> null
        }
    }

    private fun parseDpiRange(text: String): IntRange? {
        val normalized = text.lowercase().replace(" ", "")
        if (normalized.contains("nodpi") || normalized.contains("anydpi")) return null
        val range = Regex("(\\d+)-(\\d+)dpi").find(normalized)
        if (range != null) {
            val low = range.groupValues[1].toIntOrNull() ?: return null
            val high = range.groupValues[2].toIntOrNull() ?: return null
            return if (low <= high) low..high else null
        }
        val single = Regex("(\\d+)dpi").find(normalized)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
        return single?.let { it..it }
    }

    private fun supportedAbis(): List<String> =
        Build.SUPPORTED_ABIS
            .map { it.lowercase() }
            .filter { it.isNotBlank() }
            .distinct()

    private fun archTokens(text: String): List<String> =
        text.lowercase()
            .split(Regex("[+,/\\s]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun isArchCompatible(text: String, abis: List<String>): Boolean {
        val tokens = archTokens(text)
        if (tokens.isEmpty()) return false
        if (tokens.any { it == "universal" }) return true
        return tokens.any { it in abis }
    }

    private fun archRank(text: String, primaryAbi: String?): Int {
        val tokens = archTokens(text)
        if (tokens.any { it == "universal" }) return 2
        return if (primaryAbi != null && primaryAbi in tokens) 0 else 1
    }

    private fun deviceDensity(context: Context): Int {
        val metrics = context.resources.displayMetrics
        return metrics.densityDpi.takeIf { it > 0 }
            ?: (metrics.density * 160f).roundToInt().takeIf { it > 0 }
            ?: 320
    }

    private fun isDpiCompatible(range: IntRange?, density: Int): Boolean =
        range == null || density in range

    private fun dpiWidth(range: IntRange?): Int =
        range?.let { it.last - it.first } ?: Int.MAX_VALUE

    private fun verifyVariantPage(html: String, target: TargetApp, variant: Variant) {
        val text = visibleText(html)
        if (!text.contains("Package: ${target.packageName}")) {
            error("APKMirror variant page does not match package ${target.packageName}")
        }
        val marker = "Version: ${variant.versionName} (${variant.versionCode})"
        if (!text.contains(marker)) {
            error(
                "APKMirror variant page does not match ${variant.versionName} " +
                    "(${variant.versionCode})"
            )
        }
    }

    private fun extractDownloadKeyUrl(page: Page): String {
        val href = keyLinkRegex.find(page.html)
            ?.groupValues
            ?.get(1)
            ?.let(::decodeHtmlEntities)
            ?: error("APKMirror download button was not found for this variant")
        return resolveUrl(page.url, href)
    }

    private fun extractDownloadPhpUrl(page: Page): String {
        val anchor = downloadLinkAnchorRegex.find(page.html)?.value
        val href = anchor?.let { anchorHrefRegex.find(it)?.groupValues?.get(1) }
            ?: downloadPhpRegex.find(page.html)?.groupValues?.get(1)
            ?: error("APKMirror download page did not provide a download link")
        return resolveUrl(page.url, decodeHtmlEntities(href))
    }

    private fun resolveUrl(base: String, reference: String): String =
        base.toHttpUrl().resolve(reference)?.toString()
            ?: error("Invalid APKMirror link: $reference")

    private suspend fun streamArtifact(
        url: String,
        referer: String?,
        partial: File,
        label: String,
        versionCode: Long,
        onProgress: (PatchProgress) -> Unit,
    ) {
        var currentUrl = url
        var currentReferer = referer
        var redirects = 0
        while (true) {
            coroutineContext.ensureActive()
            val builder = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/octet-stream,application/zip,*/*;q=0.8")
                .header("Accept-Encoding", "identity")
                .header("Accept-Language", "en-US,en;q=0.9")
            if (!currentReferer.isNullOrBlank()) builder.header("Referer", currentReferer)
            val response = downloadHttp.newCall(builder.build()).execute()
            val responseCode = response.code
            if (responseCode == 301 || responseCode == 302 || responseCode == 303 ||
                responseCode == 307 || responseCode == 308
            ) {
                val location = response.header("Location")
                val base = response.request.url.toString()
                response.close()
                if (location.isNullOrBlank()) {
                    error("APKMirror download redirect had no location")
                }
                redirects++
                if (redirects > MAX_REDIRECTS) {
                    error("APKMirror download redirected too many times")
                }
                currentReferer = base
                currentUrl = resolveUrl(base, decodeHtmlEntities(location))
                continue
            }
            response.use { finalResponse ->
                if (!finalResponse.isSuccessful) {
                    error("APKMirror download failed: HTTP ${finalResponse.code}")
                }
                val body = finalResponse.body ?: error("APKMirror download returned no data")
                val total = body.contentLength().takeIf { it > 0L }
                partial.delete()
                var copied = 0L
                var lastPercent = -1
                var lastMegabyte = -1L
                body.byteStream().use { input ->
                    partial.outputStream().buffered().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            copied += read
                            if (total != null) {
                                val percent = ((copied * 100L) / total)
                                    .coerceIn(0L, 100L)
                                    .toInt()
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(
                                        PatchProgress(
                                            title = "Downloading $label",
                                            detail = "$versionCode · $percent%",
                                            fraction = (copied.toFloat() / total)
                                                .coerceIn(0f, 1f),
                                        )
                                    )
                                }
                            } else {
                                val megabyte = copied / 1048576L
                                if (megabyte != lastMegabyte) {
                                    lastMegabyte = megabyte
                                    onProgress(
                                        PatchProgress(
                                            title = "Downloading $label",
                                            detail = "$versionCode · $megabyte MB",
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
                if (copied <= 0L) error("APKMirror download was empty")
                if (total != null && copied != total) {
                    error("APKMirror download was incomplete ($copied of $total bytes)")
                }
            }
            return
        }
    }

    private fun verifyDownloadedFile(
        context: Context,
        target: TargetApp,
        variant: Variant,
        file: File,
    ) {
        if (!file.isFile || file.length() == 0L) {
            error("Downloaded file is missing or empty")
        }
        when (variant.format) {
            VariantFormat.APK -> verifyApk(context, target, variant, file)
            VariantFormat.BUNDLE -> verifyBundle(target, variant, file)
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApk(
        context: Context,
        target: TargetApp,
        variant: Variant,
        file: File,
    ) {
        val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            ?: error("Downloaded file is not a readable APK")
        val actualVersionName = info.versionName
        val actualVersionCode = info.longVersionCodeCompat()
        if (info.packageName != target.packageName ||
            actualVersionName != variant.versionName ||
            actualVersionCode != variant.versionCode
        ) {
            error(
                "Downloaded APK is ${info.packageName} $actualVersionName ($actualVersionCode), " +
                    "expected ${target.packageName} ${variant.versionName} " +
                    "(${variant.versionCode})"
            )
        }
    }

    private fun verifyBundle(target: TargetApp, variant: Variant, file: File) {
        val info = try {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("info.json")
                    ?: error("Downloaded bundle has no info.json")
                val text = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use {
                    it.readText()
                }
                runCatching { JsonParser.parseString(text).asJsonObject }
                    .getOrElse { error("Downloaded bundle info.json is invalid") }
            }
        } catch (error: IOException) {
            throw IllegalStateException(
                "Downloaded file is not a valid APKM bundle: ${error.message}",
                error,
            )
        }
        val packageName = info.stringValue("pname")
        val releaseVersion = info.stringValue("release_version")
        val versionCode = info.longValue("versioncode")
        if (packageName != target.packageName ||
            releaseVersion != variant.versionName ||
            versionCode != variant.versionCode
        ) {
            error(
                "Downloaded bundle is $packageName $releaseVersion ($versionCode), " +
                    "expected ${target.packageName} ${variant.versionName} " +
                    "(${variant.versionCode})"
            )
        }
    }

    private fun JsonObject.stringValue(name: String): String? {
        val element = get(name) ?: return null
        if (!element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        return when {
            primitive.isString || primitive.isNumber -> primitive.asString.trim()
            else -> null
        }
    }

    private fun JsonObject.longValue(name: String): Long? =
        stringValue(name)?.toLongOrNull()

    private fun saveToDownloads(
        context: Context,
        source: File,
        displayName: String,
        mimeType: String,
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return saveWithMediaStore(context, source, displayName, mimeType)
        }
        return saveLegacy(context, source, displayName, mimeType)
    }

    private fun saveWithMediaStore(
        context: Context,
        source: File,
        displayName: String,
        mimeType: String,
    ): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values)
            ?: error("Could not create a file in the Download folder")
        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                source.inputStream().use { input ->
                    input.copyTo(output, 256 * 1024)
                }
            } ?: error("Could not open the Download file for writing")
            val completed = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, completed, null, null)
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw IllegalStateException(
                "Could not save $displayName to Download: ${error.message}",
                error,
            )
        }
        val actualName = runCatching {
            resolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: displayName
        return "${Environment.DIRECTORY_DOWNLOADS}/$actualName"
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(
        context: Context,
        source: File,
        displayName: String,
        mimeType: String,
    ): String {
        val directory =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!directory.exists() && !directory.mkdirs()) {
            error("Could not create the Download folder")
        }
        val baseName = displayName.substringBeforeLast('.', displayName)
        val extension = displayName.substringAfterLast('.', "")
        var target = File(directory, displayName)
        var index = 1
        while (target.exists()) {
            target = File(directory, "$baseName ($index).$extension")
            index++
        }
        try {
            source.inputStream().use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output, 256 * 1024)
                }
            }
        } catch (error: Throwable) {
            target.delete()
            throw IllegalStateException(
                "Could not save $displayName to Download: ${error.message}",
                error,
            )
        }
        MediaScannerConnection.scanFile(
            context.applicationContext,
            arrayOf(target.absolutePath),
            arrayOf(mimeType),
            null,
        )
        return "${Environment.DIRECTORY_DOWNLOADS}/${target.name}"
    }

    private fun visibleText(html: String): String =
        stripHtml(styleRegex.replace(scriptRegex.replace(html, " "), " "))

    private fun stripHtml(html: String): String =
        decodeHtmlEntities(tagRegex.replace(html, " "))
            .replace('\u00A0', ' ')
            .replace(whitespaceRegex, " ")
            .trim()

    private fun decodeHtmlEntities(value: String): String {
        if ('&' !in value) return value
        val numeric = numericEntityRegex.replace(value) { match ->
            val hex = match.groupValues[1].takeIf { it.isNotEmpty() }
            val code = if (hex != null) {
                hex.toIntOrNull(16)
            } else {
                match.groupValues[2].toIntOrNull()
            }
            if (code != null && Character.isValidCodePoint(code)) {
                String(Character.toChars(code))
            } else {
                match.value
            }
        }
        return numeric
            .replace("&nbsp;", " ")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }
}
