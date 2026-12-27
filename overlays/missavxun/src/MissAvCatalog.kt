// Derived from Yūzōnō MissAV 16.35 (Apache-2.0). Xun changes: raw JSON requests,
// code normalization, explicit failures, query-scoped paging and deduplication.
package eu.kanade.tachiyomi.animeextension.all.missavxun

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.text.Normalizer

internal data class Entry(val url: String, val title: String, val cover: String?)
internal data class Listing(val items: List<Entry>, val hasNext: Boolean)

internal object SearchText {
    // Restrict normalization to an entire catalogue number. Preserve names, C++,
    // percent signs and the spelling of multi-word searches.
    private val code = Regex("""([A-Za-z]{2,12})[-‐‑–—_\s]*(\d{2,7})([A-Za-z]?)""")
    private val hosts = setOf("missav.live", "missav.ai", "missav.ws")
    private val detail = Regex("""/(?:dm\d+/)?[a-z]{2}(?:-[a-z]{2})?/([\w.-]+)/?""", RegexOption.IGNORE_CASE)

    fun normalize(input: String): String {
        val text = input.trim()
        val url = text.toHttpUrlOrNull()
        if (url != null) {
            if (url.host.removePrefix("www.") !in hosts) throw IOException("请输入关键词、番号或 MissAV 作品链接")
            return detail.matchEntire(url.encodedPath)?.groupValues?.get(1)
                ?: throw IOException("请粘贴 MissAV 作品详情链接")
        }
        val match = code.matchEntire(Normalizer.normalize(text, Normalizer.Form.NFKC)) ?: return text
        val (prefix, number, suffix) = match.destructured
        return "${prefix.uppercase()}-$number${suffix.uppercase()}"
    }
}

internal fun checkStatus(status: Int, challenge: Boolean = false) {
    when {
        challenge || status == 403 -> throw IOException("MissAV 要求验证或拒绝了请求，请在 WebView 打开来源确认后重试（HTTP $status）")
        status == 429 -> throw IOException("MissAV 请求过于频繁，请稍后重试（HTTP 429）")
        status !in 200..299 -> throw IOException("MissAV 请求失败（HTTP $status），请重试")
    }
}

@Serializable
private class SearchResponse(
    val recommId: String? = null,
    val recomms: List<Suggestion>,
)

@Serializable
private class RelatedResponse(val json: SearchResponse? = null)

@Serializable
private class Suggestion(val id: String, val values: Metadata? = null) {
    fun entry(): Entry? {
        if (id.isBlank() || id == "." || id == ".." || id.any { it in "/?#\\" }) return null
        val base = id.lowercase().removeSuffix("-uncensored-leak")
            .removeSuffix("-chinese-subtitle").removeSuffix("-english-subtitle")
        val code = base.uppercase()
        val title = values?.title.orEmpty().trim()
        val label = when {
            title.isEmpty() -> code
            title.startsWith(code, ignoreCase = true) -> title
            else -> "$code $title"
        }
        val prefix = values?.dm?.takeIf { it > 0 }?.let { "/dm$it" }.orEmpty()
        return Entry("$prefix/en/$id", label, "https://fourhoi.com/$base/cover-t.jpg")
    }
}

@Serializable
private class Metadata(
    val dm: Int? = null,
    @SerialName("title_en") val title: String? = null,
)

internal class MissAvCatalog(
    private val uuid: () -> String,
    private val headers: () -> Headers,
    private val json: Json,
    private val execute: suspend (Request) -> String,
) {
    private class Cursor {
        val lock = Mutex()
        val seen = mutableSetOf<String>()
        var lastPage = 0
        var lastResult: Listing? = null
        var next: String? = null
    }

    private val sessions = object : LinkedHashMap<String, Cursor>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cursor>) = size > 8
    }

    // MissAvApi supplies complete JSON documents, including the batch and next-page bodies.
    private suspend inline fun <reified T> post(url: String, payload: String): T {
        val request = Request.Builder().url(url).headers(headers())
            .post(payload.toRequestBody("application/json".toMediaType())).build()
        val body = execute(request)
        return try {
            json.decodeFromString<T>(body)
        } catch (_: SerializationException) {
            throw IOException("MissAV 返回的数据格式异常，请稍后重试")
        }
    }

    suspend fun search(input: String, page: Int): Listing {
        val query = SearchText.normalize(input)
        require(query.isNotBlank() && page > 0)
        val cursor = synchronized(sessions) {
            if (page == 1) Cursor().also { sessions[query] = it } else sessions[query]
        } ?: throw IOException("搜索已过期，请刷新第一页")
        return cursor.lock.withLock {
            if (page == cursor.lastPage) return@withLock checkNotNull(cursor.lastResult)
            if (page != cursor.lastPage + 1) throw IOException("搜索页码不连续，请刷新第一页")
            val response: SearchResponse = if (page == 1) {
                post(MissAvApi.searchURL(uuid()), MissAvApi.searchData(query))
            } else {
                val id = cursor.next ?: return@withLock Listing(emptyList(), false)
                post(MissAvApi.recommURL(id), MissAvApi.recommData)
            }
            val entries = response.recomms.mapNotNull { it.entry() }
            if (response.recomms.isNotEmpty() && entries.isEmpty()) throw IOException("MissAV 搜索结果格式异常")
            val items = entries.filter { cursor.seen.add(it.url.substringAfterLast('/')) }
            val next = response.recommId?.takeIf {
                it.isNotBlank() && items.isNotEmpty() && response.recomms.size >= MissAvApi.RESULT_COUNT
            }
            Listing(items, next != null).also {
                cursor.next = next
                cursor.lastPage = page
                cursor.lastResult = it
            }
        }
    }

    suspend fun related(path: String): List<Entry> {
        val id = path.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
        if (id.isBlank()) return emptyList()
        val groups = post<List<RelatedResponse>>(MissAvApi.relatedURL(), MissAvApi.relatedData(uuid(), id))
        if (groups.isNotEmpty() && groups.none { it.json != null }) throw IOException("MissAV 推荐请求失败")
        return groups.flatMap { it.json?.recomms.orEmpty() }.filterNot { it.id == id }
            .distinctBy { it.id }.mapNotNull { it.entry() }
    }
}
