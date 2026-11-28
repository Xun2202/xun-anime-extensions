package aniyomi.lib.sankakumedia

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
) {
    val path: String get() = "/posts/$id"

    companion object {
        private val ID = Regex("[A-Za-z0-9_-]{1,64}")

        fun idFromPath(path: String): String = path.removePrefix("/posts/").also {
            require(path.startsWith("/posts/") && ID.matches(it)) { "无法识别帖子地址" }
        }

        fun parse(data: JsonObject): SankakuPost? {
            val id = data.text("id")?.takeIf(ID::matches) ?: return null
            if (data.text("status") in setOf("deleted", "blocked", "banned")) return null
            val fileType = data.text("file_type").orEmpty().lowercase()
            val type =
                when {
                    fileType.startsWith("video/") -> MediaType.VIDEO
                    fileType == "image/gif" -> MediaType.GIF
                    fileType.startsWith("image/") && fileType != "image/svg+xml" -> MediaType.IMAGE
                    else -> return null
                }
            val tags = (data["tags"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

            fun tagName(tag: JsonObject) = tag.text("name_en") ?: tag.text("name") ?: tag.text("name_ja")
            val names = tags.mapNotNull(::tagName).distinct()
            val artist = tags.firstOrNull { it.long("type") == 1L }?.let(::tagName)
            val subject = tags.firstNotNullOfOrNull { tag -> tagName(tag).takeIf { tag.long("type") == 4L } }
            val title = data.text("title") ?: subject?.replace('_', ' ')?.let { "$it · #$id" } ?: "${type.label} #$id"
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
