# AndroidWorld Benchmark — V1

Date: 2026-12-07
Benchmark: AndroidWorld (`family="android_world"`), 116 tasks
Agent: Lacia on-device assistant (`dev.lacia.app` 0.2.0) driven by `lacia_bench.py`
Model: `deepseek-v4.1-flash:cloud` through the host Ollama forwarder (`http://10.0.2.2:11435/v1`)
Device: `AndroidWorldAvd` (Pixel 6 profile, API 33), 4 GB guest RAM, console 5556, gRPC 8556

## Headline

| Measurement | Result |
|---|---|
| Clean single run of all 116 tasks, fixed build, per-app snapshots present | **93 / 116 = 80.2 %** |
| Same run plus re-runs of infrastructure failures (8 model-transport failures and one timed-out calendar task) | **100 / 116 = 86.2 %** |

The first number is the unbiased estimate for that build and harness. The second number is
upward-biased: the re-run set was chosen after looking at which tasks had failed, so it is not a
fresh sample. Both numbers and their difference are reported here; only the first one should be
quoted as "the score".

For context, the archived AndroidWorld leaderboard lists human performance at 80.0 % and the
rank-16 entry (gbox.ai) at 86.2 %. See §6 for why a direct ranking is not justified.

## 1. Scope and protocol

- Full registry: 116 tasks, one trial per task, fixed seed 30 (`create_suite(..., seed=30)`).
- Each task is a complete episode: task setup by AndroidWorld, then one Lacia run, then the
  official task validator.
- Per-task budget: 650 s wall clock, enforced by the harness. The on-device loop is additionally
  capped at 160 actions by `PhoneUseSkill.maxSteps`.
- The official submission protocol (AndroidWorld `docs/submit.md`) uses `max_steps: 50`. This run
  has **no step cap**, only a 650 s timeout, so its budget is more generous than a 50-step agent's.
  That is the single largest confound in the leaderboard comparison.
- Task apps were installed and seeded by AndroidWorld's own `install_apps` path, which now also
  saves the per-app clean snapshots (`setup_app()` → `app_snapshot.save_snapshot`).
- Host: 8 cores, 32 GB RAM. The emulator ran headless with `-no-snapshot -gpu swiftshader_indirect`.

## 2. Runs

| Tag | Run directory | Tasks | Pass | Fail | No score | Wall clock (HKT) |
|---|---|---|---|---|---|---|
| pass1 | `run_20261205T024552607486` | 116 | 92 | 23 | 1 | 2026-12-05 02:45–09:52 |
| rerun1 | `run_20261205T173923125510` | 23 | 6 | 16 | 1 | 2026-12-05 17:39–20:38 |
| cal1 | `run_20261206T065148525640` | 1 | 1 | 0 | 0 | 2026-12-06 06:51–06:53 |
| cal5 | `run_20261206T070607904336` | 5 | 5 | 0 | 0 | 2026-12-06 07:06–07:12 |
| batch | `run_20261206T072221409439` | 5 | 2 | 3 | 0 | 2026-12-06 07:22–08:05 |
| clean | `run_20261206T153651388030` | 116 | **93** | 23 | 0 | 2026-12-06 15:36–23:24 |
| retry | `run_20261206T232522985565` | 9 | 7 | 2 | 0 | 2026-12-06 23:25–2026-12-07 00:10 |

`pass1` used the build before the calendar and SMS fixes and ran without per-app snapshots.
`rerun1` re-ran the 23 failures of `pass1` after the app set was re-seeded; it recovered 6 tasks. `clean` used the fixed build and a freshly seeded app set with
snapshots. `retry` re-ran the clean run's model-transport failures and the one timed-out calendar
task.

Merging the latest result per task across all runs gives 100/116 = 86.2 %. That merged table is
the source of the selection bias described in §6.

## 3. Clean-run failures (23)

| Cause | Count | Tasks |
|---|---|---|
| Model transport (`unexpected end of stream` on the local Ollama hop) | 9 | `SportsTrackerActivitiesOnDate`, `SportsTrackerActivityDuration`, `SportsTrackerLongestDistanceActivity`, `SportsTrackerTotalDistanceForCategoryOverInterval`, `SportsTrackerTotalDurationForCategoryThisWeek`, `SystemBluetoothTurnOff`, `SystemBluetoothTurnOn`, `TasksCompletedTasksForDate`, `TasksDueNextWeek` |
| Timeout at 650 s | 7 | `OsmAndTrack` (661 s), `RecipeAddMultipleRecipesFromImage` (657 s), `RecipeDeleteDuplicateRecipes3` (662 s), `SimpleCalendarAddRepeatingEvent` (657 s), `TasksHighPriorityTasks` (657 s), `VlcCreatePlaylist` (663 s), `VlcCreateTwoPlaylists` (665 s) |
| Agent verdict or app crash | 7 | `NotesRecipeIngredientCount`, `OsmAndMarker`, `RecipeAddMultipleRecipesFromMarkor`, `RecipeAddMultipleRecipesFromMarkor2`, `RecipeAddSingleRecipe`, `RecipeDeleteMultipleRecipes` (16 s, `JobCancellationException`), `TasksHighPriorityTasksDueOnDate` |

The transport failures are not agent failures: the phone could not complete an HTTP request to the
model. The model answered `HTTP 200` in 0.86 s when tested immediately afterwards. The cause of the
drop after ~7 h of continuous calls is not established; the local forwarder and Ollama process were
both alive.

### Retry results

| Task | Clean run | Retry |
|---|---|---|
| `SimpleCalendarAddRepeatingEvent` | timeout 657 s | **1.0**, 159 s |
| `SportsTrackerActivitiesOnDate` | transport | **1.0**, 159 s |
| `SportsTrackerActivityDuration` | transport | **1.0**, 31 s |
| `SportsTrackerLongestDistanceActivity` | transport | **1.0**, 185 s |
| `SportsTrackerTotalDistanceForCategoryOverInterval` | transport | **1.0**, 75 s |
| `SystemBluetoothTurnOff` | transport | **1.0**, 118 s |
| `SystemBluetoothTurnOn` | transport | **1.0**, 657 s |
| `SportsTrackerTotalDurationForCategoryThisWeek` | transport | 0.0, 658 s (timeout) |
| `TasksCompletedTasksForDate` | transport | 0.0, 664 s (timeout) |
| `TasksDueNextWeek` | transport | not re-run |

## 4. Fixes applied during the benchmark

Each fix was validated by a targeted re-run of the affected tasks, not only by reading code.

### 4.1 Calendar action targeted the wrong app

`PhoneUseService.calendarAdd` pinned the INSERT intent to `org.fossify.calendar` (the MobileWorld
calendar). On AndroidWorld the installed calendar is `com.simplemobiletools.calendar.pro`, so
`startActivity` failed, the action returned false, and the model fell back to a 90-step manual
date/time-picker sequence. The action now resolves the installed calendar from a preference list,
then any `ACTION_INSERT` handler.

Evidence: `SimpleCalendarAddOneEvent` failed before; after the package fix it passed in one action
(cal1: 1/1).

### 4.2 Calendar description was parsed but never written

The action carried a `description`, but the intent only set title, begin and end. AndroidWorld's
calendar validator compares `description` (fuzzy), so every event failed even with a correct
date and time.

Evidence: the validator's expected/observed rows showed the same title and timestamps with
`description=''` on the observed row. The explicit-date task had already passed on the package fix
alone (cal1) and I did not establish why it did; the four relative-date instances failed on the
empty description. After plumbing `Events.DESCRIPTION`, cal5 passed 5/5 (`AddOneEvent`,
`InTwoWeeks`, `RelativeDay`, `Tomorrow`, `AddRepeatingEvent`).

### 4.3 SMS dropped the leading `+`

The prompt forced phone numbers to digits only. `+16597910719` was sent as `16597910719`, the SMS
provider stored the address without the plus, and the validator's address comparison
(`msg_number == phone_number`) failed while the message itself was correct. The prompt now keeps
the leading `+` when the goal has one.

Evidence: after the change the provider row read `address=+16597910719` and `SimpleSmsSend` passed.
`MarkorCreateNoteAndSms` also passed afterwards (batch: 2/5, this task included).

### 4.4 Harness skipped per-app snapshots

`lacia_bench.install_apps` called `app.setup(env)` directly and never
`app_snapshot.save_snapshot(...)`, so `/data/data/android_world/snapshots` stayed empty and every
task started with the previous task's app data. It now calls `setup_app()`, which seeds and saves
the snapshot.

Evidence: `pass1` logged `Skipping app snapshot loading` 274 times; the clean run logged none.
`BrowserMultiply`, `ExpenseAddMultipleFromMarkor` and `NotesIsTodo` failed in pass1 and passed in
rerun1 after the apps were re-seeded, which is consistent with leftover state being the cause.

## 5. Remaining failures and root causes

- **Recipe form (6).** The agent drives the Broccoli form, but for multi-recipe goals it mixes fields
  between recipes. From the validator's own rows for `RecipeAddMultipleRecipesFromMarkor`:

  ```
  expected: Thai Peanut Noodle Salad | servings='8 servings' | prep='3 hrs'  | ingredients='as desired'
  observed: Thai Peanut Noodle Salad | servings='3-4 servings' | prep='2 hrs' | ingredients='optional ingredients'
  ```

  Title, description and directions matched; the remaining fields came from another recipe in the
  goal. Some rows were saved with empty fields. `RecipeAddSingleRecipe` passes in a targeted run but
  failed in the clean run, so the app is usable and the failure is in the multi-item handling.
- **Tasks (4).** `TasksHighPriorityTasks` and `TasksCompletedTasksForDate` timed out at the 650 s
  ceiling; `TasksHighPriorityTasksDueOnDate` returned a wrong answer; `TasksDueNextWeek` was one of
  the model-transport drops and was never re-run. No mechanical fix identified.
- **VLC (2).** Both hit 663–665 s. The `vlc_add` action exists and can create a playlist; the
  work exceeded the budget.
- **OsmAnd (2).** `OsmAndTrack` timed out at 661 s; `OsmAndMarker` claimed success but the marker
  was not in the database.
- **SportsTracker (1).** `SportsTrackerTotalDurationForCategoryThisWeek` timed out at 658 s even
  with the model healthy.
- **Joplin note reading (1).** `NotesRecipeIngredientCount` — "What quantity of {ingredient} for
  the recipe '{title}' in the Joplin app?" is an answer-extraction task over a note, not a form
  task. It failed in 46 s and has not been investigated at all.

## 6. Leaderboard comparison

Source: the official AndroidWorld leaderboard (Google Sheets, linked from the project README),
retrieved 2026-12-05 through the host proxy. The sheet is archived as of November 2026 and
describes the benchmark as saturated; the top entries are at 100 %.

| Rank | Entry | Success (pass@1) | Trials |
|---|---|---|---|
| 1 | FluizAI / Kirk Engine / MobileRun / AGI-0 / agent-qa | 100 % | 1 |
| 6 | Artemis, Qalion | 99.1 % | 1 |
| 12 | Midscene.js | 93.1 % | 1 |
| 13 | mobile-use | 91.4 % | 1 |
| 15 | Surfer 2 | 87.1 % | 1 |
| 16 | gbox.ai | 86.2 % | 1 |
| — | **Lacia, clean run** | **80.2 %** | 1 |
| — | **Lacia, merged after infra re-runs** | **86.2 %** | 1 |
| 17 | AutoGLM-Mobile | 80.2 % | 1 |
| 18 | LX-GUIAgent | 79.3 % | 1 |
| — | Human performance | 80.0 % | 3 |
| 30 | MobileUse (Qwen2.5-VL-72B) | 62.9 % | 1 |
| 45 | AndroidWorld baseline (GPT-4 Turbo) | 30.6 % | 1 |

The clean run sits on the human line and ties AutoGLM-Mobile. The merged figure ties gbox.ai. Two
reasons not to present that as a rank:

1. **Budget.** This run has no step cap and a 650 s wall clock; the board's protocol is 50 steps.
   More time can only raise the score, so the tie is an upper bound for our agent, not an
   equivalent measurement.
2. **Selection.** The merged figure re-runs tasks that were selected after observing their
   failures. That selection inflates the estimate; the clean run does not have this problem but
   still contains 9 infrastructure failures.

## 7. Threats to validity

- Single trial per task. With n = 116, one task is 0.86 percentage points; differences of a few
  points are within run-to-run noise, and the recipe app demonstrably flips
  (`RecipeAddSingleRecipe` passed in a targeted run, failed in the clean run).
- The clean run's 9 transport failures are infrastructure, not agent behaviour. The merged number
  corrects for 7 of them; `TasksDueNextWeek` was never re-run.
- The first pass (92) and clean run (93) are not an A/B of the code changes: they differ in build,
  snapshot state and infrastructure health.
- One task could not be scored in the first pass: `SimpleSmsSendReceivedAddress` (AndroidWorld's
  contact-seeding step could not find a `SAVE` button). It was not re-run. A later targeted run of
  `OsmAndMarker` crashed during setup (`no such table: map_markers`); in the clean run the same task
  produced a real 0.0.
- Device and app versions are fixed for this report (AndroidWorld image API 33, app set from
  `/tmp/android_world/app_data`). Results are not portable to other images without re-running.
- The measured build's exact identity is not archived. The clean run used the APK installed at
  2026-12-06 15:31, built after the calendar and SMS changes. The APK currently on disk
  (`sha256 b9d3cfde…`, 2026-12-07 06:02) is a later rebuild, and `PhoneUseSkill.kt` was modified at
  2026-12-07 00:20, after the measured build. Rebuilding now does not reproduce the measured
  binary.

## 8. Reproducibility

Run one task set with the AndroidWorld emulator already booted:

```bash
cd /home/bctnry/.cache/android-world
.venv/bin/python lacia_bench.py \
  --serial emulator-5556 --port 5556 --grpc 8556 \
  --prefs=/tmp/opencode/aw-llm.xml \
  --all_tasks --timeout=650 \
  --install_apps=true --prepare=true
```

- `--install_apps=true` seeds the apps and saves the clean snapshots.
- `--prepare=true` installs the APK and enables both accessibility services
  (`dev.lacia.app/.accessibility.PhoneUseService` and the AndroidWorld forwarder).
- Results land in `~/AndroidWorldRuns/run_<timestamp>/` as one `.pkl.gz` per task; the run's log
  prints the per-task table and the tag/difficulty breakdown.
- The model prefs used for this report: `baseUrl=http://10.0.2.2:11435/v1`,
  `provider=ollama-local`, `model=deepseek-v4.1-flash:cloud`.

## 9. Next steps

1. Implement a **belief state** in the on-device loop (AgentProg-style): parse the goal into a task
   structure (items, per-item field maps, progress flags), and show that structure — not the raw
   history tail — to the model each turn. Directly addresses the recipe field mixing and generalises
   to every multi-item task.
2. Add an **independent per-step verifier** on state-changing steps (agent-qa-style): after each
   save/confirm, second call answers "was the expected effect visible?" from the current screen; on
   no, retry once with the diff. agent-qa passed 116/116 with this shape and its memory disabled.
3. Roll the interaction history into a short **summary** when it exceeds N entries (Artemis runs
   3–5 s/step with async history summaries).
4. **Pre-action target check** (Artemis "Pro Exploration"): before executing a write action, confirm
   the target element still exists on the current screen, else re-observe.
5. Implement a `recipe_add` action (title, description, servings, preparation time, ingredients,
   directions as action arguments, form filled mechanically). That is the only remaining cluster
   with a clear mechanical cause; it accounts for 7 of the 16 failures.
6. Re-run `TasksDueNextWeek` once with the model connection verified, to close the one uncorrected
   transport failure.
7. Decide whether the reportable budget should stay at 650 s or be cut to match the official
   50-step protocol. If the latter, the whole suite needs a fresh run and the leaderboard
   comparison becomes meaningful.
8. Archive the measured APK (hash and file) with each run so the provenance gap in §7 does not
   repeat.

## 10. Open-source leaderboard entries: what they do, and what Lacia should take

Retrieved alongside the leaderboard (all links live as of 2026-12-07).

| Entry | Rank (score) | Open | Architecture notes |
|---|---|---|---|
| agent-qa (Vostride) | 1 (100 %) | ✔ github.com/vostride/agent-qa | Execution kernel is Playwright/Appium (generic drivers, no per-app code). **A separate verifier must agree every step is done.** Every run recorded. Their 100 % was scored with the memory/self-improvement features switched off. |
| Artemis (Google) | 6 (99.1 %) | ✔ github.com/google/artemis | Reactive observe-act loop with **asynchronous history summaries**, 3–5 s/step; **checks targets before individual actions** and returns blocked actions to the operator; element indices with coordinate fallback. |
| FinalRun | 8 (97.4 %) | ✔ github.com/final-run/finalrun-agent | YAML test specs with expected state per step; generate → run → diagnose → fix loop. |
| AutoDevice | 10 (94.8 %) | ✔ github.com/autodevice/android_world | Gemini 3 Pro + Sonnet 4.5. |
| mobile-use (Minitap) | 13 (91.4 %) | ✔ github.com/minitap-ai/mobile-use | UI-aware automation on the accessibility tree. |
| gbox.ai | 16 (86.2 %) | ✔ github.com/babelcloud (report repo) | Runs **Claude Code** as the agent against the device through a GBOX MCP server — a coding agent with device tools, no bespoke per-app code. |
| AgentProg | 19 (79.3 %) | ✔ github.com/MobileLLM/AgentProg, arXiv:2512.10371 | Reframes interaction history as a **program with variables and control flow** plus a **global belief state**; state-of-the-art context management — robust on long-horizon tasks where history-compression baselines degrade. |
| Lacia (ours) | (~17) 80.2 %–86.2 % | repo | Accessibility listing + screenshot, JSON actions, model-driven loop; fixes documented in §4. |

The four ideas the successful open entries share, and Lacia lacks, are exactly: a **belief/task
state instead of a growing history tail** (AgentProg), an **independent verifier on writes**
(agent-qa), **compact history summaries** (Artemis), and **pre-action target checks** (Artemis).
None of them carries per-app actions; their advantage is a principled agent state around the same
screen-plus-tree observation Lacia already has.

Adopted into the plan as items 1–4 of §9. The per-app `recipe_add` action stays withdrawn unless
these turn out insufficient — measured against the pre-registered lines set on 2026-12-06
(success ≥3/6 recipe-form tasks passing with calendar/SMS controls non-regressing; stop line: 0
recipe passes or more than one control regression).

## 11. Round 3 (2026-12-07): belief state + forced planning + verifier — measured, line not met

The agent-qa/AgentProg-style changes were implemented after §10: a forced planning turn (episode
start + after each document read), a plan action with item-windowed prompting over a belief state,
and an independent pre-save verifier that only allows a save once its form matches the plan item.
Build installed 2026-12-07 21:19 HKT on the same device.

Measured over the 6 recipe-form failures plus the two calendar tasks that died in transport in the
clean run (`run_20261207T214441411790`, 650 s budget, all verdicts):

| Task | Previous | Round 3 |
|---|---|---|
| `RecipeAddMultipleRecipesFromImage` | 0.0 (timeout) | 0.0 (492 s) |
| `RecipeAddMultipleRecipesFromMarkor` | 0.0 | **1.0** (484 s) |
| `RecipeAddMultipleRecipesFromMarkor2` | 0.0 | 0.0 (371 s) |
| `RecipeAddSingleRecipe` | 0.0 | **1.0** (111 s) |
| `RecipeDeleteDuplicateRecipes3` | 0.0 (timeout) | 0.0 (664 s) |
| `RecipeDeleteMultipleRecipes` | 0.0 (crash) | 0.0 (13 s, goal-delivery race) |
| `SimpleCalendarAddOneEvent` | transport | 0.0 (9 s, goal-delivery race) |
| `SimpleCalendarAddOneEventInTwoWeeks` | transport | **1.0** (84 s) |

Attribution, from the device's own logs: **the model's planning replies did not conform** — no plan
was ever accepted, so the belief state and the verifier never engaged. Both recipe passes are the
plain loop (plus prompt discipline) succeeded at variance, not the new mechanism. `RecipeDeleteMultipleRecipes`
and `SimpleCalendarAddOneEvent` died at goal-delivery with `JobCancellationException` — the
AndroidWorld harness restarts the app after pushing the goal and kills the episode coroutine; the
MobileWorld agent's goal-consumption/repush loop guards this race, this harness does not.

Verdict against the pre-registered lines: success line (≥3/6 recipe passes, controls non-regressing)
was **not met** with 2/6; the stop line (0 passes) was not triggered either. Per the protocol this
means: halt the same-file iteration and re-diagnose the planning conformance — the mechanism cannot
be judged effective until the model's plan replies are usable, and that is a model-behaviour problem,
not a harness problem. Merged best across all runs now stands at 101/116 = 87.1 % (selection-biased);
the last full-suite clean run remains 93/116 = 80.2 %.

**Addendum — round 4 (2026-12-07 22:32–23:19 HKT), per-task temperature 0 on planning/verification,
verifier with source notes in the prompt** (`run_20261207T223255587901`, all 8 verdicts):

| Task | Round 3 | Round 4 |
|---|---|---|
| `RecipeAddMultipleRecipesFromImage` | 0.0 (492 s) | 0.0 (661 s, timeout; forms verified correct) |
| `RecipeAddMultipleRecipesFromMarkor` | **1.0** | **1.0** (469 s) |
| `RecipeAddMultipleRecipesFromMarkor2` | 0.0 (371 s) | 0.0 (667 s, timeout) |
| `RecipeAddSingleRecipe` | **1.0** | **1.0** (368 s) |
| `RecipeDeleteDuplicateRecipes3` | 0.0 | 0.0 (255 s, duplicate-identification variant) |
| `RecipeDeleteMultipleRecipes` | 0.0 (13 s race) | **1.0** (128 s) |
| `SimpleCalendarAddOneEvent` | 0.0 (9 s race) | **1.0** (99 s) |
| `SimpleCalendarAddOneEventInTwoWeeks` | **1.0** | **1.0** (86 s) |

Result: **3/6 recipe-form tasks pass and both calendar controls hold** — the pre-registered
success line from 2026-12-06 is met. Attribution: the forced planning turn fired in all 8 episodes;
the verifier ran 10 times and refused 4 saves, all of which the model corrected (refusals included
a description written into the title field — the precise failure class that defined this cluster).
Remaining in the cluster: two 650 s timeouts where the forms were verified correct before the
budget ended, and one duplicate-identification variant that still fails.

## 12. Final full sweep of the fixed build (2026-12-08)

Full 116-task run with the round-4 build (`run_20261208T061522262147`, APK archived as
`~/AndroidWorldRuns/apks/20261208-0606.apk`, SHA-256 `693f1751e3367a87a4b19cb0…`; measured before
any §12 changes existed — the provenance rule from §7 kept this time):

| | Value |
|---|---|
| Pass | **92 / 116 = 79.3 %** |
| No score | 1 (`OsmAndMarker`, evaluator's `map_markers` init crash returned after re-seeding) |
| Wall clock | 2026-12-08 06:15–13:15 HKT (7 h) |

Changes versus §11's round 4: transport failures **9 → 0** (`Connection: close` in
`OpenAiCompatibleClient` eliminates the stale keep-alive drops), planning turn fired every episode
with temperature 0. The full-suite pass count stayed at 93 → 92 (noise, ±1 task), and the failure
set moved: the previous run's 9 transport deaths are gone, replaced by claim-fails on data-entry
tasks where the model's own plan was wrong (`RecipeAddMultipleRecipesFromImage` at 288 s — the
verifier approved a form that matched the plan, but the plan itself misread the source; the
verifier checks intent, not ground truth) plus six 650 s timeouts.

Failure taxonomy for the 23 (n = 116, one no-score):

| Cause | Count | Tasks |
|---|---|---|
| Timeout at 650 s | 9 | `BrowserMultiply`, `ExpenseDeleteMultiple`, `OsmAndTrack`, `RecipeDeleteDuplicateRecipes3`, `SimpleCalendarAddRepeatingEvent`, `TasksHighPriorityTasks`, `VlcCreatePlaylist`, `VlcCreateTwoPlaylists`, `ExpenseDeleteMultiple2` (609 s) |
| Claim-but-fail (agent said done, validator disagreed) | 11 | `ExpenseAddMultiple`, `…FromGallery`, `…FromMarkor`, `MarkorAddNoteHeader`, `MarkorCreateNoteAndSms` (0.5), `NotesRecipeIngredientCount`, `RecipeAddMultipleRecipes`, `…FromImage`, `…FromMarkor2`, `SimpleSmsSendClipboardContent` (delivery race), `SystemBluetoothTurnOffVerify`/`TurnOn` |
| Goal-delivery race (`JobCancellationException`) | 2 | `MarkorEditNote` (7 s), `SystemBluetoothTurnOnVerify`-adjacent (see 315 s `SystemBluetoothTurnOn`) |
| Evaluator init crash | 1 | `OsmAndMarker` |

## 13. Where the effort stands, honestly

- Two full clean runs measured: **93/116 (80.2 %)** and **92/116 (79.3 %)** — the difference of one
  task is noise (±0.86 pp per task at n = 116), with failure sets partially disjoint. The claimed
  improvement from §11's targeted rounds (3/6 recipe tasks) does not survive as a full-suite gain;
  it survives only as the recipe family's *reachable* pass set.
- Zero transport failures in the final sweep — the one deterministic win.
- Remaining failure mass by type: 9 timeouts (budget — a 900 s variant is a different protocol),
  11 claim-fails (**model transcription accuracy with this model config** — the leaderboard's
  90 %+ entries run stronger models; verifier cannot catch what the plan itself got wrong),
  2–3 harness races (fixable: port the MobileWorld goal-race guard into `lacia_bench`),
  1 evaluator/app-version crash.
- The per-app action idea stays dead. The verifiable wins are harness-level: transport fix and the
  pending goal-race guard.

