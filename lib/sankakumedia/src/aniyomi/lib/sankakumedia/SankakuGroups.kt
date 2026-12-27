package aniyomi.lib.sankakumedia

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class SankakuBook(
    val id: String,
    val name: String,
    val description: String?,
    val author: String?,
    val preview: String?,
    val count: Int,
    val publishedDate: String?,
    val score: Long?,
    val pages: List<Page>,
) {
    data class Page(
        val number: Int,
        val post: SankakuPost,
    )

    companion object {
        fun parse(data: JsonObject): SankakuBook? {
            val id = data.text("id")?.takeIf(ENTRY_ID::matches) ?: return null
            if (!data.visible()) return null
            val pages =
                data
                    .objects("posts")
                    .mapIndexedNotNull { index, item ->
                        val post = SankakuPost.parse(item) ?: return@mapIndexedNotNull null
                        val number =
                            item
                                .long("sequence")
                                ?.takeIf { it in 0..Int.MAX_VALUE - 1L }
                                ?.toInt()
                                ?.plus(1) ?: index + 1
                        Page(number, post)
                    }.sortedBy(Page::number)
                    .distinctBy { it.post.id }
            return SankakuBook(
                id = id,
                name = data.text("name_en") ?: data.text("name") ?: data.text("name_ja") ?: "图集 #$id",
                description = data.text("description_en") ?: data.text("description"),
                author = data.obj("author")?.text("name"),
                preview = data.cover(),
                count = (data.long("post_count") ?: data.long("pages_count"))?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: pages.size,
                publishedDate = data.text("created_at")?.take(10),
                score = data.score(),
                pages = pages,
            )
        }
    }
}

internal data class SankakuCollection(
    val id: String,
    val name: String,
    val description: String?,
    val author: String?,
    val accessible: Boolean,
    val score: Long?,
    val previews: Map<String, Preview>,
    val postIds: List<String>,
    val bookIds: List<String>,
    val seriesIds: List<String>,
) {
    data class Preview(
        val url: String?,
        val labels: PostLabels,
    )

    fun postTitle(index: Int): String {
        val id = postIds[index]
        return listOfNotNull("帖子 ${index + 1}", previews[id]?.labels?.caption, "#$id").joinToString(" · ")
    }

    companion object {
        fun parse(data: JsonObject): SankakuCollection? {
            val id = data.text("id")?.takeIf(ENTRY_ID::matches) ?: return null
            if (!data.visible()) return null
            val accessible = data.text("is_accessible") != "false"
            return SankakuCollection(
                id = id,
                name = data.text("name") ?: "集合 #$id",
                description = data.text("description"),
                author = data.obj("author")?.text("name"),
                accessible = accessible,
                score = data.score(),
                previews =
                    data
                        .objects("previews")
                        .mapNotNull { preview ->
                            if (!accessible || !preview.visible()) return@mapNotNull null
                            val key = preview.text("id")?.takeIf(ENTRY_ID::matches) ?: return@mapNotNull null
                            key to Preview(preview.cover(), PostLabels.parse(preview, key))
                        }.toMap(),
                postIds = if (accessible) data.ids("post_ids") else emptyList(),
                bookIds = if (accessible) data.ids("pool_ids") else emptyList(),
                seriesIds = if (accessible) data.ids("series_ids") else emptyList(),
            )
        }
    }
}

internal fun JsonObject.objects(key: String): List<JsonObject> = (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

internal fun JsonObject.score(): Long? = long("total_score") ?: long("score")

internal fun JsonObject.visible(): Boolean = text("status") !in setOf("deleted", "blocked", "banned") && text("isBlacklisted") != "true"

private fun JsonObject.ids(key: String): List<String> = (this[key] as? JsonArray)
    .orEmpty()
    .mapNotNull {
        (it as? JsonPrimitive)?.content?.takeIf(ENTRY_ID::matches)
    }.distinct()

internal fun JsonObject.cover(): String? = sequenceOf(
    text("preview_url"),
    text("sample_url"),
    obj("cover_post")?.text("preview_url"),
    obj("coverPost")?.text("previewUrl"),
).mapNotNull(::mediaUrl).firstOrNull()

internal val ENTRY_ID = Regex("[A-Za-z0-9_-]{1,64}")

internal fun itemId(
    prefix: String,
    path: String,
): String = path.removePrefix(prefix).also {
    require(path.startsWith(prefix) && ENTRY_ID.matches(it)) { "无法识别来源条目地址" }
}
