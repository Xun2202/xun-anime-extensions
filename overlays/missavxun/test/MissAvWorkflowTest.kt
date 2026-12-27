package eu.kanade.tachiyomi.animeextension.all.missavxun

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.Headers.Companion.headersOf
import okhttp3.Request
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MissAvWorkflowTest {
    private val origin = "https://missav.live"
    private fun api(send: suspend (Request) -> String) =
        MissAvCatalog({ "local" }, { headersOf() }, Json { ignoreUnknownKeys = true }, send)

    private fun rows(ids: Iterable<Int>, calls: Int = 0): String {
        val data = ids.joinToString(",") { """{"id":"abc-$it"}""" }
        return """{"recommId":"one","numberNextRecommsCalls":$calls,"recomms":[$data]}"""
    }

    @Test
    fun fc2CodesAreNormalizedWithoutChangingFreeText() {
        for (text in listOf("FC2-PPV-1234567", "fc2ppv1234567", "FC2 1234567", "ＦＣ２＿ＰＰＶ＿１２３４５６７")) {
            assertEquals("FC2-PPV-1234567", SearchText.normalize(text))
        }
        assertEquals("FC2 2020 event", SearchText.normalize("FC2 2020 event"))
        assertThrows(IOException::class.java) { SearchText.normalize("https://example.org/en/test") }
        assertThrows(IOException::class.java) { SearchText.normalize("https://missav.live/en/search/test") }
    }

    @Test
    fun concurrentLoadsShareOneCursorAndOtherQueriesStillProgress() = runBlocking {
        withTimeout(5000) {
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var next = 0
            val catalog = api {
                if (it.url.encodedPath.endsWith("/items/one")) {
                    next++
                    started.complete(Unit)
                    resume.await()
                    rows(25..48, 1)
                } else {
                    rows(1..24)
                }
            }
            catalog.search("first", 1)
            val waiting = List(6) { async { catalog.search("first", 2) } }
            started.await()
            assertEquals(24, catalog.search("second", 1).items.size)
            resume.complete(Unit)
            assertEquals(1, waiting.awaitAll().distinct().size)
            assertEquals(1, next)
        }
    }

    @Test
    fun cancellationAndAdvancedServerCursorRecoverUnseenRowsAcrossReordering() = runBlocking {
        withTimeout(5000) {
            val sent = CompletableDeferred<Unit>()
            var n = 0
            val catalog = api {
                when (++n) {
                    1 -> rows(1..24)
                    2 -> {
                        sent.complete(Unit)
                        CompletableDeferred<String>().await()
                    }
                    3 -> rows(49..72, 2)
                    4 -> rows((1..48).reversed())
                    else -> rows(49..72, 1)
                }
            }
            catalog.search("query", 1)
            val canceled = launch { catalog.search("query", 2) }
            sent.await()
            canceled.cancelAndJoin()
            val second = catalog.search("query", 2)
            assertEquals((25..48).map { "/en/abc-$it" }.toSet(), second.items.map { it.url }.toSet())
            assertEquals(second, catalog.search("query", 2))
            assertEquals("/en/abc-49", catalog.search("query", 3).items.first().url)
            assertEquals(5, n)
        }
    }

    @Test
    fun oneMalformedResultOrRecommendationGroupDoesNotDiscardOthers() = runBlocking {
        val mixed = """{"recomms":[{},null,{"id":"self"},{"id":"ok"},{"id":"../bad"},{"id":"ok"}]}"""
        val catalog = api { mixed }
        assertEquals(listOf("/en/self", "/en/ok"), catalog.search("test", 1).items.map { it.url })
        val related = api { """[{"json":{"error":"unavailable"}},{"json":$mixed}]""" }
        assertEquals(listOf("/en/ok"), related.related("/en/self").map { it.url })
        assertTrue(runCatching { api { """{"recomms":[{}]}""" }.search("test", 1) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { api { """[{"json":{"error":"offline"}}]""" }.related("/en/self") }.exceptionOrNull() is IOException)
    }

    @Test
    fun everyGenreAndSortCombinationPreservesPathAndPage() {
        val genre = GenreList()
        val sort = SortFilter()
        for (i in genre.values.indices) {
            genre.state = i
            for (j in sort.values.indices) {
                sort.state = j
                val path = genre.selected ?: "en/new"
                val target = MissAvPages.browseUrl(origin, path, sort.selected, 2)
                assertEquals("/$path", target.encodedPath)
                assertEquals(sort.selected, target.queryParameter("sort"))
                assertEquals("2", target.queryParameter("page"))
                assertFalse(target.encodedPath.contains("%2520"))
            }
        }
        genre.state = Int.MAX_VALUE
        sort.state = -1
        assertEquals(null, genre.selected)
        assertEquals(null, sort.selected)
    }

    @Test
    fun cardsHandleExtraAnchorsLazyImagesPostersAndMissingThumbnails() {
        val page = Jsoup.parse(
            """
            <div class="thumbnail"><a href="https://ads.invalid/a">A</a><a href="/en/test-01">First</a>
            <img src="/placeholder.png"><img data-src="" data-original="/one.jpg"></div>
            <div class="thumbnail"><a href="/en/test-02">Second</a><video data-poster="/two.jpg"></video></div>
            <div class="thumbnail"><a href="/dm2/en/test-03-chinese-subtitle">Third</a></div>
            <div class="thumbnail"><a href="/en/test-02">Repeated</a></div>
            """,
            "$origin/en/today-hot",
        )
        val result = MissAvPages.listing(page, 1)
        assertEquals(listOf("$origin/one.jpg", "$origin/two.jpg", MissAvCovers.thumbnail("test-03")), result.items.map { it.cover })
        assertFalse(result.hasNext)
        assertEquals(Listing(emptyList(), false), MissAvPages.listing(Jsoup.parse(""), 2))
    }

    @Test
    fun detailPrefersPlayerOverPreviewsAndPlaylistPreservesQuery() {
        val doc = Jsoup.parse(
            """
            <h1>Site</h1><h1 class="text-base">Actual title</h1>
            <video poster="/ad.jpg"></video><video class="player" data-poster="/real.jpg"></video>
            <script>var source = 'https:\/\/media.invalid\/video.m3u8?a=1\u0026b=2';</script>
            """,
            "$origin/en/test-01",
        )
        val entry = MissAvPages.detail(doc)
        assertEquals("Actual title", entry.title)
        assertEquals("$origin/real.jpg", entry.cover)
        assertEquals("https://media.invalid/video.m3u8?a=1&b=2", MissAvPages.playlist(doc))
        val challenge = Jsoup.parse("<div id='challenge-running'></div>", origin)
        assertThrows(IOException::class.java) { MissAvPages.detail(challenge) }
        assertThrows(IOException::class.java) { MissAvPages.playlist(challenge) }
    }
}
