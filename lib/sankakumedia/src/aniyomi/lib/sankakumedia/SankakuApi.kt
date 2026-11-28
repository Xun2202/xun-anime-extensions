package aniyomi.lib.sankakumedia

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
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
) {
    data class ApiResponse(
        val code: Int,
        val body: String,
    )

    data class Listing(
        val posts: List<SankakuPost>,
        val next: String?,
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

    suspend fun currentUsername(): String {
        val body = get(url("users", "me"), requireLogin = true)
        val profile = body.obj("data") ?: body
        return profile.text("name")?.takeIf { USERNAME.matches(it) }
            ?: throw IOException("网站没有返回可用于筛选收藏的用户名")
    }

    suspend fun list(
        tags: String,
        page: Int,
        next: String?,
    ): Listing {
        val url =
            url("v2", "posts", "keyset")
                .newBuilder()
                .addQueryParameter("lang", "en")
                .addQueryParameter("limit", PAGE_SIZE.toString())
                .addQueryParameter("page", page.toString())
                .apply {
                    if (tags.isNotBlank()) addQueryParameter("tags", tags)
                    next?.let { addQueryParameter("next", it) }
                }.build()
        val body = get(url)
        val rows = body["data"] as? JsonArray ?: throw IOException("网站没有返回帖子列表")
        val posts = rows.mapNotNull { (it as? JsonObject)?.let(SankakuPost::parse) }.distinctBy { it.id }
        val continuation = body.obj("meta")?.text("next")?.takeIf { it.length <= 512 && it != next }
        return Listing(posts, continuation)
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
    ): JsonObject {
        val token = access()
        if (requireLogin && token == null) throw IOException(LOGIN_HINT)
        val first = execute(client, request(url, token).build())
        if (first.code != 401 || token == null) return first.json()
        val refreshed = access(rejected = token)
        if (requireLogin && refreshed == null) throw IOException(LOGIN_HINT)
        return execute(client, request(url, refreshed).build()).json()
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
        val value = response.json()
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
        .header(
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

    private fun ApiResponse.json(): JsonObject {
        if (code !in 200..299) throw HttpFailure(code)
        return try {
            (Json.parseToJsonElement(body) as? JsonObject)?.takeUnless { it.text("success") == "false" }
                ?: throw IOException("网站没有返回可用数据")
        } catch (_: IllegalArgumentException) {
            throw IOException("网站没有返回可用的 JSON 数据")
        }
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
        internal const val LOGIN_HINT = "请在来源右上角的 WebView 中登录网站，返回后刷新"
        private const val ACCESS = "accessToken"
        private const val REFRESH = "refreshToken"
        private val TOKEN = Regex("[A-Za-z0-9._~+/=-]+")
        private val USERNAME = Regex("[^\\s:/\\\\]{1,80}")
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.let {
    it.content.takeIf { value -> value != "null" && value.isNotBlank() }
}

internal fun JsonObject.long(key: String): Long? = text(key)?.toLongOrNull()
