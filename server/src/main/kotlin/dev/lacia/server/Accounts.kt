package dev.lacia.server

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

class AccountsException(message: String) : Exception(message)

/** The outcome of redeeming an email-confirmation token. */
sealed interface EmailVerificationResult {
    data class Verified(val userId: Long) : EmailVerificationResult
    data object Invalid : EmailVerificationResult
    data object Expired : EmailVerificationResult
}

/** The outcome of redeeming a pending email change. */
sealed interface EmailChangeResult {
    data class Changed(val userId: Long, val newEmail: String) : EmailChangeResult
    data object Invalid : EmailChangeResult
    data object Expired : EmailChangeResult
    data object EmailTaken : EmailChangeResult
}

/** Which device a pairing or a device-token issuance produced. */
data class DeviceGrant(
    val deviceId: Long,
    val deviceToken: String,
    val scopes: List<String>,
    /** The per-device Layer A keypair's public half, for sealing transit payload keys. */
    val layerAPublic: ByteArray?,
)

data class DeviceAuth(
    val deviceId: Long,
    val userId: Long,
    val scopes: List<String>,
    /** Layer A: the server side of the device's transit sealing pair, raw 32 bytes. */
    val layerAPrivateRaw: ByteArray?,
    /** Layer B: the device's artifact-sealing public half, raw 32 bytes — server never holds the private. */
    val layerBPubRaw: ByteArray?,
)

/**
 * Argon2id password hashing in the PHC string form
 * `$argon2id$v=19$m=…,t=…,p=…$salt$hash`, so stored hashes stay verifiable and
 * upgradable without a migration note anywhere else.
 */
object Passwords {
    private const val MEMORY_KB = 16_384
    private const val ITERATIONS = 2
    private const val PARALLELISM = 1

    private fun generatorFor(salt: ByteArray): Argon2BytesGenerator = Argon2BytesGenerator().apply {
        init(
            Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withSalt(salt)
                .withParallelism(PARALLELISM)
                .withMemoryAsKB(MEMORY_KB)
                .withIterations(ITERATIONS)
                .build(),
        )
    }

    fun hash(password: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hash = ByteArray(32).also { output -> generatorFor(salt).generateBytes(password.toCharArray(), output, 0, output.size) }
        val encoded = Base64.getUrlEncoder().withoutPadding()
        return "\$argon2id\$v=19\$m=$MEMORY_KB,t=$ITERATIONS,p=$PARALLELISM\$${encoded.encodeToString(salt)}\$${encoded.encodeToString(hash)}"
    }

    fun verify(password: String, encoded: String): Boolean {
        val parts = encoded.split('$')
        if (parts.size != 6 || parts[1] != "argon2id") return false
        return runCatching {
            val salt = Base64.getUrlDecoder().decode(parts[4])
            val expected = Base64.getUrlDecoder().decode(parts[5])
            val candidate = ByteArray(expected.size)
            generatorFor(salt).generateBytes(password.toCharArray(), candidate, 0, candidate.size)
            MessageDigest.isEqual(expected, candidate)
        }.getOrDefault(false)
    }
}

/** Secret material: pairing codes for humans on a phone keyboard, tokens for machines. */
object Secrets {
    /** No I, O, 0 or 1: the code is typed on a phone, and those four lie. */
    private const val PAIRING_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun newPairingCode(): String {
        val random = SecureRandom()
        return buildString { repeat(8) { append(PAIRING_ALPHABET[random.nextInt(PAIRING_ALPHABET.length)]) } }
    }

    fun newDeviceToken(): String =
        "lt_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also { SecureRandom().nextBytes(it) })

    fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun now(): String = Instant.now().toString()

    /** The UTC date (YYYY-MM-DD) — what usage quotas count against. */
    fun today(): String = Instant.now().toString().take(10)

    fun nowPlusMinutes(minutes: Long): String = Instant.now().plusSeconds(minutes * 60).toString()
}

/**
 * Users, devices, pairing codes and device tokens over both dialects (SQLite personal
 * mode, PostgreSQL hosted). Subscriptions and usage metering belong to Phase 2c and do
 * not exist here yet; the schema bootstraps with IF NOT EXISTS so they can join without
 * a destructive migration.
 */
class AccountsStore(private val data: Db) {

    fun createUser(email: String, password: String, displayName: String, emailVerified: Boolean = true): Long {
        val normalized = email.trim().lowercase()
        if (password.length < 8) throw AccountsException("password needs at least 8 characters")
        data.use { connection ->
            val hashed = Passwords.hash(password)
            try {
                connection.prepareStatement(
                    "INSERT INTO users(email, password_hash, status, created_at, email_verified) VALUES (?, ?, 'active', ?, ?)",
                ).use {
                    it.setString(1, normalized)
                    it.setString(2, hashed)
                    it.setString(3, Secrets.now())
                    it.setBoolean(4, emailVerified)
                    it.executeUpdate()
                }
            } catch (conflict: java.sql.SQLException) {
                if (conflict.message?.contains("UNIQUE", ignoreCase = true) == true || conflict.sqlState == "23505") {
                    throw AccountsException("email already registered: $normalized")
                }
                throw conflict
            }
            val userId = connection.prepareStatement("SELECT id FROM users WHERE email = ?").use {
                it.setString(1, normalized)
                it.executeQuery().use { rows ->
                    if (!rows.next()) throw AccountsException("insert vanished")
                    rows.getLong(1)
                }
            }
            // The subscription seeds the account's tier at creation: the admin console's
            // stored default when one exists, the deployment env value otherwise.
            connection.prepareStatement("INSERT INTO subscriptions(user_id, plan, status, period_start, period_end) VALUES (?, ?, 'active', NULL, NULL)").use {
                it.setLong(1, userId)
                it.setString(2, defaultTierOn(connection))
                it.executeUpdate()
            }
            return userId
        }
    }

