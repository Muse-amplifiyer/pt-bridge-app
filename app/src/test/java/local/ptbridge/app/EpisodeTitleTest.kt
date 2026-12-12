package local.ptbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pack/series episode title resolution: the requested video's own
 * title from the meta videos list, not the pack name.
 */
class EpisodeTitleTest {

    private val packMeta = """
        {"meta": {
          "id": "mp-example:1",
          "name": "Example Mega Pack",
          "videos": [
            {"id": "mp-example:1:1", "title": "First Scene Title",
             "season": 1, "episode": 1},
            {"id": "mp-example:1:2", "title": "Second Scene Title",
             "season": 1, "episode": 2}
          ]
        }}
    """.trimIndent()

    @Test
    fun parseMetaReadsNameAndVideos() {
        val meta = BridgeLogic.parseMeta(packMeta)!!
        assertEquals("Example Mega Pack", meta.name)
        assertEquals(2, meta.videos.size)
        assertEquals("First Scene Title", meta.videos[0].title)
        assertEquals(1, meta.videos[0].season)
        assertEquals(2, meta.videos[1].episode)
    }

    @Test
    fun exactIdMatchWins() {
        val meta = BridgeLogic.parseMeta(packMeta)!!
        assertEquals(
            "Second Scene Title",
            BridgeLogic.episodeTitleFor(meta, "mp-example:1:2")
        )
    }

    @Test
    fun seasonEpisodeFieldsMatchWhenIdsDiffer() {
        val meta = BridgeLogic.parseMeta(
            """
            {"meta": {"name": "Pack", "videos": [
              {"id": "other-a", "title": "Alpha", "season": 1, "episode": 1},
              {"id": "other-b", "name": "Beta", "season": "1", "episode": "2"}
            ]}}
            """.trimIndent()
        )!!
        assertEquals("Beta", BridgeLogic.episodeTitleFor(meta, "mp-x:1:2"))
    }

    @Test
    fun videoIdTrailingNumbersMatch() {
        val meta = BridgeLogic.parseMeta(
            """
            {"meta": {"name": "Pack", "videos": [
              {"id": "vid:2:3", "title": "Gamma"}
            ]}}
            """.trimIndent()
        )!!
        assertEquals("Gamma", BridgeLogic.episodeTitleFor(meta, "mp-x:2:3"))
        assertNull(BridgeLogic.episodeTitleFor(meta, "mp-x:2:4"))
    }

    @Test
    fun noMatchReturnsNull() {
        val meta = BridgeLogic.parseMeta(packMeta)!!
        assertNull(BridgeLogic.episodeTitleFor(meta, "mp-example:9:9"))
        assertNull(BridgeLogic.episodeTitleFor(meta, "mp-example"))
    }

    @Test
    fun parentIdsStripNumericSegmentsOnly() {
        assertEquals(
            listOf("mp-example:1", "mp-example"),
            BridgeLogic.parentIds("mp-example:1:1")
        )
        assertEquals(
            listOf("stash:abc"),
            BridgeLogic.parentIds("stash:abc:1")
        )
        // A plain numeric item id must not degrade to its prefix.
        assertEquals(emptyList<String>(), BridgeLogic.parentIds("porndb:12345"))
        assertEquals(emptyList<String>(), BridgeLogic.parentIds("pt:prt:1164858")
            .filter { it == "pt" })
    }

    @Test
    fun episodeSearchTitlePrefixesStudioToken() {
        assertEquals(
            "Example First Scene Title",
            BridgeLogic.episodeSearchTitle("Example Mega Pack", "First Scene Title")
        )
        // Studio already in the episode title: no duplication.
        assertEquals(
            "Example First Scene",
            BridgeLogic.episodeSearchTitle("Example Mega Pack", "Example First Scene")
        )
        assertEquals(
            "First Scene Title",
            BridgeLogic.episodeSearchTitle(null, "First Scene Title")
        )
    }

    @Test
    fun cleanTitleDropsPackWords() {
        val queries = BridgeLogic.cleanTitle("Example Mega Pack")
        assertTrue(queries.none { it.contains("Mega") || it.contains("Pack") })
        val episodeQueries = BridgeLogic.cleanTitle(
            BridgeLogic.episodeSearchTitle(
                "Example Mega Pack", "Performer Name Scene Title"
            )
        )
        assertEquals("Example Performer Name Scene Title", episodeQueries.first())
        assertTrue(episodeQueries.none { it == "Mega Pack" })
    }

    @Test
    fun parseMetaRejectsEmpty() {
        assertNull(BridgeLogic.parseMeta("{}"))
        assertNull(BridgeLogic.parseMeta("not json"))
        assertNull(BridgeLogic.parseMeta("""{"meta": {"name": ""}}"""))
    }
}
