// Adapted from Yūzōnō MissAV 16.35, Apache-2.0. See NOTICE.
// Keep the original source identity and local HLS transport for Anikku downloads.
package eu.kanade.tachiyomi.animeextension.all.missavxun

import androidx.preference.PreferenceScreen
import aniyomi.lib.javcoverfetcher.JavCoverFetcher
import aniyomi.lib.javcoverfetcher.JavCoverFetcher.fetchHDCovers
import aniyomi.lib.m3u8server.M3u8Integration
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.jsonInstance
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import java.io.IOException

@Source
abstract class MissAV : AniSource(), ConfigurableAnimeSource {
    private val preferences by getPreferencesLazy()
    private val visitor by lazy {
        preferences.getString("missav_uuid", null) ?: MissAvApi.generateUUID().also {
            preferences.edit().putString("missav_uuid", it).apply()
        }
    }
    private val docHeaders: Headers
        get() = headers.newBuilder().set("Origin", baseUrl).set("Referer", "$baseUrl/").build()

    private val catalog by lazy {
        MissAvCatalog({ visitor }, { docHeaders }, Json(jsonInstance) { ignoreUnknownKeys = true }) { request ->
            client.newCall(request).await().use {
                checkStatus(it.code, it.header("cf-mitigated") == "challenge")
                it.body.string()
            }
        }
    }
    private val streams by lazy { M3u8Integration(client) }

    private val covers = MissAvCovers { baseUrl }

    override fun OkHttpClient.Builder.configureClient() = addInterceptor(covers)

    override val supportsLatest = true
    override val hasRelatedAnime = true
    override val relatedAnimeBySearch = true

    private suspend fun document(url: String): Document = client.newCall(GET(url, docHeaders)).await().use {
        checkStatus(it.code, it.header("cf-mitigated") == "challenge")
        it.asJsoup()
    }

    private fun Entry.toAnime() = SAnime.create().also {
        it.url = url
        it.title = title
        it.thumbnail_url = cover
        covers.remember(this)
    }

    private fun Listing.page() = AnimesPage(items.map { it.toAnime() }, hasNext)

    private suspend fun browse(page: Int, route: String, sort: String? = null): AnimesPage {
        val url = MissAvPages.browseUrl(baseUrl, route, sort, page)
        return MissAvPages.listing(document(url.toString()), page).page()
    }

    override suspend fun getPopularAnime(page: Int) = browse(page, "en/today-hot")
    override suspend fun getLatestUpdates(page: Int) = browse(page, "en/new")
    override fun getFilterList() = getFilters()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) return catalog.search(query, page).page()
        val genre = filters.filterIsInstance<GenreList>().firstOrNull()?.selected ?: "en/new"
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.selected
        return browse(page, genre, sort)
    }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val items = catalog.related(anime.url).map { it.toAnime() }
        return if (items.isEmpty()) emptyList() else listOf(Related("相关推荐", items))
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) {
            details(document(getAnimeUrl(anime))).apply { url = anime.url }
        } else {
            anime
        },
        episodes = if (fetchEpisodes) {
            listOf(SEpisode.create().apply {
                url = anime.url
                name = "Episode"
            })
        } else {
            episodes
        },
    )

    private fun details(doc: Document): SAnime {
        fun info(path: String) = doc.select("div.text-secondary > a[href*=$path]").eachText()
            .distinct().joinToString().ifBlank { null }
        val item = MissAvPages.detail(doc)
        return item.toAnime().apply {
            genre = info("/genres/")
            author = listOfNotNull(info("/directors/"), info("/makers/")).joinToString()
            artist = info("/actresses/")
            status = SAnime.COMPLETED
            description = buildList {
                doc.selectFirst("div.mb-1")?.text()?.let(::add)
                info("/labels/")?.let { add("厂牌：$it") }
                info("/series/")?.let { add("系列：$it") }
                addAll(doc.select("div.text-secondary:not(:has(a)):has(span)").eachText())
            }.distinct().joinToString("\n")
            val originalTitle = doc.select("div.text-secondary span:contains(title) + span").text()
            if (preferences.fetchHDCovers && originalTitle.isNotBlank()) {
                thumbnail_url = JavCoverFetcher.getCoverByTitle(originalTitle) ?: item.cover
            }
        }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val url = MissAvPages.playlist(document(getEpisodeUrl(episode)))
        val variants = PlaylistUtils(client, docHeaders).extractFromHls(url, referer = "$baseUrl/")
        if (variants.isEmpty()) throw IOException("MissAV 播放列表为空，请稍后重试")
        return streams.processVideoList(variants).toHosterList()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString("preferred_quality", "720") ?: "720"
        return sortedByDescending { it.videoTitle.contains(quality) }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = "preferred_quality",
            title = "首选清晰度",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
            default = "720",
            summary = "%s",
        )
        JavCoverFetcher.addPreferenceToScreen(screen)
    }
}