    // ---- Email change ------------------------------------------------------------
    // Two-step by design: the request stores the new address under a hashed token and the
    // account keeps its old address until that token is redeemed from the new inbox.
    // Requesting again invalidates the previous pending change.

    fun createEmailChange(userId: Long, newEmail: String, ttlMinutes: Long = 24L * 60): String {
        val normalized = newEmail.trim().lowercase()
        val raw = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val hash = Secrets.sha256Hex(raw)
        data.transaction { connection ->
            connection.prepareStatement("DELETE FROM email_changes WHERE user_id = ?").use {
                it.setLong(1, userId)
                it.executeUpdate()
            }
            connection.prepareStatement(
                "INSERT INTO email_changes(token_hash, user_id, new_email, created_at, expires_at, used_at) " +
                    "VALUES (?, ?, ?, ?, ?, NULL)",
            ).use {
                it.setString(1, hash)
                it.setLong(2, userId)
                it.setString(3, normalized)
                it.setString(4, Secrets.now())
                it.setString(5, Secrets.nowPlusMinutes(ttlMinutes))
                it.executeUpdate()
            }
        }
        return raw
    }

    fun redeemEmailChange(raw: String): EmailChangeResult {
        if (raw.isBlank()) return EmailChangeResult.Invalid
        val hash = Secrets.sha256Hex(raw)
        return data.transaction { connection ->
            val row = connection.prepareStatement(
                "SELECT user_id, new_email, expires_at, used_at FROM email_changes WHERE token_hash = ?",
            ).use {
                it.setString(1, hash)
                it.executeQuery().use { rows ->
                    if (!rows.next()) null
                    else Quad(rows.getLong(1), rows.getString(2), rows.getString(3), rows.getString(4))
                }
            } ?: return@transaction EmailChangeResult.Invalid
            if (row.usedAt != null) return@transaction EmailChangeResult.Invalid
            if (row.expiresAt < Secrets.now()) return@transaction EmailChangeResult.Expired
            val taken = connection.prepareStatement("SELECT 1 FROM users WHERE email = ? AND id <> ?").use {
                it.setString(1, row.newEmail)
                it.setLong(2, row.userId)
                it.executeQuery().use { rows -> rows.next() }
            }
            if (taken) {
                connection.prepareStatement("UPDATE email_changes SET used_at = ? WHERE token_hash = ?").use {
                    it.setString(1, Secrets.now())
                    it.setString(2, hash)
                    it.executeUpdate()
                }
                return@transaction EmailChangeResult.EmailTaken
            }
            connection.prepareStatement("UPDATE email_changes SET used_at = ? WHERE token_hash = ?").use {
                it.setString(1, Secrets.now())
                it.setString(2, hash)
                it.executeUpdate()
            }
            connection.prepareStatement("UPDATE users SET email = ? WHERE id = ?").use {
                it.setString(1, row.newEmail)
                it.setLong(2, row.userId)
                it.executeUpdate()
            }
            EmailChangeResult.Changed(row.userId, row.newEmail)
        }
    }

    private data class Quad(
        val userId: Long,
        val newEmail: String,
        val expiresAt: String,
        val usedAt: String?,
    )

    // ---- Email confirmation ------------------------------------------------------
    // The token is stored as a SHA-256 hash and is single-use; the raw value exists only
    // in the emailed link. Creating a new token invalidates the account's old ones.

    fun isEmailVerified(userId: Long): Boolean = data.use { connection ->
        connection.prepareStatement("SELECT email_verified FROM users WHERE id = ?").use {
            it.setLong(1, userId)
            it.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }
    }

    fun markEmailVerified(userId: Long) {
        data.use { connection ->
            connection.prepareStatement("UPDATE users SET email_verified = ? WHERE id = ?").use {
                it.setBoolean(1, true)
                it.setLong(2, userId)
                it.executeUpdate()
            }
        }
    }

    /** Returns the raw token for the email link; only its hash is stored. */
    fun createEmailVerification(userId: Long, ttlMinutes: Long = 24L * 60): String {
        val raw = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val hash = Secrets.sha256Hex(raw)
        data.transaction { connection ->
            connection.prepareStatement("DELETE FROM email_verifications WHERE user_id = ?").use {
                it.setLong(1, userId)
                it.executeUpdate()
            }
            connection.prepareStatement(
                "INSERT INTO email_verifications(token_hash, user_id, created_at, expires_at, used_at) VALUES (?, ?, ?, ?, NULL)",
            ).use {
                it.setString(1, hash)
                it.setLong(2, userId)
                it.setString(3, Secrets.now())
                it.setString(4, Secrets.nowPlusMinutes(ttlMinutes))
                it.executeUpdate()
            }
        }
        return raw
    }

