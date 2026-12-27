// Derived from Yūzōnō MissAV 16.35 (Apache-2.0). Xun page and playlist parsing.
package eu.kanade.tachiyomi.animeextension.all.missavxun

import keiyoushi.lib.unpacker.Unpacker
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException

internal object MissAvPages {
    private val sourceAssignment = Regex("""(?:^|[^\w$])source\s*=\s*["']([^"']+)["']""")
    private val mirrors = setOf("missav.live", "missav.ai", "missav.ws")

    fun browseUrl(origin: String, route: String, sort: String?, page: Int) =
        origin.toHttpUrl().newBuilder()
            .addEncodedPathSegments(route)
            .apply { if (sort != null) addQueryParameter("sort", sort) }
            .addQueryParameter("page", page.toString())
            .build()

    fun checkPage(doc: Document) {
        if (doc.selectFirst("#challenge-form, #challenge-running, #cf-challenge-running, script[src*=/cdn-cgi/challenge-platform/]") != null &&
            doc.selectFirst("div.thumbnail, h1.text-base, video.player") == null
        ) {
            throw IOException("请在 WebView 中完成 MissAV 站点验证后重试")
        }
    }

    private fun Element.media(vararg attributes: String): String? =
        attributes.firstNotNullOfOrNull { key ->
            if (attr(key).isBlank()) null else absUrl(key).toHttpUrlOrNull()?.toString()
        }

    private fun poster(element: Element): String? =
        element.select("video[data-poster], video[poster]").firstNotNullOfOrNull { it.media("data-poster", "poster") }

    private fun fallbackCover(path: String): String? {
        val id = path.trimEnd('/').substringAfterLast('/')
        return id.takeIf { it.any(Char::isDigit) && it.all { c -> c.isLetterOrDigit() || c in "-_." } }
            ?.let(MissAvCovers::thumbnail)
    }

    fun listing(doc: Document, page: Int): Listing {
        checkPage(doc)
        val cards = doc.select("div.thumbnail")
        val items = cards.mapNotNull { card ->
            val links = card.select("a[href]").sortedByDescending { it.hasClass("text-secondary") }
            val (link, url) = links.firstNotNullOfOrNull { anchor ->
                val href = anchor.attr("href").trim()
                if (href.isEmpty() || href.startsWith('#')) return@firstNotNullOfOrNull null
                val target = anchor.absUrl("href").toHttpUrlOrNull() ?: return@firstNotNullOfOrNull null
                if (target.host.removePrefix("www.") !in mirrors || target.encodedPath == "/") null else anchor to target
            } ?: return@mapNotNull null
            val images = card.select("img")
            val title = sequenceOf(link.text(), link.attr("title"), images.firstOrNull()?.attr("alt").orEmpty())
                .map { it.trim() }.firstOrNull { it.isNotBlank() } ?: return@mapNotNull null
            val cover = images.firstNotNullOfOrNull { it.media("data-src", "data-original", "data-lazy-src") }
                ?: poster(card) ?: images.firstNotNullOfOrNull { it.media("src") } ?: fallbackCover(url.encodedPath)
            Entry(url.encodedPath, title, cover)
        }.distinctBy { it.url }
        if (items.isEmpty() && (page == 1 || cards.isNotEmpty())) throw IOException("MissAV 未返回可识别的作品列表，请检查站点或切换镜像")
        return Listing(items, items.isNotEmpty() && doc.selectFirst("a[rel=next][href]") != null)
    }

    fun detail(doc: Document): Entry {
        checkPage(doc)
        val title = doc.selectFirst("h1.text-base")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: throw IOException("MissAV 未返回作品详情，请检查站点验证或切换镜像")
        val path = doc.location().toHttpUrl().encodedPath
        val cover = doc.selectFirst("video.player")?.media("data-poster", "poster")
            ?: doc.selectFirst("meta[property=og:image]")?.media("content")
            ?: poster(doc) ?: fallbackCover(path)
        return Entry(path, title, cover)
    }

    fun playlist(doc: Document): String {
        checkPage(doc)
        val base = doc.location().toHttpUrl()
        for (script in doc.select("script:not([src])")) {
            val text = script.data()
            val unpacked = if ("function(p,a,c,k,e,d)" in text) {
                runCatching { Unpacker.unpack(text) }.getOrNull()
            } else {
                null
            }
            for (data in listOfNotNull(unpacked, text)) {
                for (match in sourceAssignment.findAll(data)) {
                    val raw = match.groupValues[1].replace("\\/", "/").replace("\\u0026", "&")
                    val url = base.resolve(raw) ?: continue
                    if (url.encodedPath.endsWith(".m3u8", ignoreCase = true)) return url.toString()
                }
            }
        }
        return doc.select("video.player[src], video source[src]").firstNotNullOfOrNull {
            it.absUrl("src").toHttpUrlOrNull()?.takeIf { url -> url.encodedPath.endsWith(".m3u8", true) }?.toString()
        } ?: throw IOException("MissAV 未返回播放列表，请在 WebView 中检查该作品是否可播放")
    }
}
