# The hosted-loop server

The server that accepts an episode step (goal, screen, optional screenshot) and returns the
next JSON action, plus accounts, pairing, the dashboard, and the model relay. This document
is about **where its files are, how to build it without the app, and what stands in the way
of merging it**. The wire details are in [`../../SERVER_API_DOC.md`](../../SERVER_API_DOC.md)
and [`../../contract/`](../../contract/); the design record is `HOSTED_LOOP_PLAN.md` in the
worktree (intentionally untracked).

## 1. Where the files are

The server was **merged into `main` on 2026-12-04** (merge commit `43b9bff`). It lives in
the `server/` module of the repository and builds from either worktree:

| | Path |
|---|---|
| Repository | `/home/bctnry/workspace/project-lacia` |
| Main worktree | `/home/bctnry/workspace/project-lacia` (now contains `server/`) |
| Server worktree | `/home/bctnry/workspace/project-lacia-hosted-loop` (`hosted-loop` branch kept) |
| Server module | `server/` |
| Wire specs | `contract/` (same revision in both worktrees since the merge) |
| Client guide | `SERVER_API_DOC.md` at the repository root |

The server was developed on its own branch because the app work in progress touched the same
files a merge would need (`PhoneUseSkill.kt`, `PhoneController.kt`, the onboarding flow).
That work is committed as `59058f2`, the branch was merged as `43b9bff`, and the branch itself
is kept rather than deleted so the server commits remain easy to inspect in isolation.

Everything that makes up the server is in the module:

| Path | What it is |
|---|---|
| `server/src/main/kotlin/dev/lacia/server/Main.kt` | Entry point, env parsing, CLI commands, startup |
| `DecideHandler.kt` | Every HTTP route: decide, gateway, pair, dashboard, admin, static |
| `Accounts.kt` | Users, sessions, devices, tiers, roles, knobs, usage, episodes index |
| `Guard.kt` | Body caps, failure limiter, proxy-aware client addresses |
| `KeyExchange.kt`, `Vault.kt` | Layer A/B envelopes, Layer C credential vault |
| `Tiers.kt`, `Episodes.kt`, `Db.kt`, `Contract.kt` | Plan quotas, episode logging, schema/migrations, wire types |
| `server/src/main/resources/dashboard/` | `index.html` (console), `admin.html`, `console.js`, `admin.js`, `styles.css` |
| `server/README.md` | The operational reference: every environment variable, every CLI command |

The module has **no dependency on the app or on `core`**: nothing under `server/src` imports
`dev.lacia.core.*` or `dev.lacia.app.*`. Its dependencies are five external libraries
(`org.json`, `sqlite-jdbc`, `postgresql`, `HikariCP`, `bcprov`) declared in
`server/build.gradle.kts`.

## 2. Building only the server

### In the multi-project build

From the server worktree:

```bash
cd /home/bctnry/workspace/project-lacia-hosted-loop
./gradlew :server:installDist \
  -Dorg.gradle.java.home=/home/bctnry/.gradle/jdks/eclipse_adoptium-21-amd64-linux.2 \
  -Pkotlin.compiler.execution.strategy=in-process
```

`installDist` compiles and packages only `:server`; the app modules are configured but their
compile tasks do not run. Output: `server/build/install/server/bin/server`. The task works
from either worktree now that `main` includes `:server`.

Two flags are not optional on this machine:

- `-Dorg.gradle.java.home=…21…` — Kotlin 2.0.21's jrt reader throws
  `IllegalArgumentException: 25.0.4` on the Android Studio JBR (JDK 25), so the server
  compiles on a JDK 21. The same reason is recorded in `settings.gradle.kts` next to the
  toolchain plugin.
- `-Pkotlin.compiler.execution.strategy=in-process` — the default Kotlin daemon inherits the
  wrong JDK in this setup.

### As a standalone project

The server also builds with no app modules in the build at all. This was verified on
2026-12-04 (43 s, `installDist` produced a working launcher). The directory needs:

```
lacia-server-standalone/
├── build.gradle.kts        # alias(libs.plugins.kotlin.jvm) apply false
├── settings.gradle.kts     # plugin + dependency repositories, include(":server")
├── gradle/
│   ├── libs.versions.toml  # from the hosted-loop branch, not main
│   └── wrapper/…
├── gradlew
└── server/                 # copied from the hosted-loop worktree
```

`settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories { gradlePluginPortal(); mavenCentral(); google() }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositories { mavenCentral(); google() }
}
rootProject.name = "lacia-server"
include(":server")
```

`build.gradle.kts`:

```kotlin
plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}
```

Then `./gradlew :server:installDist` with the same two flags. One trap: copy
`gradle/libs.versions.toml` from the **hosted-loop** branch. `main`'s catalog has neither the
`kotlin-jvm` plugin alias nor the server dependency aliases, and the build fails with a
confusing accessor error.

## 3. Configuration surface

What an operator can change from the browser, and what belongs to the deployment:

| Setting | Where | Takes effect |
|---|---|---|
| Server default model (base URL, model, key) | admin console → Server → Save | next decide/gateway call |
| Tier plan and default tier | admin console → Server → Save plan | next request; existing accounts on a removed tier resolve to the default |
| Sign-up open/closed | admin console → Accounts switch | immediately |
| Per-user model credentials | user console → Language model | next request |
| Account tier, role, status | admin console → Accounts table | immediately |
| `LACIA_MODEL_BASE_URL` / `_MODEL` / `_API_KEY` | env file | restart; used when no stored server default exists |
| `LACIA_TIERS` / `LACIA_DEFAULT_TIER` | env file | restart; used only while no stored tier plan exists |
| `LACIA_SIGNUP_OPEN` | env file | seeds the sign-up switch before an admin flips it |
| `LACIA_SERVER_PORT`, `LACIA_BIND` | env file | restart |
| `LACIA_DB_PATH` or `LACIA_DB_URL/USER/PASSWORD` | env file | restart |
| `LACIA_EPISODES_DIR` | env file | restart |
| `LACIA_WORKERS` | env file | restart |
| `LACIA_TRUST_PROXY` | env file | restart |
| `LACIA_SERVER_TOKEN` / `LACIA_SERVER_TOKEN_FILE` | env file | restart |
| `LACIA_VAULT_KEY` | env file (else the 0600 key file) | restart; changing it makes stored keys unreadable |
| `LACIA_EMAIL_API_KEY` | env file | restart; enables the email-confirmation gate (unset = signup auto-confirms) |
| `LACIA_EMAIL_FROM` | env file | restart; default `Lacia <no-reply@lacia.canton.graphics>` |
| `LACIA_PUBLIC_URL` | env file | restart; base for the confirmation link, default `https://lacia.canton.graphics` |

The read-only half of that table is displayed in the admin console's Server tab, so the
live deployment's effective values are visible without shell access. The env model is
the fallback for the stored server default, not a competing source: personal credential →
stored server default → env.

## 4. Running it locally

```bash
server/build/install/server/bin/server
```

It refuses to start until a model is configured: `LACIA_MODEL_BASE_URL` and
`LACIA_MODEL_MODEL` are mandatory, `LACIA_MODEL_API_KEY` only when the provider wants one.
Port defaults to `8080`; **bind defaults to every interface**, so set `LACIA_BIND=127.0.0.1`
when something else terminates TLS. The device token comes from `LACIA_SERVER_TOKEN` or the
`LACIA_SERVER_TOKEN_FILE` it points at, and is printed at startup when neither is set.

The accounts layer is optional: with neither `LACIA_DB_PATH` (SQLite) nor `LACIA_DB_URL`
(PostgreSQL) set, the server runs in the original single-token personal mode with no
pairing and no dashboard. Set one of them to get `/v1/pair` and the consoles.
`GET /health` answers `{"ok":true}`.

The dashboard is at `/` and `/admin`; its session store is the same SQLite/PostgreSQL
database. Static assets are bundled into `server.jar`, so any HTML/JS/CSS change needs a
rebuild, not just a file copy.

## 5. Tests

```bash
./gradlew :server:test \
  -Dorg.gradle.java.home=/home/bctnry/.gradle/jdks/eclipse_adoptium-21-amd64-linux.2 \
  -Pkotlin.compiler.execution.strategy=in-process \
  -Dlacia.test.postgres.url=jdbc:postgresql://127.0.0.1:55432/lacia
```

