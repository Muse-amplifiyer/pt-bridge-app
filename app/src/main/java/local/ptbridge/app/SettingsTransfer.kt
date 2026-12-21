package local.ptbridge.app

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Complete settings snapshot used for import/export. Contains secrets. */
data class SettingsSnapshot(
    val indexers: List<Indexer>,
    val nntpProviders: List<NntpProvider>,
    val easynewsUsername: String,
    val easynewsPassword: String,
    val easynewsEnabled: Boolean,
    val sourceBase: String,
    val secondSourceBases: List<String>,
    val token: String,
    val port: Int,
    val autostart: Boolean
) {
    /** Counts only — safe for dialogs and logs. */
    fun summary(): String {
        val sourceCount = (if (sourceBase.isNotEmpty()) 1 else 0) +
            secondSourceBases.size
        return "${indexers.size} indexer(s), ${nntpProviders.size} NNTP " +
            "provider(s), $sourceCount source addon URL(s), Easynews " +
            "search ${if (easynewsEnabled) "on" else "off"}, token " +
            "included, port $port, start on boot " +
            (if (autostart) "on" else "off")
    }
}

open class SettingsTransferException(message: String) : Exception(message)

class SettingsPassphraseRequiredException :
    SettingsTransferException("This settings file is encrypted.")

data class ParsedSettingsImport(
    val snapshot: SettingsSnapshot,
    val encrypted: Boolean,
    val exportedAt: String
)

/**
 * Settings file format, version 1.
 *
 * The file contains every key/password by design (the user asked for a
 * complete move-to-another-phone export). Plain files are therefore
 * sensitive. With a passphrase, the settings JSON is encrypted with
 * AES-256-GCM; the key is derived with PBKDF2-HMAC-SHA256. The KDF is
 * implemented directly over UTF-8 passphrase bytes so the result does
 * not depend on a platform provider's char-to-byte conversion.
 */
object SettingsTransfer {
    private const val APP_ID = "pt-bridge"
    private const val EXPORT_VERSION = 1
    private const val KDF_ITERATIONS = 600_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BYTES = 32
    private const val GCM_TAG_BITS = 128
    private val AAD = "pt-bridge-settings-v1".toByteArray(StandardCharsets.UTF_8)
    private val TOKEN_RE = Regex("[A-Za-z0-9_-]{8,128}")

