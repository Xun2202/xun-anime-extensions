package aniyomi.lib.sankakumedia

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal enum class Library(
    val label: String,
) {
    POSTS("帖子"),
    BOOKS("图集（Books）"),
    COLLECTIONS("集合（Collections）"),
}

internal enum class Feed(
    val label: String,
    val sort: String? = null,
    val accountTag: String? = null,
) {
    EXPLORE("Explore"),
    FOR_YOU("For You"),
    FOLLOWING("关注的内容"),
    FAVORITES("我的收藏", accountTag = "fav"),
    POPULAR("Popular", "order:popularity"),
    TOP("Top", "order:quality"),
    MY_UPLOADS("我发布的", accountTag = "user"),
    ;

    val needsAccount: Boolean get() = accountTag != null || this == FOLLOWING
    val postsOnly: Boolean get() = this == FOR_YOU || this == FOLLOWING
}

internal data class SitePage(
    val number: Int = 1,
    val cursor: String? = null,
    val afterEmptyPage: Boolean = false,
    val count: Int = 0,
    val limit: Int? = null,
    val previous: List<String> = emptyList(),
    val recent: List<String> = emptyList(),
)

internal fun catalogTags(
    query: String,
    type: MediaType,
    sort: String?,
    username: String?,
    accountTag: String? = "fav",
    rating: String? = null,
    date: String? = null,
): String {
    val replacements = LinkedHashMap<String, String>()

    fun add(token: String?) {
        if (token != null) replacements[token.substringBefore(':')] = token
    }
    add(type.queryTag)
    add(sort)
    add(rating?.let { "rating:$it" })
    add(date?.let { "date:$it" })
    if (username != null && accountTag != null) add("$accountTag:$username")
    return buildList {
        addAll(
            query.trim().split(WHITESPACE).filter {
                val tag = it.substringBefore(':').removePrefix("-").lowercase(Locale.ROOT)
                it.isNotEmpty() && replacements.keys.none { key -> key.equals(tag, ignoreCase = true) } &&
                    !(username != null && accountTag == "fav" && tag == "favoritedby")
            },
        )
        addAll(replacements.values)
    }.joinToString(" ")
}

internal fun dateSelection(
    input: String,
    days: Int?,
    nowMillis: Long = System.currentTimeMillis(),
): String? {
    val format =
        SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
            isLenient = false
            timeZone = TimeZone.getDefault()
        }
    if (input.isNotBlank()) {
        val parts = input.trim().split("..")
        if (parts.size !in 1..2 || parts.any { !DATE.matches(it) || runCatching { format.parse(it) }.getOrNull() == null } ||
            parts.first() > parts.last()
        ) {
            throw IOException("日期格式为 YYYY-MM-DD 或 YYYY-MM-DD..YYYY-MM-DD")
        }
        return parts.joinToString("..")
    }
    if (days == null) return null
    val end = format.format(Date(nowMillis))
    if (days == 1) return end
    val start =
        Calendar.getInstance(format.timeZone).apply {
            timeInMillis = nowMillis
            add(Calendar.DAY_OF_MONTH, 1 - days)
        }
    return "${format.format(start.time)}..$end"
}

private val WHITESPACE = Regex("\\s+")
private val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")

internal class SankakuCursors {
    private class History {
        val lock = Mutex()
        private val positions = linkedMapOf<Int, SitePage>()

        @Synchronized
        fun get(page: Int) = positions[page] ?: SitePage().takeIf { page == 1 }

        @Synchronized
        fun nearest(page: Int): Pair<Int, SitePage> {
            val previous = positions.entries.filter { it.key <= page }.maxByOrNull { it.key }
            return previous?.toPair() ?: (1 to SitePage())
        }

        @Synchronized
        fun skipEmpty(page: Int, next: SitePage) {
            positions[page] = next
        }

        @Synchronized
        fun update(page: Int, next: SitePage?) {
            // Refreshing an earlier page invalidates all its old successors.
            if (page == 1) positions.clear() else positions.keys.removeAll { it > page }
            if (next != null) positions[page + 1] = next
            if (positions.size > 64) positions.remove(positions.keys.first())
        }
    }

    private val queries = LinkedHashMap<String, History>(8, 0.75f, true)

    @Synchronized
    private fun history(query: String): History {
        val history = queries.getOrPut(query) { History() }
        if (queries.size > 10) {
            val idle = queries.filterValues { it !== history && !it.lock.isLocked }.keys
            val oldest = idle.firstOrNull { !it.startsWith("feed/") } ?: idle.firstOrNull()
            oldest?.let { queries.remove(it) }
        }
        return history
    }

    // Anikku can restore a page after the in-memory cursor has been evicted. Only
    // non-empty responses count as app pages. Keep the actual site cursor and
    // browsing limit even when recovery spans multiple bounded retry attempts.
    suspend fun <T> load(
        query: String,
        page: Int,
        fetch: suspend (SitePage) -> SankakuApi.Listing<T>,
    ): SankakuApi.Listing<T> {
        require(page >= 1)
        val history = history(query)
        return history.lock.withLock {
            var (current, position) = history.nearest(page)
            val recovering = current < page
            repeat(5) {
                currentCoroutineContext().ensureActive()
                val result = fetch(position)
                currentCoroutineContext().ensureActive()
                val next = result.next
                if (result.items.isNotEmpty() || next == null) {
                    history.update(current, next)
                    if (current == page) return@withLock result
                    if (next == null) return@withLock result.copy(items = emptyList())
                    current++
                } else {
                    history.skipEmpty(current, next)
                }
                position = next
            }
            if (recovering) {
                throw IOException("正在恢复翻页位置，点重试可继续。")
            }
            throw IOException("这一段暂无符合条件的内容，点重试可从下一段继续。")
        }
    }

    fun get(
        query: String,
        page: Int,
    ): SitePage? = history(query).get(page)

    fun update(
        query: String,
        page: Int,
        next: SitePage?,
    ) = history(query).update(page, next)
}

internal data class MediaVariant(
    val url: String,
    val title: String,
    val original: Boolean = false,
)

internal fun variants(
    post: SankakuPost,
    files: SankakuApi.Media,
): List<MediaVariant> {
    val image = post.type != MediaType.VIDEO
    val originalTitle = if (image) "原图" else post.height?.let { "原始 · ${it}p" } ?: "原始视频"
    return listOfNotNull(
        files.original?.let { MediaVariant(it, originalTitle, original = true) },
        files.sample?.let { MediaVariant(it, if (image) "预览图" else "预览画质") },
        files.fallback?.let { MediaVariant(it, if (image) "备用图" else "备用视频") },
    ).distinctBy { it.url }
}
