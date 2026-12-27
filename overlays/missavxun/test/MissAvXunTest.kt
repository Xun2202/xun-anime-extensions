package eu.kanade.tachiyomi.animeextension.all.missavxun

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers.Companion.headersOf
import okhttp3.Request
import okio.Buffer
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MissAvXunTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun catalog(send: (Request) -> String) =
        MissAvCatalog({ "test" }, { headersOf("Origin", "https://missav.live") }, json) { send(it) }

    private fun response(cursor: String, count: Int = 24): String {
        val entries = (1..count).joinToString(",") { """{"id":"$cursor-$it","values":{"dm":1,"title_en":"Example"}}""" }
        return """{"recommId":"$cursor","recomms":[$entries],"numberNextRecommsCalls":0}"""
    }

    @Test
    fun pageBodiesAreObjectsAndPagingDoesNotRepeatOrCrossQueries() = runBlocking {
        var calls = 0
        val api = catalog { request ->
            assertEquals("POST", request.method)
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val payload = json.parseToJsonElement(body).jsonObject
            assertEquals("24", payload.getValue("count").jsonPrimitive.content)
            when (++calls) {
                1 -> {
                    assertEquals("DDK-242", payload.getValue("searchQuery").jsonPrimitive.content)
                    response("a")
                }
                2 -> response("b")
                else -> {
                    assertTrue(request.url.encodedPath.endsWith("/items/a"))
                    assertFalse("searchQuery" in payload)
                    response("c", 3)
                }
            }
        }
        assertTrue(api.search("ddk242", 1).hasNext)
        api.search("second", 1)
        val next = api.search("DDK 242", 2)
        assertEquals(3, next.items.size)
        assertFalse(next.hasNext)
        assertEquals(next, api.search("DDK-242", 2))
        assertEquals(3, calls)
    }

    @Test
    fun emptyResultIsDifferentFromMalformedDataAndUnsuccessfulRequests() {
        assertEquals(emptyList<Entry>(), runBlocking { catalog { response("x", 0) }.search("x", 1).items })
        assertThrows(IOException::class.java) { runBlocking { catalog { "<html>" }.search("x", 1) } }
        for (status in listOf(400, 403, 429, 503)) {
            val error = assertThrows(IOException::class.java) { checkStatus(status) }
            assertTrue(error.message.orEmpty().contains(status.toString()))
        }
        assertThrows(IOException::class.java) { checkStatus(200, true) }
    }

    @Test
    fun failedNextPageCanBeRetriedAndDuplicateOnlyPageStops() = runBlocking {
        var calls = 0
        val api = catalog {
            if (++calls == 2) throw IOException("offline")
            response("cursor")
        }
        api.search("first", 1)
        assertTrue(runCatching { api.search("first", 2) }.exceptionOrNull() is IOException)
        assertEquals(Listing(emptyList(), false), api.search("first", 2))
        assertEquals(3, calls)
    }

    @Test
    fun recommendationsUseBatchBodyRemoveCurrentAndAcceptPartialMetadata() = runBlocking {
        val api = catalog {
            val body = Buffer().also { b -> it.body!!.writeTo(b) }.readUtf8()
            assertTrue("requests" in json.parseToJsonElement(body).jsonObject)
            assertTrue("/items/here/items/" in body)
            """[{"json":{"recomms":[{"id":"here"},{"id":"other","values":{"dm":2}}]}},{"json":{"recomms":[{"id":"other"},{"id":"new"}]}}]"""
        }
        val related = api.related("/en/here/?from=foo")
        assertEquals(listOf("/dm2/en/other", "/en/new"), related.map { it.url })
        assertEquals("OTHER", related.first().title)
    }

    @Test
    fun normalizationOnlyChangesStandaloneCodes() {
        for (q in listOf(" ddk242 ", "DDK-242", "ＤＤＫ－２４２", "DDK 242", "ddk_242")) {
            assertEquals("DDK-242", SearchText.normalize(q))
        }
        assertEquals("中文 + 50%", SearchText.normalize(" 中文 + 50% "))
        assertEquals("ddk-242", SearchText.normalize("https://missav.live/dm2/en/ddk-242?from=search"))
    }

    @Test
    fun listAndFiltersRetainPagingAndAvoidDoubleEncoding() {
        val url = MissAvPages.browseUrl("https://missav.live", "en/genres/Time%20Stops", "views", 2)
        assertEquals("https://missav.live/en/genres/Time%20Stops?sort=views&page=2", url.toString())
        val html = """
            <div class="thumbnail"><a href="/en/id" class="text-secondary">A</a><img data-src="/a.jpg"></div>
            <div class="thumbnail"><a href="/en/second"><img alt="B" src="/b.jpg"></a></div>
            <div class="thumbnail"><a href="https://example.org/ad">ad</a></div>
            <a href="?page=3" rel="next"></a>
        """
        val page = MissAvPages.listing(Jsoup.parse(html, url.toString()), 2)
        assertEquals(listOf("A", "B"), page.items.map { it.title })
        assertEquals("https://missav.live/a.jpg", page.items.first().cover)
        assertTrue(page.hasNext)
    }

    @Test
    fun detailAndPlaylistsAcceptAlternateMarkupAndRejectVerificationPages() {
        val base = "https://missav.live/en/example"
        val detail = Jsoup.parse("""<meta property="og:title" content="Movie"><video poster="/cover.jpg"></video>""", base)
        assertEquals("Movie", MissAvPages.detail(detail).title)
        assertEquals("https://missav.live/cover.jpg", MissAvPages.detail(detail).cover)
        val page = Jsoup.parse("""<script>source720="old.m3u8";const source = '/a/master.m3u8?t=1';</script>""", base)
        assertEquals("https://missav.live/a/master.m3u8?t=1", MissAvPages.playlist(page))
        val packed = Jsoup.parse("""<script>eval(function(p,a,c,k,e,d){}('0="/x/a.m3u8";',1,1,'source'.split('|'),0,{}))</script>""", base)
        assertEquals("https://missav.live/x/a.m3u8", MissAvPages.playlist(packed))
        assertThrows(IOException::class.java) { MissAvPages.listing(Jsoup.parse("<form id=challenge-form></form>", base), 1) }
        assertThrows(IOException::class.java) { MissAvPages.playlist(detail) }
    }
}
