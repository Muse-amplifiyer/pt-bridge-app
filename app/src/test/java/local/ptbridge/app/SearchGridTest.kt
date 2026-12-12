package local.ptbridge.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Search grid: preview-image extraction from Newznab/Easynews
 * results, and merging per-source releases into one capped,
 * deduped, fairly-shared grid.
 */
class SearchGridTest {

    private fun itemXml(extra: String): String = """
        <rss><channel><item>
          <title>Studio.26.01.01.First.Last.Scene.1080p</title>
          <guid>https://indexer.example/details/abc123</guid>
          <pubDate>Thu, 01 Jan 2026 00:00:00 +0000</pubDate>
          <enclosure url="https://indexer.example/api?t=get&amp;id=abc123&amp;apikey=SECRET" length="1000" type="application/x-nzb"/>
          <newznab:attr name="size" value="1000"/>
          <newznab:attr name="category" value="6000"/>
          $extra
        </item></channel></rss>
    """.trimIndent()

    @Test
    fun coverUrlAttrExtracted() {
        val items = BridgeLogic.parseNewznabXml(
            itemXml(
                """<newznab:attr name="coverurl" value="https://img.example/cover.jpg"/>"""
            )
        )
        assertEquals(1, items.size)
        assertEquals("https://img.example/cover.jpg", items[0].imageUrl)
        assertEquals("abc123", items[0].guid)
    }

    @Test
    fun previewBeatsCoverAndAttrOrderFlips() {
        val items = BridgeLogic.parseNewznabXml(
            itemXml(
                """
                <newznab:attr value="https://img.example/cover.jpg" name="coverurl"/>
                <newznab:attr value="https://img.example/shot.jpg" name="preview"/>
                """.trimIndent()
            )
        )
        assertEquals("https://img.example/shot.jpg", items[0].imageUrl)
    }

    @Test
    fun mediaThumbnailAndContentExtracted() {
        val thumb = BridgeLogic.parseNewznabXml(
            itemXml(
                """<media:thumbnail url="https://img.example/t.jpg"/>"""
            )
        )
        assertEquals("https://img.example/t.jpg", thumb[0].imageUrl)

        val content = BridgeLogic.parseNewznabXml(
            itemXml(
                """<media:content url="https://img.example/c.jpg" type="image/jpeg"/>"""
            )
        )
        assertEquals("https://img.example/c.jpg", content[0].imageUrl)
    }

    @Test
    fun imageEnclosureDoesNotStealNzbUrl() {
        val xml = """
            <rss><channel><item>
              <title>Studio.Scene.1080p</title>
              <enclosure url="https://img.example/shot.jpg" type="image/jpeg"/>
              <enclosure url="https://indexer.example/get/xyz.nzb" type="application/x-nzb"/>
            </item></channel></rss>
        """.trimIndent()
        val items = BridgeLogic.parseNewznabXml(xml)
        assertEquals(1, items.size)
        assertEquals("https://indexer.example/get/xyz.nzb", items[0].nzbUrl)
        assertEquals("https://img.example/shot.jpg", items[0].imageUrl)
    }

    @Test
    fun noImageAnywhereMeansEmpty() {
        val items = BridgeLogic.parseNewznabXml(itemXml(""))
        assertEquals("", items[0].imageUrl)
    }

    @Test
    fun descriptionImgIsLastResort() {
        val items = BridgeLogic.parseNewznabXml(
            itemXml(
                """<description>&lt;img src="https://img.example/d.jpg"/&gt;</description>"""
            )
        )
        assertEquals("https://img.example/d.jpg", items[0].imageUrl)
    }

    private fun candidate(
        source: String,
        sourceOrder: Int,
        score: Int,
        order: Int,
        title: String,
        size: Long,
        container: Boolean = false
    ) = BridgeLogic.SearchCandidate(
        sourceId = source,
        sourceOrder = sourceOrder,
        score = score,
        container = container,
        order = order,
        dedupeKey = BridgeLogic.dedupeKey(source, title, size, order),
        meta = JSONObject().put("name", title)
    )

    @Test
    fun identicalReleaseDedupedAcrossSources() {
        val merged = BridgeLogic.mergeSearchCandidates(
            listOf(
                candidate("a", 0, 3, 0, "Studio.Scene.1080p", 1000),
                candidate("b", 1, 3, 0, "Studio Scene 1080p", 1000),
                candidate("b", 1, 2, 1, "Studio.Other.1080p", 2000)
            )
        )
        assertEquals(2, merged.size)
        assertEquals("a", merged[0].sourceId)
    }

