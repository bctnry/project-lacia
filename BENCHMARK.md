# Phone-Use Agent Benchmarks

A survey of test suites and benchmarks for mobile GUI agents, collected 2026-11-30. AndroidWorld is the reference point throughout: a live Android Virtual Device (AVD — the emulator image), 116 hand-built tasks over 20 open-source apps, task parameters randomized at instantiation, and success checked programmatically against device or app state. Reported state-of-the-art success on AndroidWorld is now above 90%, which is why most entries below exist.

Numbers come from each project's own paper, and they disagree with each other about what counts as a task or an app, so treat every count as approximate.

## Summary table

| Benchmark | Tasks | Apps | Environment | Success signal |
| --- | --- | --- | --- | --- |
| AndroidWorld | 116 | 20 | AVD, open-source apps | Programmatic state check |
| MobileWorld | 201 | 20 | AVD in Docker, self-hosted backends | DB / callback / storage checks |
| AndroidLab | 138 | 9 | AVD, open-source apps | Programmatic + sub-goals |
| MobileAgentBench | 100 | 10 | AVD, open-source apps | Programmatic |
| AndroidReality | 116 (wrapped) | 20 | AVD, AndroidWorld + perturbations | AndroidWorld verifiers |
| SPA-Bench | 340 | 66 | Real apps, English + Chinese | Mixed, partly LLM-judged |
| A3 (Android Agent Arena) | 100–200 | ~20 | Real Google Play apps | Multimodal model as judge |
| MobileBench-OL | 1080 | 80 | Three physical phones, Chinese apps | Auto-eval + reset |
| AndroidDaily | 235 | 48 | Real daily-use apps | Mixed |
| Pro-Bench | 200 | 34 | Real apps | Mixed |
| AndroidLens | 571 | 74 | Real apps, long-horizon | Milestone-based partial credit |
| AnyAppBench | 520 task–app pairs | 52 | Live Android | Fixed task, varying app |
| GMA | — | — | Android | Mixed |
| AppSim-Bench | 557 | 17 simulated | Simulated clones of commercial apps | Programmatic |
| SimuWoB | 120 | 63 simulated | Synthetic apps | Generated validators |
| MobiBench | — | — | Offline, multi-branch | Modular, multi-path |
| Mobile-Bench-v2 | — | — | Offline, multi-path | Multi-path scoring |
| DAC-Bench | 830 episodes | 35 | Android + iOS | Step and branch metrics |
| UniGUI-Bench | 2000+ items | — | Android, iOS, iPadOS, Windows, macOS, Ubuntu | Capability diagnostics |
| LlamaTouch | 496 | 57 | AVD / device | Programmatic |
| Mobster | — | — | Real iPhone | Assertions in test code |

## Closest in shape: live Android emulator with programmatic, reproducible checks

These preserve AndroidWorld's core contract: the agent drives a real Android instance, and a program checks resulting state instead of comparing action traces to a golden path.

- **MobileWorld** (Alibaba Tongyi, ACL 2026) — built explicitly as the harder AndroidWorld successor. 201 tasks over 20 apps. Runs Docker-in-Docker with a rooted AVD and self-hosted backends for Mattermost (Slack stand-in), Mastodon (X stand-in), and Mall4Uni (e-commerce), so state can be verified by direct database query, app callback, or local storage inspection. Averages 27.8 steps per task against AndroidWorld's 14.3, with 62% cross-app tasks. Two task types AndroidWorld lacks: agent–user dialogue, where a simulated user holds information the agent must ask for, and Model Context Protocol (MCP — a standard way to expose external tools to a model) calls interleaved with GUI actions. Repo: `Tongyi-MAI/MobileWorld`.
- **AndroidLab** (Tsinghua) — 138 tasks over 9 apps, deterministic AVD environment, sub-goal success rate for partial credit, and the Android Instruct training set alongside the benchmark. The usual choice when you want evaluation and fine-tuning data from one project.
- **MobileAgentBench** — 100 tasks over 10 apps, deterministic checks, built on the AppAgent framework and open-source apps. Smaller and older, but cheap to run.
- **AndroidReality** — a perturbation wrapper around AndroidWorld that injects realistic state, transition, and action noise (popups, latency, layout drift) while keeping AndroidWorld's tasks and verifiers unchanged. Useful when the question is robustness rather than raw capability.

