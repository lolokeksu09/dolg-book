# CI efficiency: accepted configuration and evidence

## Accepted baseline

**Status: accepted and merged.** As of 2026-11-29, source baseline `8fa62471da182a018329cdc0fe751485d4416540` (PR #56, tested head `076a574e3429de9273961a73338af17dbc7b920f`; matching trees). The following is the current operating contract; historical experiments below are evidence, not pending work.

| Measurement | Result | Evidence |
|---|---:|---|
| Original native smoke job | 20:25 (1225s) | PR #44 historical baseline below |
| Accepted parallel pipeline, first run | 7:43 (463s) | [46248562937](https://github.com/lolokeksu09/dolg-book/actions/runs/46248562937) |
| Accepted parallel pipeline, warm run | 7:12 (432s) | [46250675904](https://github.com/lolokeksu09/dolg-book/actions/runs/46250675904) |

Warm run: 88 fresh instrumented tests; 9 UI probe host tests; 3 freshness guard tests; input helper PASS; all smoke markers; 311 fresh accepted hierarchy dumps; 88 Gradle task-output cache hits (21 app + 31 probe + 36 instrumentation). Active runner seconds: 705; critical path elapsed 432s from first active job start through aggregate. Observed reduction vs historical baseline 64.7%, not a controlled same-revision causal comparison. Runner time and wall time differ; 7:12 is a measured reference, not a guaranteed duration or ceiling on future coverage.

**Preserve:**

- [Native smoke workflow](../.github/workflows/android-native-smoke.yml): default parallel instrumentation and UI on independently pristine emulators, existing fail-closed `emulator` aggregate; retain manual serial/CLI/cache-disabled/fixed-wait/input-batch-disabled controls. No selected failed, skipped or cancelled job can pass the aggregate.
- [Clean AVD action](../.github/actions/clean-avd/action.yml): exact compatible fingerprint, pristine seed saved before app installation, no post-test snapshot saves; clean boot fallback only when snapshot unavailable. Keep SDK compatibility checks.
- Gradle task-output caching for debug CI, never cached or skipped instrumentation verdicts; [fresh execution guard](../scripts/verify-ci-instrumentation.py) requires positive matching start/finish counts and actual connected test execution.
- Persistent authenticated [UI probe](../scripts/ci-ui-probe-client.py), unique active-root scope, at most three fresh requests on missing active root; reject invalid XML, ambiguous roots and transport errors. Preserve [bounded waits](../scripts/ci-ui-wait.sh), [isolated input batching](../scripts/ci-ui-input.sh), all financial/persistence assertions, captures, benchmark evidence and phase measurements. Signed/local/staging paths retain their existing contract.
- Any proposed optimization must preserve coverage and demonstrate a benefit with comparable cold/warm runs, matching source/configuration where practical, full gate results, critical path and runner seconds. Avoid repeated tests on unchanged inputs solely to collect a green badge; do not skip applicable checks. Stop CI-only optimization unless a real regression, material bottleneck or explicit owner request justifies it.

**Rejected experiment:** [PR #57](https://github.com/lolokeksu09/dolg-book/pull/57), head `12b6b2e546a87c9b742670464f174c2b75a8fa7f`, closed without merge. Direct cold boot first [run](https://github.com/lolokeksu09/dolg-book/actions/runs/46252823727) passed in 577s (9:37); [warm control](https://github.com/lolokeksu09/dolg-book/actions/runs/46254484196) passed 88 instrumented tests but UI failed after 47 accepted requests (`Cannot find UI target after scrolling: Крупный текст`). No complete warm timing or demonstrated benefit; causal link to cold boot not established. Snapshot-based main remains accepted.

---

Baseline: PR #44, head `372861c015bf7fe2e1aa515dde67224b8c302329` (all required PR workflows passed). Job durations from GitHub Actions API (start to completion, excluding queue):

| Job | Run | Seconds |
|---|---:|---:|
| Native smoke emulator | 46171229041 | 1225 |
| Licensed staging integration | 46171228981 | 503 |
| Rust JNI preview | 46171228976 | 368 |
| Public licensed candidate (unsigned PR) | 46171228974 | 186 |
| Android APK | 46171228985 | 137 |
| Kotlin contract | 46171228993 | 136 |
| JNI host / Rust contract | 46171228993 | 25 / 12 |

The native emulator action itself took 1209 seconds, including the test script; this is not boot time. SDK provisioning was 3–5 seconds in ordinary Android jobs; Android Rust ABI compilation took 11 seconds on the JNI preview job. Gradle setup caching already exists; independent jobs already run in parallel. Do not equate adding caches with acceleration.

## Pilot scope

- Use one shared API 35 x86_64 Pixel 6 clean-snapshot action for native smoke, Rust JNI runtime and licensed staging. Cache only the AVD before app installation; no adb keys, APKs, test data or TLS state in this cache. Fingerprint installed SDK emulator/image revisions and hosted runner image; no broad restore keys. Snapshot generation is optional; missing snapshot uses a cold boot. Required test command and failure behavior remain unchanged. No post-test snapshot save.
- Allow Gradle dependency-cache writes within ordinary PR scope, including native smoke, JNI preview, Android APK and Kotlin contract. Staging and signed candidate caching rules unchanged. No shared signing material or signed artifacts.
- Keep all required job names, scripts and variant boundaries. Do not merge while the current signed candidate is being verified. The current release SHA and release profile are unchanged.
- SDK bulk caching and Cargo target caching are deferred pending measured benefit; dependency/target cache transfer can cost more than the observed short install/build. Cross-workflow APK reuse is deferred because debug, native preview, staging and owner-signed releases have different variants, and changing the independent required workflows' dependency graph needs separate exact-SHA artifact provenance and regression verification.

## Acceptance and rollout

1. Run PR cold path, verify all affected workflows, clean package precondition, snapshot seed and artifact outputs. Record native test duration separately from runner preparation. Validate actual snapshot availability or the explicit cold fallback.
2. Rerun the same PR revision to measure cache hit and compare the same jobs and assertions. GitHub cache scope permits same-PR reuse; cross-PR benefits require a trusted default-branch seed and matching environment. Record cache transfer cost, hit/miss and durations. Revert if slower or unstable.
3. No skipped required tests, no changes to signing, license, JSON, SQLite or production. Do not treat cached state as test evidence. Record exact SHA, workflow run IDs and cold/warm results before merge.
4. Only after pilot success, evaluate further duplicate build removal and shared adoption in other Ventry Android repositories.

Reference: https://github.com/ReactiveCircus/android-emulator-runner#usage

## Verified pilot results (PR #45)

Exact PR head `b0ff561d30fab1ba6c126579e6a887748dd14cf6`, merged as `95ddac79ef4fe4b099da1cffaf3996d17cf2a825`. Five applicable workflows and seven required jobs succeeded (owner-only staging APK skipped as designed). Candidate workflow did not apply to the CI-only diff.

| Job | Baseline seconds | Pilot attempt 1 | Pilot attempt 2 (AVD hit) | Run |
|---|---:|---:|---:|---:|
| Native smoke | 1225 | 1071 | 1157 | 46175069955 |
| Rust JNI preview | 368 | 418 | 278 | 46175069944 |
| Licensed staging | 503 | 487 | 387 | 46175069949 |

All three attempt-2 logs confirmed the exact AVD cache key restored and default_boot snapshot loaded (1361/1758/1731 ms respectively). All affected tests passed. This is snapshot load time, not total emulator preparation time. Summed job duration fell from 2096 s to 1822 s (13.1%); jobs run independently, so this is not pipeline wall time. One warm sample per job is not enough for a statistically stable estimate.

## Follow-up: trusted default-branch cache and smoke hot path

- Seed pristine AVD caches from main for the existing Ubuntu 24.04 and ubuntu-latest runner variants, on relevant merges and twice weekly (plus manual dispatch). PR validation seeds only the PR cache namespace. No app, credentials or build artifact in the seed; reuse requires the exact runner/emulator/system-image fingerprint. Runner changes may still cause cache misses; retain cold fallback.
- Native smoke: connectedDebugAndroidTest already assembles and installs both debug APKs. Remove only the preceding duplicate standalone assemble/install. Retain all instrumentation tests, Maven 429 retry policy, benchmark log extraction, post-instrumentation reinstall, signed-APK path and all UI assertions. Validate APK presence after Gradle. Signed candidate and staging workflows remain separate.
- Consolidate UI hierarchy retrieval into one adb shell invocation; delete previous test-only hierarchy before dumping and require the complete XML closing element. Record instrumentation wall time, total UI phase, dump count and cumulative dump time. No sleeps, scroll attempts, business scenarios or assertions removed. Repeated warm-run log on #45: 88 instrumentation tests, roughly 4m14s from first Gradle build to end of instrumentation, then roughly 13m15s of UI work.
- Verify cold/warm seed runs on both runner types, then a different PR restoring a matching default-branch cache. For smoke, compare same workload and confirm all instrumentation tests, onboarding/analytics completion markers, screenshots and unchanged variant checks. Do not claim cross-PR cache hits or further speedup until observed. Rollback by reverting the CI-only patch; no release version change.

## Persistent UI Automator experiment

PR #47 first Native Smoke: 1238s, instrumentation 248s (88 tests), UI 833s, 312 fresh hierarchy dumps totaling 678707ms (81.5% of the UI phase). This is the measured bottleneck, not Android boot.

The separate, debug-only test project `tools/ci-ui-probe` keeps an AndroidX UI Automator 2.3.0 session alive. It does not enter the product Gradle settings, APK, or release profile. The pilot transports only fresh hierarchy XML through a random authenticated local ADB-forwarded socket and checks exactly one active package/class root; missing/ambiguous roots fail, rather than broadening selector scope. UI actions, sleeps, test assertions, screenshots and normal signed smoke path remain intact. The original CLI smoke remains a separate baseline on the same revision. The pilot has no automatic fallback: a probe failure fails its job.

Acceptance: validate both build paths, all 88 app instrumentation tests, native analytics/onboarding completion, pilot completion and positive dump count, exact-SHA evidence, screenshots and negative transport/root tests. Compare total job duration including helper build/install/start and the per-dump/total UI timings on comparable cold/warm runs. AndroidX may still wait for idle and its hierarchy format may differ: no adoption or claim of speedup before real CI confirms compatibility and benefit. No new release or signing change.

API: https://developer.android.com/reference/androidx/test/uiautomator/UiDevice

## API backend promotion

Two independent paired runs demonstrated benefit. First pair (PR #48, `b2812bd`): ordinary job 1076s, API job 598s including helper build; UI 751/226s, XML 621339/88370ms, 309/309 dumps. Second pair (`d7ac865`, synchronized with JNI/analytics #46/#49): runs [CLI](https://github.com/lolokeksu09/dolg-book/actions/runs/46187790719) and [API](https://github.com/lolokeksu09/dolg-book/actions/runs/46187790682), 88/88 app tests, UI 782/238s, XML 644379/95104ms, 309/310 fresh dumps (bounded polling difference), smoke command 976/404s. Both PRs merged, main `2767f4c`.

Promotion preserves the Native Android emulator smoke workflow and required `emulator` job. Default PR and manual backend is API, manual `backend=cli` is the diagnostic/rollback option. Helper inputs trigger Native Smoke; Python negative tests and helper build run before API use. Pilot workflow becomes manual-only, not a second automatic emulator job. Signed candidate script defaults remain unchanged; no automatic API-to-CLI fallback on failure. Existing screenshots retained, helper instrumentation evidence added.

Default-branch seed also triggers on Native Smoke workflow changes so the first promotion merge can populate caches on main even if earlier merge events did not start a seed. Verify actual main seed, then a different PR with matching fingerprint before claiming cross-PR cache reuse. Verify promotion on its own PR revision: helper negative tests, 88 app tests, analytics/onboarding and API markers, request counts and artifacts. No release version or production changes.

## Adaptive UI waits (next pilot)

PR #50 `4de49d2` merged as `53a5ddc`. [Native Smoke](https://github.com/lolokeksu09/dolg-book/actions/runs/46193366142) passed in 639s, 88 app tests, UI 262s, 317 dumps (99926ms), instrumentation 221s, helper build 54s. Three jobs succeeded. AVD cache hit, but the source scope has not been independently established.

The smoke script contains 177 literal sleep statements (82.2s when counted once; loop executions vary). Replace only 27 specifically selected positive-transition delays with fresh bounded hierarchy polling; keep original positive assertions, negative-state delays, all actions and screenshots. Legacy CLI and signed path retain fixed delays. Fail on transport error, never accept stale XML. Manual `backend=api-fixed` provides a same-revision comparison; `backend=cli` remains diagnostic. Record wait count, retries and cumulative time plus existing smoke metrics. Unit-check ready, delayed, missing and transport-error cases; actual emulator gate remains mandatory. Compare the same revision and runner/cache condition before claiming further speed improvement. No production changes.

### Verified adaptive waits

PR #52 merged as `da3f3f38` after exact-head Native Smoke [46225475764](https://github.com/lolokeksu09/dolg-book/actions/runs/46225475764): 528s, 88 tests, UI 230s, 312 dumps, 27 adaptive waits and one retry. One-off paired #53 [46233303973](https://github.com/lolokeksu09/dolg-book/actions/runs/46233303973) on `728f0eb`: adaptive 667s total / 249s UI / 313 dumps, fixed 608s total / 260s UI / 316 dumps; both passed all 88 app tests, identical AVD key. First fixed attempt failed ClientsComposeTest with ComposeTimeoutException before smoke; explicit retry passed. UI improved 11s (4.2%), not total CI in this pair. Keep bounded state waits for reliability. #53 closed without merge.

## Gradle task-output cache pilot

On #52 job 141229442964 Gradle executed all 57 probe tasks (build 33s) and all 67 app tasks (connected test invocation 146s). Dependency restoration alone does not enable task-output caching. Enable Gradle's built-in `--build-cache` only in Native Smoke's isolated debug build and probe. Existing setup-gradle v4 already persists Gradle User Home task-output cache; no additional archive/cache action or global project setting. Keep `--no-daemon`, Gradle 8.11.1, variants, dependency versions, actual connected test invocation and release/staging workflows unchanged. No configuration-cache, signing data or cached test verdicts.

Manual `gradle_cache=disabled` disables task-output cache for comparison while retaining dependency cache. Fresh successful invocation log must contain the executed connected task and matching positive start/finish counts, never FROM-CACHE or UP-TO-DATE for the connected task. Run guard self-tests and preserve instrumentation logs and result XML. Record probe build time, compilation cache-hit counts, test count, instrumentation phase and total duration. First run seeds task outputs; repeat on the exact PR head with compatible runner/cache, then validate actual FROM-CACHE and fresh 88 tests. Compare before adoption. Cross-PR trusted main cache source remains an independent verification; no guaranteed speedup.

References: https://docs.gradle.org/current/userguide/build_cache.html ; https://github.com/gradle/actions/blob/v4/docs/setup-gradle.md

### Probe failure investigation and bounded recovery

PR #54 first and second runs (46235653661) both passed 88/88 app tests and fresh execution guard. Probe task-output hits 6/31, app hits 6/36, probe build 37/12s, connected invocation 174/145s. Both UI phases failed at the same client boundary: the active root sampled after a multi-window dump had zero matching roots in that dump (135/141 requests). The exact cause (window transition or omitted window) is not established by these logs; Gradle caching itself does not establish causation. No complete speedup result yet.

Retry only a zero-match root with at most three new authenticated dump requests, 150ms between attempts. Every accepted snapshot still contains exactly one matching root and all original UI assertions execute. Ambiguous roots, malformed XML and transport failures fail immediately; persistent missing roots fail after the bound. Log package/class metadata, attempt count and failing dump call-site, never text or token. New host regression cases cover recovery, exhaustion, ambiguous/malformed/transport failures. Confirm on full emulator gate and record actual missing-root recovery and timing. No production, cache policy or test coverage changes.

### Gradle cache pilot acceptance

PR #54 merged as `ea26b2a7`. Exact head `e09dadf` [Native Smoke 46239592009](https://github.com/lolokeksu09/dolg-book/actions/runs/46239592009) passed in 578s; 31/57 probe tasks, 36/67 app tasks from cache, 88 fresh app tests, 6 probe host tests, 3 freshness guard tests, 312 hierarchy requests. Actual missing-root retry was not needed in this successful run; host tests verified recovery and exhaustion. Cache reuse confirmed; total CI acceleration not established.

## Parallel native smoke pilot

Run instrumentation and the existing full UI scenario concurrently on two independently pristine hosted emulators. Instrumentation still runs the original connectedDebugAndroidTest task with its fresh execution guard, preserves benchmark evidence and fails on any test failure. UI builds the same debug variant at the same checked-out revision before emulator startup, installs it on a clean emulator, and runs unchanged onboarding, ledger, analytics, crash and tablet checks. Split modes are debug GitHub CI only and reject preinstalled Raschet packages or signed APKs. The default script still runs both phases sequentially; manual workflow layout=serial retains original combined path for comparison.

Keep the existing required emulator check as a fail-closed aggregator: both selected parallel jobs must succeed, or the serial job must succeed in manual serial mode; skipped/cancelled/failed selected jobs cannot pass. All existing host tests and captures remain; benchmark and instrumentation XML uploaded in the instrumentation lane. No release/staging changes, no device state sharing, no cached test verdicts.

This experiment duplicates debug compilation (not necessarily byte-identical APKs across runners because of debug signing); Gradle task-output caching reduces repeated work. Do not claim artifact reuse. Compare exact revision and matching runner/cache conditions: actual wall time from earliest job start to aggregate completion, both lane durations, total runner seconds, all 88 tests and all UI markers. Additional runner minutes and fresh independent state are tradeoffs. If wall time does not improve materially or stability worsens, revert or select serial mode. No guaranteed 5–7 minute outcome.

### Parallel pilot: observed failure and targeted repair

First #55 run 46241430531 at `ea1ce648` succeeded (561s elapsed from first active job start through aggregate, 940 runner seconds); 88 fresh app tests, complete UI scenario, real zero-match recovery. Warm run 46242844205: app build 86→19s, probe build 41→14s, instrumentation 271→96s, 88 tests, instrumentation job 382→200s. UI failed after 63 successful dumps. Downloaded failure artifact 15302716516, `build/ui-probe-instrumentation.txt`: `java.lang.AssertionError: No active accessibility root` at HierarchyProbeTest.java:64. This killed the server before a response header could be returned. Root cause of transport symptom is confirmed; underlying Android transient null-root condition is not established beyond that observation.

Replace only the fatal null-root assertion with an authenticated, explicit `NO_ACTIVE_ROOT` response. Do not increment successful dump count for it. Client recognizes exactly this status and uses the existing maximum of three fresh requests, never accepting missing/ambiguous roots, corrupted status/XML or transport errors. Tests cover recovery, retry exhaustion and invalid status. No broad retry or skipped scenario. Verify actual CI on changed revision; no complete warm speedup claimed yet.

### Parallel pilot acceptance and remaining bottlenecks

PR #55 merged as `a6f30b75`. Run [46245554101](https://github.com/lolokeksu09/dolg-book/actions/runs/46245554101), exact head `70f252b`: total wall 444s, instrumentation 232s, UI 437s, aggregator 4s, active runner sum 673s. 88 fresh tests; 9 probe tests; all UI assertions. 311 accepted snapshots, 312 server dumps; one zero-match root recovery. Null-root regression tests pass, actual null-root status not observed in the successful device run. APK build 14s, probe 12s, UI scenario 262s including 118676ms hierarchy capture. Compared with original 1225s measurement, 63.8% less elapsed, not a controlled same-revision comparison. Compared with #54 serial 578s, 23.2% less elapsed, 16.4% more active runner seconds. SDK fingerprint provisioning downloaded emulator and system image in about 45s; AVD archive 1616145022 bytes restored in about 28s. The upstream action also installs SDK unconditionally. Do not remove SDK provisioning or reuse an incompatible snapshot without a separate controlled pilot.

### UI phase profiling and input batching pilot

Log elapsed milliseconds, accepted hierarchy count and hierarchy milliseconds per existing scenario section. Batch only consecutive synthetic ASCII form tap/type/back, select-all/type/back and search type/back commands in the isolated parallel debug API UI lane, retaining the exact remote input operations in order with shell AND chaining. No input actions, UI checks, sleeps, test assertions, screenshots or app state checks removed. Legacy serial, CLI and signed path keep individual calls. Manual `ui_batch=disabled` permits comparison. Test helper argument validation, exact batched sequence, failure propagation and legacy paths before emulator. Compare stage totals, complete UI scenario, runner duration and actual fresh-test count against baseline; no unmeasured speedup claim.
