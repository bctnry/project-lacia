package dev.lacia.server

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import kotlin.PublishedApi

/**
 * The accounts data layer's connection source, speaking both dialects the hosted server
 * runs on: SQLite for the zero-infra personal mode (one file, no daemon) and PostgreSQL
 * for the hosted service (the plan's multi-user target, the user's stated intent).
 *
 * The rest of the store writes deliberately portable SQL — timestamps as ISO-8601 text,
 * no native date functions, no RETURNING — so the two dialects differ only in their
 * identity-column DDL, split here into two schema constants. The schema bootstrap is
 * idempotent (`IF NOT EXISTS`); migrations beyond v1 will grow a versioned table when
 * the schema first changes.
 */
enum class DbDialect { SQLITE, POSTGRES }

class Db private constructor(
    /** The connection pool. @PublishedApi: the inline [use] below touches it. */
    @PublishedApi
    internal val pool: HikariDataSource,
    val dialect: DbDialect,
) {

    /**
     * Inline, so the store's non-local returns inside `use { }` work like Kotlin's own
     * `Closeable.use`. The pool must be exposed through the published-API mechanism for
     * the same reason.
     */
    inline fun <T> use(block: (Connection) -> T): T = pool.connection.use(block)

    fun close() {
        pool.close()
    }

    inline fun <T> transaction(block: (Connection) -> T): T = use { connection ->
        val previous = connection.autoCommit
        connection.autoCommit = false
        try {
            val result = block(connection)
            connection.commit()
            result
        } catch (throwable: Throwable) {
            connection.rollback()
            throw throwable
        } finally {
            connection.autoCommit = previous
        }
    }

    /** The row id an INSERT just produced, per dialect. Only valid right after that insert. */
    fun lastId(connection: Connection): Long {
        val sql = when (dialect) {
            DbDialect.SQLITE -> "SELECT last_insert_rowid()"
            DbDialect.POSTGRES -> "SELECT lastval()"
        }
        connection.prepareStatement(sql).use { it.executeQuery().use { rows ->
            if (!rows.next()) throw IllegalStateException("no generated id available")
            return rows.getLong(1)
        } }
    }

    companion object {

        /**
         * Environment resolution, called by `serve` and by the admin CLI:
         * `LACIA_DB_URL` (a `jdbc:postgresql://…` URL) means PostgreSQL;
         * `LACIA_DB_PATH` (a file) means SQLite; neither set returns null, which is the
         * personal single-token mode with no accounts at all.
         */
        fun forEnv(): Db? {
            val url = System.getenv("LACIA_DB_URL")?.trim().orEmpty()
            val path = System.getenv("LACIA_DB_PATH")?.trim().orEmpty()
            return when {
                url.isNotEmpty() -> postgres(
                    url,
                    System.getenv("LACIA_DB_USER") ?: "",
                    System.getenv("LACIA_DB_PASSWORD") ?: "",
                )
                path.isNotEmpty() -> sqlite(Path.of(path))
                else -> null
            }
        }

        fun sqlite(path: Path): Db {
            val config = HikariConfig().apply {
                jdbcUrl = "jdbc:sqlite:${path.toAbsolutePath()}"
                // One connection: a personal instance serializes anyway, and it sidesteps
                // write-lock contention entirely. WAL keeps the data safe anyway.
                maximumPoolSize = 1
            }
            return open(DbDialect.SQLITE, config)
        }

        fun postgres(url: String, user: String, password: String): Db {
            val config = HikariConfig().apply {
                this.jdbcUrl = url
                this.username = user
                this.password = password
                maximumPoolSize = 8
            }
            return open(DbDialect.POSTGRES, config)
        }

        private fun open(dialect: DbDialect, config: HikariConfig): Db {
            if (dialect == DbDialect.SQLITE) SqliteNative.pointLoaderAtExtractedNative()
            val pool = HikariDataSource(config)
            val source = Db(pool, dialect)
            val schema = if (dialect == DbDialect.SQLITE) SqliteSchema.STATEMENTS else PostgresSchema.STATEMENTS
            source.use { connection ->
                connection.createStatement().use { statement ->
                    schema.forEach { sql -> statement.execute(sql) }
                }
            }
            source.migrate()
            return source
        }
    }

    // ---- Schema migrations ------------------------------------------------------------
    // The bootstrap above is only ever CREATE IF NOT EXISTS (v1, the first release).
    // Anything after that arrives here as a numbered migration, applied once and stamped
    // in schema_meta, with a dialect split where the SQL differs.

    private val LATEST_SCHEMA_VERSION = 9

    private fun migrate() {
        val version = use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE IF NOT EXISTS schema_meta (version INTEGER NOT NULL)")
                statement.executeQuery("SELECT version FROM schema_meta").use { rows ->
                    if (rows.next()) rows.getInt(1) else {
                        // No row yet: v1 tables exist, so stamp the bootstrap release.
                        statement.execute("INSERT INTO schema_meta VALUES (1)")
                        1
                    }
                }
            }
        }
        if (version >= LATEST_SCHEMA_VERSION) return
        use { connection ->
            if (version < 2) applyMigration2(connection)
            if (version < 3) applyMigration3(connection)
            if (version < 4) applyMigration4(connection)
            if (version < 5) applyMigration5(connection)
            if (version < 6) applyMigration6(connection)
            if (version < 7) applyMigration7(connection)
            if (version < 8) applyMigration8(connection)
            if (version < 9) applyMigration9(connection)
        }
        use { connection ->
            connection.createStatement().use { it.execute("DELETE FROM schema_meta"); it.execute("INSERT INTO schema_meta VALUES ($LATEST_SCHEMA_VERSION)") }
        }
    }

    /**
     * v4: personas — per-account assistant personas the dashboard edits and the phone pulls.
     * Name is unique per account (the app keys its active selection by it), prompt is free
     * text, timestamps are house-style ISO-8601 text.
     */
    /**
     * v9: pending email changes. A change is two-step: the request stores the new address
     * under a hashed single-use token, and the account moves only when that token is
     * redeemed from the new inbox. The old address stays valid until then.
     */
    private fun applyMigration9(connection: Connection) {
        when (dialect) {
            DbDialect.SQLITE -> connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS email_changes (" +
                        "token_hash TEXT PRIMARY KEY, " +
                        "user_id INTEGER NOT NULL REFERENCES users(id), " +
                        "new_email TEXT NOT NULL, " +
                        "created_at TEXT NOT NULL, " +
                        "expires_at TEXT NOT NULL, " +
                        "used_at TEXT)"
                )
            }
            DbDialect.POSTGRES -> connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS email_changes (" +
                        "token_hash TEXT PRIMARY KEY, " +
                        "user_id BIGINT NOT NULL REFERENCES users(id), " +
                        "new_email TEXT NOT NULL, " +
                        "created_at TEXT NOT NULL, " +
                        "expires_at TEXT NOT NULL, " +
                        "used_at TEXT)"
                )
            }
        }
    }

    /**
     * v8: email confirmation. Existing accounts are stamped verified — they predate the
     * requirement and locking the operator out of their own deployment would be a
     * self-inflicted outage. The verification token is stored hashed and single-use;
     * the raw value exists only in the email link.
     */
    private fun applyMigration8(connection: Connection) {
        when (dialect) {
            DbDialect.SQLITE -> {
                connection.createStatement().use { statement ->
                    statement.execute("ALTER TABLE users ADD COLUMN email_verified INTEGER NOT NULL DEFAULT 1")
                    statement.execute(
                        "CREATE TABLE IF NOT EXISTS email_verifications (" +
                            "token_hash TEXT PRIMARY KEY, " +
                            "user_id INTEGER NOT NULL REFERENCES users(id), " +
                            "created_at TEXT NOT NULL, " +
                            "expires_at TEXT NOT NULL, " +
                            "used_at TEXT)"
                    )
                }
            }
            DbDialect.POSTGRES -> {
                connection.createStatement().use { statement ->
                    statement.execute("ALTER TABLE users ADD COLUMN email_verified BOOLEAN NOT NULL DEFAULT TRUE")
                    statement.execute(
                        "CREATE TABLE IF NOT EXISTS email_verifications (" +
                            "token_hash TEXT PRIMARY KEY, " +
                            "user_id BIGINT NOT NULL REFERENCES users(id), " +
                            "created_at TEXT NOT NULL, " +
                            "expires_at TEXT NOT NULL, " +
                            "used_at TEXT)"
                    )
                }
            }
        }
    }

    /**
     * v7: the account's active persona, by name. Separate from settings_meta because the
     * selection is not part of the settings map: it changes when the user switches persona,
     * not when preferences change, and the sync payload reports them under separate keys.
     */
    private fun applyMigration7(connection: Connection) {
        when (dialect) {
            DbDialect.SQLITE -> connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS active_personas (" +
                        "user_id INTEGER PRIMARY KEY REFERENCES users(id), " +
                        "name TEXT NOT NULL, " +
                        "updated_at TEXT NOT NULL)"
                )
            }
            DbDialect.POSTGRES -> connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS active_personas (" +
                        "user_id BIGINT PRIMARY KEY REFERENCES users(id), " +
                        "name TEXT NOT NULL, " +
                        "updated_at TEXT NOT NULL)"
                )
            }
        }
    }

    /**
     * v6: settings change marker — one row per account carrying the last time its
     * settings map changed at all. Without it, deleting the newest key would make the
     * map's reported timestamp move backwards, and a polling client would conclude
     * nothing had changed.
     */
    private fun applyMigration6(connection: Connection) {
        when (dialect) {
            DbDialect.SQLITE -> connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS settings_meta (" +
                        "user_id INTEGER PRIMARY KEY REFERENCES users(id), " +
                        "updated_at TEXT NOT NULL)"
                )
            }
            DbDialect.POSTGRES -> connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS settings_meta (" +
                        "user_id BIGINT PRIMARY KEY REFERENCES users(id), " +
                        "updated_at TEXT NOT NULL)"
                )
            }
        }
    }

    /**
     * v5: settings sync — one row per account and key, value as a JSON scalar. The key is
     * part of the primary key because the phone's sync is a per-key last-write-wins map,
     * and timestamps are per key so a client can tell which value changed most recently.
     */
    private fun applyMigration5(connection: Connection) {
        when (dialect) {
            DbDialect.SQLITE -> connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS user_settings (" +
                        "user_id INTEGER NOT NULL REFERENCES users(id), " +
                        "key TEXT NOT NULL, " +
                        "value_json TEXT NOT NULL, " +
                        "updated_at TEXT NOT NULL, " +
                        "PRIMARY KEY (user_id, key))"
                )
            }
            DbDialect.POSTGRES -> connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS user_settings (" +
                        "user_id BIGINT NOT NULL REFERENCES users(id), " +
                        "key TEXT NOT NULL, " +
                        "value_json TEXT NOT NULL, " +
                        "updated_at TEXT NOT NULL, " +
                        "PRIMARY KEY (user_id, key))"
                )
            }
        }
    }

    private fun applyMigration4(connection: Connection) {
        when (dialect) {
            DbDialect.SQLITE -> connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS personas (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "user_id INTEGER NOT NULL REFERENCES users(id), " +
                        "name TEXT NOT NULL, " +
                        "prompt TEXT NOT NULL, " +
                        "created_at TEXT NOT NULL, " +
                        "updated_at TEXT NOT NULL, " +
                        "UNIQUE (user_id, name))"
                )
            }
            DbDialect.POSTGRES -> connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE IF NOT EXISTS personas (" +
                        "id BIGSERIAL PRIMARY KEY, " +
                        "user_id BIGINT NOT NULL REFERENCES users(id), " +
                        "name TEXT NOT NULL, " +
                        "prompt TEXT NOT NULL, " +
                        "created_at TEXT NOT NULL, " +
                        "updated_at TEXT NOT NULL, " +
                        "UNIQUE (user_id, name))"
                )
            }
        }
    }

    private fun applyMigration3(connection: Connection) {
        when (dialect) {
            DbDialect.SQLITE -> {
                val userColumns = mutableSetOf<String>()
                connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA table_info(users)").use { rows ->
                        while (rows.next()) userColumns.add(rows.getString("name"))
                    }
                }
                connection.createStatement().use { statement ->
                    if ("role" !in userColumns) statement.execute("ALTER TABLE users ADD COLUMN role TEXT NOT NULL DEFAULT 'user'")
                    statement.execute("CREATE TABLE IF NOT EXISTS server_knobs (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                }
            }
            DbDialect.POSTGRES -> {
                connection.createStatement().use { statement ->
                    statement.execute("ALTER TABLE users ADD COLUMN IF NOT EXISTS role TEXT NOT NULL DEFAULT 'user'")
                    statement.execute("CREATE TABLE IF NOT EXISTS server_knobs (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                }
            }
        }
    }

    private fun applyMigration2(connection: Connection) {
        when (dialect) {
            DbDialect.SQLITE -> {
                val columns = mutableSetOf<String>()
                connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA table_info(devices)").use { rows ->
                        while (rows.next()) columns.add(rows.getString("name"))
                    }
                }
                connection.createStatement().use { statement ->
                    if ("layer_a_private" !in columns) statement.execute("ALTER TABLE devices ADD COLUMN layer_a_private TEXT")
                    if ("layer_b_pub" !in columns) statement.execute("ALTER TABLE devices ADD COLUMN layer_b_pub TEXT")
                }
            }
            DbDialect.POSTGRES -> {
                connection.createStatement().use { statement ->
                    // The device's Layer A private half (server-held) and Layer B public
                    // half (device-held) for the transit envelope and artifact sealing.
                    statement.execute("ALTER TABLE devices ADD COLUMN IF NOT EXISTS layer_a_private TEXT")
                    statement.execute("ALTER TABLE devices ADD COLUMN IF NOT EXISTS layer_b_pub TEXT")
                }
            }
        }
    }
}

