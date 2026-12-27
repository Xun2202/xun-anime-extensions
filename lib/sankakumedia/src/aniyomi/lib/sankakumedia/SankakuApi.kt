package aniyomi.lib.sankakumedia

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.decodeBase64
import java.io.IOException

/** The two web apps use distinct API and first-party cookie origins. */
internal class SankakuApi(
    private val site: HttpUrl,
    private val api: HttpUrl,
    private val cookies: CookieJar,
    private val client: OkHttpClient,
    private val execute: suspend (OkHttpClient, Request) -> ApiResponse,
    private val now: () -> Long = System::currentTimeMillis,
    private val loginOrigin: HttpUrl? = null,
    private val loginClientId: String? = null,
) {
    data class ApiResponse(
        val code: Int,
        val body: String,
        val headers: Headers = Headers.Builder().build(),
    )

    data class Listing<T>(
        val items: List<T>,
        val next: SitePage?,
        val reachedLimit: Int? = null,
    )

    data class Media(
        val original: String?,
        val sample: String?,
        val fallback: String?,
    )

    private data class Session(
        val access: String?,
        val refresh: String?,
    )

    private val refreshLock = Mutex()

    fun hasWebsiteSession(): Boolean = session().let { it.access != null || it.refresh != null }

    suspend fun signIn(
        login: String,
        password: String,
    ): String = refreshLock.withLock {
        val origin = checkNotNull(loginOrigin)
        val clientId = checkNotNull(loginClientId)
        val passwordBody =
            buildJsonObject {
                put("login", login)
                put("password", password)
                put("mfaParams", buildJsonObject {})
            }.toString().toRequestBody(JSON_TYPE)
        val authUrl = origin.newBuilder().addPathSegments("auth/token").build()
        // The identity service and the catalogue speak different protocols. Do not
        // attach API version headers, site tokens, or existing session cookies here.
        val identityRequest =
            Request
                .Builder()
                .url(authUrl)
                .header("Platform", "web-app")
                .header("Accept", "application/json, text/plain, */*")
                .header("Origin", site.toString().removeSuffix("/"))
                .header("Referer", site.toString())
                .post(passwordBody)
                .build()
        val before = session()
        val identity = execute(client, identityRequest).loginResult("账号验证")
        val ticket =
            identity.text("access_token")?.takeIf(TOKEN::matches)
                ?: throw LoginFailure("账号验证未完成，请在内置网页完成额外验证。")
        val exchangeBody =
            buildJsonObject {
                put("access_token", ticket)
                put("client_id", clientId)
                put("url", site.toString().removeSuffix("/"))
            }.toString().toRequestBody(JSON_TYPE)
        val exchangeUrl = url("sso", "token-exchange").newBuilder().addQueryParameter("lang", "en").build()
        val exchange = execute(client, request(exchangeUrl, null).post(exchangeBody).build()).loginResult("站点授权")
        val access = exchange.text("access_token")?.takeIf(TOKEN::matches) ?: throw LoginFailure(LOGIN_VIA_WEB)
        val refresh = exchange.text("refresh_token")?.takeIf(TOKEN::matches)
        val username =
            exchange.obj("current_user")?.text("name") ?: run {
                val profile = execute(client, request(url("users", "me"), access).build()).loginResult("账号确认")
                profile.text("name") ?: throw LoginFailure(LOGIN_VIA_WEB)
            }
        currentCoroutineContext().ensureActive()
        if (session() != before) throw LoginFailure("网页登录状态已更新，请返回来源刷新。")
        saveSession(access, refresh, exchange.long("access_token_ttl") ?: 3600L, exchange.long("refresh_token_ttl") ?: 604800L)
        if (session().access != access) throw LoginFailure("无法保存站点会话，请使用内置网页登录。")
        username
    }

    private fun ApiResponse.loginResult(stage: String): JsonObject {
        if (code == 429) throw LoginFailure("登录请求较频繁，请稍后再试。")
        val result = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val data = result?.obj("data") ?: result
        if (code !in 200..299 || data == null || result?.text("success") == "false" || data.text("success") == "false") {
            val reason =
                when {
                    code == 403 -> "站点需要网页验证"
                    code == 401 || code == 404 -> "请确认账号和密码，或完成额外验证"
                    code >= 500 -> "站点暂时不可用"
                    else -> "请在网页确认登录要求"
                }
            throw LoginFailure("$stage 未完成（HTTP $code）。$reason，可切换到内置网页。")
        }
        return data
    }

    class LoginFailure(
        message: String,
    ) : IOException(message)

    suspend fun currentUsername(): String {
        val body = get(url("users", "me"), requireLogin = true)
        val profile = body.obj("data") ?: body
        return profile.text("name")?.takeIf { USERNAME.matches(it) }
            ?: throw IOException("网站没有返回可用于筛选收藏的用户名")
    }

    suspend fun list(
        tags: String,
        page: SitePage,
        feed: Feed = Feed.EXPLORE,
    ): Listing<SankakuPost> {
        // A run of hidden posts can produce several empty keyset pages. Widen only the
        // next post request, using the site's cursor so the original ordering is preserved.
        val limit =
            when {
                feed == Feed.FOR_YOU -> 40 // The recommendation cursor depends on a consistent page size.
                page.afterEmptyPage -> SPARSE_POST_LIMIT
                else -> PAGE_SIZE
            }
        val url =
            browseUrl(url("v2", "posts", "keyset"), page, tags, limit)
                .apply {
                    if (feed == Feed.FOR_YOU) addQueryParameter("is_recommendation", "true")
                    if (feed == Feed.FOLLOWING) addQueryParameter("is_following", "true")
                }.build()
        return fetchListing(url, page, "post", feed.needsAccount, SankakuPost::parse)
    }

    suspend fun listBooks(
        tags: String,
        page: SitePage,
    ): Listing<SankakuBook> {
        val url = browseUrl(url("pools", "keyset"), page, tags).addQueryParameter("exceptStatuses[]", "deleted").build()
        return fetchListing(url, page, "book", false, SankakuBook::parse)
    }

    suspend fun listCollections(
        tags: String,
        page: SitePage,
    ): Listing<SankakuCollection> {
        val url = browseUrl(url("collections"), page, tags).addQueryParameter("show_empty", "false").build()
        val payload = send(url)
        val rows =
            (payload as? JsonArray ?: (payload as? JsonObject)?.get("data") as? JsonArray)
                ?: throw IOException("网站没有返回集合列表")
        val next = SitePage(page.number + 1).takeIf { rows.size >= PAGE_SIZE }
        return Listing(rows.filterIsInstance<JsonObject>().mapNotNull(SankakuCollection::parse).distinctBy { it.id }, next)
    }

    private fun browseUrl(
        url: HttpUrl,
        page: SitePage,
        tags: String,
        limit: Int = PAGE_SIZE,
    ): HttpUrl.Builder = url
        .newBuilder()
        .addQueryParameter("lang", "en")
        .addQueryParameter("limit", limit.toString())
        .addQueryParameter("page", page.number.toString())
        .apply {
            if (tags.isNotBlank()) addQueryParameter("tags", tags)
            page.cursor?.let { addQueryParameter("next", it) }
        }

    private suspend fun <T> fetchListing(
        url: HttpUrl,
        page: SitePage,
        kind: String,
        requireLogin: Boolean,
        parse: (JsonObject) -> T?,
    ): Listing<T> {
        val response = response(url, requireLogin)
        val body = response.json() as? JsonObject ?: throw IOException("网站没有返回列表")
        val rows = body["data"] as? JsonArray ?: throw IOException("网站没有返回列表")
        val explicit =
            url
                .queryParameter("tags")
                .orEmpty()
                .split(' ')
                .any { it == "rating:e" || it == "rating:explicit" }
        val header = "browsing-limit-$kind"
        val raw = ((if (explicit) response.headers["$header-explicit"] else null) ?: response.headers[header])?.trim()
        val limit = if (raw.equals("Infinity", ignoreCase = true)) null else raw?.toIntOrNull()?.takeIf { it >= 0 } ?: page.limit
        val remaining = limit?.let { (it - page.count).coerceAtLeast(0) } ?: Int.MAX_VALUE
        val ids = mutableListOf<String>()
        val items =
            rows.filterIsInstance<JsonObject>().distinctBy { it.text("id") }.mapNotNull { item ->
                val id = item.text("id") ?: return@mapNotNull null
                if (id in page.recent || ids.size >= remaining) return@mapNotNull null
                parse(item)?.also { ids.add(id) }
            }
        val count = page.count + ids.size
        val reached = limit?.takeIf { count >= it }
        val cursor =
            body.obj("meta")?.text("next")?.takeIf {
                reached == null && it.length <= 512 && it != page.cursor && it !in page.previous
            }
        val next =
            cursor?.let {
                SitePage(
                    number = page.number + 1,
                    cursor = it,
                    afterEmptyPage = rows.isEmpty(),
                    count = count,
                    limit = limit,
                    previous = (page.previous + listOfNotNull(page.cursor)).takeLast(6),
                    recent = (page.recent + ids).takeLast(150),
                )
            }
        return Listing(items, next, reached)
    }

    /** Detail recommendations must never mutate the browsing or search cursors. */
    suspend fun related(
        path: String,
        tags: List<String>,
        excludeIds: Set<String> = emptySet(),
    ): List<SankakuPost> {
        val book = path.startsWith("/books/")
        val id = itemId(if (book) "/books/" else "/posts/", path)
        val query = if (book) "recommended_for_book:$id" else "recommended_for_post:$id"

        fun Listing<SankakuPost>.others() = items.filter { it.path != path && it.id !in excludeIds }
        val results = list(query, SitePage()).others()
        if (results.isNotEmpty()) return results
        val tag =
            tags.firstOrNull { it.length in 2..96 && !it.startsWith('-') && it.none { c -> c.isWhitespace() || c == ':' } }
                ?: return emptyList()
        return list(tag, SitePage()).others()
    }

    suspend fun book(id: String): SankakuBook {
        val url =
            url("pools", id)
                .newBuilder()
                .addQueryParameter("lang", "en")
                .addQueryParameter("exceptStatuses[]", "deleted")
                .build()
        val body = get(url)
        val data = body.obj("data") ?: body
        if (data.text("redirect_to_signup") == "true" && !hasWebsiteSession()) throw IOException(LOGIN_HINT)
        return SankakuBook.parse(data)?.takeIf { it.id == id } ?: throw IOException("网站没有返回这个图集")
    }

    suspend fun collection(id: String): SankakuCollection {
        val body = get(url("collections", id))
        val entry =
            SankakuCollection.parse(body.obj("data") ?: body)?.takeIf { it.id == id }
                ?: throw IOException("网站没有返回这个集合")
        if (!entry.accessible) throw IOException("网站限制访问此集合。请在 WebView 确认账号权限。")
        return entry
    }

    suspend fun series(id: String): JsonObject {
        val query =
            buildJsonObject {
                put("operationName", "Series")
                put("variables", buildJsonObject { put("id", id) })
                put("query", SERIES_QUERY)
            }.toString().toRequestBody(JSON_TYPE)
        val body = send(url("graphql"), data = query) as? JsonObject
        return body?.obj("data")?.obj("seriesV2") ?: throw IOException("网站没有返回这个系列")
    }

    suspend fun post(id: String): SankakuPost {
        val body = get(url("posts", id))
        val post = SankakuPost.parse(body.obj("data") ?: body)
        return post?.takeIf { it.id == id } ?: throw IOException("网站没有返回这条帖子的详情")
    }

    suspend fun media(post: SankakuPost): Media {
        if (post.requiresLogin && !hasWebsiteSession()) throw IOException(LOGIN_HINT)
        val body =
            try {
                get(url("posts", post.id, "fu"), requireLogin = post.requiresLogin)
            } catch (error: HttpFailure) {
                if (error.code in setOf(403, 404) && post.requiresLogin) throw IOException("网站限制访问此原文件。请在 WebView 打开该帖子查看账号权限。")
                throw error
            }
        val data = body.obj("data") ?: body
        return Media(mediaUrl(data.text("file_url")), mediaUrl(data.text("sample_url")), mediaUrl(data.text("fallback_url")))
    }

    private suspend fun get(
        url: HttpUrl,
        requireLogin: Boolean = false,
    ): JsonObject = send(url, requireLogin) as? JsonObject ?: throw IOException("网站没有返回可用数据")

    private suspend fun send(
        url: HttpUrl,
        requireLogin: Boolean = false,
        data: RequestBody? = null,
    ): JsonElement = response(url, requireLogin, data).json()

    private suspend fun response(
        url: HttpUrl,
        requireLogin: Boolean = false,
        data: RequestBody? = null,
    ): ApiResponse {
        suspend fun call(token: String?): ApiResponse {
            val req = request(url, token).apply { data?.let { post(it) } }.build()
            if (data != null || !url.encodedPath.endsWith("/keyset")) return execute(client, req)
            val result =
                try {
                    execute(client, req)
                } catch (error: IOException) {
                    if (error is javax.net.ssl.SSLException) throw error
                    delay(800)
                    return execute(client, req)
                }
            // Only retry a safe page request, once. Leave long rate-limit waits to the user.
            val retry = result.headers["Retry-After"]
            val seconds = retry?.toLongOrNull()
            if (retry != null && (seconds == null || seconds !in 0..3)) return result
            if (result.code in listOf(502, 503, 504) || (result.code == 429 && seconds != null)) {
                delay((seconds ?: 1).coerceAtLeast(1) * 1000L)
                return execute(client, req)
            }
            return result
        }
        val token = access()
        if (requireLogin && token == null) throw IOException(LOGIN_HINT)
        val first = call(token)
        if (first.code != 401 || token == null) return first
        val refreshed = access(rejected = token)
        if (requireLogin && refreshed == null) throw IOException(LOGIN_HINT)
        return call(refreshed)
    }

    private suspend fun access(rejected: String? = null): String? = refreshLock.withLock {
        val old = session()
        old.access?.takeIf { it != rejected && isCurrent(it) }?.let { return@withLock it }
        val refresh = old.refresh ?: return@withLock null
        val body = buildJsonObject { put("refresh_token", refresh) }.toString().toRequestBody(JSON_TYPE)
        val response = execute(client, request(url("auth", "token"), null).post(body).build())

        // WebView can finish a new login while the refresh is in flight.
        val current = session()
        if (current != old) return@withLock current.access?.takeIf { it != rejected && isCurrent(it) }
        if (response.code == 401 || (response.code == 400 && response.body.contains("\"invalid_grant\""))) {
            saveSession(null, null, 0, 0)
            return@withLock null
        }
        val value = response.json() as? JsonObject ?: throw IOException("网站登录返回的数据不完整")
        val token = value.obj("data") ?: value
        val access = token.text("access_token")?.takeIf(TOKEN::matches) ?: throw IOException("网站登录返回的数据不完整")
        val renewed = token.text("refresh_token")?.takeIf(TOKEN::matches) ?: refresh
        saveSession(access, renewed, token.long("access_token_ttl") ?: 3600L, token.long("refresh_token_ttl") ?: 604800L)
        access
    }

    private fun isCurrent(token: String): Boolean {
        val payload =
            token
                .split('.', limit = 3)
                .getOrNull(1)
                ?.decodeBase64()
                ?.utf8() ?: return true
        val expiry = runCatching { (Json.parseToJsonElement(payload) as? JsonObject)?.long("exp") }.getOrNull() ?: return true
        return expiry > now() / 1000 + 20
    }

    private fun session(): Session {
        val values = cookies.loadForRequest(site).associateBy { it.name }

        fun value(name: String) = values[name]?.value?.takeIf { it.length <= 8192 && TOKEN.matches(it) }
        return Session(value(ACCESS), value(REFRESH))
    }

    private fun saveSession(
        access: String?,
        refresh: String?,
        accessTtl: Long,
        refreshTtl: Long,
    ) {
        fun cookie(
            name: String,
            value: String?,
            ttl: Long,
        ): Cookie = Cookie
            .Builder()
            .hostOnlyDomain(site.host)
            .path("/")
            .secure()
            .name(name)
            .value(value.orEmpty())
            .expiresAt(if (value == null) 0 else now() + ttl.coerceIn(1, 31_536_000) * 1000)
            .build()
        cookies.saveFromResponse(site, listOf(cookie(ACCESS, access, accessTtl), cookie(REFRESH, refresh, refreshTtl)))
    }

    private fun request(
        url: HttpUrl,
        token: String?,
    ): Request.Builder = Request
        .Builder()
        .url(url)
        .cacheControl(CacheControl.FORCE_NETWORK)
        .header("Accept", "application/vnd.sankaku.api+json;v=2")
        .header("Api-Version", "2")
        .header("Enable-New-Tag-Type", "true")
        .header("Platform", "web-app")
        .header("Client-Type", "non-premium")
        .header("Expiration-Policy", "reduced")
        .apply {
            if (url.queryParameter("is_recommendation") == "true" || url.queryParameter("tags")?.startsWith("recommended_for_") == true) {
                header("X-Sankaku-Capabilities", "recommendation-context-v2")
            }
        }.header(
            "Origin",
            site
                .newBuilder()
                .encodedPath("/")
                .build()
                .toString()
                .removeSuffix("/"),
        ).header("Referer", site.toString())
        .apply { token?.let { header("Authorization", "Bearer $it") } }

    private fun url(vararg path: String): HttpUrl = api.newBuilder().apply { path.forEach { addPathSegment(it) } }.build()

    private fun ApiResponse.json(): JsonElement {
        if (code !in 200..299) throw HttpFailure(code)
        val result =
            try {
                Json.parseToJsonElement(body)
            } catch (_: IllegalArgumentException) {
                throw IOException("网站没有返回可用的 JSON 数据")
            }
        if ((result as? JsonObject)?.text("success") == "false") throw IOException("网站没有返回可用数据")
        return result
    }

    private class HttpFailure(
        val code: Int,
    ) : IOException(
            when (code) {
                401 -> LOGIN_HINT
                403 -> "网站拒绝访问。请在 WebView 中确认登录状态和帖子权限。"
                404 -> "网站没有返回这条帖子或原文件。"
                429 -> "网站请求较多，请稍后刷新。"
                else -> "网站请求失败（HTTP $code）"
            },
        )

    companion object {
        internal const val PAGE_SIZE = 30
        private const val SPARSE_POST_LIMIT = 100
        private const val LOGIN_VIA_WEB = "登录未完成。请核对账号密码；若站点要求额外验证，请在内置网页完成登录。"
        internal const val LOGIN_HINT = "请在来源右上角的 WebView 中登录网站，返回后刷新"
        private const val ACCESS = "accessToken"
        private const val REFRESH = "refreshToken"
        private val TOKEN = Regex("[A-Za-z0-9._~+/=-]+")
        private val USERNAME = Regex("[^\\s:/\\\\]{1,80}")
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val SERIES_QUERY = $$"""query Series($id: StringOrInt!) {
            seriesV2(id: $id) {
                name nameJa descriptionEn description
                coverPool { coverPost { previewUrl } }
                pools { id name nameEn status isBlacklisted coverPost { previewUrl } }
            }
        }"""
    }
}

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.let {
    it.content.takeIf { value -> value != "null" && value.isNotBlank() }
}

internal fun JsonObject.long(key: String): Long? = text(key)?.toLongOrNull()
