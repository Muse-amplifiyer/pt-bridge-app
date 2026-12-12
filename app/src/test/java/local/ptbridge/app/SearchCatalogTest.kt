package local.ptbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Per-source search catalogs (v1.4.1): manifest catalog shape,
 * poster host fallback, and release-id shape diagnostics.
 */
class SearchCatalogTest {

    @Test
    fun oneCatalogPerSourceWithSearchExtra() {
        val catalogs = BridgeLogic.searchCatalogs(
            listOf(
                "nzbfinder" to "NZBFinder",
                "crawler" to "Usenet-Crawler",
                "easynews" to "Easynews"
            )
        )
        assertEquals(3, catalogs.length())
        val first = catalogs.getJSONObject(0)
        assertEquals("movie", first.getString("type"))
        assertEquals("usenet-nzbfinder", first.getString("id"))
        assertEquals("NZBFinder", first.getString("name"))
        val extra = first.getJSONArray("extra")
        assertEquals(2, extra.length())
        assertEquals("search", extra.getJSONObject(0).getString("name"))
        // Search extra must NOT be required: required extras keep
        // the catalog out of Discover/Home, which is where the
        // poster grid lives (v1.4.3).
        assertTrue(!extra.getJSONObject(0).optBoolean("isRequired", false))
        assertEquals("skip", extra.getJSONObject(1).getString("name"))
        assertTrue(!extra.getJSONObject(1).optBoolean("isRequired", false))
        assertEquals(
            "usenet-easynews",
            catalogs.getJSONObject(2).getString("id")
        )
    }

    @Test
    fun legacyMergedCatalogIdShape() {
        // No source configured: manifest declares the legacy merged
        // catalog so the addon stays installable before setup.
        val catalogs = BridgeLogic.searchCatalogs(
            listOf("search" to "Usenet Indexers")
        )
        assertEquals(1, catalogs.length())
        assertEquals(
            "usenet-search",
            catalogs.getJSONObject(0).getString("id")
        )
    }

    @Test
    fun effectiveHostPrefersHeaderThenSocketThenLoopback() {
        assertEquals(
            "192.168.1.50:8977",
            BridgeLogic.effectiveHost("192.168.1.50:8977", "10.0.0.2", 8977)
        )
        assertEquals(
            "192.168.1.50:8977",
            BridgeLogic.effectiveHost(null, "192.168.1.50", 8977)
        )
        assertEquals(
            "127.0.0.1:8977",
            BridgeLogic.effectiveHost("", "127.0.0.1", 8977)
        )
        assertEquals(
            "[fe80::1]:8977",
            BridgeLogic.effectiveHost(null, "fe80::1", 8977)
        )
        assertEquals(
            "127.0.0.1:8977",
            BridgeLogic.effectiveHost(null, null, 8977)
        )
        assertEquals(
            "127.0.0.1:8977",
            BridgeLogic.effectiveHost("  ", "  ", 8977)
        )
    }

    @Test
    fun streamShapeErrorNamesTheFailure() {
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("j:{}".toByteArray(Charsets.UTF_8))
        assertNull(
            BridgeLogic.searchStreamShapeError(
                "nzbsearch:nzbfinder:rel:$payload"
            )
        )
        assertEquals(
            "bad id shape",
            BridgeLogic.searchStreamShapeError("tt1234567")
        )
        assertEquals(
            "bad id shape",
            BridgeLogic.searchStreamShapeError("nzbsearch:nzbfinder:rel")
        )
        // Legacy prefix ids (cached items) are still accepted.
        assertNull(
            BridgeLogic.searchStreamShapeError(
                "ptsearch:nzbfinder:rel:$payload"
            )
        )
        assertEquals(
            "bad payload encoding",
            BridgeLogic.searchStreamShapeError(
                "nzbsearch:nzbfinder:rel:!!!not-base64!!!"
            )
        )
    }

    @Test
    fun releaseSourceIdParsedForLogs() {
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("e:{}".toByteArray(Charsets.UTF_8))
        assertEquals(
            "easynews",
            BridgeLogic.searchReleaseSourceId(
                "nzbsearch:easynews:rel:$payload"
            )
        )
        assertNull(BridgeLogic.searchReleaseSourceId("mp-pack:1:1"))
    }
}