    fun redeemEmailVerification(raw: String): EmailVerificationResult {
        if (raw.isBlank()) return EmailVerificationResult.Invalid
        val hash = Secrets.sha256Hex(raw)
        return data.transaction { connection ->
            val row = connection.prepareStatement(
                "SELECT user_id, expires_at, used_at FROM email_verifications WHERE token_hash = ?",
            ).use {
                it.setString(1, hash)
                it.executeQuery().use { rows ->
                    if (rows.next()) Triple(rows.getLong(1), rows.getString(2), rows.getString(3)) else null
                }
            } ?: return@transaction EmailVerificationResult.Invalid
            val (userId, expiresAt, usedAt) = row
            if (usedAt != null) return@transaction EmailVerificationResult.Invalid
            if (expiresAt < Secrets.now()) return@transaction EmailVerificationResult.Expired
            connection.prepareStatement("UPDATE email_verifications SET used_at = ? WHERE token_hash = ?").use {
                it.setString(1, Secrets.now())
                it.setString(2, hash)
                it.executeUpdate()
            }
            connection.prepareStatement("UPDATE users SET email_verified = ? WHERE id = ?").use {
                it.setBoolean(1, true)
                it.setLong(2, userId)
                it.executeUpdate()
            }
            EmailVerificationResult.Verified(userId)
        }
    }

    fun verifyUserPassword(email: String, password: String): Boolean = data.use { connection ->
        connection.prepareStatement("SELECT password_hash, status FROM users WHERE email = ?").use {
            it.setString(1, email.trim().lowercase())
            it.executeQuery().use { rows ->
                if (!rows.next()) return false
                return rows.getString(2) == "active" && Passwords.verify(password, rows.getString(1))
            }
        }
    }

    fun idByEmail(email: String): Long? = data.use { connection ->
        connection.prepareStatement("SELECT id FROM users WHERE email = ? AND status = 'active'").use {
            it.setString(1, email.trim().lowercase())
            it.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
        }
    }

    /** Returns the plaintext code once; only its hash is stored. Ten minutes to redeem. */
    fun issuePairingCode(email: String): String {
        val userId = idByEmail(email) ?: throw AccountsException("no such user: ${email.trim().lowercase()}")
        val code = Secrets.newPairingCode()
        data.use { connection ->
            connection.prepareStatement("INSERT INTO pairing_codes(code_hash, user_id, created_at, expires_at) VALUES (?, ?, ?, ?)").use {
                it.setString(1, Secrets.sha256Hex(code))
                it.setLong(2, userId)
                it.setString(3, Secrets.now())
                it.setString(4, Secrets.nowPlusMinutes(10))
                it.executeUpdate()
            }
        }
        return code
    }

    /**
     * Single-use redemption: the consumed check runs in the same transaction as the
     * update, so two devices presenting the same code at once get one grant and one
     * rejection, whatever the dialect's write interleaving does. Pairing also generates
     * the Layer A per-device sealing keypair (server holds the private half) and stores
     * the device's Layer B public half when the client brought one.
     */
    fun redeemPairingCode(code: String, deviceName: String, platform: String, layerBPubRaw: ByteArray? = null): DeviceGrant = data.transaction { connection ->
        val codeHash = Secrets.sha256Hex(code)
        connection.prepareStatement("SELECT user_id, expires_at, used_at FROM pairing_codes WHERE code_hash = ?").use {
            it.setString(1, codeHash)
            it.executeQuery().use { rows ->
                if (!rows.next()) throw AccountsException("pairing code is invalid, expired or already used")
                if (rows.getString(3) != null) throw AccountsException("pairing code is invalid, expired or already used")
                if (rows.getString(2) < Secrets.now()) throw AccountsException("pairing code is invalid, expired or already used")
            }
        }
        connection.prepareStatement("UPDATE pairing_codes SET used_at = ? WHERE code_hash = ? AND used_at IS NULL AND expires_at > ?").use {
            it.setString(1, Secrets.now())
            it.setString(2, codeHash)
            it.setString(3, Secrets.now())
            if (it.executeUpdate() != 1) throw AccountsException("pairing code is invalid, expired or already used")
        }
        val userId = connection.prepareStatement("SELECT user_id FROM pairing_codes WHERE code_hash = ?").use {
            it.setString(1, codeHash)
            it.executeQuery().use { rows -> if (!rows.next()) throw AccountsException("pairing code is invalid, expired or already used"); rows.getLong(1) }
        }
        grant(deviceName, platform, userId, connection, layerBPubRaw)
    }

    /** Admin-issued token for harnesses and CLIs: a device is registered without pairing. */
    fun issueDeviceToken(email: String, deviceName: String, platform: String = "cli"): DeviceGrant {
        val userId = idByEmail(email) ?: throw AccountsException("no such user: ${email.trim().lowercase()}")
        return data.transaction { connection -> grant(deviceName, platform, userId, connection, layerBPubRaw = null) }
    }

