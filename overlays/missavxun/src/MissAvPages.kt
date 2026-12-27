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
        attributes.firstNotNullOfOrNull { attr -> absUrl(attr).toHttpUrlOrNull()?.toString() }

    fun listing(doc: Document, page: Int): Listing {
        checkPage(doc)
        val cards = doc.select("div.thumbnail")
        val items = cards.mapNotNull { card ->
            val link = card.selectFirst("a.text-secondary[href]") ?: card.selectFirst("a[href]") ?: return@mapNotNull null
            val url = link.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            if (url.host.removePrefix("www.") !in mirrors || url.encodedPath == "/") return@mapNotNull null
            val image = card.selectFirst("img")
            val title = sequenceOf(link.text(), link.attr("title"), image?.attr("alt").orEmpty())
                .map { it.trim() }.firstOrNull { it.isNotBlank() } ?: return@mapNotNull null
            Entry(url.encodedPath, title, image?.media("data-src", "data-original", "src"))
        }.distinctBy { it.url }
        if (items.isEmpty() && (page == 1 || cards.isNotEmpty())) throw IOException("MissAV 未返回可识别的作品列表，请检查站点或切换镜像")
        return Listing(items, items.isNotEmpty() && doc.selectFirst("a[rel=next][href]") != null)
    }

    fun detail(doc: Document): Entry {
        checkPage(doc)
        val title = doc.selectFirst("h1.text-base, h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: throw IOException("MissAV 未返回作品详情，请检查站点验证或切换镜像")
        val cover = doc.selectFirst("video.player, video[poster]")?.media("data-poster", "poster")
            ?: doc.selectFirst("meta[property=og:image]")?.media("content")
        return Entry(doc.location().toHttpUrl().encodedPath, title, cover)
    }

    fun playlist(doc: Document): String {
        checkPage(doc)
        val base = doc.location().toHttpUrl()
        for (script in doc.select("script:not([src])")) {
            val text = script.data()
            val scriptData = if ("function(p,a,c,k,e,d)" in text) {
                runCatching { Unpacker.unpack(text) }.getOrNull().orEmpty()
            } else {
                text
            }
            for (match in sourceAssignment.findAll(scriptData)) {
                val url = base.resolve(match.groupValues[1].replace("\\/", "/")) ?: continue
                if (url.encodedPath.endsWith(".m3u8", ignoreCase = true)) return url.toString()
            }
        }
        return doc.select("video.player[src], video source[src]").firstNotNullOfOrNull {
            it.absUrl("src").toHttpUrlOrNull()?.takeIf { url -> url.encodedPath.endsWith(".m3u8", true) }?.toString()
        } ?: throw IOException("MissAV 未返回播放列表，请在 WebView 中检查该作品是否可播放")
    }
}
