package dev.lacia.server

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

fun main(args: Array<String>) {
    when (val command = args.firstOrNull() ?: "serve") {
        "serve" -> serve()
        "add-user" -> admin { accounts ->
            val email = adminArg(command, args, 1)
            val password = args.getOrNull(2)?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString().replace("-", "").also { println("generated password: $it") }
            println("user ${accounts.createUser(email, password, email)} created for $email")
        }
        "pair-code" -> admin { accounts ->
            val code = accounts.issuePairingCode(adminArg(command, args, 1))
            println("pairing code: $code (10 minutes, single use)")
        }
        "device-token" -> admin { accounts ->
            val grant = accounts.issueDeviceToken(
                email = adminArg(command, args, 1),
                deviceName = args.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "cli",
            )
            println("device ${grant.deviceId} -> ${grant.deviceToken}")
        }
        "revoke-device" -> admin { accounts ->
            val raw = adminArg(command, args, 1)
            println(if (accounts.revokeDeviceToken(raw)) "token revoked" else "no such token (never issued, or already revoked)")
        }
        "set-subscription" -> admin { accounts ->
            val status = args.getOrNull(2)?.takeIf { it.isNotBlank() } ?: run {
                System.err.println("set-subscription needs <email> <status>")
                kotlin.system.exitProcess(2)
                ""
            }
            val userId = accounts.idByEmail(adminArg(command, args, 1)) ?: run {
                System.err.println("no such user")
                kotlin.system.exitProcess(1)
                0L
            }
            println(if (accounts.setSubscriptionStatus(userId, status)) "subscription set to $status" else "no subscription row (a user without one heals on next use)")
        }
        "set-tier" -> admin { accounts ->
            val tier = args.getOrNull(2)?.takeIf { it.isNotBlank() } ?: run {
                System.err.println("set-tier needs <email> <tier>")
                kotlin.system.exitProcess(2)
                ""
            }
            val userId = accounts.idByEmail(adminArg(command, args, 1)) ?: run {
                System.err.println("no such user")
                kotlin.system.exitProcess(1)
                0L
            }
            println(if (accounts.setTier(userId, tier)) "tier set to $tier" else "no subscription row")
        }
        "delete-user" -> admin { accounts ->
            val email = adminArg(command, args, 1)
            val id = accounts.idByEmail(email) ?: run {
                System.err.println("no such user: $email")
                kotlin.system.exitProcess(1)
                0L
            }
            println(if (accounts.deleteAccount(id)) "user deleted: $email" else "could not delete: $email")
        }
        "set-role" -> admin { accounts ->
            val role = args.getOrNull(2)?.takeIf { it.isNotBlank() } ?: run {
                System.err.println("set-role needs <email> <user|admin>")
                kotlin.system.exitProcess(2)
                ""
            }
            val userId = accounts.idByEmail(adminArg(command, args, 1)) ?: run {
                System.err.println("no such user")
                kotlin.system.exitProcess(1)
                0L
            }
            println(if (accounts.setRole(userId, role)) "role set to $role" else "no such user")
        }
        "list-users" -> admin { accounts -> accounts.listUsers().forEach { println(it) } }
        "list-devices" -> admin { accounts -> accounts.listDevices(adminArg(command, args, 1)).forEach { println(it) } }
        else -> {
            System.err.println(
                "unknown command: $command — serve (default), add-user <email> [password], " +
                    "pair-code <email>, device-token <email> [name], revoke-device <token>, " +
                    "set-subscription <email> <active|paused>, set-tier <email> <tier>, set-role <email> <user|admin>, delete-user <email>, list-users, list-devices <email>",
            )
            kotlin.system.exitProcess(2)
        }
    }
}

private fun admin(block: (AccountsStore) -> Unit) {
    val db = Db.forEnv()
    if (db == null) {
        System.err.println("no accounts store: set LACIA_DB_PATH (sqlite) or LACIA_DB_URL/LACIA_DB_USER/LACIA_DB_PASSWORD (postgres)")
        kotlin.system.exitProcess(1)
    }
    block(AccountsStore(db))
}

private fun adminArg(command: String, args: Array<String>, index: Int): String =
    args.getOrNull(index)?.takeIf { it.isNotBlank() } ?: run {
        System.err.println("$command needs argument ${index + 1}")
        kotlin.system.exitProcess(2)
        @Suppress("UNREACHABLE_CODE") ""
    }