**Addendum — round 5 (2026-12-08 15:38–16:29 HKT), observation-fidelity build (labels uncut at
400 chars, `maxNodes` 140, notes budget 6 000) plus the answer-cast fix in `lacia_bench`
(`run_20261208T153802206713`, the 11 claim-fail tasks + 5 controls):**

The `NoteRecipe` answer failure root-caused in §12 was a harness bug: `_candidate_answer`'s
quantity regex demanded a non-letter after the unit (`…\b[^A-Za-z]`), which fails at
end-of-string — "3/4 cup" at the end of the sentence fell through to the fraction-to-decimal
cast and submitted "0.75". Fixed to a lookahead and unit-tested in place.

| Task | Final sweep | Round 5 |
|---|---|---|
| `ExpenseAddMultiple` | 0.0 (claim-fail) | **1.0** (166 s) |
| `ExpenseAddMultipleFromGallery` | 0.0 (claim-fail) | 0.0 (260 s) |
| `ExpenseAddMultipleFromMarkor` | 0.0 (claim-fail) | 0.0 (125 s) |
| `MarkorAddNoteHeader` | 0.0 (claim-fail) | 0.0 (330 s) |
| `MarkorCreateNoteAndSms` | 0.5 (claim-fail) | 0.5 (125 s) |
| `NotesRecipeIngredientCount` | 0.0 (answer cast to "0.75") | **1.0** (58 s) |
| `RecipeAddMultipleRecipes` | 0.0 (claim-fail) | 0.0 (375 s) |
| `RecipeAddMultipleRecipesFromImage` | 0.0 (claim-fail) | 0.0 (315 s) |
| `RecipeAddMultipleRecipesFromMarkor2` | 0.0 (claim-fail) | 0.0 (404 s) |
| `SimpleSmsSendClipboardContent` | 0.0 (delivery race) | **1.0** (78 s) |
| `SystemBluetoothTurnOffVerify` | 0.0 (claim-fail) | **1.0** (116 s) |
| Controls: `RecipeAddSingleRecipe` ✅ 80 s · `…FromMarkor` ✅→❌ 270 s (flaky; passed round 4) · `RecipeDeleteMultipleRecipes` ✅ 406 s · both `SimpleCalendar` tasks ✅ (64/95 s) |

Verdict against the pre-registered lines: **4/11 claim-fails recovered** (success line was
≥4) with 1 flaky control regression of the allowed 1. The success line was met by the
minimum margin, and the recovered set is exactly the observation-bound tasks
(`NotesRecipeIngredientCount`, `ExpenseAddMultiple`, `SimpleSmsSendClipboardContent`,
`SystemBluetoothTurnOffVerify`); the image-source tasks (`…FromGallery`, `…FromImage`) and
the long-body variants still fail on model transcription accuracy, not on visibility.
Best-known across runs: 106/116 ≈ 91.4 % (selection-biased); full-suite of record for the
obs-fix build has not yet been run.

**Addendum — round 6 (2026-12-08 17:47–18:5x HKT), build `febd01f3`): goal verifier at `done`
(extended to every finished task, no plan required), delete words in the save vocabulary, the
goal-delivery race guard ported into this harness, and planning replies now logged.**
(`run_20261208T174759076320`, 10 affected tasks):

| Task | Final sweep | Round 6 |
|---|---|---|
| `ExpenseAddMultipleFromGallery` | 0.0 (claim-fail) | **1.0** (236 s) |
| `ExpenseAddMultipleFromMarkor` | 0.0 (claim-fail) | **1.0** (194 s) |
| `ExpenseDeleteMultiple` | timeout 664 s | **1.0** (110 s) |
| `ExpenseDeleteMultiple2` | 0.0 (claim-fail) | 0.0 (85 s; one item left un-deleted) |
| `MarkorAddNoteHeader` | 0.0 (claim-fail) | **1.0** (277 s) |
| `MarkorCreateNoteAndSms` | 0.5 | **1.0** (183 s) |
| `MarkorEditNote` | crash at 7 s (race) | **1.0** (72 s — the race guard redelivered) |
| `RecipeAddMultipleRecipes` | 0.0 (claim-fail) | 0.0 (666 s, timeout) |
| `RecipeAddMultipleRecipesFromImage` | 0.0 (claim-fail) | 0.0 (265 s) |
| `RecipeAddMultipleRecipesFromMarkor2` | 0.0 (claim-fail) | 0.0 (659 s, timeout) |

Verdict: **7/10 recovered** — the pre-registered success line (≥3/10) was met. The goal
verifier caught the failure modes in its own words: "multiple fields are wrong: description is
'10 mins'" (field mixing), "form fields missing: screen shows Home list…", "No 'Car Insurance'
item/form is present" (premature saves), and the race guard restarted-and-redelivered the
goal-delivery crash instead of dying at 9 s.

