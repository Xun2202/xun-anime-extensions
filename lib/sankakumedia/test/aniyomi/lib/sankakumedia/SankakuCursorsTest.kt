package aniyomi.lib.sankakumedia

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SankakuCursorsTest {
    @Test
    fun restoreEvictedSearchAcrossEmptyWindowsAndRetryWithoutReplayingThePrefix() = runBlocking {
        val cursors = SankakuCursors()
        val query = "search/old"
        cursors.update(query, 1, SitePage(2, "old"))
        repeat(12) { cursors.update("search/$it", 1, SitePage(2, "other")) }
        assertNull(cursors.get(query, 2))
        val calls = mutableListOf<Int>()

        suspend fun restore() = cursors.load(query, 4) { page ->
            val n = page.number
            calls.add(n)
            assertEquals(if (n == 1) null else "cursor-$n", page.cursor)
            val rows = if (n in setOf(2, 4, 6)) emptyList() else listOf(n)
            SankakuApi.Listing(rows, SitePage(n + 1, "cursor-${n + 1}"))
        }

        assertTrue(runCatching { restore() }.exceptionOrNull() is IOException)
        assertEquals(5, calls.size)
        assertEquals(listOf(7), restore().items)
        assertEquals((1..7).toList(), calls)
        assertEquals("cursor-8", cursors.get(query, 5)?.cursor)
    }

    @Test
    fun nearestCheckpointPreservesLimitsAndDoesNotReturnTheWrongPage() = runBlocking {
        val cursors = SankakuCursors()
        cursors.update("query", 1, SitePage(2, "second", count = 2, limit = 3))
        val result = cursors.load("query", 4) {
            assertEquals("second", it.cursor)
            assertEquals(2, it.count)
            SankakuApi.Listing(listOf("last"), null, it.limit)
        }
        assertTrue(result.items.isEmpty())
        assertEquals(3, result.reachedLimit)
        assertNull(result.next)
        assertNull(cursors.get("query", 3))
    }

    @Test
    fun recoveryResumesAtAnInterruptedRequestAndRefreshDropsStaleSuccessors() = runBlocking {
        val cursors = SankakuCursors()
        val result = runCatching {
            cursors.load("q", 3) {
                if (it.number == 3) throw IOException("interrupted")
                SankakuApi.Listing(listOf(it.number), SitePage(it.number + 1, "next"))
            }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        val page = cursors.load("q", 3) {
            assertEquals(3, it.number)
            SankakuApi.Listing(listOf(3), SitePage(4, "stale"))
        }
        assertEquals(listOf(3), page.items)
        cursors.load("q", 1) { SankakuApi.Listing(listOf(1), SitePage(2, "fresh")) }
        assertNull(cursors.get("q", 4))
        assertEquals("fresh", cursors.get("q", 2)?.cursor)
    }

    @Test
    fun overlappingPageLoadsUseTheNewFirstPageCursor() = runBlocking {
        val cursors = SankakuCursors()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async {
            cursors.load("q", 1) {
                entered.complete(Unit)
                release.await()
                SankakuApi.Listing(listOf(1), SitePage(2, "new"))
            }
        }
        entered.await()
        val second = async {
            cursors.load("q", 2) {
                assertEquals("new", it.cursor)
                SankakuApi.Listing(listOf(2), null)
            }
        }
        release.complete(Unit)
        first.await()
        assertEquals(listOf(2), second.await().items)
    }
}