    @Test
    fun unknownSizeNeverDedupesOnTitleAlone() {
        val merged = BridgeLogic.mergeSearchCandidates(
            listOf(
                candidate("a", 0, 3, 0, "Studio.Scene", 0),
                candidate("b", 1, 3, 0, "Studio.Scene", 0)
            )
        )
        assertEquals(2, merged.size)
    }

    @Test
    fun relevanceThenContainerOrdering() {
        val merged = BridgeLogic.mergeSearchCandidates(
            listOf(
                candidate("a", 0, 2, 0, "Low", 1),
                candidate("a", 0, 3, 1, "HighPacked", 2),
                candidate("b", 1, 3, 0, "HighMp4", 3, container = true)
            )
        )
        assertEquals(
            listOf("HighMp4", "HighPacked", "Low"),
            merged.map { it.meta.optString("name") }
        )
    }

    @Test
    fun fairnessCapSharesGridAcrossSources() {
        val many = (0 until 90).map {
            candidate("a", 0, 3, it, "A$it", 1000L + it)
        }
        val few = (0 until 30).map {
            candidate("b", 1, 3, it, "B$it", 5000L + it)
        }
        val merged = BridgeLogic.mergeSearchCandidates(many + few, cap = 100)
        assertEquals(100, merged.size)
        // B gets its fair share instead of being flooded out by A.
        assertEquals(30, merged.count { it.sourceId == "b" })
        assertEquals(70, merged.count { it.sourceId == "a" })
    }

    @Test
    fun easynewsThumbnailFieldParsedDefensively() {
        val body = """
            {"downURL":"https://members.easynews.com/dl","dlFarm":"farm",
             "dlPort":"443","results":1,"returned":1,"hidden":0,
             "data":[{"0":"hash1","10":"Studio.Scene","11":".mp4",
               "4":"1 GB","14":"10:00","rawSize":1000,"fullres":"1080p",
               "ts":1700000000,
               "thumbURL":"https://thumbs.example/hash1.jpg"}]}
        """.trimIndent()
        val parsed = Easynews.parseResponse(body)
        assertEquals(1, parsed.items.size)
        assertEquals(
            "https://thumbs.example/hash1.jpg",
            parsed.items[0].thumbnailUrl
        )
        assertTrue(parsed.itemKeys.contains("thumbURL"))
    }

    @Test
    fun easynewsThumbnailConstructedFromTopLevelThumbUrl() {
        val body = """
            {"downURL":"https://members.easynews.com/dl","dlFarm":"farm",
             "dlPort":"443","thumbURL":"https://thumbs.example/thumbnails-abc/",
             "results":1,"returned":1,"hidden":0,
             "data":[{"0":"abcdef1234","10":"Love is in the web",
               "11":".mkv","4":"1 GB","14":"10:00","rawSize":1000,
               "fullres":"1080p","ts":1700000000}]}
        """.trimIndent()
        val parsed = Easynews.parseResponse(body)
        assertTrue(parsed.hasThumbUrl)
        assertEquals(
            "https://thumbs.example/thumbnails-abc/abc/" +
                "pr-abcdef1234.jpg/th-Love%20is%20in%20the%20web.jpg",
            parsed.items[0].thumbnailUrl
        )
    }

    @Test
    fun easynewsWithoutThumbnailFieldStaysEmpty() {
        val body = """
            {"downURL":"https://members.easynews.com/dl","dlFarm":"farm",
             "dlPort":"443","data":[{"0":"hash1","10":"Studio.Scene",
               "11":".mp4","rawSize":1000}]}
        """.trimIndent()
        val parsed = Easynews.parseResponse(body)
        assertEquals("", parsed.items[0].thumbnailUrl)
    }

    @Test
    fun imageProxyIdLeaksNothingAndSniffsTypes() {
        val id = ImageProxy.register(
            "https://img.example/shot.jpg?apikey=SECRET",
            "nzbfinder", "NZBFinder", ImageProxy.AuthKind.INDEXER
        )
        assertTrue(id.matches(Regex("[0-9a-f]{24}")))
        assertTrue(!id.contains("SECRET"))
        assertEquals(
            "image/jpeg",
            ImageProxy.sniffContentType(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0)
            )
        )
        assertEquals(
            "image/png",
            ImageProxy.sniffContentType(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0)
            )
        )
        assertEquals(
            null,
            ImageProxy.sniffContentType("<html>login</html>".toByteArray())
        )
    }
}
