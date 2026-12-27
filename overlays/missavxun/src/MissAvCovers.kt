package eu.kanade.tachiyomi.animeextension.all.missavxun

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

internal class MissAvCovers(private val origin: () -> String) : Interceptor {
    companion object {
        private const val CDN = "fourhoi.mrstcdn.store"
        private const val LEGACY = "fourhoi.com"
        private val coverPath = Regex("""/[a-zA-Z0-9_.-]+/cover-[nt]\.jpg""")

        fun thumbnail(code: String): String = "https://$CDN/".toHttpUrl().newBuilder()
            .addPathSegment(code).addPathSegment("cover-t.jpg").build().toString()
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
        for ((index, url) in urls.withIndex()) {
            if (chain.call().isCanceled()) throw IOException("Canceled")
            val retry = request.newBuilder().url(url).header("Referer", referrer).build()
            val response = try {
                chain.proceed(retry)
            } catch (error: IOException) {
                if (chain.call().isCanceled() || index == urls.lastIndex) throw error
                continue
            }
            val type = response.body.contentType()
            val badImage = response.isSuccessful && (response.body.contentLength() == 0L ||
                type?.type == "text" || type?.subtype == "xml" || type?.subtype == "json")
            val missing = response.code in listOf(403, 404, 410) || response.code in 500..599
            if (response.header("cf-mitigated") == "challenge" || (!missing && !badImage)) return response
            if (index == urls.lastIndex && !badImage) return response
            response.close()
        }
        throw IOException("MissAV 封面暂时不可用")
    }
}
