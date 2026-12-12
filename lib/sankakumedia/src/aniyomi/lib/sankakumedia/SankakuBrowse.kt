package aniyomi.lib.sankakumedia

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
    private val queries = LinkedHashMap<String, MutableMap<Int, SitePage>>(8, 0.75f, true)

    @Synchronized
    fun get(
        query: String,
        page: Int,
    ): SitePage? = if (page == 1) SitePage() else queries[query]?.get(page)

    @Synchronized
    fun update(
        query: String,
        page: Int,
        next: SitePage?,
    ) {
        if (page == 1) queries.remove(query)
        val cursors = queries.getOrPut(query) { linkedMapOf() }
        if (next == null) cursors.remove(page + 1) else cursors[page + 1] = next
        if (cursors.size > 64) cursors.remove(cursors.keys.first())
        if (queries.size > 8) queries.remove(queries.keys.first())
    }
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
