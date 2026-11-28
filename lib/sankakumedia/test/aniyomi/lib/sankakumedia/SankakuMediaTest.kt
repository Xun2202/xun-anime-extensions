package aniyomi.lib.sankakumedia

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SankakuMediaTest {
    @Test
    fun mixedPostsAndPagination() = runBlocking {
        val server = Fixture()
        server.respond = { request ->
            assertEquals("/v2/posts/keyset", request.url.encodedPath)
            assertEquals("park file_type:image order:date", request.url.queryParameter("tags"))
            assertNull(request.header("Authorization"))
            val page = request.url.queryParameter("page")
            if (page == "1") {
                assertNull(request.url.queryParameter("next"))
                json(
                    """{"data":[
                        {"id":"PhotoA","file_type":"image/jpeg","created_at":{"s":42},"preview_url":"//cs.sankakucomplex.com/p.jpg"},
                        {"id":"Clip-2","file_type":"video/mp4","height":1080},
                        {"id":"Gif3","file_type":"image/gif"},
                        {"id":"PhotoA","file_type":"image/jpeg"},
                        {"id":"Deleted","file_type":"image/jpeg","status":"deleted"},
                        {"id":"unsupported","file_type":"application/pdf"},
                        {"id":"a/b","file_type":"image/jpeg"}
                    ],"meta":{"next":"opaque-page-token"}}""",
                )
            } else {
                assertEquals("opaque-page-token", request.url.queryParameter("next"))
                json("""{"data":[],"meta":{"next":"opaque-page-token"}}""")
            }
        }
        val tags = catalogTags(" park file_type:video order:popular ", MediaType.IMAGE, "order:date", null)
        val first = server.api.list(tags, 1, null)
        assertEquals(listOf(MediaType.IMAGE, MediaType.VIDEO, MediaType.GIF), first.posts.map { it.type })
        assertEquals(42_000L, first.posts.first().timeMillis)
        assertEquals("https://cs.sankakucomplex.com/p.jpg", first.posts.first().preview)
        val cursor = SankakuCursors().apply { update(tags, 1, first.next) }
        assertNull(cursor.get("another query", 2))
        assertNull(server.api.list(tags, 2, cursor.get(tags, 2)).next)
        assertEquals("park fav:my_name", catalogTags("park fav:someone", MediaType.ALL, null, "my_name"))
    }

    @Test
    fun loginAndRefreshStayOnTheirOwnOrigins() = runBlocking {
        val store = WebsiteCookies()
        val old = "old_session"
        val current = "new_session"
        val server = Fixture(store = store)
        val idol = Fixture("www.idolcomplex.com", "i.sankakuapi.com", store)
        store.set(server.site, "accessToken", old)
        store.set(server.site, "refreshToken", "site_refresh")
        store.set(idol.site, "accessToken", "idol_session")
        var refreshes = 0
        server.respond = { request ->
            assertEquals("sankakuapi.com", request.url.host)
            assertNull(request.header("Cookie"))
            if (request.url.encodedPath == "/auth/token") {
                assertNull(request.header("Authorization"))
                assertEquals("""{"refresh_token":"site_refresh"}""", Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
                refreshes++
                json("""{"access_token":"$current","refresh_token":"rotated","access_token_ttl":3600,"refresh_token_ttl":8000}""")
            } else if (request.header("Authorization") == "Bearer $old") {
                SankakuApi.ApiResponse(401, "{}")
            } else {
                assertEquals("Bearer $current", request.header("Authorization"))
                json("""{"name":"site_user"}""")
            }
        }
        idol.respond = { request ->
            assertEquals("i.sankakuapi.com", request.url.host)
            assertEquals("Bearer idol_session", request.header("Authorization"))
            json("""{"data":{"name":"idol_user"}}""")
        }
        val first = async { server.api.currentUsername() }
        val second = async { server.api.currentUsername() }
        assertEquals("site_user", first.await())
        assertEquals("site_user", second.await())
        assertEquals(1, refreshes)
        assertEquals("idol_user", idol.api.currentUsername())
        assertTrue(store.loadForRequest(server.site).any { it.name == "refreshToken" && it.value == "rotated" })
    }

    @Test
    fun websiteSessionIsRequiredForGatedMediaAndSignedUrlsAreFresh() = runBlocking {
        val server = Fixture()
        var fetched = 0
        server.respond = { request ->
            when (request.url.encodedPath) {
                "/posts/PhotoA" -> {
                    json("""{"id":"PhotoA","file_type":"image/jpeg","redirect_to_signup":true}""")
                }
                "/posts/PhotoA/fu" -> {
                    fetched++
                    val url = "https://s.sankakucomplex.com/p.jpg?expires=$fetched"
                    json(
                        """{"success":true,"data":{"file_url":"$url","sample_url":"$url","fallback_url":"https://sankakucomplex.com.example.test/wrong.jpg"}}""",
                    )
                }
                else -> {
                    error("Unexpected request")
                }
            }
        }
        val post = server.api.post("PhotoA")
        assertTrue(runCatching { server.api.media(post) }.exceptionOrNull() is IOException)
        assertEquals(0, fetched)
        server.store.set(server.site, "accessToken", "logged_in")
        val first = variants(post, server.api.media(post))
        val second = variants(post, server.api.media(post))
        assertEquals(1, first.size)
        assertEquals("原图", first[0].title)
        assertTrue(first[0].url.endsWith("expires=1"))
        assertTrue(second[0].url.endsWith("expires=2"))
        assertFalse(first[0].url.contains("logged_in"))
        assertNull(mediaUrl("http://s.sankakucomplex.com/p.jpg"))
    }

    @Test
    fun rejectedAndTransientSessionsAreHandledWithoutLeakingCredentials() = runBlocking {
        val server = Fixture()
        server.store.set(server.site, "refreshToken", "website_session")
        server.respond = { request ->
            assertEquals("/auth/token", request.url.encodedPath)
            SankakuApi.ApiResponse(503, """{"error":"private response fields"}""")
        }
        val serverError = runCatching { server.api.currentUsername() }.exceptionOrNull()!!
        assertTrue(serverError.message.orEmpty().contains("503"))
        assertFalse(serverError.message.orEmpty().contains("private response fields"))
        assertTrue(server.api.hasWebsiteSession())

        server.respond = { SankakuApi.ApiResponse(401, "{}") }
        assertEquals(SankakuApi.LOGIN_HINT, runCatching { server.api.currentUsername() }.exceptionOrNull()?.message)
        assertFalse(server.api.hasWebsiteSession())
    }

    private class Fixture(
        website: String = "www.sankakucomplex.com",
        apiHost: String = "sankakuapi.com",
        val store: WebsiteCookies = WebsiteCookies(),
    ) {
        val site = "https://$website/".toHttpUrl()
        lateinit var respond: (Request) -> SankakuApi.ApiResponse
        val api = SankakuApi(site, "https://$apiHost/".toHttpUrl(), store, OkHttpClient(), execute = { _, request -> respond(request) })
    }

    private class WebsiteCookies : CookieJar {
        private val values = mutableMapOf<Pair<String, String>, Cookie>()

        override fun loadForRequest(url: HttpUrl) = values.values.filter { it.matches(url) && it.expiresAt > System.currentTimeMillis() }

        override fun saveFromResponse(
            url: HttpUrl,
            cookies: List<Cookie>,
        ) {
            for (cookie in cookies) values[url.host to cookie.name] = cookie
        }

        fun set(
            url: HttpUrl,
            name: String,
            value: String,
        ) {
            saveFromResponse(
                url,
                listOf(
                    Cookie
                        .Builder()
                        .hostOnlyDomain(url.host)
                        .path("/")
                        .name(name)
                        .value(value)
                        .build(),
                ),
            )
        }
    }

    private fun json(body: String) = SankakuApi.ApiResponse(200, body)
}