class RelevanceWebTermTest {

    @Test
    fun webIsAContentTermNotAQualityTag() {
        assertEquals(
            listOf("love", "web"),
            Relevance.terms("love is in the web")
        )
        // WEB-DL tag shapes never produce a "web" term.
        assertEquals(
            listOf("love", "blind", "s02e07", "h", "264"),
            Relevance.terms("Love.Is.Blind.S02E07.1080p.WEB-DL.H.264")
        )
        assertTrue(
            "web" !in Relevance.terms("Scene.Title.1080p.WEBRip.x265")
        )
        assertTrue(
            "web" !in Relevance.terms("Scene.Title.WEB.DL.720p")
        )
    }

    @Test
    fun loveWebQueryKeepsExactTitleDropsWebDlNoise() {
        val queryTerms = Relevance.terms("love is in the web")
        assertTrue(
            Relevance.keeps(queryTerms, "Love is in the web (2002).mkv")
        )
        assertTrue(
            Relevance.keeps(
                queryTerms, "Love.Is.In.The.Web.2002.1080p.WEB-DL.mkv"
            )
        )
        assertTrue(
            !Relevance.keeps(
                queryTerms,
                "Love.Is.Blind.Habibi.S02E07.1080p.NF.WEB-DL.H.264"
            )
        )
    }

    @Test
    fun longReleaseNamesStillClean() {
        val terms = Relevance.terms(
            "Studio.26.11.27.First.Last.Scene.Title.XXX.1080p.HEVC.x265.PRT"
        )
        assertTrue("studio" in terms && "scene" in terms)
        assertTrue("1080p" !in terms && "hevc" !in terms)
    }
}

class DisplayNameTest {

    @Test
    fun dottedMovieNameWithYear() {
        assertEquals(
            "Love is in the web (2002)",
            BridgeLogic.displayName("Love.is.in.the.web.2002.mkv")
        )
    }

    @Test
    fun sceneReleaseTailStripped() {
        assertEquals(
            "HouseHumpers 26 11 27 Lulu Chu And Liora Vane " +
                "Newlywed Open House",
            BridgeLogic.displayName(
                "HouseHumpers.26.11.27.Lulu.Chu.And.Liora.Vane." +
                    "Newlywed.Open.House.XXX.1080p.HEVC.x265.PRT"
            )
        )
    }

    @Test
    fun groupSuffixAndQualityTailStripped() {
        assertEquals(
            "Love Is Blind Habibi S02E07 Meet The In-laws",
            BridgeLogic.displayName(
                "Love.Is.Blind.Habibi.S02E07.Meet.The.In-laws." +
                    "1080p.NF.WEB-DL.DUAL.DDP5.1.H.264-RAWR"
            )
        )
        assertEquals(
            "Studio Scene Title",
            BridgeLogic.displayName(
                "Studio_Scene_Title_720p_WEBRip_x264-GRP.mp4"
            )
        )
    }

    @Test
    fun plainTitleUnchanged() {
        assertEquals(
            "Some Plain Title",
            BridgeLogic.displayName("Some Plain Title")
        )
    }

    @Test
    fun catalogExtrasAnyCombinationAndOrder() {
        val a = BridgeLogic.parseCatalogExtras("search=love+is&skip=50")
        assertEquals("love is", a["search"])
        assertEquals("50", a["skip"])
        val b = BridgeLogic.parseCatalogExtras("skip=100&genre=All")
        assertEquals("100", b["skip"])
        assertEquals("All", b["genre"])
        assertNull(b["search"])
        val c = BridgeLogic.parseCatalogExtras("genre=Sci-Fi&search=x%20y")
        assertEquals("Sci-Fi", c["genre"])
        assertEquals("x y", c["search"])
        assertTrue(BridgeLogic.parseCatalogExtras("").isEmpty())
        assertTrue(BridgeLogic.parseCatalogExtras("skip").isEmpty())
    }

