package dev.lacia.server

import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Per-user model credentials, encrypted at rest (HOSTED_LOOP_PLAN.md §7, Layer C).
 *
 * Envelope shape: one master key (the KEK) and AES-256-GCM per value, with a fresh
 * 12-byte IV per encryption. The stored format is `v1:<keyId>:<iv b64u>:<ciphertext b64u>`
 * where `<keyId>` is a digest of the master key, so a rotated or foreign key makes a row
 * *detectably* unreadable instead of lying about it.
 *
 * The honest boundary, restated from the plan: Layer C protects stored credentials from
 * database compromise — NOT from the operator, who holds the master key and could unwrap
 * it. That operator-in-the-reader-set fact is the same fact §7's "unavoidable row"
 * records for content during processing.
 */
object VaultCrypto {

    const val FORMAT = "v1"

    fun generateKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }

    /** Stable fingerprint of the master key; stored beside each credential. */
    fun keyIdFor(key: SecretKey): String =
        MessageDigest.getInstance("SHA-256").digest(key.encoded).joinToString("") { "%02x".format(it) }.take(16)

    fun encrypt(key: SecretKey, plaintext: ByteArray): String {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext)
        val encoded = Base64.getUrlEncoder().withoutPadding()
        return "$FORMAT:${keyIdFor(key)}:${encoded.encodeToString(iv)}:${encoded.encodeToString(ciphertext)}"
    }

    fun decrypt(key: SecretKey, encoded: String): ByteArray {
        val parts = encoded.split(":")
        if (parts.size != 4 || parts[0] != FORMAT) throw IllegalArgumentException("unknown vault format")
        val encoded = Base64.getUrlDecoder()
        val iv = encoded.decode(parts[2])
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return cipher.doFinal(encoded.decode(parts[3]))
    }
}

/** The settings one user's agent uses, stored encrypted, applied at decide time. */
data class ModelConfig(
    val baseUrl: String,
    val model: String,
    val apiKey: String,
)

/** Hex master key from `LACIA_VAULT_KEY`, else a 0600 key file under ~/.lacia. */
object VaultKeys {

    fun resolve(): SecretKey {
        val fromEnv = System.getenv("LACIA_VAULT_KEY")?.trim().orEmpty()
        if (fromEnv.isNotEmpty()) {
            val bytes = fromEnv.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray()
            if (bytes.size == 32) return SecretKeySpec(bytes, "AES")
            System.err.println("LACIA_VAULT_KEY is not 64 hex characters; falling back to the key file")
        }
        val dir = Path.of(System.getProperty("user.home"), ".lacia")
        val file = dir.resolve("server-vault.key")
        if (Files.exists(file)) return SecretKeySpec(Files.readAllBytes(file), "AES")
        val key = VaultCrypto.generateKey()
        Files.createDirectories(dir)
        Files.write(file, key)
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        println("vault master key generated at $file — back it up; without it, saved credentials are unreadable")
        return SecretKeySpec(key, "AES")
    }
}

/**
 * The vault itself: one credential per user (the panel overwrites it), unwrapped only
 * inside the server process at decide time. A row whose keyId does not match loads as
 * null — the dashboard then shows it as unreadable, repairable only by re-saving.
 */
class CredentialVault(private val data: Db, private val masterKey: SecretKey) {

    private val keyId = VaultCrypto.keyIdFor(masterKey)

    fun save(userId: Long, config: ModelConfig) {
        val payload = JSONObject()
            .put("baseUrl", config.baseUrl.trimEnd('/'))
            .put("model", config.model)
            .put("apiKey", config.apiKey)
            .toString()
        val encrypted = VaultCrypto.encrypt(masterKey, payload.toByteArray(Charsets.UTF_8))
        data.use { connection ->
            connection.prepareStatement(
                "INSERT INTO llm_credentials(user_id, settings_enc, key_id, updated_at) VALUES (?, ?, ?, ?) " +
                    "ON CONFLICT (user_id) DO UPDATE SET settings_enc = excluded.settings_enc, key_id = excluded.key_id, updated_at = excluded.updated_at",
            ).use {
                it.setLong(1, userId)
                it.setString(2, encrypted)
                it.setString(3, keyId)
                it.setString(4, Secrets.now())
                it.executeUpdate()
            }
        }
    }

