package com.jarvis.assistant.automation.video.motion.assets

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.jarvis.assistant.automation.video.motion.AttributionRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

enum class ExternalMediaType {
    IMAGE,
    VIDEO,
    VECTOR
}

data class ExternalAssetSearchResult(
    val externalId: String,
    val providerId: String,
    val providerDisplayName: String,
    val title: String,
    val mediaType: ExternalMediaType,
    val previewUrl: String,
    val downloadUrl: String,
    val sourcePageUrl: String,
    val width: Int,
    val height: Int,
    val durationSec: Int = 0,
    val creatorName: String = "Creator",
    val licenseName: String = "Free Stock License",
    val relevanceScore: Double = 0.0
)

data class MediaValidationResult(
    val isValid: Boolean,
    val detectedKind: String,
    val reason: String = ""
)

interface ExternalAssetProvider {
    val providerId: String
    val displayName: String
    fun isConfigured(): Boolean
    suspend fun searchMedia(
        query: String,
        mediaType: ExternalMediaType,
        orientation: String,
        minWidth: Int = 640,
        maxDurationSec: Int = 30
    ): Result<List<ExternalAssetSearchResult>>
}

/**
 * Pure JVM + Android compatible MIME & magic-byte media signature validator + SHA-256 hasher.
 */
object MediaFileValidator {

    fun validateMediaFileSignature(file: File, expectedExtension: String? = null): MediaValidationResult {
        if (!file.exists() || !file.isFile) {
            return MediaValidationResult(false, "missing", "File does not exist.")
        }
        val len = file.length()
        if (len < 32L) {
            return MediaValidationResult(false, "empty", "File too small ($len bytes).")
        }

        val head = ByteArray(minOf(len.toInt(), 512))
        file.inputStream().use { inp ->
            inp.read(head)
        }

        val detected = detectMagicFormat(head)
        if (detected == "unknown") {
            return MediaValidationResult(false, "unknown", "Unrecognized magic bytes in media file.")
        }
        if (!expectedExtension.isNullOrBlank()) {
            val exp = expectedExtension.lowercase().trimStart('.')
            val compatible = when (exp) {
                "jpg", "jpeg" -> detected == "jpg"
                "png" -> detected == "png"
                "webp" -> detected == "webp"
                "svg" -> detected == "svg"
                "mp4", "mov" -> detected == "mp4"
                "wav" -> detected == "wav"
                "mp3" -> detected == "mp3"
                else -> true
            }
            if (!compatible) {
                return MediaValidationResult(false, detected, "Expected $exp but binary signature is $detected.")
            }
        }
        return MediaValidationResult(true, detected)
    }

