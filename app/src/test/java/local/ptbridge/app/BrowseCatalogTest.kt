package local.ptbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Browse catalogs (v1.5.0): caps category-tree parsing, genre
 * label -> category mapping with the 6000 default first, browse
 * URL building, cache keys, manifest catalog shape, and the
 * per-indexer browse toggle's JSON round-trip.
 */
class BrowseCatalogTest {

    // NZBFinder-shaped caps: XXX tree with the verified subcats,
    // plus Movies/TV trees around it.
    private val capsXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <caps>
          <limits max="100" default="100"/>
          <categories>
            <category id="2000" name="Movies">
              <subcat id="2030" name="SD"/>
              <subcat id="2040" name="HD"/>
              <subcat id="2045" name="UHD"/>
            </category>
            <category id="5000" name="TV">
              <subcat id="5030" name="SD"/>
              <subcat id="5040" name="HD"/>
            </category>
            <category id="6000" name="XXX">
              <subcat id="6010" name="DVD"/>
              <subcat id="6030" name="SD"/>
              <subcat id="6040" name="HD"/>
              <subcat id="6045" name="UHD"/>
              <subcat id="6046" name="VR"/>
              <subcat id="6047" name="OnlyFans"/>
              <subcat id="6048" name="JAV"/>
              <subcat id="6050" name="Pack"/>
              <subcat id="6060" name="Imageset"/>
              <subcat id="6999" name="Other"/>
            </category>
            <category id="8000" name="Other"/>
          </categories>
        </caps>
    """.trimIndent()

    @Test
    fun capsParsingReadsTree() {
        val categories = BridgeLogic.parseCapsCategories(capsXml)
        assertEquals(
            listOf("2000", "5000", "6000", "8000"),
            categories.map { it.id }
        )
        val xxx = categories.first { it.id == "6000" }
        assertEquals("XXX", xxx.name)
        assertEquals(
            listOf(
                "6010", "6030", "6040", "6045", "6046",
                "6047", "6048", "6050", "6060", "6999"
            ),
            xxx.subcategories.map { it.id }
        )
        assertEquals(
            listOf(
                "DVD", "SD", "HD", "UHD", "VR",
                "OnlyFans", "JAV", "Pack", "Imageset", "Other"
            ),
            xxx.subcategories.map { it.name }
        )
        // Self-closing root with no subcats survives.
        assertTrue(categories.first { it.id == "8000" }.subcategories.isEmpty())
        assertEquals(4 + 3 + 2 + 10, BridgeLogic.categoryCount(categories))
    }

    @Test
    fun capsParsingToleratesAttrOrderAndJunk() {
        val xml = """
            <caps><categories>
              <category name="Movies &amp; More" id="2000">
                <subcat name="HD" id="2040"/>
                <subcat id="x" name="Bad"/>
              </category>
              <category id="6000" name="XXX"></category>
              <category id="6000" name="Duplicate"/>
            </categories></caps>
        """.trimIndent()
        val categories = BridgeLogic.parseCapsCategories(xml)
        assertEquals(listOf("2000", "6000"), categories.map { it.id })
        assertEquals("Movies & More", categories[0].name)
        assertEquals(listOf("2040"), categories[0].subcategories.map { it.id })
        assertTrue(BridgeLogic.parseCapsCategories("<caps/>").isEmpty())
        assertTrue(BridgeLogic.parseCapsCategories("not xml").isEmpty())
    }

    @Test
    fun genreLabelsAndDefaultFirst() {
        val categories = BridgeLogic.parseCapsCategories(capsXml)
        val options = BridgeLogic.browseOptions(categories)
        // Default (6000) first: clients open Discover on the
        // first genre option.
        assertEquals("XXX", options.first().label)
        assertEquals("6000", options.first().categoryId)
        val byLabel = options.associate { it.label to it.categoryId }
        assertEquals("6040", byLabel["XXX · HD"])
        assertEquals("6047", byLabel["XXX · OnlyFans"])
        assertEquals("6048", byLabel["XXX · JAV"])
        assertEquals("2040", byLabel["Movies · HD"])
        assertEquals("2000", byLabel["Movies"])
        assertEquals("8000", byLabel["Other"])
        // Every label unique (mapping stays unambiguous).
        assertEquals(options.size, byLabel.size)
    }

    @Test
    fun genreLabelMappingFallsBackToDefault() {
        val categories = BridgeLogic.parseCapsCategories(capsXml)
        assertEquals(
            "6040",
            BridgeLogic.browseCategoryId(categories, "XXX · HD")
        )
        assertEquals(
            "6000", BridgeLogic.browseCategoryId(categories, null)
        )
        assertEquals(
            "6000", BridgeLogic.browseCategoryId(categories, "")
        )
        assertEquals(
            "6000",
            BridgeLogic.browseCategoryId(categories, "No Such Genre")
        )
        // No 6000 tree (e.g. Althub): default is the first root.
        val noXxx = categories.filter { it.id != "6000" }
        assertEquals(
            "2000", BridgeLogic.browseCategoryId(noXxx, null)
        )
        assertEquals(
            "Movies",
            BridgeLogic.defaultBrowseOption(noXxx)?.label
        )
    }

    @Test
    fun fallbackTreeHasXxxBranch() {
        val fallback = BridgeLogic.fallbackCategories()
        val xxx = fallback.firstOrNull { it.id == "6000" }
        assertTrue(xxx != null)
        assertEquals(
            listOf(
                "6010", "6030", "6040", "6045", "6046",
                "6047", "6048", "6050", "6060", "6999"
            ),
            xxx!!.subcategories.map { it.id }
        )
        assertEquals(
            "6000", BridgeLogic.browseCategoryId(fallback, null)
        )
    }

    @Test
    fun browseCatalogManifestShape() {
        val indexer = Indexer(
            "nzbfinder", "NZBFinder", "https://nzbfinder.ws/api", "key"
        )
        val catalog = BridgeLogic.browseCatalog(
            indexer, BridgeLogic.parseCapsCategories(capsXml)
        )
        assertEquals("movie", catalog.getString("type"))
        assertEquals("browse-nzbfinder", catalog.getString("id"))
        assertEquals("NZBFinder Browse", catalog.getString("name"))
        val extra = catalog.getJSONArray("extra")
        assertEquals(2, extra.length())
        // Genre + skip, neither required, and NO search extra:
        // Discover/Home list the catalog and render the grid.
        assertEquals("genre", extra.getJSONObject(0).getString("name"))
        assertFalse(extra.getJSONObject(0).optBoolean("isRequired", false))
        assertEquals("skip", extra.getJSONObject(1).getString("name"))
        assertFalse(extra.getJSONObject(1).optBoolean("isRequired", false))
        val options = extra.getJSONObject(0).getJSONArray("options")
        assertEquals("XXX", options.getString(0))
        val labels = (0 until options.length()).map { options.getString(it) }
        assertTrue("XXX · HD" in labels)
        assertTrue("Movies · UHD" in labels)
    }

    @Test
    fun browseUrlHasNoQueryAndMapsSkipToOffset() {
        val url = BridgeLogic.browseSearchUrl(
            "https://nzbfinder.ws/api/", "6040", 200, 100, "key123"
        )
        assertEquals(
            "https://nzbfinder.ws/api?t=search&cat=6040" +
                "&extended=1&limit=100&offset=200&apikey=key123",
            url
        )
        assertFalse(url.contains("&q="))
        // Negative skip clamps to the first page.
        assertTrue(
            BridgeLogic.browseSearchUrl(
                "https://nzbfinder.ws/api", "6000", -50, 100, "k"
            ).contains("&offset=0&")
        )
    }

    @Test
    fun browseCacheKeyPerSourceCategoryOffset() {
        assertEquals(
            "nzbfinder|6040|200",
            BridgeLogic.browseCacheKey("nzbfinder", "6040", 200)
        )
        assertEquals(
            "nzbfinder|6040|0",
            BridgeLogic.browseCacheKey("nzbfinder", "6040", -1)
        )
        assertFalse(
            BridgeLogic.browseCacheKey("nzbfinder", "6040", 0) ==
                BridgeLogic.browseCacheKey("nzbfinder", "6000", 0)
        )
    }

    @Test
    fun categoriesJsonRoundTrip() {
        val categories = BridgeLogic.parseCapsCategories(capsXml)
        val restored = BridgeLogic.categoriesFromJson(
            BridgeLogic.categoriesToJson(categories)
        )
        assertEquals(categories, restored)
        assertTrue(BridgeLogic.categoriesFromJson("junk").isEmpty())
        assertTrue(BridgeLogic.categoriesFromJson("[]").isEmpty())
    }

    @Test
    fun browseToggleDefaultsOnAndRoundTrips() {
        val indexer = Indexer(
            "nzbfinder", "NZBFinder", "https://nzbfinder.ws/api", "key"
        )
        assertTrue(indexer.browseEnabled)
        indexer.browseEnabled = false
        val restored = Indexer.fromJson(indexer.toJson())
        assertEquals(false, restored?.browseEnabled)
        // Pre-1.5.0 settings JSON has no browseEnabled field.
        val legacy = indexer.toJson()
        legacy.remove("browseEnabled")
        assertEquals(true, Indexer.fromJson(legacy)?.browseEnabled)
    }

    @Test
    fun drunkenSlugPresetIsBrowseOnly() {
        val presets = Indexer.presets().associateBy { it.id }
        val ds = presets["drunkenslug"]
        assertTrue(ds != null)
        assertEquals("https://drunkenslug.com/api", ds!!.apiUrl)
        assertTrue(ds.browseEnabled)
        assertFalse(ds.grabEnabled)
        assertFalse(ds.searchEnabled)
        assertFalse(ds.bridgeEnabled)
        // Existing presets keep grabbing by default.
        assertTrue(presets["nzbfinder"]!!.grabEnabled)
        assertTrue(presets["crawler"]!!.grabEnabled)
        assertTrue(presets["althub"]!!.grabEnabled)
    }

    @Test
    fun grabToggleMigrationDefaults() {
        val ds = Indexer.presets().first { it.id == "drunkenslug" }
        val dsLegacy = ds.toJson()
        dsLegacy.remove("grabEnabled")
        assertEquals(false, Indexer.fromJson(dsLegacy)?.grabEnabled)
        val finder = Indexer.presets().first { it.id == "nzbfinder" }
        val finderLegacy = finder.toJson()
        finderLegacy.remove("grabEnabled")
        assertEquals(true, Indexer.fromJson(finderLegacy)?.grabEnabled)
        // Explicit value round-trips both ways.
        ds.grabEnabled = true
        assertEquals(true, Indexer.fromJson(ds.toJson())?.grabEnabled)
    }

    @Test
    fun rankResolvedPrefersExactTitleAndClosestSize() {
        fun item(title: String, size: Long) = BridgeLogic.NzbItem(
            title = title,
            guid = title,
            nzbUrl = "https://example.invalid/$title",
            size = size,
            pubDate = "",
            category = ""
        )
        val release = "Studio.26.12.12.Performer.Name.Scene.Title.XXX.1080p.HEVC.x265.PRT"
        val ranked = BridgeLogic.rankResolvedItems(
            release,
            1_000_000_000L,
            listOf(
                item("Completely.Different.Release.1080p", 1_000_000_000L),
                item(
                    "Studio.26.12.12.Performer.Name.Scene.Title.XXX.720p.PRT",
                    500_000_000L
                ),
                item(release, 1_050_000_000L),
                item(release, 1_000_000_000L)
            )
        )
        // Exact title first, closest size among exact matches;
        // wrong-title item filtered out entirely.
        assertEquals(2, ranked.size)
        assertEquals(1_000_000_000L, ranked[0].size)
        assertEquals(1_050_000_000L, ranked[1].size)
        assertEquals(release, ranked[0].title)
        assertEquals(
            BridgeLogic.exactTitleKey(release),
            BridgeLogic.exactTitleKey(ranked[0].title)
        )
    }
}
