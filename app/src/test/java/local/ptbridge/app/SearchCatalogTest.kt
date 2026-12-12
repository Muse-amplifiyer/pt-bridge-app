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
        val extra = first.getJSONArray("extra").getJSONObject(0)
        assertEquals("search", extra.getString("name"))
        assertTrue(extra.getBoolean("isRequired"))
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
}