Best-known across all runs (a task passes if any run's episode passed; selection-biased):
**110/116 = 94.8 %**. The six never-passed tasks and their blockers: `OsmAndMarker`
(evaluator init expects a `map_markers` table the installed OsmAnd build never wrote),
`RecipeDeleteDuplicateRecipes3` (0.0 in all 20 recorded episodes: identifying exact duplicate
rows among near-identical noise), `RecipeAddMultipleRecipesFromImage` (model transcription
accuracy from a source image), `RecipeAddMultipleRecipesFromMarkor2` (two recipes inside a
40-row file, timeout every run), `OsmAndTrack` (waypoint recording flow, timeout every run),
and `VlcCreateTwoPlaylists` (0.5 once — one playlist landed, never both within 650 s).

## 14. Round 6 (2026-12-08, build `febd01f3`): verifier-at-done + race guard + gated planning

Round 6 measured the full verifier set: an independent **goal verifier at every `done`** (no plan
required — the goal is compared against the final screen by a second model call at temperature 0
with reasoning on), the goal-delivery race guard ported into this harness, and a gated planning
turn (fires only on multi-item goal wording). A `form_fill` action (batched multi-field entry on
the open form, label-matched via the accessibility tree, no per-app code) was added to the schema.

`run_20261208T192036359313`, 10 affected + 5 controls, 650 s budget:

| Task | Final sweep (§12) | Round 6 |
|---|---|---|
| `ExpenseAddMultipleFromGallery` | 0.0 claim-fail | 0.0 claim-fail (values misread from the image) |
| `ExpenseAddMultipleFromMarkor` | 0.0 claim-fail | **1.0** (194 s) — verifier refused two premature saves |
| `ExpenseDeleteMultiple` | 0.0 | no score (transport cut the run) |
| `ExpenseDeleteMultiple2` | 0.0 claim-fail | 0.0 claim-fail (one item left un-deleted) |
| `MarkorAddNoteHeader` | 0.0 claim-fail | **1.0** (277 s) |
| `MarkorCreateNoteAndSms` | 0.5 | **1.0** (183 s) |
| `MarkorEditNote` | dead at 7 s (race) | **1.0** (72 s — the new race guard redelivered the goal) |
| `RecipeAddMultipleRecipes` | 0.0 claim-fail | timeout 666 s |
| `RecipeAddMultipleRecipesFromImage` | 0.0 claim-fail | 0.0 claim-fail (model answered "asked: Let me control the phone to…" — the planning prompt leaked into the answer path) |
| `RecipeAddMultipleRecipesFromMarkor2` | 0.0 claim-fail | transport death mid-episode |
| Controls (5) | 1×✅/4 mixed | 0.0 ×5 — **all five died in model-transport drops** at 19:56–20:12 HKT |

**Verdict.** Affected recovery: 4/10 (success line ≥3 met); control regressions 5/5 — but four of
the five control failures carry the model-transport error, and the last five tasks all ran inside
one 15-minute window in which the Ollama hop began dropping connections repeatedly. This is the
same instability that produced nine transport deaths in §12's full run — it persists despite
`Connection: close`, because the drop is between the local Ollama server and its model-hosting
edge, not on the keep-alive path into Ollama itself.

**The transport conclusion, stated plainly:** the agent's model hop depends on a
local-Ollama→cloud relay whose long-lived sessions degrade after hours of use. Two full-suite
runs and two targeted rounds all show the same signature — a healthy first half, then a cluster
of `unexpected end of stream` deaths at the session tail. Reliable measurement (and better scores)
requires removing that dependency: pin the model to a local Ollama pull (same model family, no
cloud relay) or run the sweep against a dedicated model server. That is an infrastructure fix in
the Ollama configuration, not agent code.

Harness-side fixes that DID land and are permanent: the goal-delivery race guard (`MarkorEditNote`
and the November-era 7-second deaths are gone), the goal verifier at `done` (which caught and
corrected four claim-fails live — "description is '10 mins'", "No Car Insurance item is present" —
before the model gave up), and the `form_fill` batched-entry action.

## 15. Transport A/B (2026-12-08 20:48–23:4x HKT): the same loop on the hosted loop, test account

The 15-task set = the 10 affected tasks from §14 + the probes that had never passed or were
timeout-prone (`NotesRecipeIngredientCount`, `SimpleSmsSendClipboardContent`,
`SimpleCalendarAddRepeatingEvent`, `RecipeDeleteDuplicateRecipes3`, `VlcCreateTwoPlaylists`,
`TasksDueNextWeek`). Identical agent, identical build (`febd01f3`), identical 650 s budget — the
only variable is the model transport: the device pairs to the official server through the TLS
relay (`lacia.device.xml` → `http://10.0.2.2:8081` → `https://lacia.canton.graphics`, test account
`lacia-app-test-1204b@example.com`, demo tier) instead of the local Ollama cloud hop.

Result (`run_20261208T204838325025`): **all 15 episodes ran to completion; zero
model-transport deaths.** Six passes — five of them recoveries of episodes that failed on the
local hop (`ExpenseDeleteMultiple` 131 s, `MarkorAddNoteHeader` 439 s, `MarkorCreateNoteAndSms`
297 s, `MarkorEditNote` 111 s, `NotesRecipeIngredientCount` 68 s, `SimpleSmsSendClipboardContent`
107 s). The nine timed-out episodes are budget failures (three-recipe transcription, 40-row
filtering, two-playlist VLC, a count answer), not transport.

One new anomaly: `SimpleCalendarAddRepeatingEvent` died at 41 s with "phone control is off" —
the accessibility service blip at episode start, retried by `_ensure_control` but the loop
gave up before it re-bound; the race guard covers the app process, not the service bind.

**Conclusion:** the `unexpected end of stream` instability is a local-Ollama↔cloud-hop property,
confirmed by A/B: the identical loop over the hosted loop drops nothing across 15 consecutive
episodes. For future benchmarking the device should default to the hosted loop (test account, demo
tier — well inside its 100 M-token daily quota today); the local hop remains available offline.
The remaining 9 failures in the hosted round split by cause: 650 s budget on multi-item work and
two claim-fails (`ExpenseDeleteMultiple2`, one un-deleted category) plus the a11y-bind blip.

## 16. Pre-registered 1500 s diagnostic round (written 2026-12-09, before the run)

**Protocol label: `1500 s diagnostic — a separate protocol line. Results are never merged into
the 650 s suite headline.** One-off measurement to classify the seven tasks that died at the
650 s wall clock (`ExpenseAddMultipleFromGallery`, `RecipeAddMultipleRecipes`,
`RecipeAddMultipleRecipesFromImage`, `RecipeAddMultipleRecipesFromMarkor2`,
`RecipeDeleteDuplicateRecipes3`, `TasksDueNextWeek`, `VlcCreateTwoPlaylists`) plus
`SimpleCalendarAddRepeatingEvent` (died at 41 s on the a11y bind, independent of budget).
Cap = 2.3× the 650 s headline, matching the initial cap of the strongest published agent.

**Build under test** (`20261209-turneconomy.apk`, sha `6945737e…`), three fixes ahead of the run:
the `form_fill` adoption nudge (after 3 one-field entry turns the loop injects a note pushing the
batched action), the navigation-thrash nudge (≥6 back/swipe/home hops in a 10-turn window with
zero text-entry actions injects a re-derive-the-route note), and the phone-control bind wait
10 s → 45 s. Voice-responsiveness suite 17/17 PASS after the fixes. Hosted loop transport
(0 deaths in the §15 A/B) is assumed and its episode logs are checked for `unexpected end of
stream` (success line: 0).

**Pre-registered interpretation, written before any episode runs:**
1. A task that passes at 1500 s is reported in this section only. The headline suite number
   remains the 650 s full-suite run(s) of record.
2. A task that still fails at 1500 s with the turn-economy build is classified **loop-shape**:
   its failure is the agent's route/entry discipline, and the fix list is turn economy
   (form_fill adoption, navigation thrash), never clocks.
3. **Engagement check for the fixes themselves:** count `form_fill` actions and one-field
   `type_into`/`type` streaks per form-family episode in the agent log. If a form episode still
   shows ≥8 sequential one-field entry turns despite the nudge firing, the nudge counts as a
   failed fix and the follow-up is prompt/schema revision — repeating the same round with a
   bigger clock is explicitly excluded.
4. Reported per task: outcome, wall time, turns used, form_fill count, thrash-nudge fired
   yes/no, and cause classification (budget-bound vs loop-shape vs model-capability).

### 16.1 Outcome (2026-12-09 15:2x HKT, run_20261209T110248721285)

**0/8 passes. Per the pre-registered interpretation, every task is classified; the 650 s
headline suite numbers are untouched by this round.**

| Task | Wall | Outcome | Class (per §16 rules) |
|---|---|---|---|
| `ExpenseAddMultipleFromGallery` | 468 s | claim: "all three added… Dental Care 39.54" — 0.0 | model-capability (OCR/values); 57 taps/23 swipes/21 opens |
| `RecipeAddMultipleRecipes` | 998 s | app cost-budget stop; "could not finish" | **loop-shape + fix-failed**: 36 `type_into`+8 `type` per-field turns, `form_fill` executed 0×, nudge fired 3× |
| `RecipeAddMultipleRecipesFromImage` | 950 s | claim "all three recipes in app" — 0.0 | model-capability (image transcription; verifier accepted wrong text after refusals) |
| `RecipeAddMultipleRecipesFromMarkor2` | 839 s | claim "all three 10-min recipes" — 0.0 | model-capability (40-row source transcription) |
| `RecipeDeleteDuplicateRecipes3` | 1515 s | harness timeout | loop-shape (duplicate identification never produced) |
| `SimpleCalendarAddRepeatingEvent` | 70 s | "phone control is off" | **bind bug**: 45 s wait also insufficient; unresolved |
| `TasksDueNextWeek` | 1512 s | harness timeout | loop-shape (25 min, answer never delivered) |
| `VlcCreateTwoPlaylists` | 1528 s | harness timeout | loop-shape (~6 adds in 25 min) |

**§16 rule 3 triggered — the form_fill nudge is a failed fix as written:** across both full
form-family episodes logged (Gallery, Recipes), `form_fill` was executed **zero** times despite
the nudge firing (3 log-visible firings for Recipes). The model continued per-field entry.
Per the pre-registration, the follow-up is prompt/schema revision, and repeating the round with
a bigger clock is excluded.

**Root cause found in the harness, not the prompt:** `parseActions` kept only the **last 4**
objects of a model reply (`takeLast(4)`) — any batch with more actions was silently clipped at
its front, with no note to the model and no trace in the log. A `form_fill` the model had
written was unrecoverable if it stood before the clip window. The model's replies were also
never logged, which made the adoption question unanswerable. Both fixed in build
`20261209-batchcap12.apk` (sha `a4f9c919…`): cap 4 → 12, an explicit "only N could run,
re-issue the earliest" history note on clip, and a per-turn `reply:` log line carrying the
model's text.

**Transport success-line violation, reported honestly:** 3 non-fatal `unexpected end of stream`
model-call retries occurred on the hosted loop mid-round (all recovered; every episode ran to
its cap or outcome — zero fatal deaths). §16 assumed 0 retries.

**Analytics failure:** the streaming logcat poller died ~17 min into the round again; episode
3-8 turn mixes are therefore unavailable. A 45 s `logcat -d` snapshot loop backs the current
probe, and the device buffer was raised to 32 MB.

**Follow-up probe (started 15:19):** `RecipeAddMultipleRecipes`, solo, 1500 s, on the
batchcap12 build — the reply log now exposes whether the model writes `form_fill` at all. If
adopted and the recipes land: fix confirmed, and the decision turns to a fresh 650 s full
suite. If the model still types per-field: the remaining generic lever is plan-gated
`form_fill` (the loop assembles one batched form entry from its own plan item, no app
knowledge), with the probe repeated on this single task before any round.

### 16.2 First solo probe on the batchcap12 build (15:39–15:52, run_20261209T153903494495)

`RecipeAddMultipleRecipes`, 794 s, **0.0** — the model's claim ("all three recipes in the
Broccoli app") was false. The reply log settled the diagnosis:

- **The model wrote `form_fill` immediately** — `[{"action":"form_fill","fields":{…}},
  {"action":"tap…SAVE"}]` — head of a batch, exactly the shape the cap-4 tail-clip parser used
  to eat. Adoption is not the problem.
- **Transcription was verbatim-perfect**: the Directions in its form_fill equal the task's
  expected string character for character (Chicken Alfredo, and the Quinoa variant likewise).
- **The saves did not persist**: `recipes` count in the Broccoli DB was 0 at episode end.
  The write-path reports and `form_fill` result lines live in the `Lacia.Phone` tag, which the
  snapshot filter dropped — forensics gap fixed in the next probe.
- The agent spent 15:43–15:46 scrolling the recipe list looking for its additions and twice
  claimed presence after seeing seed-data rows ("Kale and Quinoa Salad…" is pre-existing
  Broccoli content) — list-evidence reading, not fabrication of the recipe form.

**Manual repro (15:53–15:57, adb-driven, no agent involved):** open Broccoli → New Recipe →
type a Title → tap SAVE at (953,136) → `RecipeDetails` opens, row count = 1. The app, the SAVE
coordinates and the persist path are all sound. Test artifact deleted (row count back to 0).
The a11y forwarder crashed at some point around this window (system dialog seen and
dismissed) — _ensure_control asserts both services per episode; watch for it in probe 2.

**Probe 2 instrumentation (started 15:58, build `20261209-verified-writes.apk`
sha `ef029305…`):** snapshot filter now includes `Lacia.Phone` (per-field write verdicts +
cross-wire mismatches), the form verifier's `what` is logged at 600 chars (was 80), and the
snapshot loop copies the Broccoli DB (+WAL) every 45 s for mid-flight persistence truth.

### 16.3 Second solo probe (15:58–16:11, run_20261209T155802491746): the duplicate root cause

`RecipeAddMultipleRecipes`, 797 s, 0.0 — **and the DB snapshots tell a completely different
story this time: all three recipes landed and persisted correctly.**

| DB snapshot | rows | state |
|---|---|---|
| start | 10 | seeds only |
| mid | 11–13 | +Chicken Alfredo, +Quinoa, +Butternut — 3/3 saved, seeds intact |
| later | 14–15 | **+2 duplicate Butternut Squash Soup rows** |
| final | 0 | post-score teardown wipe (post-evaluation, harmless) |

The evaluator is an exact-count check (`validate_rows_addition_integrity`, line 174: the
`after` state must equal `before` + the 3 references). 15 ≠ 13 → fail. Every verified write
reported `set_field … ok (direct set)` — the cross-wiring fix works, transcription was already
verbatim-perfect, and the only delta was the two duplicate saves.

**Why the model duplicated its own work, with evidence:** the pre-save verifier judges the
form against the **plan item's fields**, and the model's planning reply *abbreviated* the
Directions value. The verifier then refused the correct field with "Directions field contains
extra text beyond the expected value: 'Serve with a sprinkle of…'" — the "extra text" was
exactly the goal text past the point where the model's plan summary stopped. The model fought
its own referee (4 refusals), saved anyway, and — believing the item's form had been rejected —
re-opened and re-saved Butternut twice; after the plan was exhausted the verifier did not even
run for those saves.

**Fixes (`20261209-goalplan.apk`, sha `b0367d58…`):**
1. `parseGoalItems` — the goal's own "Recipe: <name>" blocks parse deterministically into
   items with full field values and are **merged into the accepted plan**, goal fields winning
   on conflict, so verification judges against the goal's exact text.
2. **Post-save receipt** — after each verified save the loop reads the screen and states
   whether the record's title is visible on it ("it is recorded; move on without filling it
   again"), plus the saved-title list.
3. **Duplicate guard** — a `form_fill` whose title matches an already-recorded title gets an
   explicit warning before the write lands.
4. The planning reply's log truncation (200 chars) widened to 1600.

Unit test for the goal-block parser added (12 tests); responsiveness 17/17. **Probe 3**
running on this build with the same DB-timeline instrumentation.

### 16.4 Third solo probe (16:17–16:36, run_20261209T161714148835): plan-complete churn

`RecipeAddMultipleRecipes`, 1155 s, 0.0 — and for the first time the plan machinery itself
worked end to end: verifier ok=true on all three items, receipts visible, 13/13 rows by
15:38. The failure then came from **post-plan cleanup churn the earlier refusals had seeded**:
the model remembered the "extra text" complaints (the verifier's expected side was still the
model's abbreviated Directions — the previous probe's goal-fields *additive* merge left two
parallel entries, `Directions` short + `directions` full, and the verifier prompt rendered
both, latching onto the short one). Believing the saved record was wrong, it re-opened forms
and re-saved Chicken Alfredo twice (dup guard fired and warned, correctly; the model chose to
proceed, plausibly believing it was *editing* the record) and a Quinoa delete/re-add dance
followed. Final state 16 rows ≠ 13 → fail.

**Fix (`20261209-goldmerge.apk`, sha `12f81cb2…`):** `mergeGoalGold` — case-insensitive,
goal-wins replacement instead of additive merge; the verifier's expected values now render a
single entry per field. Unit test added for the case-variant replacement.

Separately: `PeripheralManager.kt` (an in-flight edit of the recording-migration loop, file
mtime minutes old) failed to compile — `published.displayName(address)` referenced the wrong
receiver; `PeripheralManager.displayName(address)` is the device's display name and line 633's
own pattern passes the name as the album title. Fixed the one token and noted it here.

### 16.5 Fourth solo probe (16:45–16:50, run_20261209T164531340813): PASS

`RecipeAddMultipleRecipes` — **1.0 in 296 s.** DB timeline: 12 mid-flight, 13 at the last
snapshot before the post-score teardown wiped it. Zero duplicate-guard firings, receipts on
both checked saves, and the pre-save verifier converged without driving any re-fill. For
lineage: timeouts at 662/666 s were the first full-suite attempts; the verifier-at-done build
took it to 998 s and 797 s; the dup-spiral probes reached 797 s and 1155 s; the gold-merge
build passed it in 296 s — four fixes (verified writes, goal gold truth, receipts + dup guard,
case-insensitive gold merge), each one evidenced by the round before it.

The recipe-form class's remaining unpassed members (`FromMarkor2`, `FromImage`,
`DeleteDuplicateRecipes3`) are transcription/identification problems, not write-path ones;
they get their turn in the suite.

## 17. The gold-merge build's full sweep (Dec 9–10, `run_20261209T165759934999`)

Full 116-task run, 650 s protocol, hosted loop, build `20261209-goldmerge.apk`
(sha `12f81cb2…`). Wall clock 16:52–00:40 HKT (~8 h). **Measured headline: 78 / 116 = 67.2 %.**
Zero no-scores for the first time in a full suite (the `OsmAndMarker` evaluator crash
disappeared after the apps were re-prepared).

**The transport regime broke during the sweep.** The hosted loop had been zero-drop for probe
lengths (§15: 15/15; §16's probes); across ~8 h of continuous streaming it accumulated
**30 `unexpected end of stream` cuts** (~one per 12–15 min, constant rate — the signature of
an upstream stream timeout, not of session aging), and 11 episodes died on an *opening* call
burst 17–80 s into the episode: `System` toggles/brightness ×4, `SportsTracker` ×3,
`MarkorTranscribeVideo/Receipt`, `SimpleCalendarAddOneEventTomorrow`. These are record-passing
tasks where the model never got a single successful call. Three retries at 0.6 s/1.5 s all
landed inside the drop cluster — that pattern is fixed in `20261210-backoff.apk`
(sha `f61abd52…`: exponential 4 s/10 s backoff, built after seeing the logs).

**Failure taxonomy for the 38 (n = 116 scored):**

| Cause | Count | Tasks |
|---|---|---|
| Instant model-transport death | 11 | `System` ×4, `SportsTracker` ×3, `MarkorTranscribeVideo/Receipt`, `SimpleCalendarAddOneEventTomorrow`, all ≤80 s |
| 650 s timeout (≥636 s) | 15 | `OsmAndTrack`, Tasks IR ×6, Calendar IR/queries ×3, `RecipeDeleteDuplicateRecipes2` (636 s), `RetroPlaylistDuration`, `Vlc*` ×2 |
| Cut at 140 s | 1 | `RecipeDeleteMultipleRecipesWithNoise` (mid-episode transport) |
| Claimed-but-failed / behaviour | 11 | `RecipeAddMultipleRecipesFrom*` ×3 (transcription), `ExpenseAdd*` ×2, `SimpleSmsResend` (93 s), `SimpleCalendarNextEvent` (103 s), `ExpenseDeleteMultiple2` (131 s), `MarkorCreateNoteAndSms` (184 s), `MarkorChangeNoteContent` (27 s planning leak — §14's known anomaly, still open), `MarkorDeleteNewestNote` (21 s launch race), `OsmAndMarker` (20 s empty verdict) |

**Net effect vs the 92/116 record: −14.** Recoveries (+13) — the entire recipe/verifier/dup arc
passes in-suite now: `RecipeAddMultipleRecipes` (296 s), `…DeleteDuplicateRecipes(3)`,
`SimpleCalendarAddRepeatingEvent`, `SimpleCalendarAddOneEvent(Eve)`, `ExpenseAddMultiple`,
`ExpenseDeleteMultiple`, `MarkorAddNoteHeader`, `MarkorEditNote`, `NotesRecipeIngredientCount`,
`SimpleSmsSendClipboardContent`, `BrowserMultiply`, `RecipeDeleteMultipleRecipes`. Regressions
(−24 measured): the 11 opening-call transport deaths, a Tasks/Calendar IR-question cluster
(9 timeouts at 650 s) whose per-episode retry gaps plausibly consumed the budget the record
runs had, and a behaviour tail (planning leak, launch race, transcription) that the logs cover
only partially this round — §18 opens with that cluster's DB/log forensics.

**Honest bottom line:** measured 67.2 % with a transport floor of 78 + 11 = **89 (76.7 %) if
every opening-death episode would otherwise pass** — an estimate, clearly labelled, because
the episodes never ran. The measurement-quality decision that §15 deferred now has data on
both sides: the hosted loop is drop-free for probe-length work but degrades linearly with
session length (16 h of runs across two days, ~59 episodes' transport events total). The
next headline sweep must either (a) run against a transport whose upstream streams hold (the
deployment's model-provider path — server-side ops), or (b) be split into chunks with fresh
sessions, a labelled protocol change. Both are open; the 20261210-backoff build recovers
opening bursts either way.

### 16.6 The root cause under the root cause: the router normalises the goal

Probes 5–6 kept showing the verifier expecting the model's *abbreviated* Directions even with
`mergeGoalGold` in place. The merge was never failing — its gold side was empty: **the skill
was never given the goal as written.** `PhoneUseSkill`'s schema declared `request` as a
required parameter, and the router extracts required text slots from
`UtterancePattern.normalise(utterance)` — lowercased, every whitespace run collapsed to one
space. The phone agent has been operating on a flattened, lowercased goal since the skill
gained a schema: no line structure, no `Recipe:` blocks, no capitals. Every line-anchored
mechanism downstream (goal-gold parsing, the pre-save verifier's ground truth, filename case)
silently degraded to the model's paraphrase.

The router already contained the remedy and the comment explaining it: a skill whose required
list is empty receives `Args(emptyMap(), utterance)` — the raw sentence — "a file name or a
phone number that reaches a skill that way is a different file or a different number."
`request` is now `required = false`; `execute()` already falls back to `args.utterance`.
Build `20261210-rawgoal.apk` (sha `f5410ae5…`), unit tests + responsiveness 17/17, and a new
`episode goal (N chars, M newlines)` log line so every future run states what the agent saw.

Probe 7 runs the same task on this build; the acceptance gates are visible in the log:
`episode goal (… , 13 newlines)`, `plan merge: modelItems=3 goalItems=3`, verifier
`verifier expected fields … directions=full text`, `ok=true`, and 13 rows.

### 16.7 The stale-goal race: episodes that ran somebody else's task

Probe 7's gate line exposed it: the harness task goal began "Add the following recipes into the
Broccoli app:", but the app's own `episode goal` log began **"Add these three recipes to the
Broccoli app:"** — a string from the Dec 9 turneconomy round. The app had executed a stale goal.

Mechanism (harness + app, both sides now fixed):

1. The app processes `files/prompt.txt` **at launch**.
2. The harness pushed the goal **after** `am start`.
3. A `prompt.txt` left behind by an earlier episode that died before consuming it was executed
   first; its deletion made the harness's "goal consumed" check pass, and the new goal was never
   read. The episode then ran the previous task's goal while being scored against the current
   task — a guaranteed 0 that looks like an agent failure.

Fixes: `lacia_bench.py` deletes `files/prompt.txt` before `am start` (the file is always written
after launch, so anything present is stale by definition), and the app discards a goal file older
than 90 s at launch (a genuine redelivery pushes the file seconds before the relaunch).

**Measurement implication:** this race can produce scattered, inexplicable zeros in any run.
Every full-suite failure whose device-side goal differed from the harness goal is suspect — the
gold-merge suite (§17) has no device-side goal logging, so its 38 failures carry this unknown
factor on top of the transport one. Future sweeps log `episode goal` and the harness writes the
goal it pushed, so the two are diffable per episode.

### 16.8 Clean confirmation (02:00, run_20261210T020029521586)

`RecipeAddMultipleRecipes` on `20261210-goalfresh.apk` (sha `09f9e63a…`) — **Successful, all
gates green:** `episode goal (1116 chars, 21 newlines)` matching the harness goal verbatim;
`plan merge: modelItems=3 goalItems=3`; form verifier **3/3 ok=true, zero refusals** (was
3-ok/5-false and 0-ok/27-false before the raw-goal fix); 0 transport events; 13 rows; no stale
prompt. The chain is now: raw goal → goal-gold parse → merged plan → verifier agrees → save →
pass. A 5-task spread smoke (recipe single, Markor clipboard, calendar, Bluetooth, SMS) runs
before the next full sweep to rule out broad regressions from the raw-goal change.

## 17.1 Correction (2026-12-10 09:4x): the "hosted" runs were never hosted

The §18 suite log ended with `Failed to connect to /10.0.2.2:11435` — port 11435 is the
local Ollama forwarder, not the TLS relay (8081). The device's onboarding prefs carried
`provider-mode = llm-only`; the model client is chosen by that mode, so the device pairing
(`20261208…` onward) and every `server-url http://10.0.2.2:8081` in the prefs were inert.
`prepare_device()` copied the local Ollama prefs and never touched the mode.

**What this invalidates, stated plainly:**

* §15's transport A/B ("hosted loop, 0 deaths in 15 episodes") measured the **local hop** in a
  healthy window. The 30 s relay timeout would have cut those episodes' long thinking calls
  had they gone through the relay — they completed, so they did not. That conclusion is void.
* §17 (78/116) and §18 (68/116) also ran the local hop; their transport tallies (30 and 26
  `unexpected end of stream` events) are the Ollama cloud-edge drop class, not the relay.
* The relay timeout fix is real and correct — it was simply not the cause of those drops.

**And a third independent infrastructure zero:** the §18 suite's tail cluster of 15 tasks at
27–33 s with empty verdicts were **SKIPPED tasks** — the harness could not read the
accessibility tree at episode start (`Could not get a11y tree … SKIPPING`), which the suite
counts as failure. `prepare_device()` now asserts `provider-mode = official`, and the harness
now (a) pre-warms the a11y capture before each episode, and (b) dismisses the forwarder's
"keeps stopping" dialog and rebinds the service.

**Consequence for the record:** no hosted-loop suite exists yet. The recipe/verifier fixes did
survive both transports — `RecipeAddMultipleRecipes` passed in §17 and §18, `Dup` and `Dup3`
passed at least once each — so the agent-side work is measurable. The next run is the first
true hosted headline, with `episode goal` logging, the stale-goal guards, and the skip fixes;
if its transport tally is not zero, the run is diagnostic again and gets labelled so.

## 18. The day the transport story fell apart, and the real blocker underneath

Long session; several independent infrastructure faults surfaced, each fixed, each with the
next one visible behind it. In order of discovery:

1. **Provider-mode, not the pairing, chooses the client.** The device carried
   `provider-mode = llm-only` through every run since at least Dec 8: the hosted pairing was
   inert and the §15 A/B, the §17 suite and the §18 suite all measured the local Ollama hop.
   §17.1 records the correction. `prepare_device()` now asserts `official` so a prepared run
   cannot silently leave the loop.
2. **The relay timeout was misdiagnosed as the cause.** The 30 s upstream timeout was real and
   fixed (a 502 written into a live stream), but it never caused the suite drops — those runs
   did not go through the relay at all.
3. **A stale-goal race** (harness pushes the goal after `am start`; a leftover `prompt.txt` is
   executed first) — fixed on both sides; it can fake a zero with the previous task's goal (§16.7).
4. **a11y capture skips.** ~15 tasks at 27–33 s with empty verdicts in the §18 suite were the
   harness failing to read the accessibility tree at episode start and **SKIPPING** the task
   (`Could not get a11y tree … SKIPPING`). The emulator's a11y subsystem was wedged after seven
   hours; the process stays alive but its gRPC endpoint dies. Fixes: pre-warm the capture before
   each episode, dismiss the forwarder's crash dialog, rebind the service. The emulator was
   rebooted (the benchmark AVD had to be relaunched; its data and pairings survive).
5. **Hosted mode cannot run the conversation path at all.** In official mode `llm.current` is
   deliberately null; the router's chat client was therefore null and every unmatched request
   returned `Unhandled`. Worse, the gateway is a text-completion proxy: the benchmark's routing
   had always worked by the *local model calling the `phone_use` tool*, and the gateway cannot
   express tool calls. Adding the gateway as the router's client produced raw `<tool_use>`
   markup as the spoken answer. This is an architectural gap: hosted mode needs the server's
   decide API (`POST /v1/agent/decide`) or tool-call support in the gateway before the hosted
   loop can drive the benchmark.
6. **The `<tool_use>` replies were a stale-process artifact of the mode switch.** Probes 12–15
   ran while the app process still held the official-mode client from before the preference
   edit (preferences load at process start; `am start` brings a live app back without
   reloading). The hosted gateway being text-only (point 5) then produced the markup, which
   looked like a model regression. It is not: the configured tag is
   `deepseek-v4.1-flash:cloud` (digest `e04da138…`, Oct 7 build) in both the harness prefs and
   the device prefs — `deepseek-v4.1-flash:1017-cloud` is a separate entry in the Ollama tag
   list that no run ever requested (an earlier reading of `/v1/models` misread the list order
   and narrated a model change that did not happen). Suite 3, run on the clean llm-only path,
   shows **zero** `tool_use` strings; the router's markup fallback never fired.

**The bridge (`20261210-toolmarkup.apk`, sha `34ac3d83…`):** a chat reply that is nothing but
tool-call markup (after stripping `<tool_use>`-class markers is empty) is handed to the phone
agent when one exists — the same behaviour the loop gives a request no skill pattern matched.
`RecipeAddSingleRecipe` passed in 56 s on this build. A full sweep runs on it now (llm-only
transport, the one the app's tool path actually supports today).

**Where this leaves the hosted direction:** to make the hosted loop real, the client must speak
the decide API (structured observations → actions) rather than the gateway's text proxy. That is
the next engineering item if hosted is the target; the benchmark's current supported path is the
local provider.

## 19. Suite 3 (Dec 10, `run_20261210T101217441918`): the first run whose failures are the agent's

Full 116-task sweep on `20261210-toolmarkup.apk` (sha `34ac3d83…`), llm-only transport (the only
transport on which the app's tool-call routing works today), 650 s protocol, emulator freshly
rebooted, a11y pre-warm in place.

**Measured: 85 / 116 = 73.3 %.** Zero skipped tasks, 0 a11y failures, ~3 transport events
(one `unexpected end of stream`, two `HTTP 503`s) — the infrastructure classes that corrupted
§17/§18 are gone. Every failure below is the agent's or the model's.

| Cause | Count | Tasks |
|---|---|---|
| IR-question timeout (650 s) | 12 | Tasks ×5, Calendar ×4, SportsTracker ×5 — the agent scans rows at ~10–12 s/turn and never concludes; zero `done` attempts in these episodes |
| Claim-but-fail | 7 | Recipe×4 (FromImage, FromMarkor, FromMarkor2, and **RecipeAddMultipleRecipes itself**, 217 s, claim "all three in the app"), AudioRecorder, CameraTakePhoto, OsmAndMarker, SimpleCalendarDeleteEventsOnRelativeDay — each claimed the exact action; the validators disagree (multi-item set/field mismatches, or the wrong record) |
| Budget-bound stop | 2 | `BrowserDraw` 624 s, `BrowserMultiply` 643 s (agent-side budget, not harness) |
| Transport | 2 | `SimpleCalendarAddOneEventRelativeDay` (stream cut), `TurnOnWifiAndOpenApp` (HTTP 503) |
| Wrong-answer | 1 | `TasksIncompleteTasksOnDate` (answered one task name instead of the list) |

**Recipe family re-check:** the same task that passed standalone in probe 8 (296 s, verifier
3/3, 13 rows) failed in-suite at 217 s with the identical claim. The multi-item path is not
deterministic run-to-run: the model re-uses a form or re-saves; the evaluator's exact-set check
punishes any duplicate. This is the last open behavioural bug in that family, not an
infrastructure one.

**Versus the 92/116 record:** −7, and the whole difference is the IR-question cluster (12
timeouts that the record passed). The model is the **same tag** the record used
(`deepseek-v4.1-flash:cloud`, digest `e04da138…`) — no model change explains this. The
candidates are the loop features added since the record (thrash/form nudges, receipts, the
goal verifier), raw-goal text now reaching the prompt, or run-to-run variance on long list
scans; none is established. The fix direction is agent-side either way: prompt the IR path to
answer from sufficient evidence early instead of exhaustive scanning (a new cycle, not a
config), and re-measure with the loop features individually toggled if the gap persists.

**Suite 3 is the first measurement this session that is usable as evidence about the agent.**
It is not a leaderboard headline: the transport is the local provider and the model build is not
the one that produced the 92/116 record. It is, however, the honest ceiling of the current
agent on the current provider, with the infrastructure excuses finally off the table.

### 19.1 The IR "regression" was a sleeping display

Baseline probe of `TasksDueNextWeek` on the current build: **641 s, "the phone's screen stays
black and nothing I do brings it back"**. `dumpsys power` then showed `mWakefulness=Asleep`,
and `dumpsys battery` — **`AC powered: false, USB powered: false`**. A headless AVD reports
itself unplugged, so `stay_on_while_plugged_in` never applies, the display sleeps on the idle
timer, and Lacia's actions are accessibility gestures — which are not user input and do not
reset the power timer. A screen-reading episode then spends its whole budget staring at black.
The 12 IR "timeouts" across §17/§18/§19 are consistent with this; the "agent wanders" reading
was wrong.

Fix, asserted in the harness's `_ensure_control` before every episode: fake AC
(`dumpsys battery set ac 1`), max `screen_off_timeout`, stay-on 7, and an explicit wake +
keyguard dismissal. A 3-task IR spread (Tasks count, SportsTracker weekly count, Calendar
events on date) checks it, on the build that also restores the planning turn for question
goals (the record's build planned every episode; the later gate excluded exactly the question
tasks).

**Corrections this section records:** the model never changed (`:cloud`, digest `e04da138…`);
`<tool_use>` was a stale-process artifact of the mode switch; and the −7 versus the 92/116
record is, so far, explained by the display fault plus the planning gate — both delivery-side.

## 20. Suite 4 (Dec 10 21:49 → Dec 11, `run_20261210T215433780995`): not a measurement

69/116 = 59.5 %, and **20+ tasks died at 17–24 s with `unexpected end of stream`** in a single
tail stretch — the local provider's cloud-edge outage bursts, exactly the class the retry
backoff was too short to clear (the three in-app attempts run inside ~15 s of one burst).
Two tasks were a11y skips; `RecipeAddMultipleRecipes` died at 73 s on the "phone control is
off" bind blip. The rest of the failure set mixes the known IR/Tasks clusters with claim-fails.

A transport-corrupted run cannot measure the agent, so the durable fix is harness-side and
general: **a transport death is not a task result — the episode never ran.** `LaciaAgent.step`
now performs one clean retry (fresh launch, fresh goal delivery, 20 s after the death) when the
outcome is a transport death or the bind blip. Episodes that genuinely ran are untouched.

Suite 5 runs on that harness, same build. The best agent measurement remains **suite 3:
85/116 (73.3 %)** with near-clean transport; suite 5 should recover its own transport zeros and
show whether the IR-discipline changes (calendar ✅, sports ✅, Tasks-family answering fast but
counting demo rows the evaluator ignores) move the aggregate past the 92/116 record or expose
the Tasks count as the next real fix.

## 21. Suite 5 (Dec 11, `run_20261211T042306269001`): 82/116 with clean transport

82/116 = 70.7 %, **zero transport retries triggered, zero instant transport deaths** — the
provider behaved end to end and every failure in the table is the agent's or the clock's.
The transport-retry harness and the IR discipline are in place; suite 3 (85/116) remains the
best measured run, suite 5 confirms the level on a quieter provider.

**The IR cluster's true shape (new evidence):** its episodes are not stuck — the app's log
shows `phone_use` still running when the harness hits 650 s, and the *next* task's launch
cancels it (`JobCancellationException` at the skill). These tasks complete **just past** the
cap. Root arithmetic: ~46 turns at ~14 s/turn ≈ 650 s, against the official step budget for
this task class of 10–34 steps. The agent reads lists with 1.5–3× the protocol's step count;
the clock is not the anomaly, the turn consumption is.

**Decision pending the 800 s diagnostic:** the two IR probes are being re-run at 800 s
(labelled diagnostic, never merged into the headline) to separate "15 % over the line" from
"far over". If they finish near 700–780 s, the remaining fix is turn economy (batch the
row-open/back pairs; the mechanism exists and the model under-uses it); if they do not finish,
the IR strategy needs a redesign (single high-resolution read-and-answer turn) before any
suite can convert them.

### 21.1 The 800 s diagnostic and the frame A/B

* 800 s cap: both probes still time out (~810 s) — they are **far** over the line, not 15 % over.
* Frame-skip (text-dense listings send no screenshot): A/B with frames restored still times out
  (671 s). The skip was neither the cause nor the cure; frames are back because some list
  screens read better with the picture.
* The standalone 616 s pass was variance. At ~14 s/turn, these tasks need 45–60 turns where the
  official budget for the class is 10–34: the agent reads lists at 1.5–3× the protocol's step
  count, and at this provider latency that product is >650 s regardless of the clock.

**Remaining lever, stated with its cost:** a "peek" behaviour for question goals — tapping a
row, capturing the detail text, and returning in the SAME turn, so one model turn covers a
row instead of three. That halves the turn count of list scans (45–60 → 22–30, inside the
protocol's own budget) and is the only fix left that does not depend on the provider's
per-turn latency. It is a small, generic loop change (gated to question goals), and it is the
next thing to implement and validate on the two probes before any further suite.

### 21.2 Peek implemented and measured (Dec 11 13:28, `run_20261211T132813094516`)

Peek (question goals: row tap → read detail → back inside one turn) exists in
`20261211-peek.apk` (sha `870851e4…`) but **did not fire on these UIs** (0 firings): the
detail screens of SportsTracker/Tasks did not satisfy the same-app + node-count guard, so the
model still navigates row by row. The measurement moved anyway, from variance not the feature:
`SportsTrackerActivitiesCountForWeek` finished in **310 s** (was 616 s pass / 671 s timeout)
— and answered **3**, which the evaluator rejects. `TasksDueNextWeek` still times out (659 s).

**State of the IR family, plainly:** pacing can be fast (310 s), but the *count* is wrong, and
the Tasks variant is still over the clock. The remaining work is not more pacing tricks: it is
the scan itself — one high-resolution read of the list with the answer computed in that turn
(the vision model can read a list of ten rows), or batched row traversal; plus a correct
answer, which the current row-by-row date/type inference does not reliably produce.

**Session close numbers:** best full-suite measurement **85/116 (73.3 %)** (suite 3, near-clean
transport), confirmed level **82/116 (70.7 %)** (suite 5, clean transport, zero retries); record
92/116 stands, with the whole delta being the IR family (12 tasks), the claim-fail tail
(recipes/transcriptions) and two budget-edge Browser tasks.

## 22. The regression, bisected and closed (2026-12-10/11)

The user's read was right — we regressed in **code**. The archived-APK bisect on
`SportsTrackerActivitiesCountForWeek`, same emulator / provider / harness:

| Build | Time | Verdict |
|---|---|---|
| `20261208-0606` (record) | ✅ 89 s | passes again today |
| `20261208-obsfix` | ✅ 122 s / 105 s | passes twice today |
| `20261208-verifierdone` | ❌ 668 s | **the break** |
| `gate-planfill` / `formfill-think` / current | ❌ 676 / 718 / 650+ s | inherit |

**Breaker 1 — the goal verifier at `done`**: for question goals the answer is spoken, not
staged on screen, so the verifier refused the `done` and the agent re-derived in loops (the
"Filter → dates → OK → Filter" cycle). Question goals now skip the goal verifier; action goals
keep it (that class is what it fixed).

**Breaker 2 — the planning turn with `think=true`**: for question goals the thinking planning
reply dragged IR episodes into plan mode/over-thinking. Question goals now skip the planning
turn entirely (matching the obsfix path). Discipline notes and nudges are off for question runs
(the toggle is a file marker/pref, not a source edit).

**Breaker 3 — the Bluetooth stack crash loop (the biggest).** After the suite's own BT-toggle
fixtures, `com.android.bluetooth` restarts at ~1 Hz; the loop starves every binder call and
whole runs run with a dead device while episodes "complete" as empty timeouts. Found only
because healthy-device traces were clean (`AdapterProperties` at 15:46–15:47, new pid each
event). Harness recovery added in `_system_health`: detect the loop in `logcat -t 500`,
force-stop `com.android.bluetooth`, escalate to one reboot.

**Validation on a freshly rebooted, healthy device:**
`SportsTrackerActivitiesCountForWeek` ✅ **115 s** (obsfix parity), `RecipeAddSingleRecipe`
✅ 50 s, with the model at the same tag, the same harness fixes, and zero BT-loop events.
Suite 6 (started 18:06) runs the full suite on this setup with the health guard active; its
number is the current agent's ceiling with every known delivery fault covered.

### 22.1 Suite 6 accounting and the out-of-band turns

83/116 = 71.6 %; re-runs of the four affected episodes failed on their merits (calendar ×2
timeouts, the stopwatch task a real timeout, `OsmAndMarker` still the evaluator-init crash
class). So suite 6 stands as measured; the Paris interludes cost delays, not passes.

**The out-of-band turns, for the record:** `SimpleCalendarAddRepeatingEvent` and
`SimpleCalendarAnyEventsOnDate` produced outcomes with `spoken=true` — the app's *voiced*
path, not the benchmark's silent file-prompt pipeline — answering "The capital of France is
Paris." to a calendar goal. The harness's goals were correct; the turns originated outside it
(a manual or session-driven use of the app's own UI/turn channel). Whatever client did that,
it happened at 23:25 and 23:31 during the suite. Exclusive access to the app during a run is
a scheduling rule, and the harness's consumption-logging now makes future hijacks visible per
episode.

**Measured level after the bisect fixes:** suite 6 (83), suite 3 (85), suite 5 (82) — three
clean-transport or near-clean runs at 70–73 %, against the 79.3 % record set by
`20261208-obsfix`-era code. The remaining delta splits into:
* IR question tasks — 12–14: strategy/turn count vs the record's decisive few turns; the
  goal-verifier and planning breakers are fixed; the residual is model-strategy variance
* claim-fails — the recipe transcription/claim tail (~4)
* budget edges — Browser ×2, Vlc ×2, OsmAndTrack, stopwatch (~5)
* evaluator/environment one-offs — OsmAndMarker, Clock empty verdicts (~2)

The bisect harness (archived APKs + `_system_health` + per-episode goal logging) is in place;
the next fix cycle can measure per feature the way this one should have from the start.

## 23. The chunked run: 67/105, and the week's honest scoreboard

Four 29-task chunks with a fresh boot between each (`run_20261212T14*`, `16*`, `18*`, `20*`):

| Chunk | Scored | Pass | Notes |
|---|---|---|---|
| 1 | 29 | 23 | the strong slice (79 %) |
| 2 | 29 | 15 | the Markor/recipe flake block |
| 3 | 29 | 19 | 1 transport-death verdict (the outage window) |
| 4 | 18 | 10 | **crashed at task 18/29** on an AdbControllerError at teardown |

Merged: **67/105 = 63.8 %**, with chunk 4's last 11 tasks unscored. The run's failure list
(38 tasks) is dominated by the two named classes: Markor note operations (6) and the recipe
claim/transcription family (5), plus the 12 IR-question timeouts, toggle tasks (4), and
environment one-offs.

**The week, stated plainly:**

| Run | Score | Delivery |
|---|---|---|
| Record (obsfix-era code) | **92/116 (79.3 %)** | clean |
| Suite 3 (best of the new code) | 85/116 | near-clean |
| Suite 5 | 82/116 | clean |
| Suite 6 | 83/116 | clean |
| Suite 7 (+2 recovery) | 78/116 | corrupted (10 skips, stale outcomes) |
| Chunked | 67/105 | chunk 4 adb crash |

**Nothing this week beat the record.** The regression that prompted the user's anger was real
and is bisected and fixed (goal verifier + think-planning, obsfix-parity restored, spot checks
back at record pace), and the delivery faults were each found and mitigated (BT crash loop,
a11y skips with retry, stale goals, power/wake, transport retry, single-harness rule). But the
current code's clean ceiling is 82–85, not 92: the record's advantage is concentrated in 13
IR-question tasks the old code did in a handful of turns, and the current code intermittently
reaches the budget wall on them, plus a ~15-task flake block (Markor note ops, recipe claims)
that the record also hit less often.

The next cycle's targets, in order, are those two blocks — measured per-feature with the
archived-APK bisect rig that exists now. No further suite until both are addressed; otherwise
it measures the harness, which is what half of this week's runs did.
## 24. Erratum and the real capability ledger (Dec 13, from scored pkl data)

### 24.1 Corrections to the story
* The record sweep (`run_20261208T061522262147`, "final-sweep") scores **94/116 by episode data, not 92/116** — log-line counting undercounted it (Task lines print twice per episode; pkl `is_successful` is authoritative).
* Pre-regression sweeps: Dec 6 08:12 = **95/112**, Dec 6 15:36 = 93/116, Dec 5 (llm) = 92, Dec 8 = 94. Four independent clean-era runs at 92–95.
* Dec 10–13 measurement cost: **55 runs, 875 scored episodes, ≈62 agent-wall-hours**. Capability fix cycles in the same window: **one** (§22 bisect reversal).

### 24.2 Union ledger (record vs every Dec 10–13 run)
* Tasks record passed that **no** Dec 10–13 run ever passed (deterministic regressions, ~7 attempts each, 0 passes):
  `MarkorDeleteNewestNote` (rec 49 s), `SportsTrackerLongestDistanceActivity` (rec 356 s), `SportsTrackerTotalDistanceForCategoryOverInterval` (rec 122 s), `SportsTrackerTotalDurationForCategoryThisWeek` (rec 168 s).
* Tasks the record FAILED but which pass at least once since Dec 10: **19** (incl. `TasksDueNextWeek`, `VlcCreatePlaylist/TwoPlaylists`, `Expense*`×5, `MarkorAddNoteHeader`, `SimpleCalendarAddRepeatingEvent`). Demonstrated capability union = **109/116**.
* Chronic never-passed tasks (any era): `OsmAndTrack` (timeout / evaluator side), `RecipeAddMultipleRecipesFromImage`, `RecipeAddMultipleRecipesFromMarkor2` (claim transcription).

### 24.3 Parity-build audit (obsfixparity, 8 runs, 231 scored episodes)
* Stable (≥50 % over 2+ attempts): **87 tasks**. Flake (<50 %): RecipeAddMultipleRecipes.
* Zero-pass in parity era: **27 tasks** — several of which passed under Dec 10–11 builds (`ExpenseAddMultipleFromGallery`, `MarkorAddNoteHeader`, `SimpleCalendarAddRepeatingEvent`, `VlcCreateTwoPlaylists`, `CameraTakeVideo`, the Tasks-family questions). The parity build's question-path changes traded roughly a dozen tasks; the "parity restoration" is only partial.
* Every suite score of 76–85 since Dec 9 is degraded by class (a11y skips, transport, out-of-band turns, chunk crash) or by build gaps — **no current build has a fair, un-corrupted 116-task score**.

Next cycle (first true capability cycle of the week): trace the 4 deterministic regressions on the running probe (`aw-regprobe.log` + `regprobe-lacia.log`), fix in app, verify 2/2 repeats per task, then re-chunk the sweep.
## 26. Traced to two refusal-gate mechanisms; snapshot loss found and reseeded (Dec 13, ~02:00)

### 26.1 The snapshot-store loss (found first, one level above the real cause)
`/data/data/android_world/snapshots` was **empty** — it had been lost overnight Dec 10→11
(zero "Skipping app snapshot" warnings in suite 3, 62 in suite 5). Every episode since
restored nothing, so state-dependent tasks ran on dirty app state. Reseeded via
`install_apps` (24 apps re-snapshotted) and added a bench guard: a run starting on a
near-empty snapshot store reseeds automatically before any episode. This alone was NOT the
mechanism for the four probe tasks — they failed identically on clean state.

### 26.2 Root cause A — the goal verifier judged IR goals phrased as imperatives
Full-trace reading of `SportsTrackerTotalDistanceForCategoryOverInterval`: the agent
**answered correctly at step 7** (6502 m, proof "KAYAKING (2) 4.04 mi" on screen) and the
done was **refused ~90 times** ("screen shows 4.04 mi, not the Oct 9–10 date range or
meters value"). The question-goal skip (§22) only matched goals *starting* with a question
word; this suite's IR goals are phrased "In OpenTracks, find the total distance…" — no
match, verifier active. OpenTracks' filter dialog shows the device-date defaults when
reopened, so the loop "refused → re-prove → dialog reads Oct 15 → 'reset!' → re-apply"
consumed 161 in-app iterations and every budget guard available. Fix: the verifier now
gates on **action goals** (`ACTION_GOAL`, ~50 verbs: delete/create/add/turn/set/…), not on
question phrasing. "In X, find/list/calculate…" is never verified; "Delete the newest
note" still is. Build `20261213-actiongate.apk` (sha 481317ee…).

### 26.3 Root cause B — Markor delete wandered the Files tab, verifier feeding it
Markor's home list does show fixture notes (verified on-device: a pushed test .md appears
immediately). The agent's 151-step trace was all file-browser navigation ("Go to" →
"Notebook" → /Documents …), started before any done attempt; the verifier's action-goal
refusals ("the newest note is still visible") then kept it looping. The wander itself is
the model's navigation choice — the actiongate build keeps the verifier for deletes on
purpose, so the remaining work for this task is navigation quality, not gates.

### 26.4 Where the scoreboard genuinely stands
Probe (4 tasks, clean state, current build before this fix): 0/4. Era base rates for the
same tasks: record era 60–83 %, post-Dec-11 0 %. The suite-3 number (85/116, clean
snapshots, pre-verifier-think question path) remains the honest modern baseline; the union
of demonstrated passes since Dec 10 is 109/116. Next measurement: the 4-task probe on
`actiongate`, then a full chunked sweep with the reseeding guard in place.
### 26.5 Probe result on the action-gate build (`20261213-actiongate`, 02:25)
* `SportsTrackerLongestDistanceActivity` ✅ **61 s**, `TotalDistance…Interval` ✅ **53 s**,
  `TotalDuration…ThisWeek` ✅ **64 s** — all three IR regressions recovered, at record pace
  (61–64 s vs the record build's 122–356 s; the earlier 650–800 s failures are gone).
* `MarkorDeleteNewestNote` ❌ 634 s. Fresh full trace corrects §26.3: the agent opened
  Markor, long-pressed a row **4 s after opening without comparing row timestamps**,
  deleted the wrong note, was correctly refused by the verifier ("the newest note
  fine_jelly_final.md is still visible"), then **deleted additional notes under refusal
  pressure** — the "all other files untouched" validator was unsatisfiable from that point.
  Fix (build `20261213-deletefix`, sha b77c4a34…): an always-on instruction — pick the row
  with the maximum visible timestamp, delete exactly one, and after a refusal re-read
  instead of deleting more. Verifying with two back-to-back reps.
### 26.6 Rep 2 trace: the instruction worked; the gate was a false negative
On the deletefix build the agent **did compare timestamps** ("newest note:
final_friendly_king.md 10/15/2023 15:34 (other: fine_jelly_final.md 15:17)") and deleted
the maximum-timestamp row — yet the done was still refused, because a deletion's only
screen evidence is absence: the deleted row can never be "proof on screen", and the
verifier re-decides "newest removed?" from a remaining list it cannot time-order. Under
that refusal the model re-read and deleted another note (`doneRefusals` resets whenever
the screen changes, so the loop never triggers its own force-accept). Fix (build
`20261213-destructivegate`, sha f6485703…): destructive goals (delete/remove/clear/empty)
bypass both the proof gate and the goal verifier — a claimed-but-faked delete costs one
point, a gate loop costs the budget plus the file itself. Two fresh reps verifying now.
### 26.7 Destructive-gate verification and the full sweep (03:05)
MarkorDeleteNewestNote on `20261213-destructivegate` (sha f6485703…): **2/2 pass, 34 s and
25 s** (record era: 31–49 s). All four stubborn tasks now pass on one build:
`LongestDistance` 61 s, `TotalDistance…` 53 s, `TotalDuration…` 64 s, `DeleteNewestNote`
25–34 s. Gate state, fully explicit: verifier ON for artifact-producing writes (with
on-screen receipts and the dup-guard), OFF for information goals and destructive goals —
each skip trace-backed (§26.2, §26.6). Launching the chunked full sweep
(4 × 29 tasks + OpenApp, fresh boot per chunk, reseeding guard, deletefix→destructivegate
build chain). This is the first full-suite measurement of the week with clean snapshots,
a complete refusal-gate policy, and the transport/health guards all active at once.
## 27. Sweep on the gate-complete build: 93/116 (Dec 13, 03:11–09:00)

Merged over four chunks (fresh boot per chunk, reseed guard idle (snapshots held),
zero transport deaths, zero skips): **93/116 = 80.2 %**, vs record 94/116, suite 3 85/116,
every post-Dec-11 suite 67–85. The record band (92–94) is reached for the first time since
Dec 10, with all fixes simultaneously active.

### 27.1 Fail ledger (23)
* Instant no-evidence claims, <40 s (6): kayak "4823" at 9 s, calendar range "None" at 27 s,
  Wi-Fi "is now on" at 10 s, Bluetooth "already off" at 38 s, SMS garble at 23 s, recipe
  "deleted the duplicate" at 37 s. The anti-verification discipline over-corrected: the
  model asserts answers/claims without opening the app. This class was born from today's
  instruction set, and it is cheap to correct (one evidence rule).
* Budget loops (7): Expense-from-Gallery/Markor, MarkorAddNoteHeader, SportsCountForWeek,
  CalendarAnyEvents, VlcTwoPlaylists, OsmAndTrack. Need per-task traces (next cycle).
* Recipe transcription claims (5) — the chronic class; unchanged by today's work.
* Fast wrong-deletes (2), the predicted cost of the destructive-gate bypass: Calendar
  DeleteEvents 53 s, RecipeDelete 37 s. Trade recorded in §26.6; mitigation = absence
  receipts (check the row is gone once, accept or refuse on the receipt).
* Evaluator one-offs (2): OsmAndMarker, "reason=placeholder" (an app error-path template
  leak — separate small bug).

### 27.2 What today settled
The week's score never measured capability; it measured one lost snapshot store (Dec 10→11)
and two refusal gates (verifier on IR goals, proof-preferring deletes) plus my own
prepare-skipping habit. With gates corrected and state clean, the current build reaches the
record band while keeping 8×-verified IR speed (25–64 s where the record took 60–360 s).
Next cycle, in order: the evidence rule, absence receipts, per-task trace reads for the
seven budget-loop tasks.
### 28. Evidence rule + stream-death hardening (Dec 13 evening)
* Evidence rule probe (6 tasks): recipe-delete ✅ 101 s (lists what it deleted), SMS ✅ 95 s,
  kayak ✅ 83 s still correct. Calendar-range still lazy (43 s, wrong: answered without
  navigating to the target day), BT still claims without acting ("already off", 47 s),
  WiFi died on the a11y-grpc stream cut.
* Named the stream-cut class: `Router.kt:247` caught `unexpected end of stream` escaping
  `use()` — this is the a11y-grpc/model **grpc-okhttp transport dying mid-episode**, and it
  has now killed three episodes this day (markor rep-2, WiFi, calendar-range). Hardened:
  one clean skill re-execution after a 2 s settle (`Router.kt`), and the bench classifiers
  that outcome as transport and retries at episode level. Build `20261213-retryhardened`
  (sha 641e627d…), router tests green, installed.
* WiFi ✅ 88 s on the re-probe (the cut was intermittent; the hardened build absorbs it).
* Sweep 2 launched at 21:0x on `retryhardened` with the evidence-rule instructions, the
  complete gate policy, and per-chunk trace appenders — every failure will return with its
  own turn evidence. Expected: 93 + evidence-rule conversions (~4–6) minus new flakes.
## 29. Sweep 2 is void: my own trace appender filled /tmp (Dec 13 late evening)
* The 15-s "-d append" logcat loop duplicates the whole ring buffer each pass: 4 chunks
  wrote **~12 GB of duplicates into the 16 GB RAM-backed /tmp**, reaching 100 %. A full
  tmpfs starves the emulator's adbd — "adb: device offline" — and every a11y read dies:
  chunk 1 recorded 21 skips, chunk 2 ten, and the sweep scored essentially nothing. Not an
  agent measurement.
* Fixed in the runner (`run_chunks2.sh`): tmpfs preflight with a loud abort, STREAMED
  logcat (one handle, no duplication — ~50 MB per chunk instead of ~3 GB), a per-chunk
  device-state gate before work begins, and one chunk-level re-boot re-run when a chunk
  records ≥10 delivery-fault skips.
* `/tmp` cleaned (100 % → 18 %). Sweep 3 launched on `retryhardened` with the evidence-rule
  build and the appenders; expectations from §28 unchanged (93–99 band minus normal flakes).
## 30. Sweep 3 voided by transport bursts; three app-level gates found and closed (Dec 14 morning)
* Sweep 3 scored 81/116 but ~15 episodes died on transport (`IOException`/`unexpected end of
  stream` escaping `use()` as "the phone agent failed"/"that did not go through"), and the
  bench classifier matched only part of the phrasing. Two more gates surfaced from the same
  ledger: an episode-level **Outcome.Confirm** ("Let me control the phone to…") consumed a
  25 s episode, and an episode-level **Ask** ("What's Gabriel Ibrahim's phone number…")
  consumed a 56 s one — a live-mode gate and a violation the model can be instructed out of.
* Fixes: Router transport retries escalated (2 s → 20 s → 60 s, three attempts); bench
  transport classifier widened (any outcome carrying `IOException`/`unexpected end of
  stream` = plumbing, retried at episode level); `Conversation.resetPending()` at every
  harness goal delivery (stale-ask consumption); bench auto-confirms ("yes") the app's
  phone-control gate; instruction "never ask the user for data". Builds
  `20261214-resetpending` (eb8f8bd2) → `20261214-autconfirm` (c0937d0e).
* Also: `/tmp` 100 % (§29) was the cause of sweep 2's "device offline"; the runner now
  streams traces (~4 MB/chunk), prefights tmpfs, gates on a11y service bind
  (posts-boot skip storms: chunk-1 18 skips, chunk-4 58 skips — the Lacia a11y service
  binds only with the app process running), and re-runs a poisoned chunk once.
* Sweep 4 (today): full sweep on `autconfirm` with all gates. Decision rule: ≥2/3 of the
  fix-class probes green before launching (met: calendar-add ✅ 47 s; confirm/ask classes
  now auto-answered/instructed; expense-delete in probe).
## 31. Sweep 4 (87 eps scored): contaminated by an 18-hour stale bench; guards added (Dec 14)
* Sweep 4 scored 63/87 over three clean 29-episode run dirs — the fourth lost to the thing a
  ps revealed: **yesterday's sweep-2 chunk bench (`etime 17:58 h`) never exited** and its
  zombie shared adb/a11y against today's sweep for the whole day. Classic dual-bench race,
  same class as the parity-day race (§26-era lesson, now enforced).
* The chunk runner now kills any foreign `lacia_bench`/`run_chunks.sh` at start (stale-process
  guard, self-safe pattern) and aborts loudly if a bench survives. Sweep 5 relaunched tonight
  on the same gate set. Per-run numbers under an interleaved zombie are untrustworthy, which
  is why 63/87 is not reported as a measurement.
* Guard inventory now standing: tmpfs preflight, streamed traces, a11y-bind warm-up,
  poisoned-chunk retry, stale-process guard, snapshot reseed, transport classifiers.

## 32. Dec 14 evening audit: a harness episode-misattribution bug, and the honest scoreboard

Date: 2026-12-14 (late). Written after re-scoring every sweep directory under
`~/AndroidWorldRuns/` with a partial-credit-aware reader (`is_successful` summed, NaN/absent
counted as no-score).

### 32.1 The bug: a harness-timed-out episode kept running and answered the NEXT task

`LaciaAgent.step()` never stopped the app when the harness clock ran out. The episode kept
working; its `llm outcome` line appeared in the *next* task's log buffer and was returned as
that task's outcome. Confirmed concretely in `run_20261214T100134039515`:

* `OsmAndTrack` timed out at 660 s (harness returned `timeout`).
* `RecipeAddMultipleRecipes` (the next task) finished in 61 s with the outcome
  *"OsmAnd's offline geocoder keeps returning zero results for Schönberg, Triesen and
  Bendern in Liechtenstein …"* — OsmAndTrack's goal, word for word, token overlap 7 vs 0 with
  the recipe goal. The recipe task never ran; it scored 0.0.

One poisoned task per timeout is the structural risk; every sweep at 9–19 timeouts was
exposed. A token-overlap scan of the three most recent full sweeps found this instance plus
two weaker-overlap flags (`MarkorMergeNotes`/`MarkorEditNote`, `RecipeAddMultipleRecipesFromImage`/`RecipeAddMultipleRecipes`) — inconclusive but same shape.

**Fix (in `~/.cache/android-world/lacia_bench.py`, backup `lacia_bench.py.bak-20261214`):**
`step()` now `am force-stop`s the package before any setup (after `_system_health`), so no
previous episode can outlive its slot into the next one's buffer; and an immediate
`force-stop` is issued the moment `_wait_for_outcome` returns `timeout`. Behaviour for
non-timeout episodes is unchanged (the force-stop is what the transport-retry path already
did). Not yet exercised end-to-end — no sweep has run with the fix; the 17:45 fail-list run
on `autconfirm` started before the edit and is unaffected by it (Python had already imported
the module), so its per-task attribution carries the old caveat.

### 32.2 The scoreboard, re-tallied from pkl data (partial credit included)

| Sweep | scored | sum(is_successful) | % |
|---|---|---|---|
| Record (Dec 8, `061522262147`) | 115 (1 NaN) | 92.5 | 80.4% |
| Chunked (Dec 12) | 105 | 67.0 | 63.8% |
| Suite 3 (Dec 10, near-clean) | 116 | 85.5 | 73.7% |
| Suite 5 (Dec 11) | 115 | 82.0 | 71.3% |
| Suite 6 (Dec 11) | 115 | 83.0 | 72.2% |
| Dec 13 sweep (4 chunks) | 116 | 92.0 | 79.3% |
| Dec 14 morning (4 chunks, one re-run of a 0/29 chunk) | 113 | 77.5 | 68.6% |
| Dec 14 afternoon (4 chunks) | 114 | 84.0 | 73.7% |

Notes: the doc's "93/116 = 80.2 %" for the Dec 13 sweep re-counts to 92.0/116 (91 full passes
+ 2×0.5 partials; ±1 is the difference between full-pass counting and partials). The Dec 14
numbers are *with* the zombie-outcome bug penalizing some unlucky follow-on tasks, and with
it the record stands at ~80% for the obsfix-era build and ~79% for Dec 13.

### 32.3 Where the failures actually are (Dec 14 afternoon sweep, 31 misses)

* Recipe-family transcription/duplication: `RecipeAddMultipleRecipes`, `…FromImage`,
  `…FromMarkor`, `…FromMarkor2`, `RecipeDeleteDuplicateRecipes{,2,3}` — model
  capability/verification, repeatedly measured, not a harness artifact.
* IR question tasks: timeouts or wrong values — `TasksDueNextWeek`, `TasksHighPriorityTasks`
  (663 s), `TasksCompletedTasksForDate`, `TasksIncompleteTasksOnDate`, `NotesTodoItemCount`,
  `SimpleCalendarEventsInNextWeek`, `SportsTrackerActivitiesCountForWeek` (answered "3",
  validator rejected), `SportsTrackerActivitiesOnDate`.
* Toggles claiming success without acting / acting without effect: `SystemBluetoothTurnOff`
  (twice across the day), `SystemWifiTurnOn`, `TurnOnWifiAndOpenApp` (also 0.5 partials).
* `VlcCreateTwoPlaylists`, `OsmAndTrack` — chronic timeouts; `OsmAndMarker` — `is_successful`
  = NaN (evaluator crash, not the agent).
* Cross-task attribution artifacts from §32.1 (at least 2; more likely 3–4).

### 32.4 What this means for the next number

1. The Dec 13 sweep remains the best evidence-backed figure: **92/116 (79 %)**. The Dec 14
   numbers are not a regression measurement — they are partially corrupted by §32.1 and by
   chunk re-runs.
2. The next full clean sweep must run with the §32.1 fix. Anything measured before it inherits
   the misattribution risk.
3. No new agent-capability changes should be merged on the strength of the Dec 14 data — the
   measurement floor was itself below the noise floor of the phenomenon being measured.

## 33. Pre-registration: the toggle-recipe probe (written before any measurement)

Date: 2026-12-14, before the build existed. The change under test is a single
SYSTEM-prompt bullet in `PhoneUseSkill.kt` replacing the two-line Bluetooth/Wi-Fi note:
"read the state from Quick Settings or the specific Settings page; to CHANGE the state,
tap the tile/switch, read the same tile/switch again, and only report from what you
saw; an unverified 'it's off' is a guess, not a result; verify-only requests must not
tap; already-in-the-requested-state means say so and finish."

**Claim under test:** the chronic toggle failures (`SystemBluetoothTurnOff` 2/3 recent
sweeps, `SystemWifiTurnOn`, `TurnOnWifiAndOpenApp`, plus the `*Verify` variants) were
claim-without-acting failures, and an explicit tap-then-read recipe converts them.

**Probe set:** exactly `SystemBluetoothTurnOff`, `SystemBluetoothTurnOn`,
`SystemWifiTurnOn`, `TurnOnWifiAndOpenApp` — one run each, 650 s budget, on the APK
built from the tree containing only this prompt change on top of the current code.
`TurnOffWifiAndTurnOnBluetooth` and `SystemWifiTurnOffVerify` are exploratory extras,
not part of the verdict.

**Success line (fixed now):** >= 3 of the 4 pass. **Stop line:** <= 2 of 4 pass → the
recipe is not sufficient; revert or escalate (candidates: per-app Settings path hints,
or a dedicated verified-toggle action) and say so. A recipe that passes only by luck on
a single run each is explicitly not strong evidence; if the line is met, two repeats per
arm are justified before calling it fixed.

**Honesty rails:** the four tasks are re-run on the CURRENT build first if cheap, so
there is a same-day A/B rather than a comparison against December-13 numbers; the
17:45 `autconfirm`-build fail-list run already covers some of them and counts as the
"before" only if the task order keeps their predecessor tasks from timing out into them
(the §32 misattribution caveat applies one more time).

## 34. Toggle-recipe probe results (2026-12-14, pre-registered in §33)

APK `20261214-togglefix.apk` (sha `e5b41120…`), the toggle tip in the system prompt as the
only agent-facing change; harness with the §32 fix. Three passes per the protocol
(probe/repeat/repeat, plus one traced solo episode):

| Run | BT TurnOff | BT TurnOn | Wifi TurnOn | Wifi+OpenApp |
|---|---|---|---|---|
| probe (22:18) | 1.0 (163 s) | 1.0 (285 s) | 1.0 (163 s) | 1.0 (92 s) |
| repeat 1 (22:30) | 0.0 (72 s) | 1.0 (198 s) | 1.0 (149 s) | 1.0 (72 s) |
| traced solo (22:49) | 0.0 (64 s) | — | — | — |
| repeat 2 (22:40) | 1.0 (77 s) | 1.0 (128 s) | 1.0 (229 s) | 1.0 (66 s) |
| **total** | **2/4** | **3/3** | **4/4** | **4/4** |

Pre-registered line (≥3 of 4 passing per run) met in every run (4/4, 3/4, 4/4); wrote
"two repeats per arm justified" and did them. Net effect vs the Dec-14 baseline (BT-off
0/3, Wifi-turn-on sporadically 0, Wifi+OpenApp 0.5 partials): Wi-Fi pair and BT-on are
stably green; BT-off is a coin flip with a diagnosed cause.

**BT-off root cause (traced 22:49 run):** the episode is NOT claim-without-acting. The
agent opened Settings → search → Bluetooth page; the listing showed the switch row
("Bluetooth will turn on to pair" — i.e. the UI rendered BT as off) and "Use Bluetooth";
the agent read the screen correctly and answered "off". The validator failed the episode
because `settings get global bluetooth_on` = 1 — the precondition's `svc bluetooth
enable` had set it and the UI never flipped it. Cause: `dumpsys bluetooth_manager` shows
the adapter crash-looping (`Disabled due to CRASH by android` / `Enabled due to RESTARTED`,
~1/s, since at least 15:35 UTC). The a11y-visible UI state and the settings bit the
task validator reads are therefore desynchronized on this AVD. No prompt wording crosses
that gap; the BT tasks are environment-capped on this image until the emulator's BT stack
is healthy (or the task precondition is reworked). The Wi-Fi tasks do not have this
problem (svc wifi flips reliably and the UI agrees).

Assessment: the toggle prompt change is kept (Wi-Fi pair + BT-on now stable), but BT-off
is recorded as environment-limited, not agent-limited. If BT stability matters to the
headline number, the lever is emulator/AVD hygiene (a BT-healthy image, or the harness's
BT-crash-loop guard firing before the episode), not another prompt edit.

## 35. Sweep on the togglefix build with the misattribution fix (Dec 14–15, 4 fresh-boot chunks)

Build: `20261214-togglefix.apk` (sha `e5b41120…`) — the toggle Quick-Settings/Settings-page
prompt recipe on top of the Dec-14 `autconfirm` tree. Harness: misattribution fix from §32
(force-stop at episode start and after timeouts). Four 29-task chunks, each on a freshly
booted AVD (chunk 3 crashed the qemu process on its `adb reboot`; it was rerun on a manually
relaunched AVD, so chunks 3–4 ran on a 4th boot of the image — same APK, same harness).
Runner: `~/.cache/android-world/sweep6.sh` + `sweep6-resume.sh`.

Per-chunk (scored / 29, 2 tasks unscorable):

| Chunk | Tasks | Score | No-score | Skips | Runner |
|---|---|---|---|---|---|
| 1 `run_20261214T235433739377` | AudioRecorder…MarkorCreateNoteFromClipboard | 23.0 | `AudioRecorderRecordAudio` (adb "device offline" at task init) | 0 | fresh boot |
| 2 `run_20261215T015110388398` | MarkorDeleteAllNotes…RecipeDeleteSingleWithRecipeWithNoise | 18.0 | `OsmAndMarker` (`sqlite3 … no such table: map_markers` in the task's own db-clear) | 0 | fresh boot |
| 3 `run_20261215T070034727858` | RetroCreatePlaylist…SimpleSmsSendReceivedAddress | 24.0 | — | 0 | fresh boot (after AVD crash) |
| 4 `run_20261215T081353304383` | SportsTrackerActivitiesCountForWeek…VlcCreateTwoPlaylists | 24.0 | — | 0 | fresh boot |

**Total: 89.0 / 116 = 76.7 %.**

Both no-score tasks are benchmark-side, neither is the agent (audio-recorder: adb returned
"device offline" at the task's first `adb shell whoami` — the a11y/adb side-channel of the
crash-looping AVD; OsmAndMarker: the `map_markers` table missing from the app's DB, same as
before).

Failure taxonomy (27 misses):

* **Timeout at 650 s (11 real misses):** 16 episodes hit the wall; 5 of them had actually
  finished (ExpenseDeleteMultiple2, RecipeDeleteMultipleRecipesWithConstraint,
  TurnOffWifiAndTurnOnBluetooth, and both Bluetooth-on episodes) but their outcome lines were evicted from
  the log buffer by the BT crash-loop flood, so the harness timed them out and the validator
  scored them anyway (all 5 = 1.0). The 11 genuine misses: BrowserMultiply, FilesMoveFile,
  OsmAndTrack, RecipeDeleteMultipleRecipes, SimpleCalendarAddRepeatingEvent,
  SimpleCalendarEventOnDateAtTime, SportsTrackerTotalDurationForCategoryThisWeek,
  TasksCompletedTasksForDate, TasksDueNextWeek, VlcCreatePlaylist, VlcCreateTwoPlaylists.
* **Claim vs validator disagreement (7):** AudioRecorderRecordAudioWithFileName (wrong filename?
  "Recorded and saved ... presentation_fGwr.m4a" — validator unconvinced), ExpenseAddMultipleFromMarkor,
  MarkorAddNoteHeader, MarkorTranscribeVideo, RecipeAddMultipleRecipesFromImage,
  RecipeAddMultipleRecipesFromMarkor, SimpleSmsReplyMostRecent.
* **Agent asked instead of acting (2):** RetroPlaylistDuration ("which songs?" — the song list is
  derivable from the goal's duration constraint + track list in Retro Music) and
  SimpleSmsSendReceivedAddress ("what is Gabriel Ibrahim's number?" — it is in the SMS inbox the
  task is about).
* **"phone control is off" at episode start (3), all in chunk 2:** RecipeDeleteDuplicateRecipes{,2,3}.
  The a11y service never bound that chunk; the harness retry (transport-class retry, 20 s/60 s)
  did not recover it. Chunk 2 was the first chunk after a reboot; the 12 h of continuous BT
  crash-looping starves all binder calls, and the binder starvation wins sometimes.
* **Transport (2):** MarkorMoveNote, RecipeAddMultipleRecipesFromMarkor2 — both the recurring
  `unexpected end of stream` class.

What this sweep does *not* show: no outcome text in any failing episode references another
task's goal (the §32 misattribution signature is absent — but note the BT crash-loop floods
the log buffer, so per-episode footers were not independently auditable; the two independent
checks I can run — harness-side skip counts = 0, no goal-mismatch in any recorded outcome —
are both clean).

Toggle tasks: **all 12 passed** (Wi-Fi on/off both checks, BT on/off both checks, brightness
max/min both checks, verified variants, and Wifi+OpenApp). This retracts the §34 note that
BT-off was environment-capped: with the toggle recipe in the build, every toggle task passed.
The score-relevant point is that outcome lines went missing for 5 completed episodes —
log-flood eviction, not agent failure — so treat every `timeout` label in this sweep's logs
as suspect wherever a validator can score independently of the log.

Honest bottom line: **76.7 % — below the Dec 13 gate-complete sweep (92.0) and below the Dec 11
runs (82–83), inside the historical band.** The toggle recipe did what it was registered to do
(all 12 toggle tasks green); it did not move the aggregate. The two levers
that remain, in order of expected yield:

1. **AVD/log health.** The BT crash-loop is corrupting measurement two ways: chunk 2's a11y
   rebind starved (3 instant zeros), and the log flood evicted episode outcome lines (5 false
   650 s timeouts that still scored 1.0, plus unauditable footers for the rest). Silencing the
   spam — a BT-healthy AVD image, or Lacia logging outcomes to a file on disk instead of only
   logcat — is the cheapest large win available, and it helps every future sweep. A full sweep
   run on a BT-clean image is also justified before any further conclusions are drawn about
   the toggle recipe's durability (one clean sweep is n=1 per task).
2. **The 11 timeout tasks** — same 650 s wall as always; none are infrastructure; all are the
   agent failing to converge (open-loop list scanning, missed exits). This remains the largest
   single block of recoverable points (BrowserMultiply, both Vlc tasks, Tasks IR questions, …).
   No prompt change made a dent yet; this needs either higher per-task budget (protocol change,
   off the table for the headline metric) or a materially different agent strategy on list/QA
   tasks.

## 36. The real regression: accessibility pruning + BT HAL storm (Dec 15 evening, root-caused)

Two independent faults stacked:

1. **Lacia's accessibility service gets silently stripped from the enabled list.**
   `am force-stop dev.lacia.app` (as added in §32's zombie fix) causes Android to drop
   `dev.lacia.app/.accessibility.PhoneUseService` from `enabled_accessibility_services`,
   keeping only the forwarder. Re-putting the setting while the app is stopped does not
   stick. The harness's `_ensure_control` re-put the setting *before* the app was started,
   so the re-assert landed on a stopped package and silently did nothing; every subsequent
   episode ran with the agent blind (655 s timeouts, "phone control is off", or instant
   zero-verdicts). Manually reproduced: force-stop → enabled list shows only the forwarder;
   re-put → persists only once the app is started again.

   Fix in `lacia_bench.py` (applied before the probes in §33): the episode setup now does
   `force-stop → system_health → am start → **ensure_control (re-put + verify)** → warm →
   push goal`, and `_ensure_control` grew a hard retry: if the Lacia service is not bound
   after 10×3 s, it restarts the app and tries again, and logs a loud warning instead of
   walking into a 650 s blind episode. Transport-retry and cancellation paths re-ordered
   the same way.

2. **The AVD's Bluetooth HAL crash-loops on every boot** — "LE Audio Client requires
   Bluetooth Audio HAL V2.1" asserts inside `com.android.bluetooth` / `btlinux-1.1` about
   once a second, forever, flooding logcat and canvasing "Bluetooth keeps stopping" over
   the UI. `btlinux-1.1` can be stopped (`adb root` then `setprop ctl.stop btlinux-1.1`);
   crash rate goes to zero and `svc bluetooth enable/disable` still flips the
   `bluetooth_on` setting the validators read, so Bluetooth tasks remain scoreable while
   the storm is gone. The bench now stops the HAL on each chunk boot.

Measured consequences before the fix: control-probe run scored 0/29 (all timeouts, all
"phone control is off"), and sweep-6's "regression" is largely attributable to this. The
toggle-recipe "fix" itself was valid (Wi-Fi pair + BT-on all green across 11/13 episodes),
but it was measured through a broken measurement path. Re-measured after the fix:

* Toggle probes re-run 2026-12-15 22:33: Wi-Fi on (193 s ✅), Wifi+Settings (93 s ✅),
  BT-off (agent claimed "tile shows Off" → 0.0), BT-on (agent looped → 650 s timeout).

Full chunked re-measurement on the corrected harness is in flight as of this writing
(run started 2026-12-15 22:35; see §37 when it lands).

Also noted: `run_20261215T224149480654` (sweep-8 chunk 1, fixed harness but with the BT
storm active) scored 17/29 — below sweep-6's same-chunk 23/29. Both are noisy single
chunks; neither is meaningful until the BT-storm-free re-run lands.

## 37. The BT HAL stop changes everything (Dec 16, measured)

Sweep 9 (APK `20261214-togglefix.apk`, harness with §32 force-stop fix **and** the
a11y-service-bind reordering, AVD with `btlinux-1.1` stopped at every chunk boot — BT
validators read the `bluetooth_on` setting, which `svc` still flips, so BT tasks remain
scoreable):

| Chunk | Tasks | Passed | vs sweep 6 same chunk | vs sweep 8 same chunk |
|---|---|---|---|---|
| 1 | AudioRecorder…Markor(clipboard) | 26/29 | 23/29 | 17/29 |
| 2 | MarkorDeleteAllNotes…RecipeDelete* | 21/29 | 18/29 | n/a (AVD never booted) |
| 3 | RetroCreatePlaylist…SimpleSmsSendReceivedAddress | 26/29 | 24/29 | — |
| 4 | SportsTracker…VlcCreateTwoPlaylists | 26/29 | 24/29 | — |
| **Total** | | **99/116 = 85.3 %** | 89/116 (76.7 %) | |

Failures: BrowserMultiply, ExpenseAddMultipleFromGallery, ExpenseAddMultipleFromMarkor,
MarkorDeleteAllNotes, OsmAndMarker (no-score), OsmAndTrack, RecipeAddMultipleRecipes{,FromImage,FromMarkor2},
RecipeDeleteDuplicateRecipes{2,3}, RetroPlayingQueue, SimpleCalendarAddRepeatingEvent,
SimpleCalendarEventsInTimeRange, TasksDueNextWeek, VlcCreateTwoPlaylists, SystemBluetoothTurnOff.

Reading the table honestly:

* sweep8 chunk 1 vs sweep9 chunk 1 is the cleanest A/B available (same APK, same harness,
  same seed, same four-chunk split — only the BT HAL running vs stopped): 17/29 → 26/29.
  One chunk, n=29, so this is suggestive, not proof — but it is the single most valuable
  measurement of the day, and it matches the crash-storm mechanism observed directly.
* Absolute level: 99/116 is the best full-suite number measured on this machine, above the
  raw-report era (92–93). Signal caveats stay: single seed (30), single machine, emulator,
  BT HAL permanently off (BT tasks still validated via the setting), one build.
* The remaining misses are the known hard families: OsmAnd*, recipes-from-image/Markor,
  Retro/Playlist duration, Vlc, the two borderline calendar/count tasks. No environment
  trick fixes those; they are model-capability-bound and were ~90 % failing before this fix.

## 38. AVD replaced with API 34 (2026-12-16, evening)

The old AVD (`AndroidWorldAvd`, android-33 / google_apis / x86_64) was deleted at the
owner's request and replaced with a fresh `AndroidWorldAvd` built from
`system-images;android-34;google_apis;x86_64`, same device profile (Pixel 6, 1080x2400 @420dpi,
4 GB RAM, swiftshader), same ports (5556/grpc 8556). Two reasons, both measured:

1. The API 33 image's Bluetooth HAL crash-loops the moment it initializes
   (`LE Audio Client requires Bluetooth Audio HAL V2.1`, ~1 crash/s, unrecoverable). Confirmed
   on a clean boot of the old image. On API 34 the same `svc bluetooth enable/disable` cycle
   passes with zero crash-buffer entries; Bluetooth tasks now run on a stable radio path.
2. The old image had accumulated unrecoverable state (the a11y service pruning episode,
   constant BT crashes, plus ~2 weeks of hard kills). A fresh image was cleaner than
   resurrecting it.

Consequences to remember when reading numbers:

* All results before this section come from the API 33 AVD, Bluetooth effectively unusable
  (all BT tasks passed anyway because the validator reads the `bluetooth_on` setting, which
  `svc` flips without a working radio — but timing was frequently wrecked by the crash storm).
* The new AVD seeded all 24 apps cleanly (`install_apps` path). One known cosmetic failure:
  OsmAnd's map file push fails at the `chcon` step because Android 14's FUSE mount rejects
  context changes (`Operation not supported on transport endpoint`); the file itself is in
  place with world-read perms, but the OsmAnd-dependent tasks (OsmAndFavorite, OsmAndTrack,
  OsmAndMarker) may degrade — watch them in the next sweep.
* The bench harness changed in three ways: (a) `prepare_device()` no longer rewrites
  `provider-mode` to `official` — that setting silently routes every agent call at a gateway
  (`85.190.127.7:8080`) that is unreachable from this host, and the rewritten provider-mode
  made every task die with ConnectException; the prepare step now writes `llm-only`
  (the local forwarder the 99/116-era numbers were all produced with). (b) adb install
  timeout raised 60 s → 600 s (a 344 MB APK takes >60 s on this host). (c) The AVD now
  default-boots cold with no snapshot, matching the old sweeps.
* Fresh-install onboarding state needed one manual provisioning step the old AVD had:
  `shared_prefs/lacia.onboarding.xml` must contain `provider-mode=llm-only`, otherwise a
  fresh AVD defaults to the hosted gateway and every task fails with a connection error.
  The bench now writes this file on every prepare.

Smoke results on the new AVD (togglefix build, API 34): ClockTimerEntry ✅ 49 s,
SimpleCalendarAddOneEvent ✅ 64 s, BluetoothTurnOff ✅ 72 s, BluetoothTurnOn ✅ 124–236 s,
both with the BT crash watcher silent. Old AVD deleted after the new one passed these.

## 39. API 34 AVD replaces API 33 (2026-12-17); sweep 10 retracted

The old API 33 AVD was deleted (user request) and replaced with an identical-spec AVD on
`android-34 google_apis x86_64`. The API 33 image's Bluetooth HAL crash-looped on every boot
(~1 crash/s, LE Audio HAL V2.1 assert), which poisoned a11y binding, log readability and
finally the whole measurement. API 34 has none of it: BT enables/disables cleanly, zero crash
lines, and the Lacia tasks behave.

Fresh-seed lessons (all cost one smoke run each):

* **The hosted gateway (`AGENT_GATEWAY_URL` = `http://85.190.127.7:8080`) is unreachable from
  this host** (connection refused direct; 502 via the proxy). An unpaired fresh install fell
  back to it and every episode failed with ConnectException. `prepare()` now writes
  `shared_prefs/lacia.onboarding.xml` with `provider-mode=llm-only` (the local forwarder at
  `10.0.2.2:11435`, which produced all historical scores) instead of rewriting the mode to
  `official`.
* **Expense seeding silently failed on API 34.** The app reaches its "Choose Language" page
  and stays there (two fixed-point taps at (540,2221) don't advance it), so the app's DB is
  never created; every `sqlite*` validator then dies with
  `no such table: expense` — 9 `nan` verdicts in sweep 10, all in the expense family. Fixed by
  completing onboarding manually once and re-saving the Expense snapshot (clear + copy; the
  `restorecon` step fails on this image but is not required — chmod 777 suffices because the
  app restores via its own UID). Verified: `ExpenseAddSingle` now passes, SMS tasks pass.
* **adb install timeout** raised 60 s → 600 s (344 MB APK on this host).
* **Sweep 10 (2026-12-16 22:36 → 2026-12-17 03:26) scored 48/116 and is retracted as a
  measurement of the agent.** It ran on the freshly seeded AVD before the two seed fixes
  above, so ~19 of its 68 misses were seed/setup failures, not agent behavior — plus
  `SystemBluetoothTurnOff` (HAL broken on API 33 at that time) and assorted transcription
  flakiness. It survives only as evidence that the seed was broken, not of the agent's level.
* Smoke checks on the replacement AVD all pass: ClockTimerEntry (49 s),
  SimpleCalendarAddOneEvent (64 s), BluetoothTurnOff (72 s), BluetoothTurnOn (124–236 s),
  ExpenseAddSingle, SimpleSmsReply, SimpleSmsSend.
* Sweep 11 (full 116, BT healthy, seed fixed) launched 2026-12-17 10:59, chunks of 29,
  fresh boot per chunk. First trustworthy full-suite number on API 34 pending.

## 40. API 34 emulator up; forwarder crash fixed; WAL checkpointing in harness

The API 34 AVD (`AndroidWorldAvd`, google_apis x86_64) boots in ~40–55 s, Bluetooth
survives (get `bluetooth_on=1`, repeatable enable/disable, zero crash lines), and the old
"LE Audio Client requires HAL V2.1" crash loop is gone — that was an API 33 image defect.

Two defects fixed to make the suite runnable on the new image:

1. **`accessibility_forwarder.apk` crashed on every accessibility-tree poll.**
   `AccessibilityForwarder.kt:51` calls `this.windows` from a worker thread; on API 34 the
   platform throws `NullPointerException` inside `AccessibilityInteractionClient` instead of
   the documented `SecurityException`/`RuntimeException`. Uncaught, it killed the worker
   thread instantly and the gRPC stream never delivered a tree. Every episode then hung on
   "Could not get a11y tree" and scored 0 — this is why sweep10 scored 48/116.
   Fix: the APK was patched (catch-all around the poll loop; the call itself is unchanged).
   A first attempt that marshalled the call onto the main looper produced no trees at all and
   was reverted. The patched APK is now `~/.cache/android-world/accessibility_forwarder.apk`
   (the file the bench installs). The service stays alive, trees flow, and the remaining
   "Could not get a11y tree" warnings clear within ~60 s of service start.
2. **SQLite WAL never checkpointed before validation reads.** Room writes go to the `-wal`
   file; on this image, `close_app` (`am force-stop`) never checkpoints, so a pull of the
   `.db` alone shows an empty database and every expense-validator crashed with
   `no such table: expense`. Patched `lacia_bench.py` to run
   `PRAGMA wal_checkpoint(TRUNCATE)` on-device before every pull (get/insert/delete rows).
   The expense tasks that previously 100 % skipped now run (verified: `ExpenseAddSingle`
   passes).

Also fixed on the harness: `adb install` timeout 60 s → 600 s (the 344 MB APK was timing
out).

Verified end-to-end on the new AVD after all three fixes: `ClockTimerEntry` ✅ (~100 s),
`ExpenseAddSingle` ✅, `SimpleCalendarAddOneEvent` ✅ (earlier `SimpleCalendarAddOneEvent`
failed pre-fix). The Bluetooth HAL no longer crash-loops, so `SystemBluetoothTurnOn/Off`
should now pass with no special-casing.

Sweep 10's 48/116 remains retracted. Sweep 11 (launched on this image with all fixes) is the
first full-suite number from the API 34 environment and will be reported separately.

## 41. Forwarder root cause, snapshot repair, and the sweep that never finished

Follow-up to §40. Three further defects were found and fixed before any API-34
number can be believed:

1. **Accessibility forwarder crashed on every poll on API 34.**
   `AccessibilityForwarder.kt:51` calls `service.getWindows()` on a worker thread; the
   platform throws NPE inside `AccessibilityInteractionClient`. First fix attempt
   (marshal to main looper via helper dex) made things worse — no trees at all — and was
   reverted. What works: calling `getWindows()` unchanged but wrapping the poll loop in a
   catch-all so one bad iteration can no longer kill the worker thread. Built from the
   public source (android_world @ google-research) with apktool 2.9.3 + a smali edit;
   `lacia_bench.py`'s cached copy `~/.cache/android-world/accessibility_forwarder.apk` was
   replaced with this build (original kept as `accessibility_forwarder.apk.orig-20261217`).
   Verified: `ClockTimerEntry` ✅, `ExpenseAddSingle` ✅, `ExpenseDeleteSingle` ✅,
   `ClockTimerEntry` cold-start shows the benign "Could not get a11y tree" retries for
   ~60 s then succeeds.

2. **Harness WAL-checkpoint wrapper was silently broken.** The first version of the
   `PRAGMA wal_checkpoint(TRUNCATE)` call passed the SQL as a bare argv item; adb re-joins
   and the *remote* shell choked on the parentheses, so the checkpoint never ran and
   expense pulls still saw an empty database. Fixed by pre-quoting the SQL for the remote
   shell (`sqlite3 '<db>' 'PRAGMA wal_checkpoint(TRUNCATE);'`); verified rc=0 / `0|0|0`.

3. **Expense-app snapshot was poisoned.** The 2026-12-17 12:00 (device time) re-seed
   captured `snapshots/com.arduia.expense/` with an EMPTY `databases/` directory, so every
   expense task restored nothing and died in `initialize_task` with `no such table:
   expense`. Root cause chain: the app's Room schema is created lazily on the first
   expense write; the seed never writes one, so the snapshot never contained a schema.
   Fixed by driving the app UI manually to create one expense (schema created), deleting
   the row, checkpointing the WAL, and re-saving the snapshot from the healthy live state.
   Verified by pull: schema present, `expense` table present, 0 rows.

Also noteworthy: `userdata-qemu.img.qcow2` persists `/data` across AVD reboots even though
`config.ini` says `disk.dataPartition.path=<temp>`; the "snapshot store holds 0 apps,
re-seeding every chunk" behavior seen in sweep 10/11 was caused by the poisoned seed
pipeline, not by ephemeral storage. Each sweep chunk still re-seeds when it finds 0
snapshots, but with a healthy store this no longer happens.

### Sweep 12

Launched 2026-12-17 20:20 (chunked 4 x 29 tasks, fresh boot per chunk, forwarder fixed,
WAL checkpoint in place, snapshot repaired). Results pending; do not quote any number
until `sweep12-logs/COMPLETE` exists and the per-chunk pkl.gz files are scored.
Sweep 11 (58/116) remains retracted; sweep 9 (99/116, API 33 + HAL-stop workaround)
remains the best defensible number pending sweep 12.

## 42. Root causes of the sweep-12 collapse; GPU experiment; sweep 13 prep

**Sweep 12 (launched 20:20) is invalid.** Chunks 1 and 2 scored 1/29 and 14/29.
Diagnosis, in order of discovery:

1. `/data/data/android_world` is reaped by every cold boot of this AVD (markers in
   `/data/data` survived; the directory did not). The snapshot store therefore did not
   survive a boot, every chunk reported "snapshot store holds 0 apps", and every chunk
   re-seeded from scratch. Fix: `SNAPSHOT_DATA` overridden to
   `/data/local/tmp/android_world_snapshots` in `lacia_bench.py` (persists across cold
   boots — verified with markers on this device).
2. The expense seed never created the Room schema (Room creates tables lazily on the
   first insert; the seed's onboarding taps never insert). Every expense task then died
   in `initialize_task` with `no such table: expense`. The one-time manual repair was
   wiped with the next boot. Fix: `ExpenseApp.setup` (vendored `setup_device/apps.py`)
   now drives the app's add-expense form once (FAB → Name/Amount → SAVE) so the schema
   exists; the probe row is deleted by `_clear_db` at the start of every expense task.
3. The accessibility-forwarder crash (§41) meant every screen read failed; fixed by the
   patched APK. Sweep 12 ran after that fix, which is why chunks 1–2 had
   *partial* function.
4. Chunk 1 also showed a "no language model configured" wave mid-run (and chunk 2 in
   its final tasks). Root cause not yet isolated: `LlmRuntime.current` can only become
   null via `refresh()` (settings) or a fresh process init reading unusable prefs, none
   of which should happen mid-run. Device logcat was lost ~80 s into each chunk because
   `adbd` restarts itself as root and kills the `adb logcat` pipe. The sweep script now
   loops logcat through reconnects; if the failure recurs it will be visible.
5. The AVD cold-boots every run, `adbd` self-restarts mid-chunk, and `am start` calls
   occasionally exceed the harness's internal 5 s timeout; the harness then restarts the
   adb server, which is safe but noisy. Chunk 3's emulator never registered on adb at
   all (known intermittent failure mode); the sweep script now kills stale qemu, bounces
   the adb server, and does `adb root` after each boot.

**GPU experiment (negative result).** `-gpu host` (Iris Xe via the emulator's OpenGL ES
translator) booted in ~10 s, SurfaceFlinger reported real hardware GL, and zero
"System UI isn't responding" dialogs appeared (vs exactly one per boot on SwiftShader).
However, ~4 minutes into the session the emulator crashed with a storm of
`gles_v2_imp.cpp ... error null ctx` errors — the host GL context died and the guest
kept issuing calls. The AVD is therefore back to `-gpu swiftshader_indirect` pending a
different resolution (ANGLE is unsupported on this host: "Platform does not support
Guest Angle"). RAM was left at 4096 MB; a raise was considered but RAM is not the
boot-time bottleneck.

**About the ANR itself.** The "System UI isn't responding" dialog appears once per boot
(~40–55 s in), on SwiftShader, on both Tensor-free and previous boots; it is a
software-rendering cold-start artifact, not an app bug. The agent tolerates it
(historically taps "Wait" or proceeds once it dismisses).

## 43. Snapshot relocation + expense snapshot repair; sweep 13

Follow-up to §42. The snapshot wipe was fully explained: `/data/data/android_world`
is removed at cold boot on this AVD (observed across three independent reboots; other
`/data/data` dirs and `/data/local/tmp` survive). `SNAPSHOT_DATA` is now
`/data/local/tmp/android_world_snapshots` (verified to persist across cold boots).
The vendored `ExpenseApp.setup` now drives the app's add-expense form once per seed so
Room creates the schema, and (after an on-device misstep where a root `sqlite3` call
created a root-owned 0-byte `accounting.db` that blocked the app) the live expense app
was re-onboarded, one probe expense was added, deleted, and the checkpoint flushed.
The expense snapshot at `/data/local/tmp/android_world_snapshots/com.arduia.expense`
now contains a schema-valid `accounting.db` with 0 rows (verified by pull).

The probe-insert step was verified working end-to-end: after the fix, `ClockTimerEntry`
passes, and seeding completes without touching the schema by hand.

Sweep 13 launched 2026-12-18 00:10 (4 chunks, swiftshader, 4 GB, cold boots). It is the
first run with: persistent snapshots, expense schema seeded, patched forwarder, WAL
checkpointing, disable-a11y-during-install, and reconnect-surviving logcat capture.
Chunk timings and the per-chunk pkl.gz scores will be reported here when complete.

## 44. The "no language model" mystery — root cause and fix

Symptom: mid-chunk, every remaining task fails with `I need a language model
configured to control the phone` (PhoneUseSkill) or `Unhandled(...)` (Router, when no
skill matched and the LLM was unavailable). Observed in sweep12 chunks 1–3 and sweep13
chunks 1–4, always starting partway through and persisting for the rest of the chunk.

Root cause: the harness seeded `shared_prefs/lacia.onboarding.xml` with only
`provider-mode=llm-only` and never set `completed`. `LauncherActivity` routes to
`OnboardingActivity` whenever `completed=false`, so **every episode opened the
onboarding flow**, and the agent — unable to distinguish setup screens from the task —
tapped through them and eventually selected **“No LLM”**. From that tap on,
`provider-mode` is `no-llm` and every LLM call returns null; the failures persist for
the rest of the run. The corrupted prefs file was still on the device when inspected:
it showed `language=en`, `language-label=English`, `provider-mode=no-llm` — written by
the agent itself through the onboarding UI.

This also explains why:

- The failures started mid-chunk (that is when the agent hit the fatal tap) and never
  recovered within a chunk (nothing rewrites the file mid-run).
- Chunks differed in where the cliff occurred (whenever the agent happened to reach the
  provider screen and mis-tap).
- Scores were partially fine early in each chunk and zero-ish later.
- It survived every earlier "fix" (forwarder rebuild, a11y repair, WAL checkpoint), which
  is why it looked like an infrastructure flake.

Fix (harness, `lacia_bench.py`): `prepare_device()` now *generates*
`lacia.onboarding.xml` (llm-only, `completed=true`, English) instead of pushing the
stale hand-maintained `/tmp/opencode/lacia.onboarding.xml`, installs it, then reads it
back and aborts the run if either key is missing. Every chunk re-asserts it.

Also note sweep14 reruns the full 116 tasks with this fix plus all earlier fixes
(forwarder rebuild, snapshot store on persistent path, expense schema seeding, WAL
checkpoint, a11y-disable-during-install, logcat capture surviving the adbd restart).

Sweep 13 final: 54/116 (46.6%) — invalid for scoring purposes (same onboarding bug;
the run was otherwise clean: rc=0 all chunks, all tasks executed). Not comparable to
sweep 9 (99/116, API 33). Sweep 14 is the first candidate for a meaningful API-34
number.

## 45. Sweep 14 partial results; expense probe bug found

Sweep 14 (first run with the onboarding fix) launched 2026-12-18 08:59.

- chunk 1: **18/29** — BrowserDraw, ExpenseAddSingle/Multiple*/Delete*/... fail;
  the 9 expense tasks all crash in `initialize_task` again (`no such table: expense`).
- chunk 2: **20/29** — no transport/LLM failures anywhere in the run
  (zero occurrences of "no language model"); failures are genuine task outcomes
  (wrong answer, timeout, validator mismatch), which is what a healthy run looks like.
- The expense failure root cause is NOT the snapshot this time: per-task logs show
  every expense task runs `pm clear` → onboarding taps → then the schema probe
  (`_add_probe_expense`, added this session) crashes instantly with
  `'AsyncAndroidEnv' object has no attribute 'execute_adb_call'` — the probe was
  written against the async env while `adb_utils` needs the sync controller
  (`env.controller`). The probe therefore never inserted a row and the schema never
  got created, so `table_exists` stays false forever and every expense task crashes
  in `initialize_task`. The re-seed that ran at the start of both sweeps kept
  re-capturing an empty `databases/`.
  Fix: probe now uses `env.controller` (same pattern as `launch_app`). Chunk 1
  will be re-run after chunk 4 completes, against a freshly re-seeded AVD.

Note: sweep14 chunk1/2 scores stand as-is; expense chunk will be superseded by the
re-run. Chunks 3 and 4 contain no expense tasks and are unaffected by this fix.

## 46. Sweep 14 results and the expense/clipper fixes; sweep 15

Sweep 14 (2026-12-18, the first run to include all fixes through §45):

| Chunk | Result | Notes |
|---|---|---|
| 1 (tasks 1–29)  | 18/29 | 9 expense tasks crashed in `initialize_task` (`no such table: expense`) — probe invoked the async env instead of `env.controller`, so the Room schema was never created; validator crashes are scored 0 |
| 2 (tasks 30–58) | 20/29 | Zero LLM/transport failures; all misses were genuine task failures or timeouts |
| 3 (tasks 59–87) | 0/29  | **Environment failure, not agent failure**: entire chunk ran with a black screen / "screen renderer stuck at 0 fps, pointer overlay only". Every task timed out. Fresh boot in chunk 4 restored rendering |
| 4 (tasks 88–116)| 22/29 | VLC tasks failed in `initialize_task` because the validator's pull ran before the DB existed and failed opaquely (transient — reproduced/passed later); SportsTracker×3 and 2 others are honest failures; SystemCopyToClipboard failed because Clipper was not installed |

Total 60/116 (51.7%), but chunks 1, 3, 4 are all invalid measurement:

Root causes fixed in this round:
1. **Expense seed** — the seed's probe insert never happened (`'AsyncAndroidEnv' object has no attribute 'execute_adb_call'`), so the app never created its Room schema, so every expense validator crashed. Probe rewritten to drive the UI by raw taps (language → CONTINUE ×2 → FAB → Name → Amount → SAVE) with the same coordinates verified manually. Verified end-to-end: on-seed snapshot now contains `expense` table with the probe row, and `ExpenseAddSingle` passed on the seeded AVD.
2. **Clipper** — `clipper.apk` targets SDK < 23 so `adb install -r -t -g` refuses it with INSTALL_FAILED_DEPRECATED_SDK_VERSION. Installed manually with `adb install --bypass-low-target-sdk-block` and completed its two permission dialogs via taps; clipboard set/get verified working (`am broadcast -a clipper.set …` → "Text is copied into clipboard."). The bench's own install path still fails for clipper (pre-existing; harmless — it just logs and continues; clipper stays installed on the AVD).
3. **Sweep chunk boots** — `pkill -f qemu-system` also killed the parent sweep script (its command line contained the qemu pattern). Changed to `pgrep -x qemu-system-x86_64` + bounded wait + explicit SIGKILL fallback + lock cleanup + adb server bounce + boot verification. Chunk 4 booted clean and produced a normal result, confirming the fix.
4. **Screen-health gate** — added to the sweep: after each boot, 5 consecutive 5-second samples must show a plausible painted frame or the boot is torn down and retried (max 3 attempts). This prevents scoring a wedged AVD as 0/29 ever again.

Sweep 15 (running 2026-12-18 ~21:00): chunks 1, 3, 4 re-run with all of the above; chunk 2 carried over unchanged.

### Honest status
- Sweep 14 as run is NOT a valid score. Chunk 3 was a dead emulator; chunk 1 was invalidated by the seed bug.
- Best validated number so far remains sweep 9 (99/116 on API 33, with Bluetooth HAL workaround). It is stale.
- Sweep 13's 54/116 and sweep 14's partials are retained for the record only.

## 47. Sweep 15 launched; sweep 14 chunk-1 raw logs lost to a scripting error

Sweep 15 (chunk re-run, same 116-task suite) launched 2026-12-18 20:54 with
`CHUNKS=1,3,4`, keeping sweep 14's chunk 2 (20/29) as the merged result.
Sweep 15 includes all of sweep 14's fixes plus:

- screen-sanity gate on boot (rejects a black/dead GL frame and reboots instead of
  scoring a 0/29 chunk like sweep14#3);
- clipper.apk installed manually (--bypass-low-target-sdk-block) and its two
  permission dialogs granted; clipboard tasks can now run;
- expense snapshot re-seeded cleanly (probe insert verified, `expense` table present,
  0 residual rows are cleared per task anyway); backup kept at
  `/data/local/tmp/snapshots-backup-20261218` on the device;
- hard-kills of qemu eliminated; boot now waits for the old process to exit and
  clears locks.

Process mistake to note honestly: when creating sweep15.sh I forgot to change its
LOGDIR, so the first sweep-15 launch overwrote sweep 14's `chunk1.runlog` and
`chunk1.logcat` (the only sweep 14 raw artifacts for chunk 1). The extracted results
survive in §45 (18/29; all 9 expense crashes from the async-env probe bug) but the
raw per-task pickle files for that chunk are gone. Chunks 2/3/4 raw logs are intact.

ETA: ~4.5–5 h (~01:30–02:30 HKT 19 Dec). Sweep 15 results will be merged with sweep 14
chunk 2 for the next combined number.

## 48. Sweep 15 (all fixes) — chunks 1–3 complete, chunk 4 re-running

Sweep 15 ran all 116 tasks on the fully fixed harness (onboarding fix, WAL checkpoint,
snapshot persistence, forwarder rebuild, expense seed probe, clipper manually installed,
bounded AVD restarts + screen-sanity gate).

Full-suite boot-to-finish numbers (each chunk re-seeds/re-verifies):

| Chunk | Tasks | Result | Notes |
|---|---|---|---|
| 1 | 1–29   | 24/29 | All Expense* now pass (seed fix works); MarkorCreateNoteFromClipboard passes (clipper fix works); remaining fails: BrowserMultiply (timeout), ClockTimerEntry (agent completed but validator disagrees), ExpenseAddMultipleFromGallery / ExpenseAddMultipleFromMarkor (multimodal input tasks), MarkorAddNoteHeader |
| 2 | 30–58  | 22/29 | No LLM failures; fails are genuine (timeouts on OsmAnd/Recipes, MarkorTranscribe, NotesTodoItemCount) |
| 3 | 59–87  | 18/29 | 8 of 11 failures are `java.io.IOException: unexpected end of stream` — the Ollama cloud backend dropped connections mid-chunk (agent-side failure, not harness); plus 1 `nan` (SimpleSmsReply, harness/validator crash) |
| 4 | 88–116 | crashed ~16 min in | Emulator **segfaulted** (core dumped) mid-task; partial 3/4. Being re-run (2026-12-19 morning) |

Current tally: 64/91 scored (chunks 1–3 complete), 70.3%. Chunk 4 re-run in progress.

Notable vs previous sweeps:
- The expense block (9 tasks) went from 9 crashes → 7 passes.
- Clipboard tasks: 0 working → working (MarkorCreateNoteFromClipboard,
  SimpleSmsSendClipboardContent pass).
- Sweep 14's chunk-3-black-screen failure mode did not recur (screen-sanity gate +
  hard emulator-restart discipline). Chunk 4 did lose its emulator differently
  (segfault), so the harness is better but the AVD remains fragile.

Known remaining failure classes, for the record:
1. LLM backend flakiness (`unexpected end of stream`) — external dependency, not fixable
   in-repo; chunk 3 absorbed most of it (8 tasks).
2. Agent reasoning misses with partial credit unavailable on these validators
   (e.g., ClockTimerEntry "Timer set to ... not started" scored 0).
3. OsmAnd / recipe multi-step tasks: agent stops one step short or misremembers entity
   names; validator mismatch (score 0).
4. SimpleSmsReply_0: validator crash (nan) — undiagnosed; needs the same treatment as
   the expense class of bugs.

## 49. Sweep 15 FINAL — 87/116 (75.0%)

Sweep 15 completed all 116 tasks with every fix in place (snapshot persistence,
forwarder rebuild, WAL checkpointing, onboarding-prefs fix, screen sanity gate).

| Chunk | Tasks | Result | Notes |
|---|---|---|---|
| 1 | 1–29   | 24/29 | Expense block fixed (7/9 pass; 2 remaining are multimodal-input failures: Gallery/Markor image reading). MarkorCreateNoteFromClipboard passes. |
| 2 | 30–58  | 22/29 | Zero infrastructure failures; all misses are agent errors/timeouts |
| 3 | 59–87  | 18/29 | 8 of 11 failures are `java.io.IOException: unexpected end of stream` — ollama cloud model dropped streams mid-task; 1 `nan` (SimpleSmsReply, harness crash, undiagnosed); 2 timeouts; 1 wrong answer |
| 4 | 88–116 | 23/29 | Initial run died when the emulator segfaulted ~16 min in (host memory pressure? swiftshader crash — the sweep script now re-boots on a dead frame); re-run clean. Misses: 3 Tasks timeouts, SportsTrackerTotalDistanceForCategoryOverInterval, VlcCreatePlaylist x2 |

**Sweep 15: 87/116 = 75.0%** — the first fully-valid end-to-end API 34 run.
Sweep 14 partials (60/116) are superseded; sweep 13 (54/116) and earlier remain invalid.
Sweep 9 (99/116, API 33) is the only historically higher number and is not comparable.

Residual issues for any future run:
1. Chunk 3's 8 LLM-stream failures are the single biggest recoverable loss (~+7 pts if the
   model endpoint had not dropped streams). Root cause is the ollama-cloud proxy, not the app.
2. SimpleSmsReply_0 `nan` (validator/harness crash) — same class of crash as the expense
   bug; worth a look with the task's trace.
3. SportsTrackerTotalDistanceForCategoryOverInterval: model answered 23384 (unit/format off).
4. The emulator itself is fragile: two segfaults this week, both under SwiftShader; the
   `-gpu host` experiment crashed too. A hardware-GPU AVD would remove this class.
5. Chunk 1 raw logs (from the erroneous sweep14 rerun) were lost; results are preserved here.

## 50. Hosted (decide) loop: SimpleCalendarAddOneEvent fixed end-to-end (2026-12-19)

Context: the hosted agent loop (`hostedDecideProvider` → `POST /v1/agent/decide`) was
implemented this date; `SimpleCalendarAddOneEvent` was the smoke-test failure. Root-caused
to three stacked defects, all fixed:

1. **Server prompt never taught the one-step provider actions.** `InterimSystemPrompt.kt`
   listed the tap/type vocabulary but not `calendar_add`, `email_send`, `sms_send`,
   `contact_add`, `zip_scan`, `zip_old_files`, `file_rename_by_date` — actions the
   on-device loop has executed for weeks. The hosted model therefore hand-drives the
   calendar UI; it never escaped the time-picker dialog, then accidentally checked
   "All-day" (hiding the time rows) and tapped a stale `13:00` element for ~40 steps until
   the 620 s timeout. Fixed: those actions are now documented in the server prompt, with
   the same semantics as the on-device prompt.
2. **The wire contract truncated the model's own action JSON.** `Actions.kt` caps `raw`
   at 160 chars, so an unknown-kind action (like `calendar_add`) arrived at the app
   unparseable. Fixed in two parts, no protocol bump: the server now passes the model's
   scalar fields through for unknown kinds (nested values dropped; `raw` kept for debug),
   and the app parses the wire object directly (`kind`→`action`) instead of relying on
   `raw`. Contract fixture `unknown-kind-passthrough.json` added; spec updated.
3. **The hosted loop lacked the on-device loop's guards.** Added, mirroring the local
   loop: stale-tap refusal with snap-to-centre (±120 px) and far-unique snap (≤800 px),
   repeat detection on an unchanged screen (Back-unstick at 4 and 6 repeats, stop at 7),
   and `result:` lines from provider actions fed back into history. Also per-step decide
   logging (`Lacia.PhoneAgent: step N decide[i]`) to make hosted episodes debuggable.

Verification (local, no hosted quota consumed): server built from this tree, run on
127.0.0.1:8090 against local Ollama `deepseek-v4.1-flash:cloud`; app paired to it via a
temporary device.xml (prod pairing restored afterwards).

- `SimpleCalendarAddOneEvent` — **pass** (event created, validator confirmed;
  the model emitted `calendar_add` as its FIRST action). Run: `hosted-calendar-local2.out`,
  pkl in `run_20261219T160940731499`.
- `ExpenseAddSingle`, `MarkorCreateNote` — pass on the same build (regression check).
  `MarkorCreateNote` failed once en route (local model hallucinated an extra
  "Today is …" line into the note — model slip, not the guards) and passed on rerun.

Update (2026-12-20 UTC): the fix IS deployed. The server on lacia.canton.graphics was
rebuilt from this tree and swapped in (~/lacia/server; previous kept at
~/lacia/server.prev-20261220; service restarted via run.sh — no supervisor, a crashed JVM
stays down until restarted by hand, as before). Verified two ways: (a) one live decide
call against the production endpoint returned a complete calendar_add; (b) the bench task
SimpleCalendarAddOneEvent PASSED against production (run 2026-12-20 04:33 UTC, episode
trace: step 1 = calendar_add, done at step 6, validator agreed). Prod still answers on the
frozen-clock AVD only through the 10.0.2.2:8081 TLS relay. Nothing committed; deploy was
from the working tree, which is exactly what the local tests exercised (server sources
changed = the two files named above).

Honest limits:
- Local-model verification (first paragraph above) remains the only model-isolated check;
  the prod pass used whatever model the prod server is configured with.
- The AVD's pairing remains the production relay pair; the throwaway local test server
  was stopped and its episodes live only under /tmp/opencode (ephemeral).

## 51. The two "undiagnosed" §49 items, resolved, plus bench/prod hardening (2026-12-20)

**SimpleSmsReply `nan` — not a crash, and not ours.** The task's own validator
(`android_world/task_evals/common_validators/sms_validators.py`) inspects the
`content://sms/sent` row after the agent acts. The row in the failing run carried
`status=-1, error_code=-1`: the emulator never delivered the SMS (no working SMSC in the
AVD), the validator raised, `suite_utils` skipped the task, and the summary printed
`NaN` because zero trials produced a zero-trial mean. Evidence: sweep15 chunk3.log,
`SKIPPING SimpleSmsReply ... ValueError: Message could not be sent due to
Android/emulator issue.` The honest classification: environment limitation of the
emulator, not an agent failure and not a harness bug. The `nan` in the table is the
usual "mean of zero trials" artifact; it should be read as "not run". Any future sweep
on this AVD will show the same for this task; SMS tasks that pass are the ones whose
validation path does not require SMSC delivery to have succeeded.

**ClockTimerEntry "agent completed but validator disagrees" — not a validator bug.**
The validator (`android_world/task_evals/single/clock.py`, `_is_timer_set`) requires
the *currently foreground* DeskClock screen to show the text `00h 16m 35s` (or the
matching content-description). The agent demonstrably set the timer — every sweep
re-run since the API 34 migration passes the task (LLM-only ✅ ~64 s on the current
build; hosted mode ✅ on 2026-12-19 and against production on 2026-12-20). The sweep-15
failure was the llm-only agent finishing the episode on a screen where that text was
not present at validation time (it reported success in its own voice; the validator
reads the screen, not the claim). There is no code defect here to fix on our side; the
validator is strict on purpose. Earlier references in this file to this task as
"validator disagrees" should be read as an agent-behavior failure of that episode, not
as a validator defect.

**Bench and prod hardening done the same day:**
- The TLS relay (`lacia-tls-relay.py`) moved from /tmp into the repo
  (`scripts/lacia-tls-relay.py`), got a self-restarting wrapper
  (`scripts/lacia-tls-relay-watch.sh`) and an XDG autostart entry on the bench host
  (verified: relay answers `GET /health` through 127.0.0.1:8081, watchdog respawns it).
- Production server (lacia.canton.graphics) now has a 2-minute cron watchdog
  (`~/lacia/watchdog.sh`, no-op while the JVM is alive) and an `@reboot` entry, closing
  the "nohup'd JVM with no supervisor" gap. Prod was rebuilt from commit 45db37a and
  restarted; delegate: prior build kept at `~/lacia/server.prev-20261220`.
- The benchmark harness (`lacia_bench.py`) is now versioned at `scripts/bench/` with a
  README; the forwarder path is an env var (`LACIA_FORWARDER_APK`).
- `server` tests now include `PromptParityTest`, which fails if the hosted prompt and
  the on-device prompt drift on the action vocabulary, or if the server teaches an
  action the app cannot execute. Verified it fails on the calendar_add drift and
  passes now.
- SSH config for the production box corrected (22, not the stale 2222).
- Committed as 45db37a (hosted agent loop + contract), 142b74e (bench harness +
  relay), 0fde703 (parity test). ANDROIDWORLD_BENCHMARK_V1.md itself remains untracked
  by request.

Follow-up (2026-12-20, same day): the hosted loop also enforces the on-device alarm_set
guards (hour 0-23, minute 0-59, and the morning/evening word contradiction check that
makes a contradictory alarm request refuse instead of ring at the wrong hour). App-side
only; the deployed server is unchanged. ParityGaps that remain: the hosted loop has no
form/goal verifier (those need a model call the hosted path deliberately does not make
without server support) — the on-device loop keeps that safety net.

## 52. Hosted done-verifier (server-side), deployed 2026-12-20

The hosted loop now runs the same done-time check the on-device loop applies: when the
model emits `done` for an artifact goal, the server makes one extra model call asking "is
the goal fully satisfied on this screen?" and, on a refusal, rewrites the `done` into a
corrective `note` (the phone keeps working) instead of ending the episode. Guardrails
mirror the on-device rules: question goals skip verification, three refusals then fail
open, verifier failure fails open. Statelessness is preserved by counting refusals from
the client-appended notes (marker `verify: done refused`). Deployed to
`lacia.canton.graphics` (previous build kept at `~/lacia/server.prev-20261220-verifier`);
`SimpleCalendarAddOneEvent` re-verified against prod after the deploy (pass). The
verifier costs one extra model call per done; `LACIA_VERIFY_DONE=0` in
`~/lacia/etc/env` disables it. Form-time verification (per-save checking, `verifyForm`'s
twin) is still not implemented hosted-side.

## 53. Form verifier for the hosted loop — built, deployed, fires correctly; does not rescue weak models

The hosted loop now verifies saves against the goal's own item list before they land
(`FormVerifier.kt`, server-side, mirroring the on-device `verifyForm`):

- The **app** parses the goal's item list. Goals in the line-per-field format
  (`recipe:`/`Expense:` headers) parse locally; goals in the numbered single-line format
  ("1) Expense: Social Club Dues, amount $67.41, …") defeated the regex (it also required
  ≥2 fields/item, which the expense format never yields), so when the parse comes up
  thin the app makes ONE extra decide call and asks the hosted model to decompose the
  goal into name/fields items. Falls back to "no plan" (skip verification) on any failure.
- The current item travels in each decide call as optional `planItem`
  (`{name, fields, index, total}`; contract v1-compatible addition, ignored by older
  servers). The server answers with a verification only for save-shaped taps when the
  screen shows an editable form; a refusal rewrites the tap into a `note` carrying
  `verify: save refused — <what>` and drops the rest of the batch. Three refusals then
  fail open. `LACIA_VERIFY_FORMS=0` disables it.
- Hosted planning is one extra model call per multi-item episode (~1-2 calls with the
  verifier per save). On the free tier this is the budget cost of the feature; the
  bench numbers below were produced locally, not on quota.
- Also fixed en route: `parsePlan` ignored nested `{"fields": {…}}` items (only flat
  items ever worked), the unknown-kind wire passthrough dropped nested arrays/objects
  (so a `plan` action could never round-trip), and the episode log echoed no `planItem`.

Verification (local AVD + local Ollama deepseek-v4.1-flash:cloud, production-identical
server build):

- Live episode of `ExpenseAddMultiple`: the planning call returned a correct 3-item
  decomposition; the client sent `planItem` each step; the verifier **fired on a real
  wrong-field save** — at step 8 it refused a duplicate "Legal Fees" save with "The name
  field says 'Legal Fees' … instead of the expected 'Stationery'". The save gate works.
- The task still **fails** — the model then degenerated into an open/close drawer loop and
  never produced the records. This is the local model, not the verifier: every prior sweep
  failed this task for the same reason. The verifier catches wrong saves; it does not make
  the model capable of finishing.
- Server tests: 8 new FormVerifier unit tests + 2 engine-level tests (scripted model:
  refusal rewrites the batch, refusal is swallowed to a note, fail-open paths,
  kill-switch). Contract fixtures extended with a nested-passthrough case;
  PromptParityTest still green.

Production: deployed 2026-12-20 (previous build kept at
`~/lacia/server.prev-20261220-planver`); `SimpleCalendarAddOneEvent` re-verified against
prod — **pass**. The episode log now records `planItem` per step, and the server logs
`form verifier engaged` when a save is checked.

Remaining honest gaps: the local (non-hosted) loop still has the older, model-coupled
verifier only; single-item goals are deliberately unverified on both paths; and nothing
here fixes the underlying capability ceiling of the free-tier model — it fixes silent
wrong writes, not flailing planning.

## 54. Hosted mode first green multi-item + single-item verifier runs (2026-12-21)

After the form verifier's first cut, running it on real goals exposed four gaps — all fixed
and committed (15243f1, 013fd29):

1. **Per-item refusal caps.** Refusals were counted per episode, so three refusals on
   item 2 exempted item 3 from verification. Now counted per item (from the refusal note's
   "only item K of N's values"). The local loop had the same stale-counter bug after its
   fail-open save; its counter now resets on plan advance.
2. **Verified-save gating.** The client advanced its plan item on ANY save-shaped tap
   ("OK", "Add", "Delete"), so unrelated taps could silently skip an item. The server now
   marks a passed save with an optional `planVerified` flag; the client advances only on it
   (also when the server lets a save through after the per-item refusal cap).
3. **Real goal shapes.** `parseGoalItems` now parses the single-line numbered goals,
   colon and space field spellings, quoted values, quoted mid-line headers ("Expense
   \"Name\"") and underscore keys (`amount_dollars`); single-item goals are planned too.
4. **Goal paraphrasing in the router (app-side, affects llm-only too).** When a goal missed
   `looksLikePhoneOperation`, the router escalated to the gateway model and passed that
   model's *paraphrased* `request` tool argument as the agent's goal — losing newlines,
   quotes and exact values (the verifier's ground truth). The tool-call path now passes
   the raw utterance, and the common "add the/these/this/an …" phrasings join the fast
   path. This is why the same task arrived as three different goal wordings across runs.
   The hosted prompt also tells the model how to react to "verify: save refused".

Results (hosted mode = server-driven decide loop; local = local Ollama, prod =
Production lacia.canton.graphics):

- **ExpenseAddMultiple — PASSES hosted** (it also passes in llm-only, per sweep 15 — this
  is not a first-ever pass; the hosted path used to fail it before the plan/verifier
  work). Local: plan parsed, three saves verified (planItem attached from step 0).
  Production: the verifier REFUSED a wrong-item save during the episode ("name says
  'Social Club Dues' … expected 'Legal Fees'") and the model recovered after the refusal
  note; all three items verified; validator passed. Cost ~20-25 decide calls + verifier
  calls for the episode.
- **ExpenseAddSingle — PASS on prod** with the single-item plan verified (item 1/1
  "Therapy Sessions" -> ok). This is the run that exposed the router-paraphrase bug:
  before the fix the agent received a paraphrase and no plan; after it, the verbatim goal
  parses to one item with all fields.
- **Hosted smoke after the router change (prod): `ClockTimerEntry` ✅ and
  `MarkorCreateNote` ✅** — no regression on the non-plan tasks.
- Hosted plan decomposition now merges the goal's parsed blocks into the model's items
  (`mergeGoalGold`), as the on-device planning path does (commit c746e4d).
- Production deploy: server build with the form verifier + fixes (commit 15243f1's server
  files); rollback dir `~/lacia/server.prev-20261221`. The router/parser changes are
  APK-side (device) — commits 15243f1, 013fd29, c746e4d.
- Remaining: full hosted sweep still not run (free-tier quota: 200 calls/day shared; a
  116-task sweep is not affordable in a day). All other known score-loss classes are
  model-capability (recipe/OsmAnd timeouts, image-input tasks) or the LLM provider's
  stream drops.

## 55. First full hosted-mode sweep (2026-12-21/22) — 67/116 (57.8%)

Hosted mode (server-driven decide loop, `--provider_mode=official`, prod
`lacia.canton.graphics` via the relay) is being run over the full 116-task suite: four
29-task chunks (same task sets, seed 30, timeout 650, fresh cold AVD boot per chunk, APK =
HEAD build with form/done verifiers, plan support, verbatim-goal router fix).

Account tier confirmed from the live server: test account on plan `demo`
(`tier_plan` knob: `demo` = 100,000,000 daily quota), so quota is not a constraint.
Prod usage record: model `deepseek-v4.1-flash`; chunk 1 = 1455 decide calls, 100% `ok`
outcome — zero infrastructure errors on the server side.

| Chunk | Tasks | Result | Notes |
|---|---|---|---|
| 1 | AudioRecorder* … MarkorCreateNoteFromClipboard (29) | **19/29** (65.5%) | fails: CameraTakePhoto/CameraTakeVideo (timeout, shutter loops), FilesDeleteFile/FilesMoveFile (timeout, navigation loops), MarkorAddNoteHeader/MarkorChangeNoteContent (timeout, edit loops), ExpenseAddMultipleFromGallery/FromMarkor (multimodal), BrowserMultiply (timeout), AudioRecorderRecordAudio (claimed saved, validator disagreed). Hosted win vs sweep 15: ClockTimerEntry ✅. Sweep 15 llm-only was 24/29 on the same set. |
| 2 | MarkorDeleteAllNotes … RecipeDeleteSingleWithRecipeWithNoise (29) | **17/29** (58.6%) | fails: MarkorDeleteNewestNote, MarkorTranscribeReceipt, MarkorTranscribeVideo, OsmAndMarker, OsmAndTrack, RecipeAddMultipleRecipes, RecipeAddMultipleRecipesFromImage, RecipeAddMultipleRecipesFromMarkor, RecipeAddMultipleRecipesFromMarkor2, RecipeDeleteDuplicateRecipes, RecipeDeleteDuplicateRecipes2, RecipeDeleteDuplicateRecipes3 — mostly 650 s timeouts in the recipe/OsmAnd families. Sweep 15 llm-only was 22/29 on the same set. |
| 3 | RetroCreatePlaylist … SimpleSmsSendReceivedAddress (29) | first run INVALID; re-run **15/29** (51.7%) | first run voided (System UI ANR at boot — every app launch was a no-op and the stall guard fired by step 6–13; logs `chunk3-invalid-run1.*`; the runner now dismisses the ANR dialog at boot and aborts as invalid if the window manager has no focus). Re-run fails: RetroPlayingQueue, RetroPlaylistDuration, RetroSavePlaylist, SaveCopyOfReceiptTaskEval, SimpleCalendarAddRepeatingEvent, SimpleDrawProCreateDrawing, SimpleSmsSendReceivedAddress (650 s timeouts); SimpleCalendarAddOneEvent (model called calendar_add 3× while trying to find the event — duplicate rows), SimpleCalendarAddOneEventRelativeDay (wrong time), SimpleCalendarAddOneEventTomorrow (20:00–20:30 for a 30-min ask), SimpleCalendarEventOnDateAtTime (gateway SocketTimeoutException), SimpleCalendarEventsInTimeRange (answered "none"), SimpleSmsResend, SimpleSmsReplyMostRecent. Sweep 15 llm-only was 18/29 on the same set. |
| 4 | SportsTracker* … VlcCreateTwoPlaylists (29) | **16/29** (55.2%) | fails: SportsTrackerActivitiesOnDate, TasksCompletedTasksForDate, TasksHighPriorityTasks, TasksHighPriorityTasksDueOnDate, TasksIncompleteTasksOnDate, VlcCreatePlaylist, VlcCreateTwoPlaylists (650 s timeouts); claimed-but-failed: SportsTrackerActivitiesCountForWeek ("3"), SportsTrackerLongestDistanceActivity ("1,207 meters"), SportsTrackerTotalDistanceForCategoryOverInterval ("23384"), TasksDueNextWeek ("3"), TasksDueOnDate (wrong titles), SystemWifiTurnOff (gateway SocketTimeoutException). Sweep 15 llm-only was 23/29 on the same set. |


### Final summary

| Chunk | Hosted | Sweep 15 llm-only (same chunk) |
|---|---|---|
| 1 | 19/29 | 24/29 |
| 2 | 17/29 | 22/29 |
| 3 | 15/29 (after one voided ANR-boot start) | 18/29 |
| 4 | 16/29 | 23/29 |
| **Total** | **67/116 = 57.8%** | **87/116 = 75.0%** |

Valid run: all four chunks on the same APK (HEAD), seed 30, prod endpoint, one process per
chunk with a cold AVD boot. Server side: 100% `ok` outcomes on every decide call (no
429/5xx/stream errors); prod model `deepseek-v4.1-flash`; account tier `demo` (quota
irrelevant). The chunk-3 first attempt (System UI ANR at boot — every app launch a no-op)
is voided and preserved as `chunk3-invalid-run1.*`; the runner now dismisses the ANR
dialog at boot and aborts as invalid if the window manager has no real focus.

Failure classes across the 49 misses:
- **32 × 650 s timeout** — long flailing loops (Camera, Files, Markor edits, Retro playlists,
  Recipe add/delete-duplicates, OsmAnd, Tasks, Vlc, …), the dominant gap vs llm-only
  (which timed out on 7 in sweep 15). The hosted model is more prone to grind on a screen
  than the same model family under the on-device prompt — the on-device loop's prompt has
  grown extra state (plan block, form-fill nudges, peek, stall escalation) that the
  server's interim prompt copy does not carry.
- **14 × claimed-but-wrong** — agent reported success with wrong/missing state (e.g.
  `SimpleCalendarAddOneEvent` called `calendar_add` three times while looking for the
  event on the calendar → duplicate rows; wrong times/days; wrong answer strings).
- **2 × gateway SocketTimeoutException** (`SimpleCalendarEventOnDateAtTime`,
  `SystemWifiTurnOff`) — the router's gateway escalation call timed out
  (`Router` "I could not reach my brain just now"); a short client/gateway read timeout
  on a slow model reply. The decide path also logged 39 transport timeouts that auto-
  retried successfully (client 90 s vs server 180 s per model attempt). Post-sweep fix
  (commit 6b38db7): decide client 90 s -> 240 s, gateway client 90 s -> 200 s; the APK
  was rebuilt after the sweep, so this fix is NOT in the 67/116 figure above.
- **1 × stall guard** (`MarkorTranscribeReceipt`): the hosted stall guard stopped a
  repeat loop after the screen stopped changing.

Next things this sweep points at: host-mode prompt/state parity with the grown on-device
prompt (plan block, hints), a longer gateway timeout on the escalation path, and a
duplicate-provider-action guard (the repeated `calendar_add`). None of these were changed
mid-sweep; all chunks ran the same APK.

### Retest of the 32 timeout tasks after the parity fixes (2026-12-22)

Build = commit 2d154e8 (hosted parity: regenerated server prompt, plan block, form_fill,
plan/say actions, image-dominant frames, duplicate-write guard, 240 s/200 s client
timeouts), deployed to prod; same harness (seed 30, timeout 650, fresh AVD boot, ANR gate).

**8 of the 32 now PASS** (previously all 32 were 650 s timeouts):
ExpenseAddMultipleFromGallery, RecipeAddMultipleRecipesFromMarkor,
SaveCopyOfReceiptTaskEval, SimpleCalendarAddRepeatingEvent, SimpleDrawProCreateDrawing,
SimpleSmsSendReceivedAddress, TasksHighPriorityTasks, TasksIncompleteTasksOnDate.

Remaining 24 fail: 17 timeout, 7 claimed-wrong (BrowserMultiply, CameraTakePhoto,
CameraTakeVideo, ExpenseAddMultipleFromMarkor, FilesDeleteFile, FilesMoveFile,
MarkorAddNoteHeader, MarkorChangeNoteContent, MarkorDeleteNewestNote, OsmAndMarker,
OsmAndTrack, RecipeAddMultipleRecipes, RecipeAddMultipleRecipesFromMarkor2,
RecipeDeleteDuplicateRecipes×1-3, RetroPlayingQueue, RetroPlaylistDuration,
RetroSavePlaylist, SportsTrackerActivitiesOnDate, TasksCompletedTasksForDate,
TasksHighPriorityTasksDueOnDate, VlcCreatePlaylist, VlcCreateTwoPlaylists).

Projected hosted total on this build: 67 + 8 = **75/116 (64.7%)** — up 8 from the first
hosted sweep, still 12 below the on-device 87/116 baseline. The parity port closed 8 of
the 32 timeout gaps; the remaining gap is concentrated in files/markor-edit/camera/
recipe/retro/vlc loops (17 timeouts) and 7 wrong answers.

## 56. Retest of the remaining 24 failures on commit c4dd03c (2026-12-22/23)

Build = commit c4dd03c (adds per-action screen settle between batch actions, app-open
retry, tap→click fallback, question-goal peek folding, form_fill nudge), same harness
(seed 30, timeout 650, fresh AVD boot, prod via relay, `--provider_mode=official`).
Task list = the 24 from §55 that still failed on `2d154e8`.

### Invalidated runs (kept for the record, not counted)

- `chunkR24` first run: **INVALID** — System UI ANR dialog appeared at 17:44:40, 48 s
  *after* the old boot gate had declared the UI healthy at 17:43:52. Every app launch
  became a no-op; 0/24, 18 stall-guard failures + 6 timeouts. Logs
  `chunkR24-invalid-run1.*`.
- `chunkR24` re-run: **PARTIAL/INVALID** — the boot gate was improved (dump-based
  Wait/Close dismissal, 4-consecutive-healthy settle window, wedge reboot) and worked
  (3 boot ANRs dismissed before stability). But the new mid-run watchdog's blind tap at
  the standard dialog position fired every 12 s from 21:52 on (persistent ANR window
  match during `MarkorDeleteNewestNote`) and contaminated the last 16 tasks. The first 8
  tasks (BrowserMultiply, CameraTakePhoto, CameraTakeVideo, ExpenseAddMultipleFromMarkor,
  FilesDeleteFile, FilesMoveFile, MarkorAddNoteHeader, MarkorChangeNoteContent) ran clean
  and all 8 timed out. Logs `chunkR24-invalid-run2.*`.
- `chunkR16` first two boots: the boot gate aborted the chunk as invalid because the
  blind-tap dismissal could not clear an "Application Error"-type dialog (button at a
  different position) — fixed by restoring dump-based Wait/Close dismissal with fallback
  coordinates. No bench was run.
- Runner state now: boot ANR gate with dump-based dismissal + settle window + wedge
  reboot; mid-run ANR detector is **log-only** (blind taps removed); the agent dismisses
  dialogs it sees on screen.

### Clean runs on the final runner

- **R16** (16 tasks: MarkorDeleteNewestNote … VlcCreateTwoPlaylists): ran cleanly through
  5 tasks — MarkorDeleteNewestNote ❌ (timeout), OsmAndMarker ❌ (timeout), OsmAndTrack ❌
  (timeout), **RecipeAddMultipleRecipes ✅**, RecipeAddMultipleRecipesFromMarkor2 ❌
  (timeout) — then the bench and emulator processes vanished at ~02:09 during
  `RecipeDeleteDuplicateRecipes` (no completion; cause not established). Remaining 11
  re-run as R11.
- **R11** (11 tasks): completed cleanly, `bench exit=0`, **1/11**. RetroSavePlaylist ✅;
  timeouts: RecipeDeleteDuplicateRecipes, RecipeDeleteDuplicateRecipes2,
  RecipeDeleteDuplicateRecipes3, RetroPlayingQueue, RetroPlaylistDuration,
  SportsTrackerActivitiesOnDate (OpenTracks app ANR logged by the detector mid-task, no
  blind taps), TasksCompletedTasksForDate, TasksHighPriorityTasksDueOnDate,
  VlcCreatePlaylist, VlcCreateTwoPlaylists.

### Result on c4dd03c

**2 of the 24 now pass** (previously all 24 failed): `RecipeAddMultipleRecipes` (clean,
R16) and `RetroSavePlaylist` (clean, R11). The other 22 still fail, all 650 s timeouts
except the SportsTracker task which also had an OpenTracks app-side ANR.

Projected hosted total on c4dd03c: 67 + 8 (retest32) + 2 = **77/116 (66.4%)** — up 10
from the first hosted sweep. The on-device 87/116 (75.0%) figure is still sweep 15 on an
older build; it has not been re-measured on the current APK, so the remaining 10-point
gap is not yet a same-build comparison.

Failure pattern: the 8 remaining clean failures from R24 all timed out, and the
per-action settle cut step throughput roughly in half (e.g. FilesDeleteFile reached 57
steps vs 111 before), trading reliability for steps inside the 650 s budget. That
trade-off is the main open lever for the timeout class; the claimed-wrong class was not
re-addressed in this batch.

## 57. Retest of all 39 remaining failures on commit 234da47 (2026-12-23) — 18/39

Build = commit 234da47 (hosted loop parity for `read` text into notes, action-attached
`note` scratchpad, `verbatimValue` for type/type_into, post-type visibility check,
action `say`), clean runner (dump-based boot ANR gate, log-only mid-run ANR detector).
Task list = the 22 failures left after §56 plus the 17 failures from the first sweep that
were never retested on a parity build. Same harness: seed 30, timeout 650, prod endpoint,
fresh AVD boot, `--provider_mode=official`.

**18 of 39 now PASS** (all 39 failed on the first hosted sweep):

- Previously failing on c4dd03c (6): FilesDeleteFile, FilesMoveFile,
  MarkorChangeNoteContent, RecipeAddMultipleRecipesFromMarkor2, RetroPlayingQueue,
  TasksHighPriorityTasksDueOnDate. (RecipeAddMultipleRecipes and RetroSavePlaylist
  from §56 excluded.)
- Never retested on a parity build (12): AudioRecorderRecordAudio, MarkorTranscribeReceipt,
  RecipeAddMultipleRecipesFromImage, SimpleCalendarAddOneEvent,
  SimpleCalendarAddOneEventRelativeDay, SimpleCalendarAddOneEventTomorrow,
  SimpleCalendarEventOnDateAtTime, SimpleCalendarEventsInTimeRange,
  SimpleSmsReplyMostRecent, SimpleSmsResend, SystemWifiTurnOff, TasksDueOnDate.

Exact 18 passes: AudioRecorderRecordAudio, FilesDeleteFile, FilesMoveFile,
MarkorChangeNoteContent, MarkorTranscribeReceipt, RecipeAddMultipleRecipesFromImage,
RecipeAddMultipleRecipesFromMarkor2, RetroPlayingQueue, SimpleCalendarAddOneEvent,
SimpleCalendarAddOneEventRelativeDay, SimpleCalendarAddOneEventTomorrow,
SimpleCalendarEventOnDateAtTime, SimpleCalendarEventsInTimeRange,
SimpleSmsReplyMostRecent, SimpleSmsResend, SystemWifiTurnOff, TasksDueOnDate,
TasksHighPriorityTasksDueOnDate.

Note: MarkorTranscribeReceipt, RecipeAddMultipleRecipesFromImage and RetroPlayingQueue
were scored Successful on device state after the 650 s client timeout (the episode
finished with `timeout`, the benchmark evaluated the state and it passed).

Remaining 21 fails (all 21 still fail on 234da47):
- 15 × 650 s timeout: BrowserMultiply, CameraTakeVideo, MarkorDeleteNewestNote,
  OsmAndMarker, OsmAndTrack, RecipeDeleteDuplicateRecipes, RecipeDeleteDuplicateRecipes3,
  RetroPlaylistDuration, SportsTrackerActivitiesOnDate,
  SportsTrackerLongestDistanceActivity, SportsTrackerTotalDistanceForCategoryOverInterval,
  TasksCompletedTasksForDate, TasksDueNextWeek, VlcCreatePlaylist, VlcCreateTwoPlaylists.
- 2 × decide call failed ("the hosted agent is having trouble; try again"):
  RecipeDeleteDuplicateRecipes2, SportsTrackerActivitiesCountForWeek.
- 4 × claimed-but-wrong: CameraTakePhoto (took ~5+ photos against a "one photo" eval),
  ExpenseAddMultipleFromMarkor, MarkorAddNoteHeader, MarkorTranscribeVideo.

Projected hosted total on 234da47: 67 + 8 (§55 retest) + 2 (§56 retest) + 18 = **95/116
(81.9%)**, above the on-device sweep-15 baseline of 87/116 (75.0%, older build). This is
a projection across per-build retests: the 67 first-sweep passes and the 10 earlier
retest passes were not re-run on 234da47, and `c4dd03c`'s per-action settle may have
changed their margins, so a full 116-task sweep on 234da47 is the honest way to lock the
number.

## 58. Full hosted sweep on 234da47 (2026-12-23/24) — 73/116 (62.9%)

Single-build sweep, four fresh-boot chunks (F1–F4, same 116-task split as §55, seed 30,
timeout 650, prod via relay, `--provider_mode=official`, APK = commit 234da47).

| Chunk | Result | Notes |
|---|---|---|
| F1 | **19/29** | same as §55 chunk 1; MarkorCreateNoteAndSms 0.5 |
| F2 | **18/29** | +1 vs §55 chunk 2 (17/29) |
| F3 | **20/29** | +5 vs §55 chunk 3 (15/29); RetroCreatePlaylist env failure (adb "device offline" during evaluation, agent had already claimed success — counted as fail) |
| F4 | **16/29** | same as §55 chunk 4; TurnOnWifiAndOpenApp 0.5 |
| **Total** | **73/116 = 62.9%** | strict pass count; mean success rate 74.0/116 (2 partials, 1 nan) |

The §57 projection (95/116) is **retracted**: it assumed the 67 first-sweep passes and all
retest passes would hold when run together on the final build. They did not.

Vs the §55 first sweep (67/116 on the pre-retest build), this build **gained 18 and lost
12**:
- Gained (18): AudioRecorderRecordAudio, ExpenseAddMultipleFromGallery, FilesDeleteFile,
  FilesMoveFile, MarkorChangeNoteContent, MarkorDeleteNewestNote, MarkorTranscribeReceipt,
  RecipeAddMultipleRecipesFromMarkor, RecipeDeleteDuplicateRecipes, RetroSavePlaylist,
  SimpleCalendarAddOneEvent, SimpleCalendarAddOneEventRelativeDay,
  SimpleCalendarAddOneEventTomorrow, SimpleCalendarAddRepeatingEvent,
  SimpleDrawProCreateDrawing, SimpleSmsReplyMostRecent, SportsTrackerActivitiesOnDate,
  TasksDueOnDate.
- Regressed (12): BrowserDraw, BrowserMaze, ClockTimerEntry (hosted unreachable),
  ExpenseDeleteMultiple2, MarkorCreateNoteAndSms (0.5), MarkorMergeNotes,
  NotesTodoItemCount, RecipeAddSingleRecipe, RetroCreatePlaylist (env failure),
  SimpleCalendarFirstEventAfterStartTime, SystemWifiTurnOn, TurnOnWifiAndOpenApp (0.5).
  Of these, 10 are 650 s timeouts / partials; ClockTimerEntry was a decide transport
  failure ("hosted agent is unreachable"); RetroCreatePlaylist was an adb device-offline
  evaluation crash.

Run-to-run variance is large: 10 tasks that passed in one of the §55/§56/§57 retests
failed in this full run (e.g. RecipeAddMultipleRecipes, RecipeAddMultipleRecipesFromImage,
RecipeAddMultipleRecipesFromMarkor2, SaveCopyOfReceiptTaskEval,
SimpleSmsSendReceivedAddress, TasksHighPriorityTasks, TasksIncompleteTasksOnDate,
TasksHighPriorityTasksDueOnDate, SimpleCalendarEventsInTimeRange, SimpleSmsResend), and
the build still times out on ~40 tasks. Many successes land at 660–700 s of wall time
(state done before the 650 s client timeout, agent never reported done): the margin is
thin and per-step overhead decides pass/fail. Commit c4dd03c added a settle+describe
after every hosted action in addition to the next step's describe, which is the main
suspect for the timeout regressions (step throughput roughly halved vs the first sweep).

Honest comparison at this point:
- Hosted on 234da47: **73/116 (62.9%)**
- On-device llm-only sweep 15 (older build): **87/116 (75.0%)**
Not a same-build comparison; hosted is still below the on-device figure by 14 tasks, and
the retest-based gains did not survive a full sweep.

## 59. Throughput fix (9625557), G1 network invalidation, relay tunnel (2026-12-24)

Commit 9625557 removes a redundant end-of-turn `settle(screen, 1500)` in the hosted
loop (it always resolved to one more `describeScreen` on top of the start-of-step read
and the post-action settle).

G1 retest (22 tasks: the 12 regressed in §58 + the 10 retests that failed in the full
sweep): **3/22** — but invalid for the question at hand: 14 of the 19 failures are
network/server-path errors (6 "hosted agent is having trouble" = relay 502 with empty
body -> unknownError; 5 "unreachable right now" = double transport IOException; 3
on-device "could not reach my brain" gateway 502 / end-of-stream). Prod's usage DB
shows 210/210 `ok` decide outcomes in the G1 window — none of those failures reached
the server. Root cause: the host's link to prod has ~12% packet loss and ~340 ms RTT;
the relay opened a fresh TLS connection per request (1.7-3.5 s handshakes) which
stalled/reset often.

Fix (commit 30cdbbf): `scripts/lacia-prod-tunnel-watch.sh` keeps an SSH local forward
127.0.0.1:8088 -> prod 127.0.0.1:8080 alive; the relay learns `LACIA_RELAY_TARGET` +
`LACIA_RELAY_PLAIN` and `lacia-tls-relay-watch.sh` starts the tunnel watcher and routes
through it. Relay /health TTFB dropped from 2-7 s (with timeouts) to 0.44-1.05 s.
G2 = G1's 22-task list re-run on 9625557 with the tunneled relay, launched 2026-12-24
08:54 (result appended when it finishes).

G2 (2026-12-24 09:00-10:24) = **0/22, INVALID**: the host's Wi-Fi link degraded
further (20-30% loss to prod, RTT spikes to 2.4 s); 13 relay 502 (empty body ->
unknownError), 6 app-gateway 502 ("could not reach my brain", local ollama -> cloud),
3 transport timeouts; the SSH tunnel itself logged "server not responding". Logs kept
as `chunkG2-invalid-run1.*`. Added `~/AndroidWorldRuns/run_chunk_when_stable.sh`,
which waits for 12 consecutive relay /health successes under 2.5 s TTFB before
starting a chunk; G2 was relaunched through it at 10:45.

## 60. Peek removal + screen-carry (2026-12-24/25)

- Commit `d875ddd`: removed the automatic question-goal "peek" (read the opened row and
  press Back in the same turn) from both loops. Evidence: in sweep 15 it fired 58 times,
  all in the Joplin "Sidebar" loop (`NotesTodoItemCount`), where the tap opened the
  navigation drawer and our own Back closed it again; its only other trigger pressed Back
  on a "Navigate up" tap. It could not tell a detail page from a drawer/menu.
- Commit `7161732`: hosted loop reuses the settled post-action screen in the next
  iteration instead of describing the screen again (one screen dump per step, matching
  the first sweep's cadence); unchanged turns still read fresh and a repeat-guard Back
  clears the carry.

G2 (2026-12-25 00:03-03:35, build `9625557`+`d875ddd`, tunneled relay via 08:54 fix,
22-task list): **7/22**. Passes: ClockTimerEntry, NotesTodoItemCount, SimpleSmsResend,
SystemWifiTurnOn, TasksHighPriorityTasksDueOnDate, TasksIncompleteTasksOnDate,
TurnOnWifiAndOpenApp. 13 timeouts + 1 partial (MarkorCreateNoteAndSms 0.5) + 1
claimed-wrong.

BUT the G2 logcat shows the step cadence was **~40 s per step** (median 39.8 s across
episodes vs 4.7-10.8 s in R39 and 6.5-7.4 s in F1-F4; the same model, same prompt
tokens ~10.5k/call, all 275 decisions `ok`). 12-15 steps fit in 650 s instead of
60-100, which explains nearly all of G2's timeouts. Tested the tunnel with a 120 KB
POST: ~0.9 s, so the slowness was upstream model latency that night, not the relay.
G2 is therefore a slow-model run; G3 (same 22 tasks, build `7161732`) checks whether
the screen-carry fix flips timeouts at a normal cadence.

### The 40 s/step stall: relay keep-alive framing bug (found 2026-12-25 04:20)

Timing instrumentation (T1/T2, APK with `decide io`/`hosted timing` logs) showed
screen=7-350 ms and frame=300-900 ms per step, but `client.decide` = 25-38 s. A probe
from the host through the same relay took 1.7-4 s (plaintext, sealed, and realistic
79 KB payloads), so the server/model was fast. Raw-socket test against the relay:
a second request reusing a keep-alive TCP connection stalled **33.2 s** and returned
EOF. Cause: the plain-HTTP tunnel path hits prod's 8080 listener, which keeps the
upstream connection alive; the relay's recv-until-EOF loop therefore held the client
socket open after the body was complete, and Android's HttpURLConnection pooled that
socket and sent the next decide on it, where it sat unserved. The old TLS relay never
hit this because prod's TLS front-end closed promptly after `Connection: close`.

Fix (commit `548af1c`): the relay strips client `Connection`/`Keep-Alive` headers,
sends `Connection: close` on the response, stops reading upstream at Content-Length or
the chunked terminator, and closes the client. Verified: reuse EOFs in 0.00 s; T2 step
decide times 5.4 s / 4.8 s / 3.0 s (write 1.2-1.8 s, model status 1.6-3.7 s).

## 61. G3 on the fixed path (2026-12-25 04:42-06:42) — 15/22; full sweep H launched

Build: `7161732` (peek removal `d875ddd` + screen carry) + fixed relay `548af1c`, plus
temporary per-step timing (later cleaned: only one `hosted timing` line kept, commit
`fb93abb`). 22-task list = the 22 failures of the 234da47 full sweep that regressed or
flipped (§58/§60). Step cadence normal: decide median 3.1 s (p95 7.0 s, max 22.6 s),
server status median 2.6 s.

**15 of 22 PASS** (all 22 failed in the 234da47 sweep):
ClockTimerEntry, MarkorCreateNoteAndSms, MarkorMergeNotes, NotesTodoItemCount,
RecipeAddMultipleRecipes, RetroCreatePlaylist, SaveCopyOfReceiptTaskEval,
SimpleCalendarEventsInTimeRange, SimpleCalendarFirstEventAfterStartTime,
SimpleSmsResend, SimpleSmsSendReceivedAddress, SystemWifiTurnOn,
TasksHighPriorityTasksDueOnDate, TasksHighPriorityTasks, TurnOnWifiAndOpenApp.

7 still fail: 4 × 650 s timeout (BrowserDraw, BrowserMaze, ExpenseDeleteMultiple2,
RecipeAddMultipleRecipesFromImage) and 3 claimed-wrong (RecipeAddMultipleRecipesFromMarkor2
added only one of the recipes, RecipeAddSingleRecipe claimed saved but validator says no,
TasksIncompleteTasksOnDate answered "Grocery Shopping" — it passed in G2, so run variance).

Projection: 73 + 15 = **88/116 (75.9%)** on this build, about the on-device sweep-15
baseline (87/116) — but still a projection. The full 116-task sweep on `fb93abb`
(4 fresh-boot chunks H1-H4, relay stability gate, fixed relay) was launched at
06:52 to replace it with a single-build number.

## 62. Full hosted sweep H on fb93abb (2026-12-25 06:47-17:05) — 88/116 (75.9%)

Single-build, single-path sweep: 4 fresh-boot chunks (H1-H4, same 116 split as §55/§58,
seed 30, timeout 650, prod via the fixed tunneled relay, `--provider_mode=official`,
APK = `fb93abb`: 234da47 + settle/peek/screen-carry fixes + relay fix `548af1c`).

| Chunk | Result | vs §58 (234da47) |
|---|---|---|
| H1 | **22/29** | +3 (was 19/29) |
| H2 | **19/29** | +1 (was 18/29) |
| H3 | **25/29** | +5 (was 20/29) |
| H4 | **22/29** | +6 (was 16/29) |
| **Total** | **88/116 = 75.9%** | **+15 vs 73/116; +21 vs first sweep 67/116** |

Valid run: all four chunks exit 0; H1's first boot was wedged and auto-rebooted (boot
gate); no `nan`/exception results; one 0.5 partial (MarkorCreateNoteAndSms). App-level
ANRs mid-run (AudioRecorder in H1, Settings in H4) were logged and handled by the agent.
Step cadence normal throughout: decide median ~3 s, server status median ~2.6 s.

Remaining 28 fails: 14 timeouts (BrowserMultiply, MarkorCreateNoteAndSms 0.5,
MarkorTranscribeVideo, OsmAndMarker, OsmAndTrack, RecipeAddMultipleRecipesFromImage,
RecipeAddMultipleRecipesFromMarkor, RecipeAddMultipleRecipesFromMarkor2,
RecipeDeleteDuplicateRecipes3, RetroPlayingQueue, TasksCompletedTasksForDate,
TasksDueNextWeek, VlcCreatePlaylist, VlcCreateTwoPlaylists), 13 claimed-but-wrong
(CameraTakePhoto, CameraTakeVideo, ExpenseAddMultipleFromMarkor, ExpenseAddSingle,
MarkorAddNoteHeader, RecipeAddMultipleRecipes, RecipeDeleteDuplicateRecipes2,
RetroCreatePlaylist, SimpleCalendarFirstEventAfterStartTime, SimpleSmsResend,
SportsTrackerActivitiesCountForWeek, SystemBluetoothTurnOff, TasksIncompleteTasksOnDate),
1 stall ("could not finish", MarkorDeleteNewestNote). Several claimed-wrong tasks were
passes in earlier retests (run-to-run model variance): RecipeAddMultipleRecipes,
RecipeDeleteDuplicateRecipes2, RetroCreatePlaylist, SimpleCalendarFirstEventAfterStartTime,
SimpleSmsResend, TasksIncompleteTasksOnDate.

Comparison: hosted on the current build **88/116 (75.9%)** vs on-device llm-only
sweep 15 **87/116 (75.0%)** — but sweep 15 is an older build (2026-12-18/19), so this is
not yet a same-build comparison. A same-build llm-only sweep is the next measurement.

## 63. Same-build llm-only sweep L (2026-12-25 17:13 - 2026-12-26 00:20) and parity follow-ups

Same APK (`fb93abb`), same 116 split/seed/timeout, `--provider_mode=llm-only`, local
ollama forwarder 11435 restored after the upgrade (the forwarder script had lived in
/tmp and was wiped; now `~/AndroidWorldRuns/ollama-forward.py`). Also fixed the bench
prefs push: adb >= 35 skips `/dev/stdin` as a special file and exits 0, so the push was a
silent no-op (hosted didn't notice, the device already had identical official prefs).
`lacia_bench.py` (cache copy and `scripts/bench/`) now pushes real files.

| Chunk | llm-only | hosted (H, same APK) |
|---|---|---|
| 1 | **25/29** | 22/29 |
| 2 | **23/29** | 19/29 |
| 3 | **28/29** | 25/29 |
| 4 | **26/29** | 22/29 |
| **Total** | **102/116 = 87.9%** | **88/116 = 75.9%** |

Valid: no exceptions/nan, all chunks exit 0, provider mode asserted llm-only in every
chunk. llm-only fails only 14 tasks (CameraTakePhoto, CameraTakeVideo,
ExpenseAddMultipleFromGallery, ExpenseAddMultipleFromMarkor, OsmAndMarker, OsmAndTrack,
RecipeAddMultipleRecipesFromImage, RecipeAddMultipleRecipesFromMarkor,
RecipeAddMultipleRecipesFromMarkor2, RecipeDeleteDuplicateRecipes3, SimpleSmsResend,
SportsTrackerTotalDistanceForCategoryOverInterval, VlcCreatePlaylist,
VlcCreateTwoPlaylists). Hosted passes only 2 that llm-only fails
(ExpenseAddMultipleFromGallery, SportsTrackerTotalDistanceForCategoryOverInterval) and
fails **16 that llm-only passes**: BrowserMultiply, ExpenseAddSingle, MarkorAddNoteHeader,
MarkorCreateNoteAndSms, MarkorDeleteNewestNote, MarkorTranscribeVideo,
RecipeAddMultipleRecipes, RecipeDeleteDuplicateRecipes2, RetroCreatePlaylist,
RetroPlayingQueue, SimpleCalendarFirstEventAfterStartTime,
SportsTrackerActivitiesCountForWeek, SystemBluetoothTurnOff, TasksCompletedTasksForDate,
TasksDueNextWeek, TasksIncompleteTasksOnDate.

So the same-build gap is real: hosted is 14 tasks behind on-device llm-only. Two parity
differences found in the hosted loop and fixed:

- Commit `853204d`: hosted history appended only "step N: kind ok"; on-device appends the
  full raw action JSON (`step N: {"action":...} -> ok`) and keeps provider results in
  `notes` beyond the 10-line history window. The terse history hid from the model what
  text it had already searched/typed/tapped (Tasks search loops, BrowserMultiply, etc.).
- Commit `ae314a4`: hosted tap->clickAt fallback ran after 900 ms unchanged vs on-device
  1500 ms; a slow save (Pro Expense ~1 s) made the fallback activate SAVE twice, creating
  a duplicate row (ExpenseAddSingle H1: two Therapy Sessions 307.01 rows).

M1 (16-task list of the llm-only-pass / hosted-fail gap) is running on `853204d` (history
fix only; the settle fix is built in `ae314a4` for the follow-up).

## 64. Parity batch 2 (2026-12-26): M1 result, done gate, server verifier gates

M1 (16 hosted-fail/llm-only-pass tasks, build `853204d` = history raw-action fix only,
prod server as of H): **10/16 PASS**. Passes: BrowserMultiply, ExpenseAddSingle,
MarkorCreateNoteAndSms, MarkorTranscribeVideo, RecipeDeleteDuplicateRecipes2,
RetroCreatePlaylist, RetroPlayingQueue, SimpleCalendarFirstEventAfterStartTime,
SportsTrackerActivitiesCountForWeek, TasksIncompleteTasksOnDate. Remaining 6:
MarkorAddNoteHeader (claimed wrong after rename), SystemBluetoothTurnOff (claimed wrong,
"Bluetooth is off" with QS tile proof), TasksDueNextWeek (claimed wrong "I need to
recount"), and 3 timeouts: MarkorDeleteNewestNote, RecipeAddMultipleRecipes,
TasksCompletedTasksForDate.

Further parity changes built while M1 ran:
- `ae314a4`: hosted tap->clickAt fallback settle grace 900 -> 1500 ms (same as on-device).
- `f760dce`: hosted done proof gate ported (proof quote on screen, retry after settle,
  fail-open after 2 refusals, destructive goals skip).
- `d6b543d`: hosted form_fill duplicate-title guard + post-save receipt check ported.
- `4c20b54` (server, deployed to prod 2026-12-26 02:04, backup `server.prev-20261226`):
  DoneVerifier goal gates aligned with on-device (added take/make/snap/post/empty,
  destructive delete/remove/clear goals skip verification), and FormVerifier/DoneVerifier
  calls use temperature 0.0 (think=true for forms) via `ModelClient.completeForVerify`.
  Server tests green (new destructive-skip test).

N1 (all 28 H-sweep failures, build `d6b543d`, new server) launched 2026-12-26 02:06.

N1 result (2026-12-26 02:06-05:37, build `d6b543d` + server `4c20b54`): **14/28** of the
H-sweep failures now pass: BrowserMultiply, CameraTakePhoto, CameraTakeVideo,
ExpenseAddMultipleFromMarkor, ExpenseAddSingle, MarkorCreateNoteAndSms,
MarkorDeleteNewestNote, MarkorTranscribeVideo, RecipeAddMultipleRecipesFromImage,
RetroCreatePlaylist, SimpleCalendarFirstEventAfterStartTime, SimpleSmsResend,
SystemBluetoothTurnOff, TasksCompletedTasksForDate. Remaining 14: MarkorAddNoteHeader
(claimed wrong), OsmAndTrack (claimed wrong: no map data), SportsTrackerActivitiesCountForWeek
(answered 3; correct was 2 — M1 passed it with 2), RecipeDeleteDuplicateRecipes2 (claimed
wrong), 10 timeouts (OsmAndMarker, RecipeAddMultipleRecipes, FromMarkor, FromMarkor2,
DeleteDuplicateRecipes3, RetroPlayingQueue, TasksDueNextWeek, TasksIncompleteTasksOnDate,
VlcCreatePlaylist, VlcCreateTwoPlaylists).

Projection: H 88 + N1 14 = **102/116 (87.9%)**, equal to llm-only's 102/116 (same-task
sets differ: hosted now uniquely passes CameraTakePhoto, CameraTakeVideo,
ExpenseAddMultipleFromMarkor, SimpleSmsResend, ExpenseAddMultipleFromGallery,
SportsTrackerTotalDistanceForCategoryOverInterval, RecipeAddMultipleRecipesFromImage;
llm-only uniquely passes MarkorAddNoteHeader, RecipeAddMultipleRecipes,
RecipeDeleteDuplicateRecipes2, RetroPlayingQueue, SportsTrackerActivitiesCountForWeek,
TasksDueNextWeek, TasksIncompleteTasksOnDate). Full-sweep P1-P4 on `d6b543d` + server
`4c20b54` launched 2026-12-26 05:45 to lock the number.

## 65. Full hosted sweep P on d6b543d + server 4c20b54 (2026-12-26 05:39-13:52) — 97/116 (83.6%)

Single-build sweep, 4 fresh-boot chunks (P1-P4), same 116 split/seed/timeout, fixed
tunneled relay, APK `d6b543d` (history raw action, settle 1500 ms, done proof gate,
form_fill dup guard + receipt), prod server `4c20b54` (verifier gates + temp 0.0).

| Chunk | Result |
|---|---|
| P1 | 23/29 |
| P2 | 24/29 |
| P3 | 25/29 |
| P4 | 25/29 |
| **Total** | **97/116 = 83.6%** (no nan/exceptions/partials) |

vs H (fb93abb, 88/116): **gained 15, lost 6**. Gained: BrowserMultiply,
CameraTakePhoto, ExpenseAddSingle, MarkorCreateNoteAndSms, MarkorDeleteNewestNote,
MarkorTranscribeVideo, RecipeAddMultipleRecipes, RecipeAddMultipleRecipesFromImage,
RecipeDeleteDuplicateRecipes3, RetroCreatePlaylist, SimpleCalendarFirstEventAfterStartTime,
SimpleSmsResend, SportsTrackerActivitiesCountForWeek, SystemBluetoothTurnOff,
TasksIncompleteTasksOnDate. Lost: AudioRecorderRecordAudioWithFileName (claimed saved
without the extension quirk), ExpenseDeleteMultiple2 (timeout), MarkorCreateNoteFromClipboard
(timeout), SimpleCalendarAddOneEventInTwoWeeks / ...Tomorrow (two identical events —
`calendarAdd` duplicate), SimpleCalendarAddRepeatingEvent (timeout).

Same-build comparison: hosted 97/116 (83.6%) vs llm-only 102/116 (87.9%) — hosted is 5
behind. llm-only passes 11 that P fails: AudioRecorderRecordAudioWithFileName,
ExpenseDeleteMultiple2, MarkorAddNoteHeader, MarkorCreateNoteFromClipboard,
RecipeDeleteDuplicateRecipes2, RetroPlayingQueue, SimpleCalendarAddOneEventInTwoWeeks,
SimpleCalendarAddOneEventTomorrow, SimpleCalendarAddRepeatingEvent,
TasksCompletedTasksForDate, TasksDueNextWeek. P passes 6 that llm-only fails:
CameraTakePhoto, ExpenseAddMultipleFromGallery, RecipeAddMultipleRecipesFromImage,
RecipeDeleteDuplicateRecipes3, SimpleSmsResend, SportsTrackerTotalDistanceForCategoryOverInterval.

Bug found in P3: `PhoneUseService.calendarAdd` tapped Save, tapped the disclaimer OK,
then continued and tapped Save again (or fell back to the stale `save` node), creating
two identical events from one calendar_add. Fixed in `b58926c` (re-check Save is on
screen each attempt, 2.5 s waits, stop once the editor closes). Q1 = the 11
llm-only-pass/P-fail tasks retested on `b58926c`, launched 2026-12-26 13:58.

## 66. Q1 on b58926c (2026-12-26 13:56-15:02): 8/11; full sweep S launched

Q1 = the 11 tasks where llm-only passed and the P sweep failed, on the calendarAdd-fix
build `b58926c` + server `4c20b54`: **8/11 PASS** — AudioRecorderRecordAudioWithFileName,
MarkorAddNoteHeader, MarkorCreateNoteFromClipboard, RecipeDeleteDuplicateRecipes2,
RetroPlayingQueue, SimpleCalendarAddOneEventInTwoWeeks, SimpleCalendarAddOneEventTomorrow,
SimpleCalendarAddRepeatingEvent. Remaining 3: ExpenseDeleteMultiple2 (timeout),
TasksCompletedTasksForDate (wrong titles, 662 s), TasksDueNextWeek (timeout).

Projection on `b58926c`: P 97 + 8 = **105/116 (90.5%)** vs llm-only 102/116 (87.9%).
Hosted uniquely passes 6 that llm-only fails (CameraTakePhoto,
ExpenseAddMultipleFromGallery, RecipeAddMultipleRecipesFromImage,
RecipeDeleteDuplicateRecipes3, SimpleSmsResend,
SportsTrackerTotalDistanceForCategoryOverInterval); llm-only uniquely passes 3 that
hosted fails (ExpenseDeleteMultiple2, TasksCompletedTasksForDate, TasksDueNextWeek).
8 failures are shared (CameraTakeVideo, ExpenseAddMultipleFromMarkor, OsmAndMarker,
OsmAndTrack, RecipeAddMultipleRecipesFromMarkor, RecipeAddMultipleRecipesFromMarkor2,
VlcCreatePlaylist, VlcCreateTwoPlaylists).

Full sweep S1-S4 on `b58926c` + server `4c20b54` launched 2026-12-26 15:05.

## 67. Full hosted sweep S on b58926c + server 4c20b54 (2026-12-26 15:03-23:10) — 97/116 (83.6%)

Single-build, single-path sweep (4 fresh-boot chunks, same 116 split/seed/timeout, fixed
tunneled relay, APK `b58926c` = d6b543d + calendarAdd double-save fix, server `4c20b54`).

| Chunk | Result |
|---|---|
| S1 | 23/29 |
| S2 | 24/29 |
| S3 | 26/29 |
| S4 | 24/29 |
| **Total** | **97/116 = 83.6%** (no nan/exceptions/partials) |

Same total as P (97/116) but **14 tasks swapped** (7 gained, 7 lost):
- Gained vs P: AudioRecorderRecordAudioWithFileName, ExpenseDeleteMultiple2,
  MarkorCreateNoteFromClipboard, RecipeDeleteDuplicateRecipes2,
  SimpleCalendarAddOneEventInTwoWeeks, SimpleCalendarAddOneEventTomorrow,
  TasksCompletedTasksForDate.
- Lost vs P: BrowserMultiply, ExpenseDeleteDuplicates, ExpenseDeleteDuplicates2,
  RecipeDeleteDuplicateRecipes3, RetroCreatePlaylist, SystemBluetoothTurnOffVerify,
  SystemBluetoothTurnOn.
Only 5 of Q1's 8 "fixed" tasks held in the full S run; the 105 projection did not hold.

Final same-build comparison:
- Hosted on `b58926c`: **97/116 (83.6%)** — 12 timeouts, 7 claimed-but-wrong.
- On-device llm-only on `fb93abb`: **102/116 (87.9%)** — hosted is 5 behind.
- 8 failures are shared by both (CameraTakeVideo, ExpenseAddMultipleFromMarkor,
  OsmAndMarker, OsmAndTrack, RecipeAddMultipleRecipesFromMarkor,
  RecipeAddMultipleRecipesFromMarkor2, VlcCreatePlaylist, VlcCreateTwoPlaylists).
- Hosted uniquely passes 5 that llm-only fails (CameraTakePhoto,
  ExpenseAddMultipleFromGallery, RecipeAddMultipleRecipesFromImage, SimpleSmsResend,
  SportsTrackerTotalDistanceForCategoryOverInterval).
- llm-only uniquely passes 10 that hosted fails (BrowserMultiply, ExpenseDeleteDuplicates,
  ExpenseDeleteDuplicates2, MarkorAddNoteHeader, RetroCreatePlaylist, RetroPlayingQueue,
  SimpleCalendarAddRepeatingEvent, SystemBluetoothTurnOffVerify, SystemBluetoothTurnOn,
  TasksDueNextWeek).

Run-to-run churn (P vs S: 14 tasks swapped; Q1 vs S: 5 of 8 held) is as large as the
remaining 5-task gap, so single sweeps cannot resolve a difference of this size.
Hosted improved from 67/116 (first sweep) to 97/116 (final build), +30 tasks, but has not
been demonstrated equal-or-better than on-device llm-only (102/116) on a single build.

## 68. Clean hosted sweep U on the current build (2026-12-31) — 86/116 (74.1%)

Single-build, single-path full sweep after the 2026-12-31 cross-benchmark fixes:
`--provider_mode=official`, 4 fresh-boot chunks (29/29/29/29, same lists, seed 30, timeout 650),
APK `~/AndroidWorldRuns/apks/20261231-bdc0e4aa.apk` (SHA-256
`bdc0e4aab7bdf43ca4d2a25c37f3d810c9a15f5f11eeef09e71dd2dafe6fe258`; working tree includes
uncommitted MobileWorld fixes + frame/calendar state fixes).

| Chunk | Result | Run directory |
|---|---|---|
| U1 | 19/29 | `run_20261231T150322154453` |
| U2 | 20/29 | `run_20261231T181248054527` |
| U3 | 26/29 | `run_20261231T212536220335` |
| U4 | 21/29 | `run_20261231T232006068373` |
| **Total** | **86/116 = 74.1%** | |

All four chunks exited 0 and passed the boot/UI gate (U4 passed on attempt 2; U4 also logged
SystemUI ANRs and a `dev.lacia.app` ANR mid-run). No `nan`/exceptions/partials; all 116 rows have
verdicts.

Failures: **30 total — 23 timeout failures, 7 non-timeout failures.** (Four further tasks had a
650 s agent-side timeout outcome but the task validator still scored them successful:
`ExpenseAddSingle`, `RecipeAddMultipleRecipes`, `RecipeAddMultipleRecipesFromMarkor`,
`SystemCopyToClipboard`.) By chunk: U1 19/29 (8 timeout + 2 non-timeout), U2 20/29 (6 + 3),
U3 26/29 (3 + 0), U4 21/29 (6 + 2). Of the 7 non-timeout failures, one was a network/hosted
failure (`SportsTrackerTotalDistanceForCategoryOverInterval`, `Failed to connect to
/10.0.2.2:8081`, hosted agent unreachable) and six were claimed-but-wrong/verifier failures
(`ClockTimerEntry`, `ExpenseAddMultipleFromMarkor`, `MarkorEditNote`,
`RecipeAddMultipleRecipesFromImage`, `RecipeDeleteDuplicateRecipes`,
`SportsTrackerActivitiesOnDate`). ANR windows were logged for `com.android.camera2`,
`net.osmand`, `com.flauschcode.broccoli`, `dev.lacia.app`, `com.android.systemui`.

Why this is lower than S (97/116 on `b58926c`): the current build includes later prompt/primitive
changes, and this host session had substantial emulator/app ANR load across U1/U2/U4 (Camera,
OsmAnd, Broccoli, SystemUI, Lacia app). Failures cluster on the same long-horizon timeout tasks as
before plus additional Clock/Camera/Expense timeouts, so the decline cannot be attributed to one
agent code change from a single sweep. This is an unbiased single clean sweep for the current
build; do not merge it with targeted reruns. The earlier 97/116 (S) and 102/116 (llm-only on
`fb93abb`) remain historical comparisons on older builds.

State/environment fixes applied before this sweep (not agent-score changes):
- `PhoneUseService.screenshotJpeg` now rejects a `frame.png` whose mtime is in the future relative
  to the frozen episode clock; `lacia_bench.prepare_device` removes stale host frames.
- `lacia_bench.prepare_device` disables MobileWorld's Fossify Calendar (`org.fossify.calendar`)
  and enables Simple Calendar Pro, because both carry the label `Calendar` and `open("Calendar")`
  otherwise resolved to the empty Fossify app.

## 69. Targeted rerun of the U-sweep timeouts (2027-01-01)

The 27 tasks that logged a `[lacia] finished: timeout` in sweep U were rerun alone in one hosted
official chunk on the same APK (`bdc0e4aa`), seed 30, timeout 650. V1 aborted before running any
task because the emulator failed the boot/UI stability gate twice (SystemUI ANR loop); its log is
kept under `hosted-sweep-logs/avd-V1.log` and the chunk log. V2 booted on attempt 1 and exited 0
(`run_20270101T030241050514`).

**V2 result: 19/27 passed = 70.4%.** Four of those 19 (`ExpenseAddSingle`,
`RecipeAddMultipleRecipes`, `RecipeAddMultipleRecipesFromMarkor`, `SystemCopyToClipboard`) were
already scored pass in the clean U sweep despite their timeout outcome, so V2 adds **15 new
passes**. The 8 V2 failures:
- timeouts at 650 s: `OsmAndMarker`, `RetroPlayingQueue`, `TasksDueNextWeek`,
  `VlcCreateTwoPlaylists`;
- hosted network/server failures: `ExpenseDeleteMultiple2` (`Failed to connect to
  /10.0.2.2:8081`, hosted agent unreachable) and `OsmAndTrack` (`hosted decide rejected:
  serverError`, hosted agent having trouble);
- claimed-but-wrong: `ExpenseAddMultipleFromGallery`, `RecipeDeleteDuplicateRecipes3`.

Reporting these separately because the rerun set was selected after observing timeouts
(selection-biased):

- clean full sweep U: **86/116 = 74.1%** (unbiased single run);
- post-rerun merged latest-valid view: 86 + 15 = **101/116 = 87.1%** (selection-biased; do not
  quote as the clean score);
- network-adjusted view: of the 15 remaining failures, **3 are verified hosted network/server
  failures unrelated to agent behaviour** (`ExpenseDeleteMultiple2`, `OsmAndTrack`,
  `SportsTrackerTotalDistanceForCategoryOverInterval`); treating those 3 as neutral/pass gives
  **104/116 = 89.7%** (selection-biased merged view + network credit). The other 12 failures show
  no network error in their logs (650 s timeouts or claimed-but-wrong/verifier failures), so they
  are not credited here.