    fun detectMagicFormat(head: ByteArray): String {
        if (head.size >= 8 &&
            head[0] == 0x89.toByte() && head[1] == 0x50.toByte() &&
            head[2] == 0x4E.toByte() && head[3] == 0x47.toByte() &&
            head[4] == 0x0D.toByte() && head[5] == 0x0A.toByte() &&
            head[6] == 0x1A.toByte() && head[7] == 0x0A.toByte()
        ) {
            return "png"
        }
        if (head.size >= 3 &&
            head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte()
        ) {
            return "jpg"
        }
        if (head.size >= 12 &&
            head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() &&
            head[2] == 'F'.code.toByte() && head[3] == 'F'.code.toByte()
        ) {
            if (head[8] == 'W'.code.toByte() && head[9] == 'E'.code.toByte() &&
                head[10] == 'B'.code.toByte() && head[11] == 'P'.code.toByte()
            ) return "webp"
            if (head[8] == 'W'.code.toByte() && head[9] == 'A'.code.toByte() &&
                head[10] == 'V'.code.toByte() && head[11] == 'E'.code.toByte()
            ) return "wav"
        }
        if (head.size >= 12 &&
            head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
            head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()
        ) {
            return "mp4"
        }
        if (head.size >= 3 &&
            ((head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) ||
                (head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0))
        ) {
            return "mp3"
        }
        val textStart = head.decodeToString().trimStart().lowercase()
        if (textStart.startsWith("<svg") || (textStart.startsWith("<?xml") && textStart.contains("<svg"))) {
            return "svg"
        }
        return "unknown"
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(8192)
            while (true) {
                val read = inp.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

class PexelsAssetProvider(
    private val config: AssetProviderStore,
    private val http: OkHttpClient = com.jarvis.assistant.network.HttpClientProvider.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build(),
    private val baseUrl: String = "https://api.pexels.com"
) : ExternalAssetProvider {

    override val providerId: String = "pexels"
    override val displayName: String = "Pexels Stock Media"

    override fun isConfigured(): Boolean = config.pexelsEnabled && config.getPexelsApiKey().isNotBlank()

    override suspend fun searchMedia(
        query: String,
        mediaType: ExternalMediaType,
        orientation: String,
        minWidth: Int,
        maxDurationSec: Int
    ): Result<List<ExternalAssetSearchResult>> = withContext(Dispatchers.IO) {
        runCatching {
            val key = config.getPexelsApiKey()
            if (!config.pexelsEnabled || key.isBlank()) {
                throw IllegalStateException("Pexels API key not configured.")
            }

            if (mediaType == ExternalMediaType.VIDEO) {
                val url = "$baseUrl/videos/search".toHttpUrlOrNull()!!.newBuilder()
                    .addQueryParameter("query", query)
                    .addQueryParameter("per_page", "12")
                    .addQueryParameter("orientation", orientation)
                    .build()
                val req = Request.Builder().url(url).header("Authorization", key).get().build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Pexels video search HTTP ${resp.code}")
                    }
                    val root = JsonParser.parseString(raw).asJsonObject
                    val videos = root.getAsJsonArray("videos") ?: return@runCatching emptyList()
                    videos.mapNotNull { el ->
                        val o = el.asJsonObject
                        val dur = o.get("duration")?.asInt ?: 0
                        if (dur > maxDurationSec * 2 && dur > 60) return@mapNotNull null
                        val files = o.getAsJsonArray("video_files") ?: return@mapNotNull null
                        val chosenFile = files.map { it.asJsonObject }
                            .filter { it.get("file_type")?.asString?.contains("mp4", true) == true }
                            .sortedByDescending { it.get("width")?.asInt ?: 0 }
                            .firstOrNull { (it.get("width")?.asInt ?: 0) in minWidth..1920 }
                            ?: files.firstOrNull()?.asJsonObject
                            ?: return@mapNotNull null
                        val w = chosenFile.get("width")?.asInt ?: 1280
                        val h = chosenFile.get("height")?.asInt ?: 720
                        val link = chosenFile.get("link")?.asString ?: return@mapNotNull null
                        val creator = o.getAsJsonObject("user")?.get("name")?.asString ?: "Pexels Creator"
                        ExternalAssetSearchResult(
                            externalId = o.get("id")?.asString.orEmpty(),
                            providerId = providerId,
                            providerDisplayName = displayName,
                            title = "$query video (${w}x$h)",
                            mediaType = ExternalMediaType.VIDEO,
                            previewUrl = o.get("image")?.asString ?: link,
                            downloadUrl = link,
                            sourcePageUrl = o.get("url")?.asString ?: "https://www.pexels.com",
                            width = w,
                            height = h,
                            durationSec = dur,
                            creatorName = creator,
                            licenseName = "Pexels License (Attribution Recorded)",
                            relevanceScore = computeRelevanceScore(query, creator, w, minWidth, dur, maxDurationSec)
                        )
                    }.sortedByDescending { it.relevanceScore }
                }
            } else {
                val url = "$baseUrl/v1/search".toHttpUrlOrNull()!!.newBuilder()
                    .addQueryParameter("query", query)
                    .addQueryParameter("per_page", "12")
                    .addQueryParameter("orientation", orientation)
                    .build()
                val req = Request.Builder().url(url).header("Authorization", key).get().build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Pexels photo search HTTP ${resp.code}")
                    }
                    val root = JsonParser.parseString(raw).asJsonObject
                    val photos = root.getAsJsonArray("photos") ?: return@runCatching emptyList()
                    photos.mapNotNull { el ->
                        val o = el.asJsonObject
                        val w = o.get("width")?.asInt ?: 0
                        val h = o.get("height")?.asInt ?: 0
                        val src = o.getAsJsonObject("src") ?: return@mapNotNull null
                        val downloadUrl = src.get("large2x")?.asString
                            ?: src.get("large")?.asString
                            ?: src.get("original")?.asString
                            ?: return@mapNotNull null
                        val previewUrl = src.get("medium")?.asString ?: downloadUrl
                        val alt = o.get("alt")?.asString?.ifBlank { query } ?: query
                        val photographer = o.get("photographer")?.asString ?: "Pexels Photographer"
                        ExternalAssetSearchResult(
                            externalId = o.get("id")?.asString.orEmpty(),
                            providerId = providerId,
                            providerDisplayName = displayName,
                            title = alt,
                            mediaType = ExternalMediaType.IMAGE,
                            previewUrl = previewUrl,
                            downloadUrl = downloadUrl,
                            sourcePageUrl = o.get("url")?.asString ?: "https://www.pexels.com",
                            width = w,
                            height = h,
                            creatorName = photographer,
                            licenseName = "Pexels License (Free Commercial Use)",
                            relevanceScore = computeRelevanceScore(query, alt, w, minWidth, 0, maxDurationSec)
                        )
                    }.sortedByDescending { it.relevanceScore }
                }
            }
        }
    }

    private fun computeRelevanceScore(
        query: String,
        title: String,
        width: Int,
        minWidth: Int,
        durSec: Int,
        maxDur: Int
    ): Double {
        val tokens = query.lowercase().split(Regex("\\s+")).filter { it.length >= 3 }
        val tLower = title.lowercase()
        val matchRatio = if (tokens.isEmpty()) 0.5 else tokens.count { tLower.contains(it) }.toDouble() / tokens.size
        val resScore = if (width >= minWidth) 0.35 else 0.15
        val durScore = if (durSec in 2..maxDur) 0.15 else 0.05
        return (matchRatio * 0.50) + resScore + durScore
    }
}