    /** The user's config, or null (absent, or unreadable under this master key). */
    fun load(userId: Long): ModelConfig? = data.use { connection ->
        connection.prepareStatement("SELECT settings_enc, key_id FROM llm_credentials WHERE user_id = ?").use {
            it.setLong(1, userId)
            it.executeQuery().use { rows ->
                if (!rows.next()) return null
                if (rows.getString(2) != keyId) {
                    System.err.println("credential row for user $userId is unreadable under this vault key (key id mismatch); re-save from the dashboard")
                    return null
                }
                return runCatching {
                    val payload = JSONObject(VaultCrypto.decrypt(masterKey, rows.getString(1)).toString(Charsets.UTF_8))
                    ModelConfig(
                        baseUrl = payload.optString("baseUrl"),
                        model = payload.optString("model"),
                        apiKey = payload.optString("apiKey"),
                    )
                }.onFailure { System.err.println("credential row for user $userId failed to decrypt: ${it.message}") }
                    .getOrNull()
            }
        }
    }

    /** The dashboard's read-back: settings visible, the key answered only by its presence. */
    fun summary(userId: Long): JSONObject? {
        val config = load(userId) ?: return null
        return JSONObject()
            .put("baseUrl", config.baseUrl)
            .put("model", config.model)
            .put("hasApiKey", config.apiKey.isNotBlank())
            .put("source", "personal")
    }

    fun delete(userId: Long): Boolean = data.use { connection ->
        connection.prepareStatement("DELETE FROM llm_credentials WHERE user_id = ?").use {
            it.setLong(1, userId)
            return it.executeUpdate() == 1
        }
    }

    // ---- The server default model ------------------------------------------------
    // Stored in server_knobs, encrypted with the same master key as personal
    // credentials: an operator-entered key is not readable from a database copy. It is
    // the fallback between a device owner's personal config and the deployment env.

    fun saveServerDefault(config: ModelConfig) {
        val payload = JSONObject()
            .put("baseUrl", config.baseUrl.trimEnd('/'))
            .put("model", config.model)
            .put("apiKey", config.apiKey)
            .toString()
        val encrypted = VaultCrypto.encrypt(masterKey, payload.toByteArray(Charsets.UTF_8))
        data.use { connection ->
            connection.prepareStatement(
                "INSERT INTO server_knobs(key, value) VALUES ('server_model', ?) " +
                    "ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            ).use {
                it.setString(1, encrypted)
                it.executeUpdate()
            }
        }
    }

    fun loadServerDefault(): ModelConfig? = data.use { connection ->
        connection.prepareStatement("SELECT value FROM server_knobs WHERE key = 'server_model'").use {
            it.executeQuery().use { rows ->
                if (!rows.next()) return null
                val encoded = rows.getString(1)
                if (!encoded.startsWith(VaultCrypto.FORMAT + ":" + keyId + ":")) {
                    System.err.println("stored server model is unreadable under this vault key; re-save it or clear it")
                    return null
                }
                return runCatching {
                    val payload = JSONObject(VaultCrypto.decrypt(masterKey, encoded).toString(Charsets.UTF_8))
                    ModelConfig(
                        baseUrl = payload.optString("baseUrl"),
                        model = payload.optString("model"),
                        apiKey = payload.optString("apiKey"),
                    )
                }.onFailure { System.err.println("stored server model failed to decrypt: ${it.message}") }
                    .getOrNull()
            }
        }
    }

    fun serverDefaultSummary(): JSONObject? {
        val config = loadServerDefault() ?: return null
        return JSONObject()
            .put("baseUrl", config.baseUrl)
            .put("model", config.model)
            .put("hasApiKey", config.apiKey.isNotBlank())
            .put("source", "stored")
    }

    fun deleteServerDefault(): Boolean = data.use { connection ->
        connection.prepareStatement("DELETE FROM server_knobs WHERE key = 'server_model'").use {
            it.executeUpdate() == 1
        }
    }
}
