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

        private fun usefulTag(name: String): Boolean {
            val tag = name.lowercase().replace(' ', '_')
            return tag.isNotBlank() && tag != "null" && !tag.endsWith("_request") &&
                !tag.startsWith("unknown_") && tag !in setOf("original", "anonymous", "highres", "absurdres", "tagme")
        }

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
            val tags = (data["tags"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

            fun tagName(tag: JsonObject) = tag.text("tagName") ?: tag.text("name_en") ?: tag.text("name") ?: tag.text("name_ja")

            fun label(kind: Long) = tags.firstNotNullOfOrNull { tag ->
                if (tag.long("type") == kind) tagName(tag)?.takeIf(::usefulTag) else null
            }
            val artist = label(1)
            val subject = label(4)
            val work = label(3)
            val names = (listOfNotNull(artist, subject, work) + tags.mapNotNull(::tagName)).distinct()
            val general = data["tag_names"] as? JsonArray
            val keywords = general.orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }.filter(::usefulTag)
            val uploader =
                data
                    .obj("author")
                    ?.let { it.text("display_name") ?: it.text("name") }
                    ?.takeUnless { data.text("is_anonymous") == "true" }
            val description =
                listOfNotNull(subject, work, artist)
                    .ifEmpty {
                        listOfNotNull(label(0)) + keywords.take(2)
                    }.distinct()
                    .take(3)
                    .joinToString(" · ") { it.replace('_', ' ') }
                    .ifBlank { uploader?.let { "投稿 · $it" }.orEmpty() }
            val title =
                data.text("title") ?: data.text("title_en") ?: data.text("title_ja")
                    ?: listOf(description, "${type.label} #$id").filter(String::isNotBlank).joinToString(" · ")
            val timestamp = data.obj("created_at")?.long("s") ?: data.long("created_at") ?: 0
            return SankakuPost(
                id,
                type,
                title,
                artist,
                mediaUrl(data.text("preview_url")) ?: mediaUrl(data.text("sample_url")),
                names,
                timestamp.coerceIn(0, Long.MAX_VALUE / 1000) * 1000,
                data.long("width")?.toInt()?.takeIf { it > 0 },
                data.long("height")?.toInt()?.takeIf { it > 0 },
                data.text("video_duration")?.toDoubleOrNull(),
                data.text("redirect_to_signup") == "true" || data.text("is_restricted_anonymous_upload") == "true",
                data.text("is_premium") == "true",
                data.score(),
            )
        }
    }
}

internal fun mediaUrl(raw: String?): String? {
    if (raw == null) return null
    val url = (if (raw.startsWith("//")) "https:$raw" else raw).toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    val trusted = listOf("sankakucomplex.com", "idolcomplex.com", "sankaku.app")
    return url.takeIf { target -> trusted.any { target.host == it || target.host.endsWith(".$it") } }?.toString()
}