class PixabayAssetProvider(
    private val config: AssetProviderStore,
    private val http: OkHttpClient = com.jarvis.assistant.network.HttpClientProvider.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build(),
    private val baseUrl: String = "https://pixabay.com"
) : ExternalAssetProvider {

    override val providerId: String = "pixabay"
    override val displayName: String = "Pixabay Stock Media"

    override fun isConfigured(): Boolean = config.pixabayEnabled && config.getPixabayApiKey().isNotBlank()

    override suspend fun searchMedia(
        query: String,
        mediaType: ExternalMediaType,
        orientation: String,
        minWidth: Int,
        maxDurationSec: Int
    ): Result<List<ExternalAssetSearchResult>> = withContext(Dispatchers.IO) {
        runCatching {
            val key = config.getPixabayApiKey()
            if (!config.pixabayEnabled || key.isBlank()) {
                throw IllegalStateException("Pixabay API key not configured.")
            }

            if (mediaType == ExternalMediaType.VIDEO) {
                val url = "$baseUrl/api/videos/".toHttpUrlOrNull()!!.newBuilder()
                    .addQueryParameter("key", key)
                    .addQueryParameter("q", query)
                    .addQueryParameter("per_page", "12")
                    .addQueryParameter("safesearch", "true")
                    .build()
                val req = Request.Builder().url(url).get().build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Pixabay video search HTTP ${resp.code}")
                    }
                    val root = JsonParser.parseString(raw).asJsonObject
                    val hits = root.getAsJsonArray("hits") ?: return@runCatching emptyList()
                    hits.mapNotNull { el ->
                        val o = el.asJsonObject
                        val dur = o.get("duration")?.asInt ?: 0
                        val videos = o.getAsJsonObject("videos") ?: return@mapNotNull null
                        val medium = videos.getAsJsonObject("medium") ?: videos.getAsJsonObject("large") ?: return@mapNotNull null
                        val dlUrl = medium.get("url")?.asString ?: return@mapNotNull null
                        val w = medium.get("width")?.asInt ?: 1280
                        val h = medium.get("height")?.asInt ?: 720
                        val tags = o.get("tags")?.asString ?: query
                        ExternalAssetSearchResult(
                            externalId = o.get("id")?.asString.orEmpty(),
                            providerId = providerId,
                            providerDisplayName = displayName,
                            title = tags,
                            mediaType = ExternalMediaType.VIDEO,
                            previewUrl = dlUrl,
                            downloadUrl = dlUrl,
                            sourcePageUrl = o.get("pageURL")?.asString ?: "https://pixabay.com",
                            width = w,
                            height = h,
                            durationSec = dur,
                            creatorName = o.get("user")?.asString ?: "Pixabay Creator",
                            licenseName = "Pixabay Content License",
                            relevanceScore = computeTagScore(query, tags, w, minWidth)
                        )
                    }.sortedByDescending { it.relevanceScore }
                }
            } else {
                val pbOrient = when (orientation) {
                    "portrait" -> "vertical"
                    "landscape" -> "horizontal"
                    else -> "all"
                }
                val pbImageType = if (mediaType == ExternalMediaType.VECTOR) "vector" else "all"
                val url = "$baseUrl/api/".toHttpUrlOrNull()!!.newBuilder()
                    .addQueryParameter("key", key)
                    .addQueryParameter("q", query)
                    .addQueryParameter("image_type", pbImageType)
                    .addQueryParameter("orientation", pbOrient)
                    .addQueryParameter("per_page", "12")
                    .addQueryParameter("safesearch", "true")
                    .build()
                val req = Request.Builder().url(url).get().build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Pixabay photo search HTTP ${resp.code}")
                    }
                    val root = JsonParser.parseString(raw).asJsonObject
                    val hits = root.getAsJsonArray("hits") ?: return@runCatching emptyList()
                    hits.mapNotNull { el ->
                        val o = el.asJsonObject
                        val dlUrl = o.get("largeImageURL")?.asString
                            ?: o.get("webformatURL")?.asString
                            ?: return@mapNotNull null
                        val preview = o.get("webformatURL")?.asString ?: dlUrl
                        val w = o.get("imageWidth")?.asInt ?: 1280
                        val h = o.get("imageHeight")?.asInt ?: 720
                        val tags = o.get("tags")?.asString ?: query
                        ExternalAssetSearchResult(
                            externalId = o.get("id")?.asString.orEmpty(),
                            providerId = providerId,
                            providerDisplayName = displayName,
                            title = tags,
                            mediaType = mediaType,
                            previewUrl = preview,
                            downloadUrl = dlUrl,
                            sourcePageUrl = o.get("pageURL")?.asString ?: "https://pixabay.com",
                            width = w,
                            height = h,
                            creatorName = o.get("user")?.asString ?: "Pixabay Creator",
                            licenseName = "Pixabay Content License",
                            relevanceScore = computeTagScore(query, tags, w, minWidth)
                        )
                    }.sortedByDescending { it.relevanceScore }
                }
            }
        }
    }

    private fun computeTagScore(query: String, tags: String, width: Int, minWidth: Int): Double {
        val tokens = query.lowercase().split(Regex("\\s+")).filter { it.length >= 3 }
        val lower = tags.lowercase()
        val hits = if (tokens.isEmpty()) 0.5 else tokens.count { lower.contains(it) }.toDouble() / tokens.size
        return hits * 0.6 + (if (width >= minWidth) 0.4 else 0.15)
    }
}

