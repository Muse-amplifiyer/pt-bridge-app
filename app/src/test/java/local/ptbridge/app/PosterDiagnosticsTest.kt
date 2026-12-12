package local.ptbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PosterDiagnosticsTest {

    @Test
    fun thumbUrlShapeMasksAccountLikeParts() {
        val shape = Easynews.thumbUrlShape(
            "https://thumbnails-secretacct9.example.com/" +
                "prv-abc123/thumbs-"
        )!!
        // Raw account-like label and path runs never appear.
        assertFalse(shape.contains("secretacct9"))
        assertFalse(shape.contains("abc123"))
        assertFalse(shape.contains("thumbnails-secretacct9"))
        assertTrue(shape.contains("scheme=https"))
        assertTrue(shape.contains("host=<label:"))
        assertTrue(shape.contains(".example.com"))
        assertTrue(shape.contains("path=/<3>-<6>/<6>-"))
        assertTrue(shape.contains("trailing=dash"))
    }

    @Test
    fun thumbUrlShapeKeepsGenericHostAndSlash() {
        val shape = Easynews.thumbUrlShape(
            "https://members.example.com/thumbnails/"
        )!!
        assertTrue(shape.contains("host=members.example.com"))
        assertTrue(shape.contains("path=/<10>/"))
        assertTrue(shape.contains("trailing=slash"))
        assertTrue(shape.contains("queryParams=0"))
    }

    @Test
    fun thumbUrlShapeEmptyAndIp() {
        assertNull(Easynews.thumbUrlShape(""))
        assertNull(Easynews.thumbUrlShape("   "))
        val shape = Easynews.thumbUrlShape("http://192.168.1.50:8080/x-")!!
        assertFalse(shape.contains("192"))
        assertTrue(shape.contains("port=<4>"))
        assertTrue(shape.contains("trailing=dash"))
    }

    @Test
    fun attrNameHistogramCountsNamesOnly() {
        val xml = """
            <rss><channel>
            <item><title>A</title>
              <newznab:attr name="size" value="123"/>
              <newznab:attr name="coverurl" value="https://x/y.jpg"/>
              <newznab:attr value="1" name="category"/>
            </item>
            <item><title>B</title>
              <newznab:attr name="size" value="456"/>
              <newznab:attr name="weird name!" value="zzz"/>
            </item>
            </channel></rss>
        """.trimIndent()
        val hist = BridgeLogic.attrNameHistogram(xml)
        assertEquals(2, hist["size"])
        assertEquals(1, hist["coverurl"])
        assertEquals(1, hist["category"])
        assertEquals(1, hist["<other>"])
        assertFalse(hist.keys.any { it.contains("http") })
    }

    @Test
    fun censusClassificationLooseImageAndArchive() {
        val xml = """
            <?xml version="1.0"?>
            <nzb>
            <file subject="[1/3] &quot;release.part01.rar&quot; yEnc">
              <segments><segment bytes="1000">a@x</segment></segments>
            </file>
            <file subject="[2/3] &quot;screenshots.rar&quot; yEnc">
              <segments><segment bytes="2000">b@x</segment></segments>
            </file>
            <file subject="[3/3] &quot;preview.jpg&quot; yEnc">
              <segments>
                <segment bytes="300">c@x</segment>
                <segment bytes="200">d@x</segment>
              </segments>
            </file>
            </nzb>
        """.trimIndent()
        val o = BridgeLogic.classifyNzbCensus(xml)
        assertEquals(3, o.optInt("fileCount"))
        assertEquals(1, o.optInt("looseImageCount"))
        assertEquals(500L, o.optLong("looseImageBytes"))
        assertEquals(2, o.optInt("looseImageSegments"))
        assertEquals(2, o.optInt("archiveCount"))
        assertEquals(1, o.optInt("imageNamedArchiveCount"))
        assertFalse(o.optBoolean("videoPresent"))
    }

    @Test
    fun censusClassificationDirectVideo() {
        val xml = """
            <nzb>
            <file subject="&quot;movie.1080p.mkv&quot; yEnc">
              <segments><segment bytes="9999">a@x</segment></segments>
            </file>
            <file subject="&quot;cover.png&quot; yEnc">
              <segments><segment bytes="111">b@x</segment></segments>
            </file>
            <file subject="&quot;movie.par2&quot; yEnc">
              <segments><segment bytes="10">c@x</segment></segments>
            </file>
            </nzb>
        """.trimIndent()
        val o = BridgeLogic.classifyNzbCensus(xml)
        assertEquals(1, o.optInt("videoCount"))
        assertTrue(o.optBoolean("videoPresent"))
        assertEquals(1, o.optInt("looseImageCount"))
        assertEquals(1, o.optInt("par2Count"))
        assertEquals(0, o.optInt("archiveCount"))
    }
}