    /** Revocation takes the raw token; the token's hash is all the store ever held. */
    fun revokeDeviceToken(rawToken: String): Boolean = data.use { connection ->
        connection.prepareStatement("UPDATE device_tokens SET revoked_at = ? WHERE token_hash = ? AND revoked_at IS NULL").use {
            it.setString(1, Secrets.now())
            it.setString(2, Secrets.sha256Hex(rawToken))
            return it.executeUpdate() == 1
        }
    }

    /** Dashboard-side revocation: the device must belong to the session's user (tenancy rule). */
    fun revokeDevice(userId: Long, deviceId: Long): Boolean = data.use { connection ->
        val owned = connection.prepareStatement("SELECT id FROM devices WHERE id = ? AND user_id = ?").use {
            it.setLong(1, deviceId)
            it.setLong(2, userId)
            it.executeQuery().use { rows -> rows.next() }
        }
        if (!owned) return false
        var touched = false
        connection.prepareStatement("UPDATE device_tokens SET revoked_at = ? WHERE device_id = ? AND revoked_at IS NULL").use {
            it.setString(1, Secrets.now())
            it.setLong(2, deviceId)
            touched = it.executeUpdate() > 0
        }
        connection.prepareStatement("UPDATE devices SET status = 'revoked' WHERE id = ?").use {
            it.setLong(1, deviceId)
            it.executeUpdate()
        }
        return touched
    }

    /**
     * The decide call's usage row: user and device come from the device token (never
     * from the payload); token counts from the provider's usage block when it reports
     * any. Called after the decision; it must never fail a decide call.
     */
    fun recordUsage(
        userId: Long,
        deviceId: Long,
        episodeId: String,
        requestId: String,
        outcome: String,
        model: String,
        promptTokens: Int?,
        completionTokens: Int?,
        bytesIn: Long,
        bytesOut: Long,
    ) {
        data.use { connection ->
            connection.prepareStatement(
                "INSERT INTO usage_records(user_id, device_id, episode_id, request_id, outcome, model, prompt_tokens, completion_tokens, bytes_in, bytes_out, at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).use {
                it.setLong(1, userId)
                it.setLong(2, deviceId)
                it.setString(3, episodeId)
                it.setString(4, requestId)
                it.setString(5, outcome)
                it.setString(6, model)
                it.setIntOrNull(7, promptTokens)
                it.setIntOrNull(8, completionTokens)
                it.setLong(9, bytesIn)
                it.setLong(10, bytesOut)
                it.setString(11, Secrets.now())
                it.executeUpdate()
            }
        }
    }

    /** Per-day rollup for the dashboard: steps and token sums of the recent window. */
    fun usageSummary(userId: Long, days: Int): List<String> = data.use { connection ->
        val since = Secrets.nowPlusMinutes(-days.toLong() * 24 * 60)
        connection.prepareStatement(
            "SELECT substr(at, 1, 10) AS day, COUNT(*) AS steps, " +
                "COALESCE(SUM(prompt_tokens), 0) AS tokens_in, COALESCE(SUM(completion_tokens), 0) AS tokens_out, " +
                "COALESCE(SUM(bytes_in), 0) AS bytes_in, COALESCE(SUM(bytes_out), 0) AS bytes_out " +
                "FROM usage_records WHERE user_id = ? AND at >= ? GROUP BY day ORDER BY day DESC",
        ).use {
            it.setLong(1, userId)
            it.setString(2, since)
            it.executeQuery().use { rows ->
                val out = ArrayList<String>()
                while (rows.next()) {
                    out.add(
                        "${rows.getString(1)} steps=${rows.getInt(2)} tokensIn=${rows.getInt(3)} " +
                            "tokensOut=${rows.getInt(4)} bytesIn=${rows.getLong(5)} bytesOut=${rows.getLong(6)}",
                    )
                }
                out
            }
        }
    }

    /** Distinct models this user actually decided with, most recent first (the BYO proof). */
    fun modelsUsed(userId: Long): List<String> = data.use { connection ->
        connection.prepareStatement("SELECT DISTINCT model FROM usage_records WHERE user_id = ? AND model <> '' ORDER BY model").use {
            it.setLong(1, userId)
            it.executeQuery().use { rows ->
                val out = ArrayList<String>()
                while (rows.next()) out.add(rows.getString(1))
                out
            }
        }
    }

    /** Login for the dashboard: one opaque cookie value, server-side expiry. */
    fun createSession(userId: Long, lifetimeMinutes: Long = 7L * 24 * 60): String {
        val session = Secrets.newDeviceToken().removePrefix("lt_")
        data.use { connection ->
            connection.prepareStatement("INSERT INTO sessions(id, user_id, created_at, expires_at) VALUES (?, ?, ?, ?)").use {
                it.setString(1, session)
                it.setLong(2, userId)
                it.setString(3, Secrets.now())
                it.setString(4, Secrets.nowPlusMinutes(lifetimeMinutes))
                it.executeUpdate()
            }
        }
        return session
    }

    /** Session resolution with expiry; expired rows are pruned opportunistically. */
    fun userBySession(session: String): Long? = data.use { connection ->
        connection.prepareStatement("DELETE FROM sessions WHERE expires_at < ?").use {
            it.setString(1, Secrets.now())
            it.executeUpdate()
        }
        connection.prepareStatement("SELECT user_id FROM sessions WHERE id = ? AND expires_at >= ?").use {
            it.setString(1, session)
            it.setString(2, Secrets.now())
            it.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
        }
    }