/**
 * Handles resumable/retryable external asset download, SHA-256 deduplication,
 * size-limit enforcement, MIME + magic-byte validation, and license attribution logging.
 */
class AssetDownloadManager(
    private val config: AssetProviderStore,
    private val http: OkHttpClient = com.jarvis.assistant.network.HttpClientProvider.newBuilder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
) {

    data class DownloadedAssetInfo(
        val file: File,
        val sha256: String,
        val attribution: AttributionRecord,
        val reusedFromCache: Boolean
    )

    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared

    suspend fun downloadAndValidateAsset(
        searchResult: ExternalAssetSearchResult,
        targetDir: File,
        baseFileName: String,
        onProgress: ((Float) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): Result<DownloadedAssetInfo> = withContext(Dispatchers.IO) {
        runCatching {
            if (!targetDir.exists()) targetDir.mkdirs()

            val ext = inferExtension(searchResult)
            val maxBytes = config.maxSingleAssetMb.toLong() * 1024L * 1024L

            // Check SHA cache index first to avoid duplicate downloads across scenes
            val urlKey = shaString("${searchResult.providerId}_${searchResult.externalId}_${searchResult.downloadUrl}")
            val cachedEntry = lookupCachedEntry(targetDir, urlKey)
            if (cachedEntry != null) {
                val existingFile = File(cachedEntry.localPath)
                if (existingFile.exists() && MediaFileValidator.validateMediaFileSignature(existingFile).isValid) {
                    onProgress?.invoke(1f)
                    return@runCatching DownloadedAssetInfo(
                        file = existingFile,
                        sha256 = cachedEntry.sha256,
                        attribution = AttributionRecord(
                            provider = searchResult.providerDisplayName,
                            sourceUrl = searchResult.sourcePageUrl,
                            creatorName = searchResult.creatorName,
                            licenseName = searchResult.licenseName,
                            assetExternalId = searchResult.externalId
                        ),
                        reusedFromCache = true
                    )
                }
            }

            enforceCacheBudget(targetDir)

            val partFile = File(targetDir, "$baseFileName.part")
            val finalFile = File(targetDir, "$baseFileName.$ext")
            var lastError: Exception? = null

            for (attempt in 1..2) {
                try {
                    if (isCancelled?.invoke() == true) throw CancellationException("Asset download cancelled.")
                    val existingBytes = if (partFile.exists() && partFile.length() < maxBytes) partFile.length() else 0L
                    val reqBuilder = Request.Builder().url(searchResult.downloadUrl).get()
                    if (existingBytes > 0L) {
                        reqBuilder.header("Range", "bytes=$existingBytes-")
                    }

                    http.newCall(reqBuilder.build()).execute().use { resp ->
                        if (!resp.isSuccessful && resp.code != 206) {
                            throw IllegalStateException("Download HTTP ${resp.code}")
                        }
                        val append = resp.code == 206 && existingBytes > 0L
                        val body = resp.body ?: throw IllegalStateException("Empty download response")
                        val contentLen = body.contentLength()
                        if (contentLen > maxBytes) {
                            throw IllegalStateException("Remote asset exceeds limit (${config.maxSingleAssetMb} MB)")
                        }
                        val totalExpected = if (contentLen > 0) existingBytes + contentLen else -1L
                        var written = if (append) existingBytes else 0L

                        body.byteStream().use { inp ->
                            FileOutputStream(partFile, append).use { out ->
                                val buf = ByteArray(16 * 1024)
                                while (true) {
                                    if (isCancelled?.invoke() == true) throw CancellationException("Cancelled")
                                    val read = inp.read(buf)
                                    if (read <= 0) break
                                    written += read
                                    if (written > maxBytes) {
                                        throw IllegalStateException("Asset exceeded ${config.maxSingleAssetMb} MB budget")
                                    }
                                    out.write(buf, 0, read)
                                    if (totalExpected > 0) {
                                        onProgress?.invoke((written.toFloat() / totalExpected.toFloat()).coerceIn(0f, 0.99f))
                                    }
                                }
                            }
                        }
                    }

                    val validation = MediaFileValidator.validateMediaFileSignature(partFile)
                    if (!validation.isValid) {
                        partFile.delete()
                        throw IllegalStateException("Downloaded asset failed integrity validation: ${validation.reason}")
                    }
                    val actualFile = if (validation.detectedKind != ext && validation.detectedKind != "unknown") {
                        File(targetDir, "$baseFileName.${validation.detectedKind}")
                    } else {
                        finalFile
                    }
                    if (actualFile.exists()) actualFile.delete()
                    if (!partFile.renameTo(actualFile)) {
                        partFile.copyTo(actualFile, overwrite = true)
                        partFile.delete()
                    }

                    val sha = MediaFileValidator.computeSha256(actualFile)
                    saveCacheEntry(targetDir, CacheIndexEntry(urlKey, actualFile.absolutePath, sha))
                    val attr = AttributionRecord(
                        provider = searchResult.providerDisplayName,
                        sourceUrl = searchResult.sourcePageUrl,
                        creatorName = searchResult.creatorName,
                        licenseName = searchResult.licenseName,
                        assetExternalId = searchResult.externalId
                    )
                    appendAttribution(targetDir, attr)
                    onProgress?.invoke(1f)
                    return@runCatching DownloadedAssetInfo(actualFile, sha, attr, reusedFromCache = false)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    lastError = e
                    if (attempt == 1) delay(400L)
                }
            }
            throw lastError ?: IllegalStateException("Download failed")
        }
    }

    private data class CacheIndexEntry(val cacheKey: String, val localPath: String, val sha256: String)

    private fun lookupCachedEntry(dir: File, cacheKey: String): CacheIndexEntry? {
        val f = File(dir, "asset_cache_index.json")
        if (!f.exists()) return null
        return runCatching {
            val type = object : TypeToken<List<CacheIndexEntry>>() {}.type
            val list: List<CacheIndexEntry> = gson.fromJson(f.readText(), type) ?: emptyList()
            list.firstOrNull { it.cacheKey == cacheKey }
        }.getOrNull()
    }

    private fun saveCacheEntry(dir: File, entry: CacheIndexEntry) {
        val f = File(dir, "asset_cache_index.json")
        runCatching {
            val type = object : TypeToken<MutableList<CacheIndexEntry>>() {}.type
            val list: MutableList<CacheIndexEntry> = if (f.exists()) {
                gson.fromJson(f.readText(), type) ?: mutableListOf()
            } else mutableListOf()
            list.removeAll { it.cacheKey == entry.cacheKey }
            list.add(entry)
            f.writeText(gson.toJson(list))
        }
    }

    private fun appendAttribution(dir: File, record: AttributionRecord) {
        val f = File(dir, "asset_attributions.json")
        runCatching {
            val type = object : TypeToken<MutableList<AttributionRecord>>() {}.type
            val list: MutableList<AttributionRecord> = if (f.exists()) {
                gson.fromJson(f.readText(), type) ?: mutableListOf()
            } else mutableListOf()
            if (list.none { it.provider == record.provider && it.assetExternalId == record.assetExternalId && record.assetExternalId.isNotBlank() }) {
                list.add(record)
                f.writeText(gson.toJson(list))
            }
        }
    }

    private fun enforceCacheBudget(dir: File) {
        val budgetBytes = config.maxCacheBudgetMb.toLong() * 1024L * 1024L
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".json") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= budgetBytes) return
        val sortedOldest = files.sortedBy { it.lastModified() }
        for (f in sortedOldest) {
            if (total <= budgetBytes * 0.85) break
            val sz = f.length()
            if (f.delete()) total -= sz
        }
    }

    private fun inferExtension(res: ExternalAssetSearchResult): String {
        val lower = res.downloadUrl.lowercase()
        return when {
            res.mediaType == ExternalMediaType.VIDEO || lower.contains(".mp4") -> "mp4"
            lower.contains(".png") -> "png"
            lower.contains(".webp") -> "webp"
            lower.contains(".svg") -> "svg"
            else -> "jpg"
        }
    }

    private fun shaString(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