    fun exportJson(snapshot: SettingsSnapshot, passphrase: CharArray?): String {
        val settings = snapshotToJson(snapshot)
        val envelope = JSONObject()
        envelope.put("app", APP_ID)
        envelope.put("exportVersion", EXPORT_VERSION)
        envelope.put("exportedAt", Instant.now().toString())

        if (passphrase == null || passphrase.isEmpty()) {
            envelope.put("encrypted", false)
            envelope.put("settings", settings)
            return envelope.toString(2)
        }

        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val key = deriveKey(passphrase, salt, KDF_ITERATIONS)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.updateAAD(AAD)
            val ciphertext = cipher.doFinal(
                settings.toString().toByteArray(StandardCharsets.UTF_8)
            )
            val encryption = JSONObject()
            encryption.put("algorithm", "AES-256-GCM")
            encryption.put("kdf", "PBKDF2-HMAC-SHA256")
            encryption.put("iterations", KDF_ITERATIONS)
            encryption.put("salt", encodeBase64(salt))
            encryption.put("iv", encodeBase64(iv))
            envelope.put("encrypted", true)
            envelope.put("encryption", encryption)
            envelope.put("ciphertext", encodeBase64(ciphertext))
            return envelope.toString(2)
        } finally {
            key.fill(0)
        }
    }

    /**
     * Parse and fully validate an import file. Nothing is applied by
     * this function; callers apply the returned snapshot atomically
     * only after user confirmation.
     */
    fun parseImport(text: String, passphrase: CharArray?): ParsedSettingsImport {
        val envelope = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw SettingsTransferException("That file is not a PT Bridge settings file.")
        }
        if (requiredString(envelope, "app", maxLength = 100) != APP_ID) {
            throw SettingsTransferException("That file is not a PT Bridge settings file.")
        }
        val version = requiredInt(envelope, "exportVersion")
        if (version != EXPORT_VERSION) {
            throw SettingsTransferException(
                "Unsupported settings file version $version."
            )
        }
        val exportedAt = requiredString(envelope, "exportedAt", maxLength = 100)
        val encrypted = requiredBoolean(envelope, "encrypted")

        val settings = if (!encrypted) {
            requiredObject(envelope, "settings")
        } else {
            if (passphrase == null || passphrase.isEmpty()) {
                throw SettingsPassphraseRequiredException()
            }
            decryptSettings(envelope, passphrase)
        }
        return ParsedSettingsImport(
            snapshot = snapshotFromJson(settings),
            encrypted = encrypted,
            exportedAt = exportedAt
        )
    }

    private fun decryptSettings(
        envelope: JSONObject,
        passphrase: CharArray
    ): JSONObject {
        val encryption = requiredObject(envelope, "encryption")
        if (requiredString(encryption, "algorithm", maxLength = 100) !=
            "AES-256-GCM" ||
            requiredString(encryption, "kdf", maxLength = 100) !=
            "PBKDF2-HMAC-SHA256"
        ) {
            throw SettingsTransferException(
                "Unsupported encryption in that settings file."
            )
        }
        val iterations = requiredInt(encryption, "iterations")
        if (iterations !in 10_000..2_000_000) {
            throw SettingsTransferException(
                "Unsupported encryption settings in that file."
            )
        }
        val salt = decodeBase64(
            requiredString(encryption, "salt", maxLength = 1000),
            "salt"
        )
        val iv = decodeBase64(
            requiredString(encryption, "iv", maxLength = 1000),
            "initialization vector"
        )
        val ciphertext = decodeBase64(
            requiredString(envelope, "ciphertext", maxLength = 4_000_000),
            "ciphertext"
        )
        if (salt.size !in 16..64 || iv.size !in 12..16 ||
            ciphertext.isEmpty()
        ) {
            throw SettingsTransferException(
                "That encrypted settings file is damaged."
            )
        }

        val key = deriveKey(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.updateAAD(AAD)
            val plaintext = try {
                cipher.doFinal(ciphertext)
            } catch (e: AEADBadTagException) {
                throw SettingsTransferException(
                    "Wrong passphrase, or that settings file is damaged."
                )
            }
            return try {
                JSONObject(String(plaintext, StandardCharsets.UTF_8))
            } catch (e: Exception) {
                throw SettingsTransferException(
                    "That encrypted settings file is damaged."
                )
            }
        } finally {
            key.fill(0)
        }
    }

    private fun snapshotToJson(snapshot: SettingsSnapshot): JSONObject {
        val settings = JSONObject()
        val indexers = JSONArray()
        for (indexer in snapshot.indexers) indexers.put(indexer.toJson())
        settings.put("indexers", indexers)

        val providers = JSONArray()
        for (provider in snapshot.nntpProviders) providers.put(provider.toJson())
        settings.put("nntpProviders", providers)

        val easynews = JSONObject()
        easynews.put("username", snapshot.easynewsUsername)
        easynews.put("password", snapshot.easynewsPassword)
        easynews.put("enabled", snapshot.easynewsEnabled)
        settings.put("easynewsSearch", easynews)

        settings.put(
            "sourceAddonManifestUrl",
            manifestUrl(snapshot.sourceBase)
        )
        val secondUrls = JSONArray()
        for (base in snapshot.secondSourceBases) {
            secondUrls.put(manifestUrl(base))
        }
        settings.put("secondSourceAddonManifestUrls", secondUrls)
        settings.put("token", snapshot.token)
        settings.put("port", snapshot.port)
        settings.put("autostart", snapshot.autostart)
        return settings
    }

    private fun manifestUrl(base: String): String {
        val clean = base.trim().trimEnd('/')
        return if (clean.isEmpty()) "" else "$clean/manifest.json"
    }

    private fun snapshotFromJson(settings: JSONObject): SettingsSnapshot {
        val indexerArray = requiredArray(settings, "indexers", maxLength = 100)
        val indexers = mutableListOf<Indexer>()
        val indexerIds = HashSet<String>()
        for (i in 0 until indexerArray.length()) {
            val o = indexerArray.optJSONObject(i)
                ?: throw SettingsTransferException("Invalid indexer entry in settings file.")
            val id = requiredString(o, "id", maxLength = 200).trim()
            if (id.isEmpty() || !indexerIds.add(id)) {
                throw SettingsTransferException("Invalid or duplicate indexer id in settings file.")
            }
            indexers.add(
                Indexer(
                    id = id,
                    name = requiredString(o, "name", maxLength = 500),
                    apiUrl = requiredString(o, "apiUrl", maxLength = 10_000),
                    apiKey = requiredString(o, "apiKey", maxLength = 10_000),
                    category = optionalString(o, "category", "6000", 100),
                    enabled = optionalBoolean(o, "enabled", false),
                    searchEnabled = requiredBoolean(o, "searchEnabled"),
                    searchCategory = requiredString(o, "searchCategory", maxLength = 100),
                    bridgeEnabled = requiredBoolean(o, "bridgeEnabled"),
                    bridgeCategory = requiredString(o, "bridgeCategory", maxLength = 100),
                    // Absent in pre-1.5.0 exports: browse defaults on.
                    browseEnabled = optionalBoolean(o, "browseEnabled", true),
                    // Absent in older exports: grabs default on,
                    // except the browse-only DrunkenSlug preset.
                    grabEnabled = optionalBoolean(
                        o, "grabEnabled", id != "drunkenslug"
                    )
                )
            )
        }

        val providerArray = requiredArray(settings, "nntpProviders", maxLength = 100)
        val providers = mutableListOf<NntpProvider>()
        val providerIds = HashSet<String>()
        for (i in 0 until providerArray.length()) {
            val o = providerArray.optJSONObject(i)
                ?: throw SettingsTransferException("Invalid NNTP provider entry in settings file.")
            val id = requiredString(o, "id", maxLength = 200).trim()
            if (id.isEmpty() || !providerIds.add(id)) {
                throw SettingsTransferException("Invalid or duplicate NNTP provider id in settings file.")
            }
            providers.add(
                NntpProvider(
                    id = id,
                    name = requiredString(o, "name", maxLength = 500),
                    serverString = requiredString(o, "serverString", maxLength = 10_000),
                    enabled = requiredBoolean(o, "enabled")
                )
            )
        }

        val easynews = requiredObject(settings, "easynewsSearch")
        val secondUrlArray = requiredArray(
            settings,
            "secondSourceAddonManifestUrls",
            maxLength = 100
        )
        val secondBases = mutableListOf<String>()
        for (i in 0 until secondUrlArray.length()) {
            val value = secondUrlArray.opt(i)
            if (value !is String || value.length > 10_000) {
                throw SettingsTransferException("Invalid second source URL in settings file.")
            }
            val base = normalizeSourceBase(value)
            if (base.isEmpty()) {
                throw SettingsTransferException("Invalid second source URL in settings file.")
            }
            if (base !in secondBases) secondBases.add(base)
        }

        val token = requiredString(settings, "token", maxLength = 128)
        if (!TOKEN_RE.matches(token)) {
            throw SettingsTransferException("Invalid token in settings file.")
        }
        val port = requiredInt(settings, "port")
        if (port !in 1024..65535) {
            throw SettingsTransferException("Invalid port in settings file.")
        }

        return SettingsSnapshot(
            indexers = indexers,
            nntpProviders = providers,
            easynewsUsername = requiredString(easynews, "username", maxLength = 10_000),
            easynewsPassword = requiredString(easynews, "password", maxLength = 10_000),
            easynewsEnabled = requiredBoolean(easynews, "enabled"),
            sourceBase = normalizeSourceBase(
                requiredString(settings, "sourceAddonManifestUrl", maxLength = 10_000)
            ),
            secondSourceBases = secondBases,
            token = token,
            port = port,
            autostart = requiredBoolean(settings, "autostart")
        )
    }

    private fun requiredObject(parent: JSONObject, key: String): JSONObject {
        if (!parent.has(key) || parent.isNull(key)) {
            throw SettingsTransferException("Settings file is missing \"$key\".")
        }
        return parent.optJSONObject(key)
            ?: throw SettingsTransferException("Settings file field \"$key\" is invalid.")
    }

    private fun requiredArray(
        parent: JSONObject,
        key: String,
        maxLength: Int
    ): JSONArray {
        if (!parent.has(key) || parent.isNull(key)) {
            throw SettingsTransferException("Settings file is missing \"$key\".")
        }
        val array = parent.optJSONArray(key)
            ?: throw SettingsTransferException("Settings file field \"$key\" is invalid.")
        if (array.length() > maxLength) {
            throw SettingsTransferException("Settings file field \"$key\" is too large.")
        }
        return array
    }

    private fun requiredString(
        parent: JSONObject,
        key: String,
        maxLength: Int
    ): String {
        if (!parent.has(key) || parent.isNull(key)) {
            throw SettingsTransferException("Settings file is missing \"$key\".")
        }
        val value = parent.opt(key)
        if (value !is String || value.length > maxLength) {
            throw SettingsTransferException("Settings file field \"$key\" is invalid.")
        }
        return value
    }

    private fun optionalString(
        parent: JSONObject,
        key: String,
        fallback: String,
        maxLength: Int
    ): String =
        if (!parent.has(key) || parent.isNull(key)) fallback
        else requiredString(parent, key, maxLength)

    private fun requiredBoolean(parent: JSONObject, key: String): Boolean {
        if (!parent.has(key) || parent.isNull(key)) {
            throw SettingsTransferException("Settings file is missing \"$key\".")
        }
        val value = parent.opt(key)
        if (value !is Boolean) {
            throw SettingsTransferException("Settings file field \"$key\" is invalid.")
        }
        return value
    }

    private fun optionalBoolean(
        parent: JSONObject,
        key: String,
        fallback: Boolean
    ): Boolean =
        if (!parent.has(key) || parent.isNull(key)) fallback
        else requiredBoolean(parent, key)

    private fun requiredInt(parent: JSONObject, key: String): Int {
        if (!parent.has(key) || parent.isNull(key)) {
            throw SettingsTransferException("Settings file is missing \"$key\".")
        }
        val value = parent.opt(key)
        val number = value as? Number
            ?: throw SettingsTransferException("Settings file field \"$key\" is invalid.")
        val asLong = number.toLong()
        if (number.toDouble() != asLong.toDouble() ||
            asLong < Int.MIN_VALUE || asLong > Int.MAX_VALUE
        ) {
            throw SettingsTransferException("Settings file field \"$key\" is invalid.")
        }
        return asLong.toInt()
    }

    private fun encodeBase64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    private fun decodeBase64(value: String, label: String): ByteArray =
        try {
            Base64.getDecoder().decode(value)
        } catch (e: IllegalArgumentException) {
            throw SettingsTransferException(
                "That encrypted settings file has invalid $label data."
            )
        }

    /** PBKDF2-HMAC-SHA256 for one 32-byte block, UTF-8 passphrase. */
    private fun deriveKey(
        passphrase: CharArray,
        salt: ByteArray,
        iterations: Int
    ): ByteArray {
        val passwordBytes = String(passphrase).toByteArray(StandardCharsets.UTF_8)
        try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(passwordBytes, "HmacSHA256"))
            mac.update(salt)
            // Block index 1, big-endian. KEY_BYTES equals the HMAC
            // output length, so one block is the whole derived key.
            var u = mac.doFinal(byteArrayOf(0, 0, 0, 1))
            val result = u.copyOf()
            repeat(iterations - 1) {
                u = mac.doFinal(u)
                for (i in result.indices) {
                    result[i] = (result[i].toInt() xor u[i].toInt()).toByte()
                }
            }
            u.fill(0)
            return result
        } finally {
            passwordBytes.fill(0)
        }
    }
}
