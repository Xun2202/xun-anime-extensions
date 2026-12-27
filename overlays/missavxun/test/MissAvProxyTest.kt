package eu.kanade.tachiyomi.animeextension.all.missavxun

import aniyomi.lib.m3u8server.M3u8HttpServer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy

class MissAvProxyTest {
    private val agent = "Sample player"
    private val referer = "https://missav.live/"
    private val bytes = ByteArray(188 * 4) { if (it % 188 == 0) 0x47 else 0x01 }
    private val local = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()

    private fun get(url: String): Response = local.newCall(Request.Builder().url(url).build()).execute()

    // Real local HTTP, with all upstream traffic served by a deterministic fixture.
    private fun withServer(test: (M3u8HttpServer) -> Unit) {
        val remote = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val builder = Response.Builder().request(request).code(200).message("sample").protocol(Protocol.HTTP_1_1)
            val body = when (request.url.encodedPath) {
                "/master" -> "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nchild?list=1".toResponseBody()
                "/child" -> {
                    builder.request(request.newBuilder().url("https://media.invalid/redirected/child").build())
                    "\uFEFF  #EXTM3U\r\n #EXTINF:3,\r\n chunk.ts?from=stream.m3u8&v=a%2Bb\r\n#EXT-X-ENDLIST".toResponseBody()
                }
                "/redirected/chunk.ts" -> {
                    if (request.url.queryParameter("v") != "a+b" || request.header("Referer") != referer ||
                        request.header("User-Agent") != agent
                    ) builder.code(400)
                    bytes.toResponseBody()
                }
                "/denied" -> {
                    builder.code(403)
                    "denied".toResponseBody()
                }
                "/limited" -> {
                    builder.code(429)
                    "slow down".toResponseBody()
                }
                "/bad-segment" -> "#EXTM3U\n#EXTINF:2,\nerror.ts\n#EXT-X-ENDLIST".toResponseBody()
                "/json" -> """{"error":"offline"}""".toResponseBody()
                else -> "<html>error</html>".toResponseBody()
            }
            builder.body(body).build()
        }.build()
        val server = M3u8HttpServer(remote)
        try {
            server.start()
            test(server)
        } finally {
            server.stop()
        }
    }

    @Test
    fun redirectNestedPlaylistAndEncodedSegmentRetainHeaders() = withServer { server ->
        val root = server.createLocalUrl("https://video.invalid/master", referer, agent)
        val master = get(root).use { it.body.string() }
        val child = master.lines().single { it.contains("/m3u8?") }
        val list = get(child).use { it.body.string() }
        assertTrue(list.startsWith("#EXTM3U"))
        val segment = list.lines().single { it.contains("/segment?") }
        get(segment).use {
            assertEquals(200, it.code)
            assertArrayEquals(bytes, it.body.bytes())
        }
    }

    @Test
    fun errorBodiesAreNotMediaAndOriginalFailuresStayVisible() = withServer { server ->
        fun stream(path: String) = get(server.createLocalUrl("https://video.invalid/$path"))
        stream("denied").use { assertEquals(403, it.code) }
        stream("limited").use { assertEquals(429, it.code) }
        stream("html").use { assertTrue(it.code in 500..599) }
        stream("json").use { assertTrue(it.code in 500..599) }
        val bad = stream("bad-segment").use { it.body.string() }
        get(bad.lines().single { it.contains("/segment?") }).use { assertTrue(it.code in 500..599) }
    }
}
