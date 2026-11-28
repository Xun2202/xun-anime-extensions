package aniyomi.lib.sankakumedia

internal fun catalogTags(
    query: String,
    type: MediaType,
    sort: String?,
    username: String?,
): String {
    val input = query.trim().split(WHITESPACE).filter(String::isNotEmpty)
    return buildList {
        addAll(
            input.filterNot {
                (type != MediaType.ALL && it.startsWith("file_type:", ignoreCase = true)) ||
                    (sort != null && it.startsWith("order:", ignoreCase = true)) ||
                    (username != null && (it.startsWith("fav:", ignoreCase = true) || it.startsWith("favoritedBy:", ignoreCase = true)))
            },
        )
        type.queryTag?.let(::add)
        sort?.let(::add)
        username?.let { add("fav:$it") }
    }.joinToString(" ")
}

private val WHITESPACE = Regex("\\s+")

internal class SankakuCursors {
    private val queries = LinkedHashMap<String, MutableMap<Int, String>>(8, 0.75f, true)

    @Synchronized
    fun get(
        query: String,
        page: Int,
    ): String? = queries[query]?.get(page)

    @Synchronized
    fun update(
        query: String,
        page: Int,
        next: String?,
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