- **39 tests** across `AccountFlowTest`, `EndpointBehaviorTest`, `FixturesContractTest`, and
  `GuardTest`; the last run was 39 passed, 0 failed, 0 skipped.
- SQLite tests need nothing. The PostgreSQL smoke test runs only when
  `lacia.test.postgres.url` is set; the local container is `lacia-pgtest` on port `55432`.
- `FixturesContractTest` replays `contract/agent-decide/v1/fixtures/*.json` through the real
  endpoint with the model stubbed, so the server and the app share those files as their
  contract test inputs.

The client-side suites live on `main` (`core/router`); they are not part of the server
module. `HostedServerLiveTest` starts a real server binary and currently looks for it at a
hard-coded path in the server worktree — see §8.

## 6. Deployment

The live instance is `https://lacia.canton.graphics` on `85.190.127.7` (FreeBSD VPS), running
the server worktree's build, not anything from `main`.

| | Path |
|---|---|
| App | `~/lacia/server` |
| Environment | `~/lacia/etc/env` (0600) |
| Device seed token | `~/lacia/etc/token` (0600) |
| Data / SQLite | `~/lacia/episodes/accounts.db` |
| Dashboard credentials | `~/lacia/etc/dashboard-credentials` (0600) |
| JVM | extracted OpenJDK 27 JRE at `~/lacia/runtime/usr/local/openjdk27-jre-headless` |
| Start script | `~/lacia/run.sh` — sources the env file and execs the JVM |
| Proxy | nginx on 443, Let's Encrypt: static site at `/`, `/v1/`, `/confirm`, `/console`, `/admin`, `/health` proxied to `127.0.0.1:8080` |
| Public site | `/usr/local/www/lacia` (from the repository's `site/`) |

The process is started with `nohup ~/lacia/run.sh &` and there is **no supervisor entry**:
the crontab has no Lacia line, so if the JVM exits nothing brings it back. That is the
current deployment's weakest operational point.

Update procedure: build `:server:installDist` in the worktree, tar
`server/build/install/server`, `scp` it to the host, unpack over `~/lacia/server`, restart
the JVM. The server does not need the app build and does not need the branch merged to
deploy.

## 7. Merge status

Merged on 2026-12-04 as `43b9bff` (`Merge branch 'hosted-loop'` into `main`), after a trial
merge had been built and tested in a scratch worktree. The merge itself brought in the
16 server commits and nothing else:

- adds `server/` with its sources, tests, and bundled dashboard;
- adds `:server` and the foojay toolchain plugin to `settings.gradle.kts`;
- adds the `kotlin-jvm` plugin alias and the four server library aliases to
  `gradle/libs.versions.toml`;
- updates `contract/` to the newer revision (adds `episodeId`, removes the obsolete
  `rawReply` fixture member, adds the gateway spec);
- keeps `main`'s app-side clients and onboarding untouched, and `SERVER_API_DOC.md` was
  already identical on both sides.

Verification on the merged tree in the main worktree:

- `:server:test` — 39 tests, 0 failures, 0 skipped (SQLite plus the PostgreSQL smoke test).
- `:core:router:testDebugUnitTest` — 45 tests, 0 failures, 2 skipped (the live-Ollama pair).

The `hosted-loop` branch and its worktree are kept. Deployments still build from that
worktree, and its server source is identical to `main`'s after the merge, so the live
instance keeps running the same code without a redeploy.

What remains is Phase 1: moving the in-app loop into `core/agent`/`core/llm`, after which
the prompt and parser code currently duplicated between the app and `server/` can be reduced
to one implementation.

## 8. Known rough edges

- `HostedServerLiveTest` (on `main`) resolves the server binary through a hard-coded path
  into this worktree. It passes here and skips on a machine without that path. After the
  merge it should use a relative path from a built `:server`.
- `contract/` is now the newer revision in both worktrees. Editing it in one worktree and
  not the other reintroduces the drift the merge just removed.
- The root copies `SERVER_API_DOC.md` and `HOSTED_LOOP_PLAN.md` are snapshots. The canonical
  `SERVER_API_DOC.md` is the one in the `hosted-loop` worktree; the plan file is a working
  note and is intentionally untracked.
- `TEST_ACCOUNT.md` in the app worktree holds credentials for a disposable live account and
  is intentionally untracked. Delete the account when it is no longer needed.
