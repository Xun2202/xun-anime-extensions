package aniyomi.lib.sankakumedia

import android.os.Handler
import android.os.Looper
import android.widget.Toast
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
import keiyoushi.utils.addListPreference
import keiyoushi.utils.applicationContext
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
    loginUrl: String,
    loginClientId: String,
) : AnimeHttpLegacySource(),
    ConfigurableAnimeSource {
    final override val lang = "all"
    final override val supportsLatest = true
    final override val supportsRelatedAnimes = true
    final override val disableRelatedAnimesBySearch = true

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
        SankakuApi(
            site = baseUrl.toHttpUrl(),
            api = apiUrl.toHttpUrl(),
            cookies = host.cookieJar,
            client = client,
            loginOrigin = loginUrl.toHttpUrl(),
            loginClientId = loginClientId,
            execute = { http, request ->
                val withUserAgent = request.newBuilder().header("User-Agent", headers["User-Agent"] ?: "Aniyomi").build()
                http.newCall(withUserAgent).await().use { SankakuApi.ApiResponse(it.code, it.body.string(), it.headers) }
            },
        )
    }
    private val cursors = SankakuCursors()

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        browse(page, Library.POSTS, Feed.EXPLORE, defaultMedia(), sort = "order:date", primary = true)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse(page, Library.POSTS, Feed.FOR_YOU, defaultMedia(), primary = true)

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val library = filters.filterIsInstance<LibraryFilter>().firstOrNull()?.selected ?: Library.POSTS
        val feed = filters.filterIsInstance<FeedFilter>().firstOrNull()?.selected ?: Feed.EXPLORE
        val type = filters.filterIsInstance<MediaFilter>().firstOrNull()?.selected ?: defaultMedia()
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.tag
        val rating = filters.filterIsInstance<RatingFilter>().firstOrNull()?.tag
        val days = filters.filterIsInstance<PeriodFilter>().firstOrNull()?.days
        val date =
            dateSelection(
                filters
                    .filterIsInstance<DateFilter>()
                    .firstOrNull()
                    ?.state
                    .orEmpty(),
                days,
            )
        val score =
            filters
                .filterIsInstance<ScoreFilter>()
                .firstOrNull()
                ?.state
                .orEmpty()
                .trim()
        val minimum =
            score.takeIf(String::isNotEmpty)?.let {
                it.toLongOrNull() ?: throw IOException("最低评分请输入整数")
            }
        return browse(page, library, feed, type, query, sort, rating, date, minimum)
    }

    private suspend fun browse(
        page: Int,
        library: Library,
        feed: Feed,
        type: MediaType,
        query: String = "",
        sort: String? = null,
        rating: String? = null,
        date: String? = null,
        minimum: Long? = null,
        primary: Boolean = false,
    ): AnimesPage {
        if (library == Library.COLLECTIONS && date != null) throw IOException("发布日期筛选适用于帖子和图集")
        if (library != Library.POSTS && feed.postsOnly) throw IOException("For You 和关注的内容适用于帖子")
        if (feed.needsAccount && !api.hasWebsiteSession()) throw IOException(SankakuApi.LOGIN_HINT)
        val media = if (library == Library.POSTS) type else MediaType.ALL
        val username = feed.accountTag?.let { api.currentUsername() }
        val tags =
            catalogTags(
                query,
                media,
                sort ?: feed.sort,
                username,
                feed.accountTag,
                rating,
                date.takeIf { library == Library.POSTS },
            )
        val bookDates = date?.split("..")?.let { it.first()..it.last() }
        val kind = if (primary) "feed" else "search"
        val key = "$kind/$library/$feed/$date/$minimum/${api.hasWebsiteSession()}/$tags"
        val listing =
            cursors.load(key, page) { position ->
                val result =
                    when (library) {
                        Library.POSTS -> {
                            api.list(tags, position, feed).map {
                                if (media == MediaType.ALL || it.type == media) ScoredAnime(it.toAnime(), it.score) else null
                            }
                        }
                        Library.BOOKS -> {
                            api.listBooks(tags, position).map {
                                val dateMatches = bookDates == null || it.publishedDate?.let { published -> published in bookDates } == true
                                if (dateMatches) ScoredAnime(it.toAnime(), it.score) else null
                            }
                        }
                        Library.COLLECTIONS -> {
                            api.listCollections(tags, position).map { ScoredAnime(it.toAnime(), it.score) }
                        }
                    }
                val cards = result.items.filter { minimum == null || (it.score != null && it.score >= minimum) }.map(ScoredAnime::anime)
                SankakuApi.Listing(cards, result.next, result.reachedLimit)
            }
        listing.reachedLimit?.let { limit ->
            val subject = if (library == Library.BOOKS) "图集" else "帖子"
            val hint = if (api.hasWebsiteSession()) "请在网页查看账号权限。" else "可在来源设置中登录后刷新。"
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(applicationContext, "$name 当前${subject}浏览上限为 $limit。$hint", Toast.LENGTH_LONG).show()
            }
        }
        return AnimesPage(listing.items, listing.next != null)
    }

    private data class ScoredAnime(
        val anime: SAnime,
        val score: Long?,
    )

    private fun <T> SankakuApi.Listing<T>.map(transform: (T) -> ScoredAnime?): SankakuApi.Listing<ScoredAnime> =
        SankakuApi.Listing(items.mapNotNull(transform), next, reachedLimit)

    override suspend fun getAnimeDetails(anime: SAnime): SAnime = when {
        anime.url.startsWith("/books/") -> {
            api.book(itemId("/books/", anime.url)).toAnime(details = true)
        }
        anime.url.startsWith("/collections/") -> {
            api.collection(itemId("/collections/", anime.url)).toAnime(details = true)
        }
        anime.url.startsWith("/series/") -> {
            val id = itemId("/series/", anime.url)
            val item = api.series(id)
            group(
                "/series/$id",
                item.text("name") ?: item.text("nameJa") ?: "图集系列 #$id",
                "图集系列",
                item.obj("coverPool")?.cover(),
                null,
                details = true,
                description = item.text("descriptionEn") ?: item.text("description") ?: "在推荐中打开系列里的图集",
            )
        }
        else -> {
            api.post(SankakuPost.idFromPath(anime.url)).toAnime(details = true)
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> = when {
        anime.url.startsWith("/books/") -> {
            val book = api.book(itemId("/books/", anime.url))
            book.pages.map { (number, post) ->
                episode(post.path, "第 $number 页 · ${post.type.label}", number, post.preview, post.timeMillis)
            }
        }
        anime.url.startsWith("/collections/") -> {
            val item = api.collection(itemId("/collections/", anime.url))
            item.postIds.mapIndexed { index, id ->
                episode("/posts/$id", item.postTitle(index), index + 1, item.previews[id]?.url)
            }
        }
        anime.url.startsWith("/series/") -> {
            emptyList()
        }
        else -> {
            val type = MediaType.entries.firstOrNull { it.label == anime.genre?.substringBefore(',') }
            val label =
                when (type) {
                    MediaType.IMAGE -> "查看原图"
                    MediaType.VIDEO -> "播放视频"
                    MediaType.GIF -> "查看 GIF"
                    else -> "查看内容"
                }
            listOf(episode(anime.url, label, 1, anime.thumbnail_url))
        }
    }

    override suspend fun fetchRelatedAnimeList(anime: SAnime): List<SAnime> = when {
        anime.url.startsWith("/posts/") -> {
            val tags =
                anime.genre
                    .orEmpty()
                    .split(", ")
                    .drop(1)
            api.related(anime.url, tags).map { it.toAnime() }
        }
        anime.url.startsWith("/books/") -> {
            val related = api.related(anime.url, emptyList())
            if (related.isNotEmpty()) {
                related.map { it.toAnime() }
            } else {
                val pages = api.book(itemId("/books/", anime.url)).pages
                val own = pages.map { it.post.id }.toSet()
                pages
                    .firstOrNull()
                    ?.post
                    ?.let { cover ->
                        api.related(cover.path, cover.tags, own).map { it.toAnime() }
                    }.orEmpty()
            }
        }
        anime.url.startsWith("/collections/") -> {
            val collection = api.collection(itemId("/collections/", anime.url))
            val groups =
                collection.bookIds.map { id -> group("/books/$id", "图集 #$id", "图集", collection.previews[id]?.url, null) } +
                    collection.seriesIds.map { id -> group("/series/$id", "图集系列 #$id", "图集系列", collection.previews[id]?.url, null) }
            groups.ifEmpty {
                collection.postIds
                    .firstOrNull()
                    ?.let { id ->
                        val own = collection.postIds.toSet()
                        val tags = collection.previews[id]?.labels?.tags.orEmpty()
                        api.related("/posts/$id", tags, own).map { it.toAnime() }
                    }.orEmpty()
            }
        }
        anime.url.startsWith("/series/") -> {
            api.series(itemId("/series/", anime.url)).objects("pools").mapNotNull { pool ->
                val id = pool.text("id")?.takeIf(ENTRY_ID::matches) ?: return@mapNotNull null
                if (!pool.visible()) return@mapNotNull null
                group("/books/$id", pool.text("nameEn") ?: pool.text("name") ?: "图集 #$id", "图集", pool.cover(), null)
            }
        }
        else -> {
            emptyList()
        }
    }

    private fun episode(
        path: String,
        label: String,
        number: Int,
        thumbnail: String?,
        time: Long = 0,
    ): SEpisode = SEpisode.create().apply {
        url = path
        name = label
        preview_url = thumbnail
        date_upload = time
        episode_number = number.toFloat()
    }

    private fun group(
        path: String,
        label: String,
        category: String,
        thumbnail: String?,
        creator: String?,
        details: Boolean = false,
        description: String? = null,
    ): SAnime = SAnime.create().apply {
        url = path
        title = label
        genre = category
        thumbnail_url = thumbnail
        author = creator
        status = SAnime.ONGOING
        initialized = details
        this.description = description
    }

    private fun SankakuBook.toAnime(details: Boolean = false): SAnime = group(
        "/books/$id",
        name,
        "图集",
        preview,
        author,
        details,
        if (details) {
            val countLabel = if (pages.size == count) "$count 页" else "当前可打开 ${pages.size} / $count 页"
            listOfNotNull(description, countLabel, score?.let { "评分 $it" }).joinToString("\n")
        } else {
            null
        },
    )

    private fun SankakuCollection.toAnime(details: Boolean = false): SAnime = group(
        "/collections/$id",
        name,
        "集合",
        previews.values.firstNotNullOfOrNull { it.url },
        author,
        details,
        if (details) {
            val summary = "${postIds.size} 个帖子 · ${bookIds.size} 个图集 · ${seriesIds.size} 个系列"
            val related = "图集与系列在推荐中打开".takeIf { bookIds.isNotEmpty() || seriesIds.isNotEmpty() }
            listOfNotNull(description, summary, score?.let { "评分 $it" }, related).joinToString("\n")
        } else {
            null
        },
    )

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
        LibraryFilter(),
        FeedFilter(),
        MediaFilter(defaultMedia()),
        SortFilter(),
        RatingFilter(),
        PeriodFilter(),
        DateFilter(),
        ScoreFilter(),
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_MEDIA,
            default = MediaType.ALL.name,
            title = "默认浏览内容",
            summary = "应用于热门和最新",
            entries = MediaType.entries.map { it.label },
            entryValues = MediaType.entries.map { it.name },
        )
        screen.addPreference(SankakuLogin.preference(screen.context, name, baseUrl, api))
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
                        post.durationSeconds?.let { add("时长 ${formatDuration(it)}") }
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

    private class LibraryFilter : AnimeFilter.Select<String>("浏览范围", Library.entries.map { it.label }.toTypedArray()) {
        val selected: Library get() = Library.entries.getOrNull(state) ?: Library.POSTS
    }

    private class FeedFilter : AnimeFilter.Select<String>("内容入口", Feed.entries.map { it.label }.toTypedArray()) {
        val selected: Feed get() = Feed.entries.getOrNull(state) ?: Feed.EXPLORE
    }

    private class MediaFilter(
        initial: MediaType,
    ) : AnimeFilter.Select<String>(
            "帖子类型",
            MediaType.entries
                .map {
                    it.label
                }.toTypedArray(),
            initial.ordinal,
        ) {
        val selected: MediaType get() = MediaType.entries.getOrNull(state) ?: MediaType.ALL
    }

    private class SortFilter : AnimeFilter.Select<String>("排序", arrayOf("跟随内容入口", "最新发布", "热门", "Top", "最近被收藏", "最近被评分")) {
        val tag: String? get() =
            listOf(
                null,
                "order:date",
                "order:popularity",
                "order:quality",
                "order:recently_favorited",
                "order:recently_voted",
            ).getOrNull(state)
    }

    private class RatingFilter : AnimeFilter.Select<String>("内容分级", arrayOf("站点默认", "Safe (S)", "Questionable (Q)", "Explicit (E)")) {
        val tag: String? get() = listOf(null, "s", "q", "e").getOrNull(state)
    }

    private class PeriodFilter : AnimeFilter.Select<String>("发布日期（帖子／图集）", arrayOf("不限", "今天", "近 7 天", "近 30 天", "近一年")) {
        val days: Int? get() = listOf(null, 1, 7, 30, 365).getOrNull(state)
    }

    private class DateFilter : AnimeFilter.Text("自定义日期（YYYY-MM-DD 或 起始..结束）")

    private class ScoreFilter : AnimeFilter.Text("最低评分")

    companion object {
        private const val PREF_MEDIA = "sankaku_default_media"
    }
}