private fun serve() {
    val port = System.getenv("LACIA_SERVER_PORT")?.toIntOrNull() ?: 8080
    // Bind address: loopback in deployments that terminate TLS in front (nginx on 443),
    // so the only public entry is the TLS front; "*" listens on every interface.
    val bind = System.getenv("LACIA_BIND").orEmpty().ifBlank { "*" }

    val token = System.getenv("LACIA_SERVER_TOKEN").takeUnless { it.isNullOrBlank() }
        ?: System.getenv("LACIA_SERVER_TOKEN_FILE")?.takeIf { it.isNotBlank() }
            ?.let { Files.readString(Path.of(it.trim())).trim().takeUnless { value -> value.isEmpty() } }
        ?: UUID.randomUUID().toString().replace("-", "").also {
            // The one seeded device token for this run (HOSTED_LOOP_PLAN.md §5, personal mode).
            println("device token: $it")
        }
        // Shape, not value: enough to debug credential loading without leaking the secret.
        println("token loaded: length=${token.length} first=${token.first()} last=${token.last()}")

    val baseUrl = System.getenv("LACIA_MODEL_BASE_URL").orEmpty().trim()
    val model = System.getenv("LACIA_MODEL_MODEL").orEmpty().trim()
    val apiKey = System.getenv("LACIA_MODEL_API_KEY") ?: ""
    if (baseUrl.isEmpty() || model.isEmpty()) {
        System.err.println(
            "the model is not configured: set LACIA_MODEL_BASE_URL and LACIA_MODEL_MODEL" +
                " (LACIA_MODEL_API_KEY when the provider wants one), the same values the app's" +
                " language-model settings screen holds",
        )
        kotlin.system.exitProcess(1)
    }

    // Opt-in episode logging (plaintext, personal mode): unset = nothing is stored.
    val episodesDir: Path? = System.getenv("LACIA_EPISODES_DIR")?.takeIf { it.isNotBlank() }
        ?.let { Path.of(it).also { dir -> Files.createDirectories(dir) } }

    // The accounts layer: absent in pure personal mode (seeded token only), present from
    // the moment a database is configured, which is what enables /v1/pair.
    val accountsDb = Db.forEnv()
    val accounts: AccountsStore? = accountsDb?.let { db ->
        println("accounts: ${if (db.dialect == DbDialect.POSTGRES) "postgres" else "sqlite"} — /v1/pair enabled")
        AccountsStore(db)
    }
    // The per-user credential vault (Layer C) — exists with the accounts store; its
    // master key comes from LACIA_VAULT_KEY or the 0600 ~/.lacia/server-vault.key file
    // (generated, printed, and yours to back up).
    val vault: CredentialVault? = accountsDb?.let { db -> CredentialVault(db, VaultKeys.resolve()) }

    val emailApiKey = System.getenv("LACIA_EMAIL_API_KEY")?.trim()
        ?: System.getenv("LACIA_RESEND_API_KEY")?.trim().orEmpty()
    val emailFrom = System.getenv("LACIA_EMAIL_FROM")?.trim().takeUnless { it.isNullOrBlank() }
        ?: "Lacia <no-reply@lacia.canton.graphics>"
    val publicBaseUrl = System.getenv("LACIA_PUBLIC_URL")?.trim().takeUnless { it.isNullOrBlank() }
        ?: "https://lacia.canton.graphics"
    val emailer: EmailSender? = emailApiKey.takeUnless { it.isNullOrBlank() }?.let {
        println("email confirmation: enabled via Resend, from $emailFrom")
        ResendEmailSender(apiKey = it, from = emailFrom, publicBaseUrl = publicBaseUrl)
    }
    if (emailer == null) {
        println("email confirmation: disabled (set LACIA_EMAIL_API_KEY to require it)")
    }

    DecideServer(
        port = port,
        token = token,
        engine = ModelDecideEngine(OpenAiCompatibleModelClient(baseUrl = baseUrl, apiKey = apiKey, model = model)),
        episodeLogger = episodesDir?.let { EpisodeLogger(it) },
        modelDescription = EpisodeStepRecord.modelDescription(model, baseUrl),
        modelName = model,
        accounts = accounts,
        personas = accountsDb?.let { PersonasStore(it) },
        settings = accountsDb?.let { SettingsStore(it) },
        signupsOpen = System.getenv("LACIA_SIGNUP_OPEN") != "false",
        vault = vault,
        defaultModelConfig = ModelConfig(baseUrl = baseUrl, apiKey = apiKey, model = model),
        bindAddress = bind,
        trustProxy = System.getenv("LACIA_TRUST_PROXY") == "true",
        emailer = emailer,
        publicBaseUrl = publicBaseUrl,
    ).start()
    println("decide v1 listening on $bind:$port" + if (episodesDir != null) ", episodes at $episodesDir" else ", episode logging off")
}
