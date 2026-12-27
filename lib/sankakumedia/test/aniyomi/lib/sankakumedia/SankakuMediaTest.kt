package aniyomi.lib.sankakumedia

import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
        val first = server.api.list(tags, SitePage())
        assertEquals(listOf(MediaType.IMAGE, MediaType.VIDEO, MediaType.GIF), first.items.map { it.type })
        assertEquals(42_000L, first.items.first().timeMillis)
        assertEquals("https://cs.sankakucomplex.com/p.jpg", first.items.first().preview)
        val cursor = SankakuCursors().apply { update(tags, 1, first.next) }
        assertNull(cursor.get("another query", 2))
        assertNull(server.api.list(tags, cursor.get(tags, 2)!!).next)
        assertEquals("park fav:my_name", catalogTags("park fav:someone", MediaType.ALL, null, "my_name"))
    }

    @Test
    fun emptyPostWindowsAdvanceByCursorAndRestoreTheNormalLimit() = runBlocking {
        val server = Fixture("www.idolcomplex.com", "i.sankakuapi.com")
        val tags = "file_type:image order:date"
        val calls = mutableListOf<Int>()
        server.respond = { request ->
            val url = request.url
            assertEquals(tags, url.queryParameter("tags"))
            assertEquals("/v2/posts/keyset", url.encodedPath)
            val start = url.queryParameter("next")?.removePrefix("cursor-")?.toInt() ?: 0
            val limit = url.queryParameter("limit")!!.toInt()
            calls += limit
            val end = start + limit
            // The first visible post is beyond five normal pages.
            val rows =
                listOf(175, 235).filter { it in start until end }.joinToString(",") {
                    """{"id":"post$it","file_type":"image/jpeg"}"""
                }
            json("""{"data":[$rows],"meta":{"next":"cursor-$end"}}""")
        }
        val cursors = SankakuCursors()
        var position = cursors.get(tags, 1)!!
        val first = server.api.list(tags, position)
        assertTrue(first.items.isEmpty())
        position = first.next!!
        val second = server.api.list(tags, position)
        assertTrue(second.items.isEmpty())
        val third = server.api.list(tags, second.next!!)
        assertEquals("post175", third.items.single().id)
        cursors.update(tags, 1, third.next)
        val next = server.api.list(tags, cursors.get(tags, 2)!!)
        assertEquals("post235", next.items.single().id)
        assertEquals(listOf(30, 100, 100, 30), calls)
    }

    @Test
    fun emptyBooksAndTerminalPostPagesKeepTheirOriginalSemantics() = runBlocking {
        val server = Fixture()
        server.respond = { request ->
            assertEquals("30", request.url.queryParameter("limit"))
            if (request.url.queryParameter("next") == null && request.url.encodedPath == "/pools/keyset") {
                json("""{"data":[],"meta":{"next":"book-cursor"}}""")
            } else {
                json("""{"data":[],"meta":{}}""")
            }
        }
        val books = server.api.listBooks("", SitePage())
        assertNull(server.api.listBooks("", books.next!!).next)
        assertNull(server.api.list("", SitePage()).next)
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

    @Test
    fun officialRecommendedAndAlbumRoutes() = runBlocking {
        val server = Fixture()
        server.respond = { req ->
            when (req.url.encodedPath) {
                "/v2/posts/keyset" -> {
                    assertEquals("true", req.url.queryParameter("is_recommendation"))
                    assertEquals("file_type:video rating:s date:2025-01-01..2025-01-05", req.url.queryParameter("tags"))
                    json("""{"data":[{"id":"Clip","file_type":"video/mp4","total_score":42}],"meta":{"next":"rec-2"}}""")
                }
                "/pools/keyset" -> {
                    assertEquals("order:quality", req.url.queryParameter("tags"))
                    json("""{"meta":{"next":"book-2"},"data":[{"id":"Book","name_en":"Album","post_count":3,"total_score":54}]}""")
                }
                "/pools/Book" -> {
                    json(
                        """{"name_en":"Album","id":"Book","post_count":3,
                    "posts":[{"id":"Anim","file_type":"image/gif","sequence":2},{"id":"Still","file_type":"image/jpeg","sequence":0},{"id":"Clip","file_type":"video/mp4","sequence":1}]}""",
                    )
                }
                else -> {
                    error("Unexpected request")
                }
            }
        }
        val days = dateSelection("2025-01-01..2025-01-05", null)
        val tags = catalogTags("", MediaType.VIDEO, null, null, rating = "s", date = days)
        val rec = server.api.list(tags, SitePage(), Feed.FOR_YOU)
        assertEquals(42L, rec.items.single().score)
        assertEquals("rec-2", rec.next?.cursor)
        val books = server.api.listBooks("order:quality", SitePage())
        assertEquals("book-2", books.next?.cursor)
        assertEquals("Album", books.items.single().name)
        val book = server.api.book("Book")
        assertEquals(listOf(1, 2, 3), book.pages.map { it.number })
        assertEquals(listOf("/posts/Still", "/posts/Clip", "/posts/Anim"), book.pages.map { it.post.path })
        assertTrue(runCatching { dateSelection("2026-02-29", null) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { dateSelection("2025-01-07..2025-01-06", null) }.exceptionOrNull() is IOException)
    }

    @Test
    fun collectionRowsKeepTheirReferencedMediaKindsAndEnforceAccess() = runBlocking {
        val server = Fixture()
        val collection =
            """
            {"id":"Mixed","name":"Mixed collection","is_accessible":true,
            "post_ids":["PhotoA","ClipB","PhotoA"],"pool_ids":["BookA"],"series_ids":["SeriesA"],"score":33}
            """.trimIndent()
        server.respond = { req ->
            when (req.url.encodedPath) {
                "/collections" -> {
                    assertEquals("order:popularity", req.url.queryParameter("tags"))
                    json("[$collection]")
                }
                "/collections/Mixed" -> {
                    json(collection)
                }
                "/collections/Private" -> {
                    json("""{"id":"Private","is_accessible":false,"post_ids":["not-exposed"]}""")
                }
                "/graphql" -> {
                    assertTrue(Buffer().apply { req.body!!.writeTo(this) }.readUtf8().contains("seriesV2"))
                    json("""{"data":{"seriesV2":{"name":"Toy series","pools":[{"id":"BookA","nameEn":"Sample"}]}}}""")
                }
                else -> {
                    error("Unexpected request")
                }
            }
        }
        val first = server.api.listCollections("order:popularity", SitePage())
        assertNull(first.next)
        assertEquals(33L, first.items.single().score)
        val detail = server.api.collection("Mixed")
        assertEquals(listOf("PhotoA", "ClipB"), detail.postIds)
        assertEquals(listOf("BookA"), detail.bookIds)
        assertEquals(listOf("SeriesA"), detail.seriesIds)
        assertEquals("Toy series", server.api.series("SeriesA").text("name"))
        assertTrue(runCatching { server.api.collection("Private") }.exceptionOrNull() is IOException)
    }

    @Test
    fun passwordGoesOnlyToTheSiteSsoAndOnlyExchangedTokensAreSaved() = runBlocking {
        val server = Fixture()
        val requests = mutableListOf<String>()
        server.respond = { req ->
            requests += req.url.host
            assertNull(req.header("Authorization"))
            val body = Buffer().apply { req.body!!.writeTo(this) }.readUtf8()
            when (req.url.encodedPath) {
                "/auth/token" -> {
                    assertEquals("login.sankakucomplex.com", req.url.host)
                    assertTrue(body.contains("fixture-pass"))
                    json("""{"success":true,"access_token":"sso_fixture"}""")
                }
                "/sso/token-exchange" -> {
                    assertEquals("sankakuapi.com", req.url.host)
                    assertFalse(body.contains("fixture-pass"))
                    assertTrue(body.contains("sankaku-web-app") && body.contains("sso_fixture"))
                    json(
                        """{"success":true,"access_token":"site_only","refresh_token":"site_refresh","current_user":{"name":"native_user"}}""",
                    )
                }
                else -> {
                    error("Unexpected request")
                }
            }
        }
        assertEquals("native_user", server.api.signIn("test@example.test", "fixture-pass"))
        assertEquals(listOf("login.sankakucomplex.com", "sankakuapi.com"), requests)
        assertEquals(
            setOf("site_only", "site_refresh"),
            server.store
                .loadForRequest(server.site)
                .map { it.value }
                .toSet(),
        )

        server.respond = { SankakuApi.ApiResponse(401, """{"code":"mfa_fixture"}""") }
        val error = runCatching { server.api.signIn("test@example.test", "fixture-pass") }.exceptionOrNull()
        assertTrue(error is SankakuApi.LoginFailure && error.message.orEmpty().contains("内置网页"))
        assertEquals(
            setOf("site_only", "site_refresh"),
            server.store
                .loadForRequest(server.site)
                .map { it.value }
                .toSet(),
        )
    }

    @Test
    fun relatedPostsDoNotDisplaceTheActiveFeedAndUseTypedNames() = runBlocking {
        val server = Fixture()
        val cursors = SankakuCursors()
        var recommendations = 0
        server.respond = { request ->
            val tags = request.url.queryParameter("tags")
            when {
                tags?.startsWith("recommended_for_post:") == true -> {
                    recommendations++
                    assertEquals("recommendation-context-v2", request.header("X-Sankaku-Capabilities"))
                    json(
                        """{"data":[{"id":"A","file_type":"image/png"},
                        {"id":"Z","file_type":"image/jpeg","tags":[{"type":1,"name":"sketch_artist"},
                        {"type":3,"name_en":"the_book"},{"type":4,"tagName":"book_hero"}]},
                        {"id":"Z","file_type":"image/jpeg"}]}""",
                    )
                }
                request.url.queryParameter("page") == "1" -> {
                    assertEquals("true", request.url.queryParameter("is_recommendation"))
                    assertEquals("40", request.url.queryParameter("limit"))
                    json("""{"data":[{"id":"A","file_type":"video/mp4","title":"Real title"}],"meta":{"next":"more"}}""")
                }
                else -> {
                    assertEquals("more", request.url.queryParameter("next"))
                    json("""{"data":[{"id":"A","file_type":"video/mp4"},{"id":"B","file_type":"image/gif","tag_names":["red_flower"]}]}""")
                }
            }
        }
        val first = cursors.load("feed/recommended", 1) { server.api.list("", it, Feed.FOR_YOU) }
        assertEquals("Real title", first.items.single().title)
        repeat(15) { i ->
            val related = server.api.related("/posts/A", emptyList())
            assertEquals("book hero · the book · sketch artist · 图片 #Z", related.single().title)
            cursors.update("search/$i", 1, SitePage(2, "search-$i"))
        }
        assertEquals(15, recommendations)
        val next = cursors.load("feed/recommended", 2) { server.api.list("", it, Feed.FOR_YOU) }
        assertEquals("red flower · GIF #B", next.items.single().title)
        assertNull(next.next)
    }

    @Test
    fun recommendationFallbackOnlyUsesOneRealTagAndFiltersSelf() = runBlocking {
        val server = Fixture()
        val calls = mutableListOf<String?>()
        server.respond = { request ->
            calls += request.url.queryParameter("tags")
            if (calls.size == 1) {
                json("""{"data":[{"id":"A","file_type":"image/png"}]}""")
            } else {
                json("""{"data":[{"id":"B","file_type":"video/mp4","author":{"name":"artist"},"is_anonymous":true}]}""")
            }
        }
        val related = server.api.related("/posts/A", listOf("fav:private", "artist_tag", "other"))
        assertEquals(listOf("recommended_for_post:A", "artist_tag"), calls)
        assertEquals("视频 #B", related.single().title)
    }

    @Test
    fun groupRecommendationsFallBackToTagsIfAllResultsBelongToTheGroup() = runBlocking {
        val server = Fixture()
        val calls = mutableListOf<String?>()
        server.respond = { request ->
            calls += request.url.queryParameter("tags")
            val id = if (calls.size == 1) "B" else "C"
            json("""{"data":[{"id":"$id","file_type":"image/jpeg"}]}""")
        }
        val related = server.api.related("/posts/A", listOf("lake"), setOf("A", "B"))
        assertEquals(listOf("recommended_for_post:A", "lake"), calls)
        assertEquals("C", related.single().id)
    }

    @Test
    fun recommendationLimitAndRepeatedCursorsEndCleanly() = runBlocking {
        val server = Fixture()
        var limit = "3"
        server.respond = { request ->
            val page = request.url.queryParameter("page")
            val next = if (page == "2") "b" else "a"
            SankakuApi.ApiResponse(
                200,
                """{"data":[{"id":"p${page}a","file_type":"image/jpeg"},{"id":"p${page}b","file_type":"video/mp4"}],
                "meta":{"next":"$next"}}""",
                okhttp3.Headers
                    .Builder()
                    .add("browsing-limit-post", limit)
                    .build(),
            )
        }
        val first = server.api.list("", SitePage())
        val last = server.api.list("", first.next!!)
        assertEquals(1, last.items.size)
        assertEquals(3, last.reachedLimit)
        assertNull(last.next)

        limit = "Infinity"
        var position = SitePage()
        repeat(2) { position = server.api.list("", position).next!! }
        val cycle = server.api.list("", position)
        assertNull(cycle.next)
        assertNull(cycle.reachedLimit)
    }

    @Test
    fun retriesResumeAfterSparseWindowsWithoutDiscardingOtherFeeds() = runBlocking {
        val cursors = SankakuCursors()
        val server = Fixture()
        var calls = 0
        server.respond = { request ->
            calls++
            val page = request.url.queryParameter("page")!!.toInt()
            if (page == 6 && calls == 6) {
                SankakuApi.ApiResponse(503, "{}")
            } else if (page == 6) {
                assertEquals("n5", request.url.queryParameter("next"))
                json("""{"data":[{"id":"result","file_type":"video/mp4"}]}""")
            } else {
                json("""{"data":[],"meta":{"next":"n$page"}}""")
            }
        }

        suspend fun load() = cursors.load("feed/latest", 1) { server.api.list("", it, Feed.FOR_YOU) }
        assertTrue(runCatching { load() }.exceptionOrNull() is IOException)
        assertEquals("result", load().items.single().id)
        assertEquals(7, calls)
        assertEquals(SitePage(), cursors.get("feed/latest", 1))
    }

    @Test
    fun failedOrCancelledLoginCannotReplaceAWebViewLogin() = runBlocking {
        val server = Fixture()
        var calls = 0
        server.respond = { request ->
            calls++
            if (calls == 1) {
                assertEquals("application/json, text/plain, */*", request.header("Accept"))
                assertNull(request.header("Api-Version"))
                json("""{"success":true,"data":{"access_token":"first_ticket"}}""")
            } else {
                assertEquals("non-premium", request.header("Client-Type"))
                assertEquals("en", request.url.queryParameter("lang"))
                server.store.set(server.site, "accessToken", "web_session")
                json("""{"success":true,"data":{"access_token":"late","refresh_token":"late2","current_user":{"name":"other"}}}""")
            }
        }
        assertTrue(runCatching { server.api.signIn("user", "fixture") }.exceptionOrNull() is SankakuApi.LoginFailure)
        assertEquals(
            "web_session",
            server.store
                .loadForRequest(server.site)
                .single()
                .value,
        )
        server.respond = { SankakuApi.ApiResponse(403, """{"error":"sensitive_reason"}""") }
        val message = runCatching { server.api.signIn("user", "fixture") }.exceptionOrNull()?.message.orEmpty()
        assertTrue(message.contains("账号验证") && message.contains("403") && !message.contains("sensitive_reason"))
        assertEquals(
            "web_session",
            server.store
                .loadForRequest(server.site)
                .single()
                .value,
        )
    }

    @Test
    fun nestedLoginWithSeparateProfileAndNoRefreshToken() = runBlocking {
        val server = Fixture()
        server.respond = { request ->
            when (request.url.encodedPath) {
                "/auth/token" -> {
                    json("""{"data":{"access_token":"ticket"}}""")
                }
                "/sso/token-exchange" -> {
                    json("""{"data":{"access_token":"session"}}""")
                }
                "/users/me" -> {
                    assertEquals("Bearer session", request.header("Authorization"))
                    json("""{"data":{"name":"profile_name"}}""")
                }
                else -> {
                    error("Unexpected request")
                }
            }
        }
        assertEquals("profile_name", server.api.signIn("user", "fixture"))
        assertEquals(
            "session",
            server.store
                .loadForRequest(server.site)
                .single()
                .value,
        )
    }

    @Test
    fun longSignedInFeedSurvivesCancellationAndOtherSearches() = runBlocking {
        val server = Fixture()
        server.store.set(server.site, "accessToken", "mock_user")
        val cursors = SankakuCursors()
        server.respond = { request ->
            assertEquals("Bearer mock_user", request.header("Authorization"))
            val page = request.url.queryParameter("page")!!.toInt()
            assertEquals(if (page == 1) null else "next${page - 1}", request.url.queryParameter("next"))
            val entries = (1..5).joinToString(",") { """{"id":"p${page}_$it","file_type":"image/png"}""" }
            SankakuApi.ApiResponse(
                200,
                """{"data":[$entries],"meta":{"next":"next$page"}}""",
                okhttp3.Headers
                    .Builder()
                    .add("browsing-limit-post", "Infinity")
                    .build(),
            )
        }
        var count = 0
        repeat(80) { i ->
            val result = cursors.load("feed/latest", i + 1) { server.api.list("", it, Feed.FOR_YOU) }
            count += result.items.size
            cursors.update("search/$i", 1, SitePage(2, "other"))
            assertNull(result.reachedLimit)
        }
        assertEquals(400, count)
        val job =
            launch {
                cursors.load("feed/latest", 81) {
                    val response = server.api.list("", it, Feed.FOR_YOU)
                    cancel()
                    response
                }
            }
        job.join()
        assertTrue(job.isCancelled)
        assertNull(cursors.get("feed/latest", 82))
        assertEquals("next80", cursors.get("feed/latest", 81)?.cursor)
        assertEquals(405, cursors.load("feed/latest", 81) { server.api.list("", it, Feed.FOR_YOU) }.next?.count)
    }

    @Test
    fun longRateLimitDoesNotHammerTheServerOrAdvanceThePage() = runBlocking {
        val server = Fixture()
        var calls = 0
        server.respond = {
            calls++
            SankakuApi.ApiResponse(
                429,
                "{}",
                okhttp3.Headers
                    .Builder()
                    .add("Retry-After", "60")
                    .build(),
            )
        }
        val cursors = SankakuCursors()
        cursors.update("feed/latest", 1, SitePage(2, "here"))
        val result = runCatching { cursors.load("feed/latest", 2) { server.api.list("", it, Feed.FOR_YOU) } }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(1, calls)
        assertEquals("here", cursors.get("feed/latest", 2)?.cursor)
        assertNull(cursors.get("feed/latest", 3))
    }

    private class Fixture(
        website: String = "www.sankakucomplex.com",
        apiHost: String = "sankakuapi.com",
        val store: WebsiteCookies = WebsiteCookies(),
    ) {
        val site = "https://$website/".toHttpUrl()
        lateinit var respond: (Request) -> SankakuApi.ApiResponse
        val api =
            SankakuApi(
                site,
                "https://$apiHost/".toHttpUrl(),
                store,
                OkHttpClient(),
                execute = { _, request -> respond(request) },
                loginOrigin = "https://login.sankakucomplex.com/".toHttpUrl(),
                loginClientId = "sankaku-web-app",
            )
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
