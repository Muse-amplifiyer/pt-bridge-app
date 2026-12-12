package local.ptbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTransferTest {

    private fun dummySnapshot() = SettingsSnapshot(
        indexers = listOf(
            Indexer(
                id = "nzbfinder",
                name = "NZBFinder",
                apiUrl = "https://example.invalid/api",
                apiKey = "dummy-indexer-key",
                category = "6000",
                enabled = true,
                searchEnabled = true,
                searchCategory = "",
                bridgeEnabled = true,
                bridgeCategory = "6000"
            ),
            Indexer(
                id = "custom-1",
                name = "Custom",
                apiUrl = "https://example.invalid/custom/api",
                apiKey = "dummy-custom-key",
                category = "6040",
                enabled = true,
                searchEnabled = false,
                searchCategory = "2000",
                bridgeEnabled = true,
                bridgeCategory = "6040"
            )
        ),
        nntpProviders = listOf(
            NntpProvider(
                id = "provider-1",
                name = "Provider One",
                serverString = "nntps://dummy:secret@example.invalid:563/10",
                enabled = true
            ),
            NntpProvider(
                id = "provider-2",
                name = "Provider Two",
                serverString = "nntps://dummy2:secret2@example.invalid:563/5",
                enabled = false
            )
        ),
        easynewsUsername = "dummy-user",
        easynewsPassword = "dummy-password",
        easynewsEnabled = true,
        sourceBase = "https://example.invalid/source/config",
        secondSourceBases = listOf(
            "https://example.invalid/second/config/p/1"
        ),
        token = "0123456789abcdef01234567",
        port = 8977,
        autostart = true
    )

    @Test
    fun plainRoundTripPreservesEverything() {
        val snapshot = dummySnapshot()
        val exported = SettingsTransfer.exportJson(snapshot, null)
        val parsed = SettingsTransfer.parseImport(exported, null)
        assertFalse(parsed.encrypted)
        assertEquals(snapshot, parsed.snapshot)
    }

    @Test
    fun encryptedRoundTripPreservesEverything() {
        val snapshot = dummySnapshot()
        val exported = SettingsTransfer.exportJson(
            snapshot,
            "correct horse battery staple".toCharArray()
        )
        assertFalse(exported.contains("dummy-indexer-key"))
        assertFalse(exported.contains("dummy-password"))
        assertThrows(SettingsPassphraseRequiredException::class.java) {
            SettingsTransfer.parseImport(exported, null)
        }
        assertThrows(SettingsTransferException::class.java) {
            SettingsTransfer.parseImport(
                exported,
                "wrong passphrase".toCharArray()
            )
        }
        val parsed = SettingsTransfer.parseImport(
            exported,
            "correct horse battery staple".toCharArray()
        )
        assertTrue(parsed.encrypted)
        assertEquals(snapshot, parsed.snapshot)
    }

    @Test
    fun malformedFilesAreRejected() {
        assertThrows(SettingsTransferException::class.java) {
            SettingsTransfer.parseImport("not json", null)
        }
        assertThrows(SettingsTransferException::class.java) {
            SettingsTransfer.parseImport(
                """{"app":"pt-bridge","exportVersion":99,""" +
                    """"exportedAt":"now","encrypted":false,"settings":{}}""",
                null
            )
        }
    }
}
