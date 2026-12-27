package eu.kanade.tachiyomi.animeextension.all.missavxun

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class MissAvCovers(private val origin: () -> String) : Interceptor {
    companion object {
        private const val CDN = "fourhoi.mrstcdn.store"
        private const val LEGACY = "fourhoi.com"
        private val coverPath = Regex("""/[a-zA-Z0-9_.-]+/cover-[nt]\.jpg""")

        fun baseCode(id: String): String = id.lowercase().removeSuffix("-uncensored-leak")
            .removeSuffix("-chinese-subtitle").removeSuffix("-english-subtitle")

        fun thumbnail(code: String): String = "https://$CDN/".toHttpUrl().newBuilder()
            .addPathSegment(baseCode(code)).addPathSegment("cover-t.jpg").build().toString()
    }

    // Only recent catalogue items have an exact detail path, including their dm prefix.
    // Never guess a detail URL from an arbitrary image request.
    private val details = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 256
    }
    private val lookingUp = AtomicBoolean()

    @Volatile
    private var blockedUntil = Long.MIN_VALUE

    fun remember(entry: Entry) {
        val cover = entry.cover ?: return
        if (!cover.startsWith("https://$CDN/") || !cover.endsWith("/cover-t.jpg")) return
        if (!entry.url.startsWith("/") || entry.url.startsWith("//")) return
        synchronized(details) { details[cover] = entry.url }
    }

    // Limit this last resort to one in-flight lookup, without queueing behind
    // other images. Back off site-wide when verification or a rate limit appears.
    private fun poster(chain: Interceptor.Chain, tried: List<HttpUrl>): HttpUrl? {
        if (System.nanoTime() < blockedUntil || !lookingUp.compareAndSet(false, true)) return null
        try {
            val path = synchronized(details) { details.remove(tried.first().toString()) } ?: return null
            val site = origin().toHttpUrl()
            val url = site.resolve(path)?.takeIf { it.host == site.host && it.isHttps && it.port == site.port } ?: return null
            val page = Request.Builder().url(url).header("Referer", site.toString()).apply {
                chain.request().header("User-Agent")?.let { header("User-Agent", it) }
            }.build()
            val limited = chain.withConnectTimeout(3, TimeUnit.SECONDS).withReadTimeout(4, TimeUnit.SECONDS)
            return limited.proceed(page).use { response ->
                if (response.code in listOf(401, 403, 429) || response.header("cf-mitigated") == "challenge") {
                    blockedUntil = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
                    return null
                }
                if (!response.isSuccessful) return null
                val html = response.peekBody(1024L * 1024).string()
                val doc = Jsoup.parse(html, response.request.url.toString())
                val cover = MissAvPages.detail(doc).cover ?: return null
                val target = cover.toHttpUrlOrNull() ?: return null
                target.takeIf {
                    it.isHttps && it.port == 443 && it !in tried &&
                        (it.host == CDN || it.host == LEGACY || it.host == site.host)
                }
            }
        } catch (_: IOException) {
            blockedUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            return null
        } finally {
            lookingUp.set(false)
        }
    }

    // Anikku can request a stored URL from an older version before it fetches
    // fresh details. Only rewrite the two public, unsigned cover paths.
    private fun candidates(url: HttpUrl): List<HttpUrl> {
        if (url.host != CDN && url.host != LEGACY) return emptyList()
        if (!url.isHttps || url.port != 443 || url.query != null || url.fragment != null ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || !coverPath.matches(url.encodedPath)
        ) return emptyList()
        val primary = url.newBuilder().host(CDN).build()
        val alternate = if (url.encodedPath.endsWith("/cover-t.jpg")) "cover-n.jpg" else "cover-t.jpg"
        return listOf(
            primary,
            primary.newBuilder().setPathSegment(1, alternate).build(),
            url.newBuilder().host(LEGACY).build(),
        )
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method != "GET" || request.header("Range") != null ||
            request.header("Cookie") != null || request.header("Authorization") != null
        ) return chain.proceed(request)
        val urls = candidates(request.url)
        if (urls.isEmpty()) return chain.proceed(request)
        val referrer = origin().trimEnd('/') + "/"
        val attempts = sequence {
            yieldAll(urls)
            if (!chain.call().isCanceled()) poster(chain, urls)?.let { yield(it) }
        }
        for (url in attempts) {
            if (chain.call().isCanceled()) throw IOException("Canceled")
            val retry = request.newBuilder().url(url).header("Referer", referrer).build()
            val response = try {
                chain.proceed(retry)
            } catch (error: IOException) {
                if (chain.call().isCanceled()) throw error
                continue
            }
            val type = response.body.contentType()
            val badImage = response.isSuccessful && (response.body.contentLength() == 0L ||
                type?.type == "text" || type?.subtype == "xml" || type?.subtype == "json")
            val missing = response.code in listOf(403, 404, 410) || response.code in 500..599
            if (response.header("cf-mitigated") == "challenge" || (!missing && !badImage)) return response
            response.close()
        }
        throw IOException("MissAV 封面暂时不可用")
    }
}
