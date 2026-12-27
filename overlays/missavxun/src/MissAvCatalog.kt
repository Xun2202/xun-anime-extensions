// Derived from Yūzōnō MissAV 16.35 (Apache-2.0). Xun changes: raw JSON requests,
// code normalization, explicit failures, query-scoped paging and deduplication.
package eu.kanade.tachiyomi.animeextension.all.missavxun

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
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
    private val fc2 = Regex("""FC2[-‐‑–—_\s]*(?:PPV[-‐‑–—_\s]*)?(\d{4,9})""", RegexOption.IGNORE_CASE)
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
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
        fc2.matchEntire(normalized)?.let { return "FC2-PPV-${it.groupValues[1]}" }
        val match = code.matchEntire(normalized) ?: return text
        val (prefix, number, suffix) = match.destructured
        return "${prefix.uppercase()}-$number${suffix.uppercase()}"
    }
}

private class InvalidPageRequest(status: Int) : IOException("MissAV 请求失败（HTTP $status），请重试")

internal fun checkStatus(status: Int, challenge: Boolean = false) {
    when {
        challenge || status == 403 -> throw IOException("MissAV 要求验证或拒绝了请求，请在 WebView 打开来源确认后重试（HTTP $status）")
        status == 429 -> throw IOException("MissAV 请求过于频繁，请稍后重试（HTTP 429）")
        status in listOf(400, 404, 410, 422) -> throw InvalidPageRequest(status)
        status !in 200..299 -> throw IOException("MissAV 请求失败（HTTP $status），请重试")
    }
}

@Serializable
private class SearchResponse(
    val recommId: String? = null,
    val numberNextRecommsCalls: Int? = null,
    val recomms: JsonArray,
)

@Serializable
private class Suggestion(val id: String, val values: Metadata? = null) {
    fun entry(): Entry? {
        if (id.isBlank() || id == "." || id == ".." || id.any { it in "/?#\\" }) return null
        val code = MissAvCovers.baseCode(id).uppercase()
        val title = values?.title.orEmpty().trim()
        val label = when {
            title.isEmpty() -> code
            title.startsWith(code, ignoreCase = true) -> title
            else -> "$code $title"
        }
        val prefix = values?.dm?.takeIf { it > 0 }?.let { "/dm$it" }.orEmpty()
        return Entry("$prefix/en/$id", label, MissAvCovers.thumbnail(id))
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
        var state = Position()
    }

    private class Position {
        val seen = mutableSetOf<String>()
        var page = 0
        var result = Listing(emptyList(), false)
        var next: String? = null
        var calls: Int? = null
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

    private suspend fun request(query: String, next: String?, count: Int): SearchResponse {
        val raw = if (next == null) MissAvApi.searchData(query) else MissAvApi.recommData
        val payload = if (count == MissAvApi.RESULT_COUNT) {
            raw
        } else {
            val params = json.parseToJsonElement(raw).jsonObject
            JsonObject(params + ("count" to JsonPrimitive(count))).toString()
        }
        val url = if (next == null) MissAvApi.searchURL(uuid()) else MissAvApi.recommURL(next)
        return post(url, payload)
    }

    // Isolate bad rows and partial failures in the two recommendation groups.
    // Keep null slots during recovery so a malformed row cannot shift a page boundary.
    private fun JsonArray.entries(): List<Entry?> = map { row ->
        try {
            json.decodeFromJsonElement<Suggestion>(row).entry()
        } catch (_: SerializationException) {
            null
        }
    }

    private fun Position.accept(response: SearchResponse, pages: Int, recovering: Set<String>? = null) {
        val size = MissAvApi.RESULT_COUNT
        val entries = response.recomms.entries()
        if (entries.isNotEmpty() && entries.all { it == null }) throw IOException("MissAV 搜索结果格式异常")
        val items = mutableListOf<Entry>()
        val before = seen.size
        entries.forEachIndexed { index, item ->
            if (item == null) return@forEachIndexed
            val id = item.url.substringAfterLast('/')
            if (!seen.add(id)) return@forEachIndexed
            val wanted = if (recovering == null) index >= (pages - 1) * size else id !in recovering
            if (wanted) items.add(item)
        }
        next = response.recommId?.takeIf {
            it.isNotBlank() && seen.size > before && entries.size >= pages * size
        }
        calls = response.numberNextRecommsCalls
        page += pages
        result = Listing(items, next != null)
    }

    // The service has a mutable next-page cursor, not a numeric offset. Rebuild
    // up to the requested page in small batches, without emitting earlier pages.
    private suspend fun restore(query: String, page: Int, known: Set<String>?): Position {
        val fresh = Position()
        // Rankings can change while the cursor is expired. When we still have
        // the previous IDs, keep unseen rows even if they moved above the cut.
        val unseen = mutableListOf<Entry>()
        while (fresh.page < page) {
            val pages = minOf(5, page - fresh.page)
            fresh.accept(request(query, fresh.next, pages * MissAvApi.RESULT_COUNT), pages, known)
            if (known != null) unseen.addAll(fresh.result.items)
            if (fresh.next == null) break
        }
        if (known != null) {
            fresh.seen.addAll(known)
            fresh.result = Listing(unseen, fresh.next != null)
        } else if (fresh.page < page) {
            fresh.result = Listing(emptyList(), false)
        }
        fresh.page = page
        return fresh
    }

    suspend fun search(input: String, page: Int): Listing {
        val query = SearchText.normalize(input)
        require(query.isNotBlank() && page > 0)
        val cursor = synchronized(sessions) { sessions.getOrPut(query) { Cursor() } }
        return cursor.lock.withLock {
            val state = cursor.state
            if (page > 1 && page == state.page) return@withLock state.result
            if (page > 1 && page == state.page + 1) {
                val id = state.next ?: return@withLock Listing(emptyList(), false)
                val response = try {
                    request(query, id, MissAvApi.RESULT_COUNT)
                } catch (_: InvalidPageRequest) {
                    null
                }
                // If an earlier request reached the server but its response was
                // lost, retrying the same cursor can silently skip a whole page.
                val previous = state.calls
                val current = response?.numberNextRecommsCalls
                if (response != null && (previous == null || current == null || current <= previous + 1)) {
                    state.accept(response, 1)
                    return@withLock state.result
                }
            }
            val known = state.seen.takeIf { page > 1 && page == state.page + 1 }
            val fresh = restore(query, page, known)
            cursor.state = fresh
            fresh.result
        }
    }

    suspend fun related(path: String): List<Entry> {
        val id = path.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
        if (id.isBlank()) return emptyList()
        val groups = post<JsonArray>(MissAvApi.relatedURL(), MissAvApi.relatedData(uuid(), id))
        val pages = groups.mapNotNull { group ->
            val response = (group as? JsonObject)?.get("json") as? JsonObject
            response?.get("recomms") as? JsonArray
        }
        if (groups.isNotEmpty() && pages.isEmpty()) throw IOException("MissAV 推荐请求失败")
        val items = pages.flatMap { it.entries().filterNotNull() }
        if (items.isEmpty() && pages.any { it.isNotEmpty() }) throw IOException("MissAV 推荐结果格式异常")
        return items.filterNot { it.url.substringAfterLast('/') == id }.distinctBy { it.url.substringAfterLast('/') }
    }
}
