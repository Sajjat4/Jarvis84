package com.jarvis.assistant.automation.knowledge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Lightweight, bounded cache converting launched Android app icons and website favicons
 * into compact base64 PNG data URIs for the Visual Knowledge Graph HUD (never rendering raw URLs).
 */
object AppIconUriCache {

    private const val ICON_SIZE_PX = 48
    private val cache = LruCache<String, String>(48)
    private val faviconInFlight = Collections.synchronizedSet(HashSet<String>())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val faviconClient by lazy {
        com.jarvis.assistant.network.HttpClientProvider.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun getAppIconDataUri(context: Context?, packageName: String?): String {
        val pkg = packageName?.trim().orEmpty()
        if (context == null || pkg.isEmpty()) return ""
        cache.get("app:$pkg")?.let { return it }

        return try {
            val drawable = context.packageManager.getApplicationIcon(pkg)
            val bitmap = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val path = Path().apply {
                addCircle(
                    ICON_SIZE_PX * 0.5f,
                    ICON_SIZE_PX * 0.5f,
                    ICON_SIZE_PX * 0.5f,
                    Path.Direction.CW
                )
            }
            canvas.clipPath(path)
            drawable.setBounds(0, 0, ICON_SIZE_PX, ICON_SIZE_PX)
            drawable.draw(canvas)

            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
            bitmap.recycle()
            val dataUri = "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            cache.put("app:$pkg", dataUri)
            dataUri
        } catch (_: Exception) {
            ""
        }
    }

    fun getCachedWebsiteFaviconUri(domainOrUrl: String?): String {
        val domain = extractDomain(domainOrUrl).ifBlank {
            domainOrUrl?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.contains('.') && !it.contains(' ') }.orEmpty()
        }
        if (domain.isEmpty()) return ""
        return cache.get("web:$domain").orEmpty()
    }

    /**
     * Silently resolves a website favicon in the background on Dispatchers.IO without opening
     * a visible browser or displaying raw URLs in UI cards.
     */
    fun fetchWebsiteFaviconAsync(
        domainOrUrl: String?,
        onLoaded: (domain: String, dataUri: String) -> Unit
    ) {
        val domain = extractDomain(domainOrUrl).ifBlank {
            domainOrUrl?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.contains('.') && !it.contains(' ') }.orEmpty()
        }
        if (domain.isEmpty()) return
        val cacheKey = "web:$domain"
        cache.get(cacheKey)?.let { cached ->
            if (cached.isNotBlank()) onLoaded(domain, cached)
            return
        }
        if (!faviconInFlight.add(domain)) return

        ioScope.launch {
            try {
                val candidates = listOf(
                    "https://www.google.com/s2/favicons?domain=$domain&sz=64",
                    "https://icons.duckduckgo.com/ip3/$domain.ico",
                    "https://$domain/favicon.ico"
                )
                var encoded = ""
                for (url in candidates) {
                    val dataUri = downloadAndEncodeCircularFavicon(url)
                    if (dataUri.isNotBlank()) {
                        encoded = dataUri
                        break
                    }
                }
                if (encoded.isNotBlank()) {
                    cache.put(cacheKey, encoded)
                    onLoaded(domain, encoded)
                }
            } finally {
                faviconInFlight.remove(domain)
            }
        }
    }

    private fun downloadAndEncodeCircularFavicon(url: String): String {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .build()
            faviconClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return ""
                val bytes = resp.body?.bytes() ?: return ""
                if (bytes.size < 32) return ""
                val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return ""
                val outBmp = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(outBmp)
                val path = Path().apply {
                    addCircle(
                        ICON_SIZE_PX * 0.5f,
                        ICON_SIZE_PX * 0.5f,
                        ICON_SIZE_PX * 0.5f,
                        Path.Direction.CW
                    )
                }
                canvas.clipPath(path)
                canvas.drawBitmap(
                    src,
                    Rect(0, 0, src.width, src.height),
                    Rect(4, 4, ICON_SIZE_PX - 4, ICON_SIZE_PX - 4),
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                )
                src.recycle()
                val out = ByteArrayOutputStream()
                outBmp.compress(Bitmap.CompressFormat.PNG, 90, out)
                outBmp.recycle()
                "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun extractDomain(rawUrlOrQuery: String?): String {
        val raw = rawUrlOrQuery?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        return try {
            val normalized = when {
                raw.startsWith("http://", ignoreCase = true) ||
                    raw.startsWith("https://", ignoreCase = true) -> raw
                raw.contains('.') && !raw.contains(' ') -> "https://$raw"
                else -> return ""
            }
            val host = URI(normalized).host?.lowercase(Locale.ROOT).orEmpty()
            host.removePrefix("www.").removePrefix("m.").removePrefix("mobile.")
        } catch (_: Exception) {
            ""
        }
    }

    fun resolveWebsiteIconKey(urlOrQuery: String?, fallback: String = "web"): String {
        val lower = urlOrQuery?.lowercase(Locale.ROOT).orEmpty()
        return when {
            lower.contains("wikipedia") -> "wikipedia"
            lower.contains("youtube") || lower.contains("youtu.be") -> "youtube"
            lower.contains("instagram") -> "instagram"
            lower.contains("whatsapp") -> "whatsapp"
            lower.contains("github") -> "github"
            lower.contains("facebook") || lower.contains("fb.com") -> "facebook"
            lower.contains("x.com") || lower.contains("twitter") -> "x"
            lower.contains("reddit") -> "reddit"
            lower.contains("spotify") -> "spotify"
            lower.contains("gmail") || lower.contains("mail.google") -> "mail"
            lower.contains("maps.google") || lower.contains("google.com/maps") -> "maps"
            lower.contains("google.") -> "google"
            else -> fallback
        }
    }
}
