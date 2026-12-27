package eu.kanade.tachiyomi.animeextension.all.missavxun

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MissAvPosterTest {
    private val origin = "https://missav.live"
    private val cdn = "https://fourhoi.mrstcdn.store"
    private val covers = MissAvCovers { origin }
    private val requests = mutableListOf<String>()

    private fun load(id: String, detailStatus: Int, poster: String, register: Boolean = true) {
        val cover = MissAvCovers.thumbnail(id)
        if (register) covers.remember(Entry("/dm3/en/$id", "Test", cover))
        val client = OkHttpClient.Builder()
            .addInterceptor(covers)
            .addInterceptor { chain ->
                val request = chain.request()
                val url = request.url.toString()
                requests.add(url)
                val builder = Response.Builder().protocol(Protocol.HTTP_1_1).request(request).message("sample")
                when (url) {
                    "$origin/dm3/en/$id" -> builder.code(detailStatus)
                        .body("""<h1>Test</h1><video class="player" data-poster="$poster"></video>""".toResponseBody())
                    poster -> builder.code(200).body("ok".toResponseBody("image/jpeg".toMediaType()))
                    else -> builder.code(503).body("offline".toResponseBody())
                }.build()
            }
            .build()
        client.newCall(Request.Builder().url(cover).build()).execute().use { assertEquals(200, it.code) }
    }

    @Test
    fun lookupUsesExactPathAndPreservesPosterQueryAfterOrdinaryImagesFail() {
        val poster = "$cdn/real/cover-n.jpg?v=42"
        load("abc-01", 200, poster)
        assertEquals(5, requests.size)
        assertEquals(listOf("$origin/dm3/en/abc-01", poster), requests.takeLast(2))
    }

    @Test
    fun verificationPausesLookupsAndUnknownOrUntrustedAddressesAreIgnored() {
        val other = "https://other.invalid/preview.jpg"
        assertThrows(IOException::class.java) { load("abc-01", 200, other, register = false) }
        assertEquals(3, requests.size)
        assertThrows(IOException::class.java) { load("abc-02", 200, other) }
        assertTrue(other !in requests)
        assertThrows(IOException::class.java) { load("abc-03", 403, other) }
        assertThrows(IOException::class.java) { load("abc-04", 200, "$cdn/real/p.jpg") }
        assertEquals(2, requests.count { it.startsWith(origin) })
    }
}
