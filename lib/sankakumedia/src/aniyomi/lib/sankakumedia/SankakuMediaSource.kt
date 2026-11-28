package aniyomi.lib.sankakumedia

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.await
import keiyoushi.network.rateLimit
import keiyoushi.utils.AnimeHttpLegacySource
import keiyoushi.utils.getPreferencesLazy
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.text.DateFormat
import java.util.Date

abstract class SankakuMediaSource(
    final override val name: String,
    final override val baseUrl: String,
    apiUrl: String,
) : AnimeHttpLegacySource(),
    ConfigurableAnimeSource {
    final override val lang = "all"
    final override val supportsLatest = true
    final override val supportsRelatedAnimes = false

    private val preferences by getPreferencesLazy()
    private val api by lazy {
        val host = network.client
        // Scope the website credentials to the API. The host's debug loggers must not see them.
        val client =
            host
                .newBuilder()
                .apply {
                    interceptors().clear()
                    networkInterceptors().clear()
                }.cookieJar(CookieJar.NO_COOKIES)
                .cache(null)
                .followRedirects(false)
                .followSslRedirects(false)
                .rateLimit(2)
                .build()
        SankakuApi(baseUrl.toHttpUrl(), apiUrl.toHttpUrl(), host.cookieJar, client, execute = { http, request ->
            http.newCall(request.newBuilder().header("User-Agent", headers["User-Agent"] ?: "Aniyomi").build()).await().use {
                SankakuApi.ApiResponse(it.code, it.body.string())
            }
        })
    }
    private val cursors = SankakuCursors()

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse(page, defaultMedia(), "order:popularity")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse(page, defaultMedia(), "order:date")

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val type = filters.filterIsInstance<MediaFilter>().firstOrNull()?.selected ?: defaultMedia()
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.tag
        val favorites = filters.filterIsInstance<FavoritesFilter>().firstOrNull()?.state == true
        val username = if (favorites) api.currentUsername() else null
        return browse(page, type, sort, query, username)
    }

    private suspend fun browse(
        page: Int,
        type: MediaType,
        sort: String?,
        query: String = "",
        username: String? = null,
    ): AnimesPage {
        val tags = catalogTags(query, type, sort, username)
        val key = (if (api.hasWebsiteSession()) "member/" else "guest/") + tags
        val cursor = cursors.get(key, page)
        if (page > 1 && cursor == null) return AnimesPage(emptyList(), false)
        val listing = api.list(tags, page, cursor)
        cursors.update(key, page, listing.next)
        val posts = listing.posts.filter { type == MediaType.ALL || it.type == type }
        return AnimesPage(posts.map { it.toAnime() }, listing.next != null)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime = api.post(SankakuPost.idFromPath(anime.url)).toAnime(details = true)

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val type = MediaType.entries.firstOrNull { it.label == anime.genre?.substringBefore(',') }
        return listOf(
            SEpisode.create().apply {
                url = anime.url
                name =
                    when (type) {
                        MediaType.IMAGE -> "查看原图"
                        MediaType.VIDEO -> "播放视频"
                        MediaType.GIF -> "查看 GIF"
                        else -> "查看内容"
                    }
                preview_url = anime.thumbnail_url
                episode_number = 1F
            },
        )
    }

    override suspend fun getVideoList(episode: SEpisode): List<Video> {
        val post = api.post(SankakuPost.idFromPath(episode.url))
        val files = api.media(post)
        val variants = variants(post, files)
        if (variants.isEmpty()) {
            throw IOException(
                if (post.restricted) {
                    "原文件受网站权限限制，请在 WebView 打开帖子查看"
                } else {
                    "网站没有返回可打开的原文件"
                },
            )
        }
        val still = post.type == MediaType.IMAGE
        val options =
            when (post.type) {
                MediaType.IMAGE -> listOf("image-display-duration" to "inf", "start" to "0")
                MediaType.GIF -> listOf("loop-file" to "inf", "start" to "0")
                else -> emptyList()
            }
        val mediaHeaders =
            Headers
                .Builder()
                .add("Referer", "$baseUrl/")
                .apply {
                    headers["User-Agent"]?.let { add("User-Agent", it) }
                }.build()
        return variants.mapIndexed { index, variant ->
            Video(
                videoUrl = variant.url,
                videoTitle = variant.title,
                resolution = if (variant.original && !still) post.height else null,
                headers = mediaHeaders,
                preferred = index == 0,
                mpvArgs = options,
                initialized = true,
            )
        }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("搜索使用网站标签，多个标签用空格分隔"),
        MediaFilter(defaultMedia()),
        SortFilter(),
        FavoritesFilter(),
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addPreference(
            ListPreference(screen.context).apply {
                key = PREF_MEDIA
                title = "默认浏览内容"
                entries = MediaType.entries.map { it.label }.toTypedArray()
                entryValues = MediaType.entries.map { it.name }.toTypedArray()
                setDefaultValue(MediaType.ALL.name)
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            },
        )
        screen.addPreference(
            Preference(screen.context).apply {
                title = "在 WebView 登录 $name"
                summary = "登录后返回即可使用「只看我的收藏」和账号可访问的原文件"
                setOnPreferenceClickListener {
                    val intent =
                        Intent()
                            .setClassName(context.packageName, "eu.kanade.tachiyomi.ui.webview.WebViewActivity")
                            .putExtra("url_key", baseUrl)
                            .putExtra("title_key", name)
                    try {
                        context.startActivity(intent)
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, SankakuApi.LOGIN_HINT, Toast.LENGTH_LONG).show()
                    }
                    true
                }
            },
        )
    }

    private fun defaultMedia(): MediaType =
        MediaType.entries.firstOrNull { it.name == preferences.getString(PREF_MEDIA, MediaType.ALL.name) } ?: MediaType.ALL

    private fun SankakuPost.toAnime(details: Boolean = false): SAnime {
        val post = this
        return SAnime.create().apply {
            url = post.path
            title = post.title
            thumbnail_url = post.preview
            artist = post.author
            author = post.author
            genre = (listOf(post.type.label) + post.tags.take(20)).distinct().joinToString(", ")
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            initialized = details
            if (details) {
                description =
                    buildList {
                        add("${post.type.label} · #${post.id}")
                        if (post.width != null && post.height != null) add("${post.width} × ${post.height}")
                        if (post.timeMillis > 0L) add("发布于 ${DateFormat.getDateInstance().format(Date(post.timeMillis))}")
                        post.durationSeconds?.takeIf { it.isFinite() && it > 0 }?.let {
                            val seconds = it.toInt()
                            add("时长 ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}")
                        }
                        if (post.requiresLogin && !api.hasWebsiteSession()) add(SankakuApi.LOGIN_HINT)
                    }.joinToString("\n")
            }
        }
    }

    // These request/parse hooks belong to the legacy host. The suspend entry points above use cursor and session state.
    override fun popularAnimeRequest(page: Int): Request = throw UnsupportedOperationException()

    override fun popularAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()

    override fun latestUpdatesParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    override fun searchAnimeRequest(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): Request = throw UnsupportedOperationException()

    override fun searchAnimeParse(response: Response): AnimesPage = throw UnsupportedOperationException()

    override fun animeDetailsParse(response: Response): SAnime = throw UnsupportedOperationException()

    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException()

    private class MediaFilter(
        initial: MediaType,
    ) : AnimeFilter.Select<String>(
            "内容类型",
            MediaType.entries
                .map {
                    it.label
                }.toTypedArray(),
            initial.ordinal,
        ) {
        val selected: MediaType get() = MediaType.entries[state]
    }

    private class SortFilter : AnimeFilter.Select<String>("排序", arrayOf("网站默认", "最新", "热门", "评分")) {
        val tag: String? get() = listOf(null, "order:date", "order:popularity", "order:quality")[state]
    }

    private class FavoritesFilter : AnimeFilter.CheckBox("只看我的收藏（需要登录）")

    companion object {
        private const val PREF_MEDIA = "sankaku_default_media"
    }
}
