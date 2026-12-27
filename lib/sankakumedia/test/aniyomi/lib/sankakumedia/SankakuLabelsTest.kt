package aniyomi.lib.sankakumedia

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SankakuLabelsTest {
    private fun post(fields: String) = SankakuPost.parse(
        Json.parseToJsonElement("""{"id":"P","file_type":"video/mp4",$fields}""").jsonObject,
    )!!

    @Test
    fun actualTitlesWinAndPlaceholdersDoNotHideMoreUsefulFields() {
        assertEquals("Original", post(""""title":"Original","title_en":"English","tags":["red_flower"]""").title)
        assertEquals("花园", post(""""title":"视频 #P","title_zh":"花园","title_en":"Garden"""").title)
        assertEquals("Garden", post(""""title":"  ","name":"Garden"""").title)
        assertEquals("red flower · 视频 #P", post(""""title":"#P","tags":["red_flower"]""").title)
    }

    @Test
    fun useMeaningfulTagsEvenWithoutATypedRole() {
        val post =
            post(
                """
                "tags":[{"type":1,"name":"unknown_artist"},{"type":6,"name":"blue_hill"}],
                "tag_names":[null,123,"tagme","artist_request","Blue_Hill","blue hill","red_sky"]
                """.trimIndent(),
            )
        assertEquals("Blue Hill · red sky · 视频 #P", post.title)
        assertEquals(listOf("blue_hill", "red_sky"), post.tags)
        assertNull(post.author)
        assertEquals("lake · 视频 #P", post(""""tags":[{"type":6,"name":"lake"}]""").title)
    }

    @Test
    fun anonymousAndSparseEntriesUseDurationOrDimensionsWithoutInventingAnAuthor() {
        val hidden = """"is_anonymous":true,"author":{"display_name":"Private"}"""
        val clip = post("""$hidden,"duration":3723.7,"width":1920,"height":1080""")
        assertEquals("1:02:03 · 1920×1080 · 视频 #P", clip.title)
        assertEquals("0:08 · 视频 #P", post("""$hidden,"video_duration":8""").title)
        assertEquals("视频 #P", post("""$hidden,"video_duration":"NaN","height":-1""").title)
        val image = SankakuPost.parse(
            Json.parseToJsonElement("""{"id":"I","file_type":"image/webp","width":900,"height":600,"duration":5}""").jsonObject,
        )!!
        assertEquals("900×600 · 图片 #I", image.title)
        assertFalse(clip.title.contains("Private"))
    }

    @Test
    fun collectionLabelsFollowThePostIdEvenWithoutAThumbnailOrMimeType() {
        val raw =
            """
            {"id":"C","post_ids":["A","B","C","D","E"],"previews":[
              {"id":"B","title":"Real title","preview_url":"//v.sankakucomplex.com/b.jpg"},
              {"id":"A","tag_names":["quiet_lake"]},
              {"id":"C","tags":[{"type":4,"name":"hero"}]},
              {"id":"E","title":"Hidden","isBlacklisted":true}
            ]}
            """.trimIndent()
        val collection = SankakuCollection.parse(Json.parseToJsonElement(raw).jsonObject)!!
        assertEquals("帖子 1 · quiet lake · #A", collection.postTitle(0))
        assertEquals("帖子 2 · Real title · #B", collection.postTitle(1))
        assertEquals("帖子 3 · hero · #C", collection.postTitle(2))
        assertEquals("帖子 4 · #D", collection.postTitle(3))
        assertEquals("帖子 5 · #E", collection.postTitle(4))
        assertNull(collection.previews["A"]?.url)
        assertEquals("https://v.sankakucomplex.com/b.jpg", collection.previews["B"]?.url)
    }
}