private object SqliteNative {
    @Volatile
    private var attempted = false

    /**
     * Xerial's loader extracts the native into `java.io.tmpdir` and `System.load`s it —
     * which breaks outright on this machine, because `/tmp` is mounted `noexec`
     * (`NativeLibraryNotFoundException` with the native plainly on the classpath, and a
     * follow-up `_open_utf8` link error on later connections in the same JVM). The
     * loader honors an explicit `org.sqlite.lib.path`, so the library is extracted once
     * into the user's home (a location that executes — the JDKs under it run), keyed by
     * the library's own SHA-256 so a driver upgrade replaces the file, and the property
     * points the driver at it. A caller's own setting wins; non-x86_64 platforms skip
     * and fall back to the driver's usual behavior.
     */
    fun pointLoaderAtExtractedNative() {
        if (attempted || System.getProperty("org.sqlite.lib.path") != null) return
        attempted = true
        val resource = "org/sqlite/native/Linux/x86_64/libsqlitejdbc.so"
        val bytes = Db::class.java.classLoader.getResourceAsStream(resource)?.use { it.readAllBytes() } ?: return
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)
        val dir = Path.of(System.getProperty("user.home"), ".lacia", "native-cache", "sqlite-$digest")
        try {
            Files.createDirectories(dir)
            val target = dir.resolve("libsqlitejdbc.so")
            if (!Files.exists(target) || Files.size(target) != bytes.size.toLong() || !Files.isExecutable(target)) {
                val part = dir.resolve("libsqlitejdbc.so.part-${ProcessHandle.current().pid()}")
                Files.write(part, bytes)
                // The loader's candidate check requires the library executable.
                Files.setPosixFilePermissions(part, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
                Files.move(part, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            }
            System.setProperty("org.sqlite.lib.path", dir.toString())
            System.setProperty("org.sqlite.lib.name", "libsqlitejdbc.so")
        } catch (io: Throwable) {
            System.err.println("sqlite native bootstrap fell back to the driver's own loader: ${io.message}")
        }
    }
}

private object SqliteSchema {
    val STATEMENTS = listOf(
        "PRAGMA journal_mode=WAL",
        """
        CREATE TABLE IF NOT EXISTS users (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          email TEXT NOT NULL UNIQUE,
          password_hash TEXT NOT NULL,
          status TEXT NOT NULL DEFAULT 'active',
          created_at TEXT NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS pairing_codes (
          code_hash TEXT PRIMARY KEY,
          user_id INTEGER NOT NULL REFERENCES users(id),
          created_at TEXT NOT NULL,
          expires_at TEXT NOT NULL,
          used_at TEXT
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS devices (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          user_id INTEGER NOT NULL REFERENCES users(id),
          name TEXT NOT NULL,
          platform TEXT NOT NULL DEFAULT '',
          status TEXT NOT NULL DEFAULT 'active',
          last_seen_at TEXT,
          layer_a_private TEXT,
          layer_b_pub TEXT,
          created_at TEXT NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS device_tokens (
          token_hash TEXT PRIMARY KEY,
          device_id INTEGER NOT NULL REFERENCES devices(id),
          scopes TEXT NOT NULL DEFAULT 'agent:decide agent:self',
          created_at TEXT NOT NULL,
          revoked_at TEXT
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS usage_records (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          user_id INTEGER NOT NULL REFERENCES users(id),
          device_id INTEGER NOT NULL REFERENCES devices(id),
          episode_id TEXT NOT NULL,
          request_id TEXT NOT NULL,
          outcome TEXT NOT NULL,
          model TEXT NOT NULL DEFAULT '',
          prompt_tokens INTEGER,
          completion_tokens INTEGER,
          bytes_in INTEGER NOT NULL DEFAULT 0,
          bytes_out INTEGER NOT NULL DEFAULT 0,
          at TEXT NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS sessions (
          id TEXT PRIMARY KEY,
          user_id INTEGER NOT NULL REFERENCES users(id),
          created_at TEXT NOT NULL,
          expires_at TEXT NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS subscriptions (
          user_id INTEGER PRIMARY KEY REFERENCES users(id),
          plan TEXT NOT NULL DEFAULT 'default',
          status TEXT NOT NULL DEFAULT 'active',
          period_start TEXT,
          period_end TEXT
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS episode_steps (
          episode_id TEXT NOT NULL,
          step INTEGER NOT NULL,
          user_id INTEGER NOT NULL REFERENCES users(id),
          device_id INTEGER NOT NULL REFERENCES devices(id),
          request_id TEXT NOT NULL,
          outcome TEXT NOT NULL,
          at TEXT NOT NULL,
          PRIMARY KEY (episode_id, step)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS llm_credentials (
          user_id INTEGER PRIMARY KEY REFERENCES users(id),
          settings_enc TEXT NOT NULL,
          key_id TEXT NOT NULL,
          updated_at TEXT NOT NULL
        )
        """.trimIndent(),
    )
}

private object PostgresSchema {
    val STATEMENTS = listOf(
        """
        CREATE TABLE IF NOT EXISTS users (
          id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
          email TEXT NOT NULL UNIQUE,
          password_hash TEXT NOT NULL,
          status TEXT NOT NULL DEFAULT 'active',
          created_at TEXT NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS pairing_codes (
          code_hash TEXT PRIMARY KEY,
          user_id BIGINT NOT NULL REFERENCES users(id),
          created_at TEXT NOT NULL,
          expires_at TEXT NOT NULL,
          used_at TEXT
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS devices (
          id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
          user_id BIGINT NOT NULL REFERENCES users(id),
          name TEXT NOT NULL,
          platform TEXT NOT NULL DEFAULT '',
          status TEXT NOT NULL DEFAULT 'active',
          last_seen_at TEXT,
          layer_a_private TEXT,
          layer_b_pub TEXT,
          created_at TEXT NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS device_tokens (
          token_hash TEXT PRIMARY KEY,
          device_id BIGINT NOT NULL REFERENCES devices(id),
          scopes TEXT NOT NULL DEFAULT 'agent:decide agent:self',
          created_at TEXT NOT NULL,
          revoked_at TEXT
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS usage_records (
          id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
          user_id BIGINT NOT NULL REFERENCES users(id),
          device_id BIGINT NOT NULL REFERENCES devices(id),
          episode_id TEXT NOT NULL,
          request_id TEXT NOT NULL,
          outcome TEXT NOT NULL,
          model TEXT NOT NULL DEFAULT '',
          prompt_tokens INTEGER,
          completion_tokens INTEGER,
          bytes_in BIGINT NOT NULL DEFAULT 0,
          bytes_out BIGINT NOT NULL DEFAULT 0,
          at TEXT NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS sessions (
          id TEXT PRIMARY KEY,
          user_id BIGINT NOT NULL REFERENCES users(id),
          created_at TEXT NOT NULL,
          expires_at TEXT NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS subscriptions (
          user_id BIGINT PRIMARY KEY REFERENCES users(id),
          plan TEXT NOT NULL DEFAULT 'default',
          status TEXT NOT NULL DEFAULT 'active',
          period_start TEXT,
          period_end TEXT
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS episode_steps (
          episode_id TEXT NOT NULL,
          step BIGINT NOT NULL,
          user_id BIGINT NOT NULL REFERENCES users(id),
          device_id BIGINT NOT NULL REFERENCES devices(id),
          request_id TEXT NOT NULL,
          outcome TEXT NOT NULL,
          at TEXT NOT NULL,
          PRIMARY KEY (episode_id, step)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS llm_credentials (
          user_id BIGINT PRIMARY KEY REFERENCES users(id),
          settings_enc TEXT NOT NULL,
          key_id TEXT NOT NULL,
          updated_at TEXT NOT NULL
        )
        """.trimIndent(),
    )
}