    @Test
    fun sliceMetasPagesBySkip() {
        val metas = (0 until 120).map {
            org.json.JSONObject().put("id", "m$it")
        }
        assertEquals(50, BridgeLogic.sliceMetas(metas, 0, 50).length())
        assertEquals(
            "m50",
            BridgeLogic.sliceMetas(metas, 50, 50)
                .getJSONObject(0).getString("id")
        )
        assertEquals(20, BridgeLogic.sliceMetas(metas, 100, 50).length())
        assertEquals(0, BridgeLogic.sliceMetas(metas, 120, 50).length())
        assertEquals(0, BridgeLogic.sliceMetas(emptyList(), 0, 50).length())
        assertEquals(50, BridgeLogic.sliceMetas(metas, -5, 50).length())
    }

    @Test
    fun easynewsThumbnailConstruction() {
        // Reference-exact concatenation first, slug RAW: thumbURL
        // is a dash-prefix the shard completes, no slash inserted,
        // no slug encoding (the form earlier builds never tried).
        assertEquals(
            "https://example.com/thumbnails-abc/pr-abcdef.jpg/" +
                "th-My Title (2002).jpg",
            Easynews.constructedThumbnail(
                "https://example.com/thumbnails-", "abcdef",
                "My Title (2002)"
            )
        )
        assertEquals(
            "",
            Easynews.constructedThumbnail("", "abcdef", "x")
        )
        assertEquals(
            "",
            Easynews.constructedThumbnail(
                "https://example.com/thumbs", "ab", "x"
            )
        )
    }

    @Test
    fun easynewsThumbnailVariantsOrdered() {
        val hash = "a".repeat(45)
        val variants = Easynews.thumbnailVariants(
            "https://example.com/thumbnails-", hash,
            "My Title (2002)", "wxyz"
        )
        // Raw, strict-encoded, loose-encoded, short-hash,
        // hash+id, pr-only, pr-only-short, th-only, alternate
        // order, id-as-hash. Distinct and bounded at 10.
        assertEquals(10, variants.size)
        assertEquals(
            "https://example.com/thumbnails-aaa/pr-$hash.jpg/" +
                "th-My Title (2002).jpg",
            variants[0]
        )
        assertTrue(variants[1].contains("th-My%20Title%20%282002%29.jpg"))
        assertTrue(variants[2].contains("th-My%20Title%20(2002).jpg"))
        assertTrue(variants[3].contains("pr-${"a".repeat(41)}.jpg/"))
        assertTrue(variants[4].contains("pr-${hash}wxyz.jpg/"))
        assertEquals(
            "https://example.com/thumbnails-aaa/pr-$hash.jpg",
            variants[5]
        )
        assertTrue(variants[6].endsWith("pr-${"a".repeat(41)}.jpg"))
        assertTrue(variants[7].endsWith("/th-My Title (2002).jpg"))
        assertTrue(
            variants[8].contains("/th-My Title (2002).jpg/pr-")
        )
        assertTrue(variants[9].contains("thumbnails-wxy/pr-wxyz.jpg/"))
        assertEquals(variants.size, variants.distinct().size)
        // Short hash / no id suffix: hash forms collapse away.
        val simple = Easynews.thumbnailVariants(
            "https://example.com/thumbs/", "abcdef", "x"
        )
        assertEquals(
            "https://example.com/thumbs/abc/pr-abcdef.jpg/th-x.jpg",
            simple[0]
        )
        assertEquals(simple.size, simple.distinct().size)
        assertTrue(simple.size <= 10)
        assertEquals(
            "a%20b'c(d)[e]",
            Easynews.looseEncode("a b'c(d)[e]")
        )
    }

    @Test
    fun rewriteUrlHostKeepsPath() {
        assertEquals(
            "http://127.0.0.1:8977/tok/img/abc",
            BridgeLogic.rewriteUrlHost(
                "http://192.168.1.50:8977/tok/img/abc", "127.0.0.1:8977"
            )
        )
        assertEquals(
            "http://192.168.1.50:8977/",
            BridgeLogic.rewriteUrlHost(
                "http://127.0.0.1:8977", "192.168.1.50:8977"
            )
        )
    }
}