## Larger or more realistic, with softer evaluation

- **SPA-Bench** — 340 tasks over 66 apps, English and Chinese, real third-party apps, seven metrics. Part of the scoring is LLM-judged because live commercial apps cannot be instrumented.
- **A3 / Android Agent Arena** — roughly 100–200 tasks over about 20 real Google Play apps. Introduces "essential-state" procedural scoring: a multimodal model judges whether the essential states of a task were reached, which yields partial credit on dynamic apps without backend access.
- **MobileBench-OL** (Xiaomi) — 1080 tasks over 80 Chinese apps, run on three physical phones connected to a control platform, with real accounts and real network conditions. Includes reasoning, exploration, and noise-robustness subsets. Reproducing it depends on their hosted devices or on installing the released Android application packages (APK files — the installable app format) yourself.
- **AndroidDaily** — about 235 tasks over 48 daily-use apps.
- **Pro-Bench** — about 200 tasks over 34 apps, aimed at production-style usage.
- **AndroidLens** — 571 tasks over 74 apps, focused on long-horizon tasks with multiple constraints. Scores stable intermediate milestones, so partial progress is visible.
- **AnyAppBench** — holds the user goal fixed and swaps the application: 520 task–application pairs over 52 apps. Measures whether success transfers when the interface changes.
- **GMA** — general mobile assistant benchmark targeting harder real-world scenarios and broader device coverage.

## Different evaluation model: offline, simulated, or diagnostic

- **AppSim-Bench** — 557 tasks across 17 simulated clones of commercial apps (Amazon, Booking, Instagram, Spotify, UberEats, WhatsApp, YouTube, Zoom and others). Gives reproducibility without depending on live commercial apps.
- **SimuWoB** — apps synthesized from task descriptions by a language model; 63 apps, 120 tasks, with generated reward validators.
- **MobiBench** — offline multi-branch evaluation built on AndroidWorld, LlamaTouch, MobileGPT, and Meta-GUI. Supports modular analysis, so you can attribute score changes to planning, grounding, or memory rather than only end-to-end success.
- **Mobile-Bench-v2** — offline, multi-path scoring, plus noisy-app and ambiguous-instruction splits.
- **DAC-Bench** — 830 episodes over 35 apps on both Android and iOS. Task structures are sequential, conjunctive, conditional, and hierarchical, so branching decisions are scored separately from step accuracy.
- **UniGUI-Bench** — capability-diagnostic rather than task-success only. Spans Android, iOS, iPadOS, Windows, macOS, and Ubuntu.
- **LlamaTouch** — 496 tasks over 57 apps. Older but still cited as a baseline.

## iOS

I did not find a direct AndroidWorld-shaped iOS benchmark: a live simulator or device, deterministic state checks, and an open task suite. The closest options are:

- **DAC-Bench** and **UniGUI-Bench** for iOS task coverage (static or mixed evaluation).
- **Mobster** for end-to-end testing of a real iPhone driven by an agent, with assertions checked against the accessibility tree. It is a test runner for your own app rather than a public benchmark of general phone use.

## How to choose

- Same determinism contract as AndroidWorld, harder tasks: **MobileWorld**.
- Benchmark plus training data: **AndroidLab**.
- Real commercial apps: **SPA-Bench**, **A3**, **MobileBench-OL**, **AppSim-Bench**.
- Robustness and failure analysis: **AndroidReality**, **AndroidLens**, **MobiBench**.
- Cross-interface generalization: **AnyAppBench**.
- Very large or Chinese-app coverage: **MobileBench-OL**.

## Caveats

- Task counts are inconsistent across papers. A3 is listed as 100 tasks in one comparison table and 201 in another; the difference is task variants versus distinct task definitions.
- Benchmarks that touch live commercial apps have weaker reproducibility and usually depend on LLM-based judging.
- Emulator-based suites differ from physical devices in rendering latency, touch response, and hardware features.
