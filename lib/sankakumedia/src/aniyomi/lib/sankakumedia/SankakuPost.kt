package aniyomi.lib.sankakumedia

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class MediaType(
    val label: String,
    val queryTag: String?,
) {
    ALL("全部", null),
    IMAGE("图片", "file_type:image"),
    VIDEO("视频", "file_type:video"),
    GIF("GIF", "file_type:gif"),
}

internal data class SankakuPost(
    val id: String,
    val type: MediaType,
    val title: String,
    val author: String?,
    val preview: String?,
    val tags: List<String>,
    val timeMillis: Long,
    val width: Int?,
    val height: Int?,
    val durationSeconds: Double?,
    val requiresLogin: Boolean,
    val restricted: Boolean,
    val score: Long?,
) {
    val path: String get() = "/posts/$id"

    companion object {
        fun idFromPath(path: String): String = itemId("/posts/", path)

        fun parse(data: JsonObject): SankakuPost? {
            val id = data.text("id")?.takeIf(ENTRY_ID::matches) ?: return null
            if (!data.visible()) return null
            val fileType = data.text("file_type").orEmpty().lowercase()
            val type =
                when {
                    fileType.startsWith("video/") -> MediaType.VIDEO
                    fileType == "image/gif" -> MediaType.GIF
                    fileType.startsWith("image/") && fileType != "image/svg+xml" -> MediaType.IMAGE
                    else -> return null
                }
            val labels = PostLabels.parse(data, id)
            val width = data.dimension("width")
            val height = data.dimension("height")
            val duration =
                sequenceOf("video_duration", "duration")
                    .mapNotNull { data.text(it)?.toDoubleOrNull() }
                    .firstOrNull { it.isFinite() && it > 0 }
            val caption =
                labels.caption ?: listOfNotNull(
                    duration?.takeIf { type == MediaType.VIDEO }?.let(::formatDuration),
                    if (width != null && height != null) "${width}×$height" else null,
                ).joinToString(" · ").ifBlank { null }
            val title = labels.original ?: listOfNotNull(caption, "${type.label} #$id").joinToString(" · ")
            val timestamp = data.obj("created_at")?.long("s") ?: data.long("created_at") ?: 0
            return SankakuPost(
                id,
                type,
                title,
                labels.artist,
                mediaUrl(data.text("preview_url")) ?: mediaUrl(data.text("sample_url")),
                labels.tags,
                timestamp.coerceIn(0, Long.MAX_VALUE / 1000) * 1000,
                width,
                height,
                duration,
                data.text("redirect_to_signup") == "true" || data.text("is_restricted_anonymous_upload") == "true",
                data.text("is_premium") == "true",
                data.score(),
            )
        }
    }
}

// Collection previews have labels but no MIME type, and may lack even the thumbnail URL.
internal data class PostLabels(
    val original: String?,
    val caption: String?,
    val artist: String?,
    val tags: List<String>,
) {
    companion object {
        private val ignored = setOf("null", "original", "anonymous", "unknown", "highres", "absurdres", "tagme")

        private fun key(text: String) = text.trim().lowercase().replace(' ', '_')

        private fun useful(text: String): Boolean {
            val tag = key(text)
            return tag.isNotBlank() && tag !in ignored && !tag.endsWith("_request") && !tag.startsWith("unknown_")
        }

        private fun tagName(tag: JsonObject) = tag.text("tagName") ?: tag.text("name_en") ?: tag.text("name") ?: tag.text("name_ja")

        fun parse(data: JsonObject, id: String): PostLabels {
            val original =
                sequenceOf("title", "title_zh", "title_en", "title_ja", "name")
                    .mapNotNull { data.text(it)?.trim() }
                    .firstOrNull { value ->
                        value != id && value != "#$id" && MediaType.entries.none { value == "${it.label} #$id" }
                    }
            val tags = data.objects("tags")

            fun label(kind: Long) = tags.firstNotNullOfOrNull { tag ->
                if (tag.long("type") == kind) tagName(tag)?.takeIf(::useful) else null
            }

            val artist = label(1)
            val subject = label(4)
            val work = label(3)
            // Some responses contain only a flat tag list. Avoid copying hundreds of tags per card.
            val keywords =
                sequenceOf("tag_names", "tags")
                    .flatMap { (data[it] as? JsonArray).orEmpty().asSequence() }
                    .mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content?.trim() }
                    .filter(::useful)
            val names =
                (listOfNotNull(artist, subject, work).asSequence() + tags.asSequence().mapNotNull(::tagName) + keywords)
                    .filter(::useful)
                    .distinctBy(::key)
                    .take(20)
                    .toList()
            val description =
                listOfNotNull(subject, work, artist)
                    .ifEmpty { (listOfNotNull(label(0)) + keywords.take(2) + names).distinctBy(::key).take(2) }
                    .distinctBy(::key)
                    .joinToString(" · ") { it.replace('_', ' ') }
            val uploader =
                data.obj("author")
                    ?.let { it.text("display_name") ?: it.text("name") }
                    ?.takeIf { data.text("is_anonymous") !in listOf("true", "1") && useful(it) }
            return PostLabels(original, original ?: description.ifBlank { uploader?.let { "投稿 · $it" } }, artist, names)
        }
    }
}

private fun JsonObject.dimension(key: String) = long(key)?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()

internal fun formatDuration(duration: Double): String {
    if (duration < 1) return "不足 1 秒"
    val seconds = duration.toInt()
    fun two(n: Int) = n.toString().padStart(2, '0')
    val minutes = if (seconds < 3600) (seconds / 60).toString() else "${seconds / 3600}:${two(seconds / 60 % 60)}"
    return "$minutes:${two(seconds % 60)}"
}

internal fun mediaUrl(raw: String?): String? {
    if (raw == null) return null
    val url = (if (raw.startsWith("//")) "https:$raw" else raw).toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    val trusted = listOf("sankakucomplex.com", "idolcomplex.com", "sankaku.app")
    return url.takeIf { target -> trusted.any { target.host == it || target.host.endsWith(".$it") } }?.toString()
}