    fun endSession(session: String): Boolean = data.use { connection ->
        connection.prepareStatement("DELETE FROM sessions WHERE id = ?").use {
            it.setString(1, session)
            return it.executeUpdate() == 1
        }
    }

    fun emailById(userId: Long): String? = data.use { connection ->
        connection.prepareStatement("SELECT email FROM users WHERE id = ?").use {
            it.setLong(1, userId)
            it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    fun episodeIdsOfUser(userId: Long): List<String> = data.use { connection ->
        connection.prepareStatement("SELECT DISTINCT episode_id FROM episode_steps WHERE user_id = ?").use {
            it.setLong(1, userId)
            it.executeQuery().use { rows ->
                val out = ArrayList<String>()
                while (rows.next()) out.add(rows.getString(1))
                out
            }
        }
    }

    // ---- Subscriptions: tiers -------------------------------------------------
    // The stub grew teeth: a plan name per user, tiers defined in Plans with a daily
    // model-call quota, enforced in one connection (heal + status + quota count).

    data class DecisionAccess(
        val allowed: Boolean,
        val tier: String,
        val planStatus: String,
        val dailyQuota: Int,
        val usedToday: Int,
    )

    private fun healSubscription(connection: java.sql.Connection, userId: Long) {
        connection.prepareStatement("SELECT status FROM subscriptions WHERE user_id = ?").use {
            it.setLong(1, userId)
            it.executeQuery().use { rows -> if (rows.next()) return }
        }
        // Self-heal: seed the account's default tier for users created before tiers existed.
        connection.prepareStatement("INSERT INTO subscriptions(user_id, plan, status, period_start, period_end) VALUES (?, ?, 'active', NULL, NULL)").use {
            it.setLong(1, userId)
            it.setString(2, defaultTierOn(connection))
            it.executeUpdate()
        }
    }

    /** One connection decides everything: heal, status, tier, and today's usage count. */
    fun decideAccess(userId: Long): DecisionAccess = data.use { connection ->
        healSubscription(connection, userId)
        val plan = connection.prepareStatement("SELECT plan, status FROM subscriptions WHERE user_id = ?").use {
            it.setLong(1, userId)
            it.executeQuery().use { rows ->
                if (!rows.next()) throw AccountsException("subscription heal did not stick")
                rows.getString(1) to rows.getString(2)
            }
        }
        val tier = Plans.effective(plan.first, tiersOn(connection), defaultTierOn(connection))
        val quotaUsed = connection.prepareStatement(
            "SELECT COUNT(*) FROM usage_records WHERE user_id = ? AND substr(at, 1, 10) = ?",
        ).use {
            it.setLong(1, userId)
            it.setString(2, Secrets.today())
            it.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else 0 }
        }
        DecisionAccess(
            allowed = plan.second == "active" && (tier.dailyQuota < 0 || quotaUsed < tier.dailyQuota),
            tier = tier.name,
            planStatus = plan.second,
            dailyQuota = tier.dailyQuota,
            usedToday = quotaUsed,
        )
    }

    fun tierOf(userId: Long): String? = data.use { connection ->
        connection.prepareStatement("SELECT plan FROM subscriptions WHERE user_id = ?").use {
            it.setLong(1, userId)
            it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    /** Admin-side tier change; the tier must exist in the current (possibly stored) plan. */
    fun setTier(userId: Long, tier: String): Boolean {
        require(tiers().any { it.name == tier }) { "unknown tier: $tier" }
        val healed = decideAccess(userId) // seeds a missing subscription row
        return data.use { connection ->
            connection.prepareStatement("UPDATE subscriptions SET plan = ? WHERE user_id = ?").use {
                it.setString(1, tier)
                it.setLong(2, userId)
                return it.executeUpdate() == 1
            }
        }
    }

    val todayUtc: String get() = Secrets.today()

    fun setSubscriptionStatus(userId: Long, status: String): Boolean {
        require(status in setOf("active", "paused")) { "status is active or paused in the stub" }
        return data.use { connection ->
            connection.prepareStatement("UPDATE subscriptions SET status = ? WHERE user_id = ?").use {
                it.setString(1, status)
                it.setLong(2, userId)
                it.executeUpdate() == 1
            }
        }
    }

    // ---- Roles -----------------------------------------------------------------
    // 'user' by default; 'admin' unlocks the dashboard's management surface. No
    // registration path can mint an admin: only an admin (or the CLI) sets roles.

    fun roleOf(userId: Long): String = data.use { connection ->
        connection.prepareStatement("SELECT role FROM users WHERE id = ?").use {
            it.setLong(1, userId)
            it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else "user" }
        }
    }

    fun setRole(userId: Long, role: String): Boolean {
        require(role in setOf("user", "admin")) { "role is user or admin" }
        return data.use { connection ->
            connection.prepareStatement("UPDATE users SET role = ? WHERE id = ?").use {
                it.setString(1, role)
                it.setLong(2, userId)
                it.executeUpdate() == 1
            }
        }
    }

    fun userIdByEmailRole(email: String): Pair<Long, String>? = idByEmail(email)?.let { it to roleOf(it) }

    /** The admin console's user list: account, role, tier, status, and today's usage. */
    fun adminUserRows(today: String): List<JSONObject> = data.use { connection ->
        connection.prepareStatement(
            "SELECT u.email, u.role, COALESCE(s.plan, 'default') AS plan, COALESCE(s.status, 'active') AS status, u.created_at, " +
                "(SELECT COUNT(*) FROM usage_records ur WHERE ur.user_id = u.id AND substr(ur.at, 1, 10) = ?) AS steps_today, " +
                "u.email_verified AS verified " +
                "FROM users u LEFT JOIN subscriptions s ON s.user_id = u.id ORDER BY u.id",
        ).use {
            it.setString(1, today)
            it.executeQuery().use { rows ->
                val out = ArrayList<JSONObject>()
                while (rows.next()) {
                    out.add(
                        JSONObject()
                            .put("email", rows.getString(1))
                            .put("role", rows.getString(2))
                            .put("tier", Plans.effective(rows.getString(3), tiersOn(connection), defaultTierOn(connection)).name)
                            .put("status", rows.getString(4))
                            .put("createdAt", rows.getString(5))
                            .put("stepsToday", rows.getInt(6))
                            .put("emailVerified", rows.getBoolean(7)),
                    )
                }
                out
            }
        }
    }

    // ---- Server knobs ------------------------------------------------------------
    // Tiny config switches the admin console flips: the signup switch lives here, with
    // the deployment env (LACIA_SIGNUP_OPEN) as the value when the knob is unset.

    fun signupOpen(defaultOpen: Boolean): Boolean = data.use { connection ->
        connection.prepareStatement("SELECT value FROM server_knobs WHERE key = 'signup_open'").use {
            it.executeQuery().use { rows ->
                if (rows.next()) rows.getString(1) == "true" else defaultOpen
            }
        }
    }

    fun setSignupOpen(open: Boolean) {
        data.use { connection ->
            connection.prepareStatement(
                "INSERT INTO server_knobs(key, value) VALUES ('signup_open', ?) " +
                    "ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            ).use {
                it.setString(1, if (open) "true" else "false")
                it.executeUpdate()
            }
        }
    }

    private fun knobOn(connection: java.sql.Connection, key: String): String? =
        connection.prepareStatement("SELECT value FROM server_knobs WHERE key = ?").use {
            it.setString(1, key)
            it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }

    private fun putKnobOn(connection: java.sql.Connection, key: String, value: String) {
        connection.prepareStatement(
            "INSERT INTO server_knobs(key, value) VALUES (?, ?) " +
                "ON CONFLICT (key) DO UPDATE SET value = excluded.value",
        ).use {
            it.setString(1, key)
            it.setString(2, value)
            it.executeUpdate()
        }
    }

    // ---- Tier plan -------------------------------------------------------------
    // The admin console's editable plans live under one knob: a JSON document with the
    // tier list and the default tier. Until an admin saves one, the env-defined plan
    // (LACIA_TIERS / LACIA_DEFAULT_TIER) is the plan, so behavior is unchanged by
    // upgrading. All reads take the connection the caller already holds: SQLite's pool
    // is a single connection, and opening a second one inside a transaction would block.

    private fun tierPlanOn(connection: java.sql.Connection): Pair<List<Plans.Tier>, String> {
        val raw = knobOn(connection, "tier_plan") ?: return Plans.ALL to Plans.DEFAULT_TIER
        return try {
            val document = JSONObject(raw)
            val array = document.getJSONArray("tiers")
            val tiers = (0 until array.length()).map { index ->
                val entry = array.getJSONObject(index)
                Plans.Tier(entry.getString("name"), entry.getInt("dailyQuota"))
            }
            val storedDefault = document.optString("default", "")
            if (tiers.isEmpty()) {
                Plans.ALL to Plans.DEFAULT_TIER
            } else {
                tiers to (storedDefault.takeIf { name -> tiers.any { it.name == name } } ?: tiers.first().name)
            }
        } catch (broken: Exception) {
            System.err.println("stored tier plan is unreadable; using the env plan: ${broken.message}")
            Plans.ALL to Plans.DEFAULT_TIER
        }
    }

    private fun tiersOn(connection: java.sql.Connection): List<Plans.Tier> = tierPlanOn(connection).first

    private fun defaultTierOn(connection: java.sql.Connection): String = tierPlanOn(connection).second

    /** The tiers the server is enforcing right now. */
    fun tiers(): List<Plans.Tier> = data.use { tiersOn(it) }

    /** The tier new accounts start on right now. */
    fun defaultTier(): String = data.use { defaultTierOn(it) }

    /**
     * Replaces the stored plan. Validation is strict because this is a quota boundary:
     * short lowercase names, unique, a non-negative-or-unlimited quota, and a default
     * that names one of the tiers. Existing accounts on a removed tier resolve to the
     * default through [Plans.effective], which the admin page warns about.
     */
    fun setTierPlan(tiers: List<Plans.Tier>, defaultName: String) {
        require(tiers.isNotEmpty() && tiers.size <= 24) { "a plan needs 1 to 24 tiers" }
        require(tiers.all { it.name.matches(Regex("[a-z0-9][a-z0-9_-]{0,31}")) }) { "tier names are a-z, 0-9, _ and -" }
        require(tiers.map { it.name }.toSet().size == tiers.size) { "tier names must be unique" }
        require(tiers.all { it.dailyQuota >= -1 }) { "a quota is a count, or -1 for unlimited" }
        require(tiers.any { it.name == defaultName }) { "the default tier must be one of the tiers" }
        val document = JSONObject()
            .put("default", defaultName)
            .put("tiers", org.json.JSONArray(tiers.map { tier ->
                JSONObject().put("name", tier.name).put("dailyQuota", tier.dailyQuota)
            }))
        data.use { putKnobOn(it, "tier_plan", document.toString()) }
    }

    // ---- Account deletion ------------------------------------------------------
    // The user's rows go in one transaction, children before parents so the Postgres
    // foreign keys stay on. Episode artifacts on disk are a handler concern (they need
    // the logger); episode index rows for this user drop here.

    public fun deleteAccount(userId: Long): Boolean = data.transaction { connection ->
        connection.prepareStatement("DELETE FROM episode_steps WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM usage_records WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM device_tokens WHERE device_id IN (SELECT id FROM devices WHERE user_id = ?)").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM devices WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM pairing_codes WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM personas WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM user_settings WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM settings_meta WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM active_personas WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM email_verifications WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM email_changes WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM sessions WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM subscriptions WHERE user_id = ?").use {
            it.setLong(1, userId); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM users WHERE id = ?").use {
            it.setLong(1, userId); it.executeUpdate() == 1
        }
    }

    // ---- Step index for the episode artifacts the logger writes on disk --------
    // Only store-backed decide calls are indexed (the personal seeded token belongs to
    // nobody in the database); the rows are what makes episodes listable, exportable
    // and deletable per user.

    public fun indexEpisodeStep(
        userId: Long,
        deviceId: Long,
        episodeId: String,
        requestId: String,
        step: Int,
        outcome: String,
    ) {
        data.use { connection ->
            connection.prepareStatement(
                "INSERT INTO episode_steps(episode_id, step, user_id, device_id, request_id, outcome, at) VALUES (?, ?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT (episode_id, step) DO NOTHING",
            ).use {
                it.setString(1, episodeId)
                it.setInt(2, step)
                it.setLong(3, userId)
                it.setLong(4, deviceId)
                it.setString(5, requestId)
                it.setString(6, outcome)
                it.setString(7, Secrets.now())
                it.executeUpdate()
            }
        }
    }

    public fun episodesOfUser(userId: Long): List<JSONObject> = data.use { connection ->
        connection.prepareStatement(
            "SELECT episode_id, COUNT(*) AS steps, MIN(at) AS began, MAX(at) AS last_seen, MIN(outcome) AS any_outcome " +
                "FROM episode_steps WHERE user_id = ? GROUP BY episode_id ORDER BY last_seen DESC",
        ).use {
            it.setLong(1, userId)
            it.executeQuery().use { rows ->
                val out = ArrayList<JSONObject>()
                while (rows.next()) {
                    out.add(
                        JSONObject()
                            .put("episodeId", rows.getString(1))
                            .put("steps", rows.getInt(2))
                            .put("began", rows.getString(3))
                            .put("lastSeen", rows.getString(4))
                            .put("outcome", rows.getString(5)),
                    )
                }
                out
            }
        }
    }

    /** Tenancy check before the logger touches the episode's files: did this user write it? */
    public fun userOwnsEpisode(userId: Long, episodeId: String): Boolean = data.use { connection ->
        connection.prepareStatement("SELECT 1 FROM episode_steps WHERE episode_id = ? AND user_id = ? LIMIT 1").use {
            it.setString(1, episodeId)
            it.setLong(2, userId)
            it.executeQuery().use { rows -> rows.next() }
        }
    }

    public fun dropEpisodeIndex(episodeId: String) {
        data.use { connection ->
            connection.prepareStatement("DELETE FROM episode_steps WHERE episode_id = ?").use {
                it.setString(1, episodeId)
                it.executeUpdate()
            }
        }
    }

    /** Pairing for the session's own user; the dashboard never passes an email for these. */
    fun issuePairingCodeForUser(userId: Long): String {
        val code = Secrets.newPairingCode()
        data.use { connection ->
            connection.prepareStatement("INSERT INTO pairing_codes(code_hash, user_id, created_at, expires_at) VALUES (?, ?, ?, ?)").use {
                it.setString(1, Secrets.sha256Hex(code))
                it.setLong(2, userId)
                it.setString(3, Secrets.now())
                it.setString(4, Secrets.nowPlusMinutes(10))
                it.executeUpdate()
            }
        }
        return code
    }

    /** The dashboard's device list as data, scoped to one user (tenancy by construction). */
    fun devicesOf(userId: Long): List<JSONObject> = data.use { connection ->
        connection.prepareStatement("SELECT id, name, platform, status, created_at, last_seen_at FROM devices WHERE user_id = ? ORDER BY id DESC").use {
            it.setLong(1, userId)
            it.executeQuery().use { rows ->
                val out = ArrayList<JSONObject>()
                while (rows.next()) {
                    out.add(
                        JSONObject()
                            .put("id", rows.getLong(1))
                            .put("name", rows.getString(2))
                            .put("platform", rows.getString(3))
                            .put("status", rows.getString(4))
                            .put("createdAt", rows.getString(5))
                            .put("lastSeenAt", rows.getString(6) ?: JSONObject.NULL),
                    )
                }
                out
            }
        }
    }

    /**
     * Token verification on the decide path: hash lookup, then device and revocation
     * state, then a last_seen touch. Layer A's private half and Layer B's public half
     * ride along — the transit envelope and the artifact sealing both need them.
     */
    fun authenticateDeviceToken(token: String, scope: String): DeviceAuth? = data.use { connection ->
        connection.prepareStatement(
            "SELECT d.id, d.user_id, d.status, t.scopes, t.revoked_at, d.layer_a_private, d.layer_b_pub FROM device_tokens t JOIN devices d ON t.device_id = d.id WHERE t.token_hash = ?",
        ).use {
            it.setString(1, Secrets.sha256Hex(token))
            it.executeQuery().use { rows ->
                if (!rows.next()) return null
                val scopes = rows.getString(4).split(' ').filter { s -> s.isNotBlank() }
                if (scope !in scopes) return null
                if (rows.getString(5) != null) return null
                if (rows.getString(3) != "active") return null
                val auth = DeviceAuth(
                    deviceId = rows.getLong(1),
                    userId = rows.getLong(2),
                    scopes = scopes,
                    layerAPrivateRaw = rows.getString(6)?.let { raw -> Base64.getUrlDecoder().decode(raw) },
                    layerBPubRaw = rows.getString(7)?.let { raw -> Base64.getUrlDecoder().decode(raw) },
                )
                connection.prepareStatement("UPDATE devices SET last_seen_at = ? WHERE id = ?").use { seen ->
                    seen.setString(1, Secrets.now())
                    seen.setLong(2, auth.deviceId)
                    seen.executeUpdate()
                }
                return auth
            }
        }
    }

    fun listUsers(): List<String> = data.use { connection ->
        connection.prepareStatement("SELECT email, status, created_at FROM users ORDER BY id").use {
            it.executeQuery().use { rows ->
                val out = ArrayList<String>()
                while (rows.next()) out.add("${rows.getString(1)} status=${rows.getString(2)} since=${rows.getString(3)}")
                out
            }
        }
    }

    fun listDevices(email: String): List<String> {
        val userId = idByEmail(email) ?: throw AccountsException("no such user: ${email.trim().lowercase()}")
        return data.use { connection ->
            connection.prepareStatement("SELECT id, name, platform, status, created_at, last_seen_at FROM devices WHERE user_id = ? ORDER BY id").use {
                it.setLong(1, userId)
                it.executeQuery().use { rows ->
                    val out = ArrayList<String>()
                    while (rows.next()) {
                        out.add(
                            "device=${rows.getLong(1)} \"${rows.getString(2)}\" ${rows.getString(3)} status=${rows.getString(4)} created=${rows.getString(5)} seen=${rows.getString(6)}",
                        )
                    }
                    out
                }
            }
        }
    }

    private fun grant(
        deviceName: String,
        platform: String,
        userId: Long,
        connection: java.sql.Connection,
        layerBPubRaw: ByteArray?,
    ): DeviceGrant {
        connection.prepareStatement(
            "INSERT INTO devices(user_id, name, platform, status, created_at, layer_a_private, layer_b_pub) VALUES (?, ?, ?, 'active', ?, ?, ?)",
        ).use {
            it.setLong(1, userId)
            it.setString(2, deviceName)
            it.setString(3, platform)
            it.setString(4, Secrets.now())
            it.setString(5, Base64.getUrlEncoder().withoutPadding().encodeToString(X25519Keys.privateRaw(X25519Keys.generate().private)))
            it.setString(6, layerBPubRaw?.let { raw -> Base64.getUrlEncoder().withoutPadding().encodeToString(raw) })
            it.executeUpdate()
        }
        val deviceId = data.lastId(connection)
        val token = Secrets.newDeviceToken()
        connection.prepareStatement("INSERT INTO device_tokens(token_hash, device_id, scopes, created_at) VALUES (?, ?, ?, ?)").use {
            it.setString(1, Secrets.sha256Hex(token))
            it.setLong(2, deviceId)
            it.setString(3, "agent:decide agent:self")
            it.setString(4, Secrets.now())
            it.executeUpdate()
        }
        // The Layer A public half travels back in the grant (the private half stays here);
        // derived from the stored scalar, since that is all the row carries.
        val layerAPubRaw: ByteArray = connection.prepareStatement("SELECT layer_a_private FROM devices WHERE id = ?").use { statement ->
            statement.setLong(1, deviceId)
            statement.executeQuery().use { rows ->
                if (!rows.next()) throw AccountsException("device vanished")
                X25519Keys.derivePublicFromPrivateRaw(Base64.getUrlDecoder().decode(rows.getString(1)))
            }
        }
        return DeviceGrant(
            deviceId = deviceId,
            deviceToken = token,
            scopes = listOf("agent:decide", "agent:self"),
            layerAPublic = layerAPubRaw,
        )
    }
}

private fun java.sql.PreparedStatement.setIntOrNull(index: Int, value: Int?) {
    if (value == null) setObject(index, null) else setInt(index, value)
}
