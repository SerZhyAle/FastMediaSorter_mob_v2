<sub class="doc-stamp">26.12.12 19:00</sub>

# Build & Test Fast Path

This playbook defines the cheapest safe validation path for common change types in `app_v2/` and `wear/`.

Goal: reduce local feedback time without lowering confidence or skipping quality gates.

## Core rule

Pick the cheapest proof that matches the risk of the change.

- Do not default to full APK builds for every edit.
- Do not default to `clean`.
- Do not default to the full unit suite when one targeted test proves the change.
- Escalate only when the previous proof level is not sufficient for the changed surface.

## Between releases: the 5 s line (S4488)

Owner order 2026-10-29, canon `rules/TESTING_AND_QA.md` section 2: the full build and every check over 5 seconds run only before or during a release, or when the owner names the run. Between releases a ticket is checked by inspection, the fast tier and a direct call of what changed, and reported as "not built, not tested until the release".

- **Fast tier** - a check whose median is 5 s or less over at least 5 executed runs. **Release tier** - everything else, and any check with no recorded time until a release run measures it. The class of each check is `scripts/quality/gate-tiers.json`, generated from the gate journal (`temp/metrics/gate-executions.jsonl`, executed runs of the last 30 days, median of `elapsedMs`) by `scripts/quality/generate-gate-tiers.ps1`; re-run it at each release. The journal time includes a wait for a build lock, which only ever moves a check towards release.
- **Which tier a run is in**, most specific first: the caller's `-Tier Fast|Release` (`post-change.ps1`, `assert-fast-gates.ps1`); `FMS_TIER`; an agent shell (`CLAUDECODE=1`) is Fast; anything else - the owner's shell, GitHub CI - is Release, as every runner behaved before. A release script exports `FMS_TIER=Release` itself.
- **The fast command**: `.\a.ps1 ff -Files "<changed paths>"` (`scripts/quality/run-fast-tier.ps1`) - `post-change.ps1 -Tier Fast -GatesOnly -ScopeToFile`: every fast check that applies to the set, nothing written. The closure that writes the dev-log row is `post-change.ps1`, which is the fast tier by default in an agent shell. Its verdict names the release-tier checks it left for the release.
- **`a.ps1` and release-tier targets**: in an agent shell a build, compile, test or lint target is refused with exit 6 unless `FMS_TIER=Release` is set; the owner's shell and CI are never refused.
- **The release run** (nothing that ran before is gone): `/spec-prerelease` step 0.4 runs `scripts/quality/assert-release-scope-gates.ps1`, which exports `FMS_TIER=Release` and now includes `assert-release-tier-closure.ps1` - `post-change.ps1 -Tier Release -GatesOnly` over every file changed since the last `v*` tag; the builds (`a.ps1 nd`, `r`), `fu`, `fl`, `fll` and the device targets are named in `/spec-prerelease` and `/skill-release`. GitHub CI runs the whole of it on the push to `main` (`docs/BUILD_VS_RELEASE.md`).

Measured 2026-10-29 on this host:

| Check | Seconds | Tier | How measured |
| --- | ---: | --- | --- |
| `a.ps1 ff` over one Markdown file | 4.8-5.0 | fast | `Measure-Command`, four consecutive runs (4.97, 4.93, 4.79, 4.98 s), exit 0 |
| `a.ps1 ff` over two PowerShell files | 12.8-13.2 | over the line | `Measure-Command`, two runs: the gates that apply to a script set start in two waves, so their times add up |
| `a.ps1 ss` | 0.82 | fast | `Measure-Command`, one run |
| `detekt-preflight` (closure step) | 3.15 | fast | gate-journal median |
| `neuroslop-gate` (closure step) | 5.89 | release | gate-journal median, last 30 days |
| `catalog-sync` (closure step) | 14.41 | release | gate-journal median |
| `script-suite-regression` (closure step) | 22.49 | release | gate-journal median |
| `a.ps1 fk` / `dq` / `fc` | 14.1 / 18.4 / 18.6 | release | this file, table below |
| every `assert-fast-gates.ps1` member over 5 s, and the batch as a whole | 78 | release | gate-journal median |

The full per-check list (89 closure steps, 109 batch members, the `a.ps1` targets) is `scripts/quality/gate-tiers.json`; the rows above are the ones a ticket meets most.
## Foreground or background: the 120 s threshold (S1338)

Backgrounding is not free. The harness re-invokes the agent when a background job finishes, so
every backgrounded command costs one extra turn - and the agent that cannot wait quietly ends up
hand-polling with `cat` and `sleep`, which is where roughly 1,297 polling turns and 81 minutes of
literal `sleep` went in one month. Backgrounding a 15 s check is strictly worse than waiting for it.

**The threshold is 120 s** - the Bash tool's foreground timeout, so it is a real boundary rather
than a round number. Above it a command must be backgrounded, because a foreground call would be
force-migrated to the background anyway and lose its clean output capture. Below it backgrounding
is forbidden: wait for the command and read its verdict in the same turn.

**The forbidden half is enforced (2026-08-08, CLAUDE.md Rule 26).** It had been prose since S1338,
and prose is the 1-8% tier - the same reason the small-task rung nudge became a hook. The global
`PreToolUse` guard `~/.claude/hooks/guard-fire-and-forget.ps1` blocks a `run_in_background` call
whose command is a gate, a closure facade or a catalog mutator, and waves through everything else,
including a long job chained with a gate on the same line. It is deny-list by literal command shape
rather than by heuristic, because a guard that over-blocks gets switched off and then nothing is
enforced. Canon home: `rules/AI_USAGE.md` section 1; smoke-tested from both sides in the canon's
`hooks/tests/smoke-hooks.ps1`.

Measured on this host, 2026-08-01, warm daemon, configuration cache reused:

| Target | Wall clock | Verdict |
| --- | ---: | --- |
| `a.ps1 fg` (fast static gates, concurrent since S2451) | 79 s | foreground |
<!-- S2612 moved this measurement out of CLAUDE.md Rule 6, which was at its always-loaded ceiling.
     `fg` is the one target that ever crossed the 120 s threshold: 45 gates running one at a time
     reached 142.8 s and were preempted into the background twice, delivering the verdict the way
     Rule 26 forbids. S2451 made the children concurrent - 117 s -> 32 s, same gates, same verdicts -
     so the margin is real again, but it is now bounded by the slowest single gate rather than by
     the batch's size. The `assert-detekt.ps1 -Module app_v2` row below was re-measured on
     2026-10-18: median 47.2 s over 6 journalled runs (it read 20.3 s before) - still far under
     the 120 s threshold, so the verdict is unchanged. -->

| `assert-detekt.ps1 -Module app_v2` | 47.2 s | foreground |
| `detekt-scoped.ps1 -ChangedFiles <1 file>` | 2.1 s | foreground |
| `detekt-scoped.ps1 -ChangedFiles <2 files>` | 3.3 s | foreground |
| `detekt-preflight` step inside `post-change.ps1` | 3.1 s | foreground |
| `assert-doc-icons-sync.ps1 -Gate` | 0.36 s | foreground |
| `a.ps1 fk` | 14.1 s | foreground |
| `a.ps1 fc` | 18.6 s | foreground |
| `a.ps1 dq` | 18.4 s | foreground |
| `a.ps1 faw` (S2355, compile wear instrumented set) | ~15 s | foreground |
| `a.ps1 d` / `dav` / `r` / `fu` | not measured | background |
| `a.ps1 fl` (S3155, Android lint on app_v2) | ~4 min on the CI runner; 11-12 min locally after a lint config change (cold cache). Ticket-end only - never per fixed finding | background |
| `a.ps1 flw` (S3155, Android lint on wear) | not measured locally | background |
| `a.ps1 fll` (S3897, Android lint on app_v2 legacy, NewApi against minSdk 23) | 10-12 min locally (10m 28s and 12m 29s measured 2026-09-29). Ticket-end only, when the change calls platform API | background |
| `a.ps1 fam` (S2306, migration tests ON a device) | not measured | background |
| `a.ps1 fwm` (S2355, wear migration tests ON a device) | not measured | background |

**Every row above is the run alone, on an empty queue** (S2606), and it stays that way (S2612). A `Build.*` domain is exclusive, so a target's wall clock is what it costs once it already holds the domain; the wait in front of it is in no number here and can dwarf them. Measured 2026-09-06 over 1327 fast checks, a short-mode run's queue wait was p50 1 s but **p90 58 s** - four times the 14.1 s the `fk` row records - with a worst case of 2996 s, and 155 of 975 short runs spent longer queueing than working (34 112 s against 4213 s).

**The classification is not adjusted for contention, because contention is not a property of a target** - the same `fk` is 14 s alone and 14 s behind a 40-minute suite, and folding a queue into the row would make the number unreadable as either. The queue is handled where it happens instead. Since S2612 a **short-class** check that finds its build domain busy takes its place in the queue, prints who is in front and the `wait-for-lock-turn.ps1` command that resumes it, and **exits 4** - the same answer `enter-code-lock.ps1` already gives for a busy code domain, closing the asymmetry that hid this: a busy code domain sent the agent to wait in the background while a busy build domain made `Enter-BuildLockOrExit` block in-process, so a foreground call simply sat there until the 120 s timeout killed it with no verdict at all. The wait budget is **60 s**, below the 88-105 s a short target can actually survive once its own 14-32 s of work is counted. It cost about twelve runs per three days a background-wait turn and stopped roughly eighty-two from returning nothing: 94 of 975 short runs waited past 60 s, 82 past 90 s, 66 past 120 s.

Long-class targets still block - they are backgrounded anyway, so they have no window to lose. To block through on a short one, pass `-BlockThrough` or set `FMS_LOCK_BLOCK=1`; the unattended queue runner is **not** an exception, since its `claude -p` children run checks through the same 120 s tool. `post-change.ps1` reports a queued gate as its exit 2 "could not verify", never as exit 1.

Read the queue before blaming a slow target - `lock-status.ps1 -Name Build.Phone -Queue` for the present second, `measure-build-lock-wait.ps1` for the history, which since S2612 buckets short-class waits by threshold, marks the operative budget and counts refusals separately. Since S2580 the holder's reason names its mode and hold class, so a wait is legible rather than anonymous.

`fam` is the only target here that needs a connected device, and it is the only one that executes a Room
migration anywhere outside a user's phone. `fa` compiles the same source set and runs nothing, so a green
`fa` is not evidence about an upgrade - see `docs/DEV_OPS.md` "Database upgrade proof".

Both device targets take `-DeviceId <serial>` (S2363), defaulting to `ANDROID_SERIAL`. Several devices
attached and none named is a refusal listing them, not a run on each - a green line naming no device is
what this ticket was opened over.

### Verdict or work (S2400)

The threshold above says *when* a call may go to the background. It does not say what to do with a call
that is short on its own, forbidden to background, and repeated until it is long - which is how the
release of 2.60.9021.951 waited on 187 consecutive `archive.ps1` runs whose only reader was the final
report. Classify a call by the nature of its result, not by its name:

- **Verdict**: its exit code branches the next action in the same turn - a gate, the closure facade, a
  status mutator, `release-queue.ps1 -Ship` (its output names the tickets left unshipped). Always
  foreground, and Rule 26's guard keeps it there.
- **Work**: its result is read only later - by a report, by a step minutes away, by nobody. For work,
  look for **one process instead of a loop first**, and only then for the background: a loop of N short
  mutators pays N interpreter starts (0.27 s each, measured 2026-09-02) plus N full journal rewrites,
  and a single batched call usually lands far below the threshold, which ends the question.

The three calls the ticket measured, and where each landed:

- `archive.ps1` takes a list of ids and archives it in one process under one catalog lock, with one
  archive-journal write and one release-queue reconcile; release step 12c calls it once.
- `catalog_sync.ps1` inside `post-change.ps1` stays after the gates. Since S1338 it already skips itself
  when no source is newer than the index, so the 14 s it costs on a Kotlin closure is a real rebuild; it
  sits after the gates because 430 failed closures once paid for an index nothing used, and running it
  beside them would bring that back.
- `release-queue.ps1 -Ship` is a verdict (see above) and stays foreground.

**Round trips, not scripts, are what a skill waits on.** Measured 2026-09-02 on the live tree, the calls a
ticket-bound skill makes while a spec is drafted, researched and documented are all short: `select.ps1`
0.1 s, `ticket-lease.ps1` 0.1 s, every `document_registry` verb 0.0-0.2 s, `drift-check.ps1` 1.8 s,
`spec-next-preflight.ps1` 3.8 s, `catalog_sync.ps1` 0.4 s when the index is fresh. What each one costs is
the model turn that follows it, and a background task does not remove that turn - it moves it to the
completion notice. So a preamble of four to six such calls is one process, not six background tasks:
`scripts/spec_catalog/spec-preamble.ps1 -Id FMSAND-#### -Reason "<skill>" -ProductArea <a> -Trigger <t>`
resolves the record, claims the lease, runs the drift check where the resume path needs it and answers
both registry facets in one call, printing one block. The same rule sends research that needs no
answer yet to a background subagent (`/spec` step 2, `/research` step 4) rather than to a longer wait.

**A job longer than the session** has a third mode. The harness's background task dies with the session
that started it, so a full Maestro sweep (about 30 minutes) cannot live there. Start it through
`scripts/utils/start-detached.ps1 -Command <repository script path, or an exe name on PATH> -Arguments '<raw args>' -Ticket FMSAND-#### -Label <slug>`:
a hidden, parent-independent process, stdout streaming into
`temp/<Ticket|scratch>/detached-<label>-<stamp>.log`, stderr appended when it ends, and `<same>.done`
holding `exit <code>`. `-Status <log>` prints `running` or `exit <code>`. It takes no build or code lock
by itself; the caller acquires whatever the command needs. It is not for anything that fits the session -
that keeps the harness's own completion notification.

The script-suite runner splits across the threshold, which is why it has two call sites rather than one (S2122, measured 2026-08-27, 39 suites in the tree):

| Run of `scripts/quality/run-script-suites.ps1` | Wall clock | Verdict |
| --- | ---: | --- |
| `a.ps1 fs` - full sweep, every suite, 39 of 39 green | 215.4 s | **background** |
| `script-suite-regression` gate in `post-change.ps1`, 6 suites selected by a 12-file changed set | 13.6 s | foreground |
| `a.ps1 fs -ListOnly` - selection only, nothing run | 0.5 s | foreground |

The sweep measured 214.8 s over 37 suites when the ticket was scoped and 215.4 s over 39 with every suite doing its full work - so the number tracks the suite count and the two readings agree. A sweep run through the agent's Bash tool reads slightly differently (221.6 s) and yellow rather than green, because that shell's PATH drops `rg` and one suite short-circuits: `docs/DEV_OPS.md` "Where a regression suite runs".

The full sweep does not fit the foreground window and never will: the distribution has a heavy tail, and six suites carry more than half the total - `spec_catalog/preview.tests` 35.1 s, `quality/detekt-scoped.tests` 23.4 s, `spec_catalog/close-and-log.tests` 21.9 s, `spec_catalog/update.tests` 20.4 s, `spec_catalog/session-bootstrap.tests` 17.4 s, `quality/assert-no-ticket-logs.tests` 15.6 s. The median suite is about 1.5 s, and 24 of the 39 finish under 3 s. So a ticket close pays for the suites guarding what it changed and nothing else, while the sweep that cannot be attributed to any changed file runs once per release from `assert-release-scope-gates.ps1`. Which suite a change selects: `docs/DEV_OPS.md` "Where a regression suite runs".

The `resource-link-gate` rows were measured on 2026-08-21 (S1915), warm daemon, `app_v2`:

| Gate run | Wall clock | Verdict |
| --- | ---: | --- |
| one flavor, nothing to relink | 1.9 s | foreground |
| one flavor, cold configuration cache | 10.6 s | foreground |
| one flavor, red - aapt rejects a layout | 15.9 s | foreground |
| one flavor, full relink after a resource change | 41.8 s | foreground |

A two-flavor set costs the sum of two such runs, because the gate invokes the helper once per flavor -
so the worst case observed here doubles to roughly 84 s and still clears the 120 s threshold. The
1.9 s row is the one that matters for everyday cost: a closure whose resource set is already linked
pays almost nothing, and the 41.8 s row is what an actual resource edit costs.

Since S2121 the gate runs once per flavor **per module**, and the modules come from the changed paths
rather than from `-Module`. The multiplier is therefore the set's own shape: a single-module closure
costs exactly what the table above says, and a set spanning two modules pays both. Flavorless modules
are the cheap case - one call, no variant segment: `:watchface:processDebugResources` measured 1.5 s
and 1.4 s on two consecutive warm-daemon runs with nothing to relink (2026-08-27), matching the
1.9 s row above. A resource path under a module the registry
(`scripts/utils/gradle-modules.ps1`) does not list costs nothing at all, because the gate refuses by
name instead of linking a module the change never touched.

The `benchmark` module is flavorless too, but its build types are not `Debug` / `Release` - the
`androidx.baselineprofile` plugin declares it `nonMinifiedRelease` and `benchmarkRelease`, and the
registry carries them (S2123). Measured 2026-08-27, warm daemon:

| Task | Wall clock | Verdict |
| --- | ---: | --- |
| `:benchmark:processNonMinifiedReleaseManifest` | 1.4 s | foreground |
| `:benchmark:processNonMinifiedReleaseResources` | 2.4 s | foreground |

Neither needs `:app_v2` to build, so a closure touching `benchmark/src/main/AndroidManifest.xml` pays
the 2.4 s row and nothing more. Before S2123 it paid nothing and proved nothing: the registry recorded
the module as having no resource-processing task, which was a verdict about the guessed name
`:benchmark:processDebugResources` rather than about the module.

A change to the module's **Kotlin** is compiled by `scripts/builders/compile-benchmark-module.ps1`
(S3322), which runs `:benchmark:compileBenchmarkReleaseKotlin` under `Build.Phone` - measured 4 s on a
warm daemon, foreground. `fk` / `fkn` / `fc` compile `app_v2` and exit 0 without touching a benchmark
file, so quoting one of them under a `benchmark/` change records a verdict about the other module, the
same trap the wear targets carry. The module offers three Kotlin compile variants -
`BenchmarkBenchmark`, `BenchmarkRelease`, `NonMinifiedBenchmark` - and no Debug one, so a bare
`:benchmark:compileBenchmarkKotlin` is refused as ambiguous rather than run.

The OCR overlay bench rows were measured on 2026-08-26 (S1782), warm daemon, `app_v2`. Both benches live
in the test source set, so nothing here ships in an APK:

| Bench | Command | Wall clock | Verdict |
| --- | --- | ---: | --- |
| rectangle axes (S1716) | `scripts/ocrbench/run-corpus.ps1` | not measured | foreground |
| concealment axis (S1782) | `check-standard-fast.ps1 -Mode Unit -Tests "*ConcealmentMetricTest*"` | 24-42 s | foreground |

The 24 s figure is an incremental re-run and the 42 s one includes recompiling the unit test source set;
a run that also has to recompile `app_v2` itself was measured at 1 m 33 s and still clears the threshold.
Each concealment run writes `temp/ocrbench/<date>/overlay-concealment-report.md` and records that path in
`temp/ocrbench/last-concealment-report.txt`. The acceptance bound is **not** in the metric code - it is in
`app_v2/src/test/resources/ocrbench/concealment-bounds.json`, which names the dated report it came from.

The three `detekt-scoped` rows were measured on 2026-08-12 (S1595). They are the only detekt rows here that do NOT take `BUILD.LOCK`: the scoped runner drives detekt's CLI directly rather than through gradle, so it never queues behind a sibling session's build - which is why its number stays honest under contention while the `assert-detekt` row above does not.

`assert-doc-icons-sync.ps1 -Gate` was measured on 2026-08-14 (S1545) as a completed foreground run with no lock wait. The 0.36 s figure is the gate's own wall-clock duration, not time spent queued for a repository lock.

Since that measurement `fg` gained one gate: `assert-shared-test-flavor-scope` (S1453) at 1.4-1.9 s, which puts the batch around 20 s and still an order of magnitude below the 120 s threshold. The row above is left at its 2026-08-01 value rather than restated, because the only re-run available on 2026-08-09 read 46.1 s wall with two sibling sessions holding `BUILD.LOCK` for gradle - a measurement of contention, not of the batch.

S2103 then added four layer-import rules to `assert-source-gates`, measured 2026-08-27 on a warm cache as a paired run over the same 4930 files: 25 rules at 20432 ms against 29 rules at 21737 ms, so the four cost **1.3 s**. Two consecutive 25-rule runs read 20431 and 20432 ms, which is what makes that delta a measurement rather than noise. The cost is a regex pass over text the walk has already loaded - the roots were unchanged, so no file is read twice - and it leaves the batch near 21 s, still far below the 120 s threshold.

S2451 then found the batch **past** the threshold, and the `fg` row above is the only one in the table not dated 2026-08-01: it is a fresh 2026-09-03 measurement. The growth the two paragraphs above track by the gate had continued unrecorded - 45 gates summing 142.8 s on 2026-09-03, and two consecutive foreground runs preempted into the background, which is the delivery Rule 26 exists to forbid. The cause was the schedule rather than the size: the children ran in a strict `foreach`, so the batch cost the sum of 45 independent read-only scans plus 45 interpreter starts, on a host with 20 logical cores of which one was busy. Running them concurrently measured **117 s -> 32 s** in one session on one tree (`-Sequential` preserves the old path and is what produced the 117 s), with the same 45 gates and the same verdicts. Rescoping the expensive gates to release scope under Rule 33 was considered and rejected: those gates judge exactly what the operator changed, so it would have paid coverage for a scheduling defect.

The batch is now bounded below by its slowest single gate, `assert-source-gates` at 38.5 s - raising the concurrency further buys nothing. If `fg` approaches the threshold again, that gate's own cost is the next lever, not the schedule.

S2935 re-measured the row on 2026-09-11 and the sentence above still points the right way, but the gap it implies is spent. Two paired runs on an unloaded host read 46.3 s and 46.8 s; the same runs put `assert-source-gates` at 38.5 s, and the 61 gates' medians sum to 381.7 s, which over a throttle of 12 is a queue floor of 31.8 s. So the slowest gate is still the binding bound - 40.6 s against 31.8 s on the 14-day medians - but the two bounds now sit **1.28x** apart where S2451 left them 2.7x apart (11.9 s of queue against 32 s of slowest gate). One more expensive gate and the batch's SIZE takes the critical path back, at which point the lever moves from that one gate's cost to the throttle and the gate count together. The batch also sits 8 s above its own slowest gate, which is a long gate starting late in the queue rather than work anyone is doing. Read against the telemetry the S2453 gate judges - 189 `(batch)` records in 14 days, median 58.2 s, p90 102.0 s - the row keeps the quiet-host convention this table's header promises, the same call made on 2026-08-09 when a 46.1 s run under contention was rejected as a measurement of contention rather than of the batch.

A gate can also end **NOT RUN** (S3075, S4380). A child exit code of 3 means the gate ran and found something its inputs did not charge to the changed set (`lib/fixed-input-scope.ps1`), and those rows are printed in their own `NOT RUN` block, outside both scope blocks and outside the failure count. `-FailOnSkipped` puts them back into the count for a caller that requires full coverage rather than "everything runnable here was green".

An absent input is a different outcome since S4380. A gitignored root (`PLAN/`, `.claude/`) or the shared contracts catalog that is not in the checkout is `COULD NOT VERIFY` with exit 2 when a gate is run plainly, because CHECK-VERDICT 0.12 item A.2 reserves exit 3 for a check that ran. The batch is the one caller that expects such a checkout - the GitHub "Static Gates" job runs it bare on a clone - so it passes `-AllowAbsentInput` to the twelve gates that read those roots (`lib/absent-input.ps1`) and `-AllowNoCatalog` to the three that read the catalog, and each ends `NOT APPLICABLE` with exit 0 in the batch's `NOT APPLICABLE` block, counted with the skipped. On a workstation the block is empty, because the roots are there. Folding the absence into FAIL is what made that job state one published fact - that `PLAN/` and `.claude/` are not published - as nine separate findings, and answering it exit 3 made a requested comparison that never ran read like an advisory.

The row carries no gate count: the `$gates` table in `assert-fast-gates.ps1` is the count, and a copy here went stale with every new gate (S2935 guarded it; S4190 removed the number and the guard).

S2453 then closed the loop that let this row go ~7x stale in silence: `scripts/quality/assert-gate-timing-claims.ps1` reads the figure out of the live table row and compares it against the same journal the gates already write, `temp/metrics/gate-executions.jsonl`. Both batch runners now add one record per run under the gate name `(batch)` - their own wall clock, which is what a row here claims and what the concurrent children's summed `elapsedMs` stopped being at S2451. The rules, each taken from the journal's own spread rather than chosen: the **median** over a **14-day** window, a floor of **5** executions before any verdict, fatal past **2x** the documented figure, and fatal on its own when the median crosses the 120 s threshold while the row still says `foreground` - that last case being the one this table exists to answer. A figure the target beat by more than half is advisory: the prose is pessimistic, which misleads more cheaply. A reworded row exits 2 rather than green, because an anchor that no longer matches means the check did not look. An absent journal is not a finding: it lives under `temp/`, which Rule 1 makes disposable, so a fresh clone and the release worktree have none and say `no telemetry` out loud. The claims themselves - the document, the anchor and the telemetry key, never a copy of the number - are `scripts/quality/gate-timing-claims.json`; the gate runs in release scope from `assert-release-scope-gates.ps1`. **So a row in this table is now load-bearing:** re-measure before editing one, because the next release reads it back.

Two caveats, recorded rather than smoothed over:

- The `fk` / `fc` / `dq` figures are runs that stopped at a **kapt failure** from another ticket's
  in-flight Kotlin, so they time the configuration and compile-graph phases but not packaging. A
  green run of the same targets is longer; the audit measured the compile chain at ~44 s.
- `d`, `dav`, `r` and `fu` could not be measured in that window for the same reason. They stay
  background-required on the standing observation that a cold gradle daemon routinely exceeds the
  120 s foreground timeout, and because `fu` is the full unit suite.
- S1375 (2026-08-03) turned KSP's incremental bookkeeping off - it crashes on this host's cross-drive
  layout, see `docs/DEV_OPS.md` "KSP incremental is off on purpose". Every Kotlin source change now
  pays a full KSP pass. Re-measured green on that date: a no-change run stays `UP-TO-DATE` at ~2 s, a
  one-file edit runs `fk` in **22-24 s**. Still foreground by a wide margin, and inside the ~44 s
  green compile-chain figure above, but the 14.1 s row is not reachable for an edit any more.

Re-measure on a green tree by timing the targets themselves - `Measure-Command { pwsh -NoProfile -File ./a.ps1 fk }`
and the same for `fc` and `fu`, once with no change and once after touching a single file. The harness this
line used to name lived under `temp/`, which CLAUDE.md Rule 1 makes disposable; it is gone, and a document
may not send a reader to a path that scratch cleanup is entitled to delete (S1850).

## Default command set

Use these commands as the standard local toolbox:

```powershell
.\a.ps1 fk
.\a.ps1 fr
.\a.ps1 fc
.\a.ps1 fu
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Unit -Tests "com.sza.fastmediasorter.SomeClassTest"
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Assemble
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Code -BuildType Release
.\a.ps1 d
.\a.ps1 db
.\a.ps1 dq
.\a.ps1 fw
.\a.ps1 fwr
.\a.ps1 fwu
.\a.ps1 wd                           # wear packaging proof (assembleStandardDebug) - fw/fwr/fwu cover the rest
.\a.ps1 adb install -Flavor standard
.\a.ps1 adb launch
.\a.ps1 adb log -Tail 400 -Grep "FATAL|ANR|FMSAND-####"
pwsh -NoProfile -File scripts/utils/recover-kapt-stall.ps1 -Task ":app_v2:testStandardDebugUnitTest"
```

### Proving a release variant compiles - and why `nl` is not that proof (S1988)

Every fast target above compiles a **debug** variant, which puts `src/debug` on the classpath beside
`src/main`. That is the wrong instrument for one specific question: does `src/main` still build once a
debug-only class is gone? A test seam reached reflectively (`CameraTestHooksBridge` -> `CameraTestHooks`)
raises exactly that question, and a debug compile answers it "yes" whether it is true or not.

`.\a.ps1 nl` looks like the missing proof and is not. `r`, `nl` and `vr` all delegate to the git worktree
at `../FastMediaSorter_release`, pull `main`, and build **there** - so a BUILD SUCCESSFUL from any of them
describes committed `main`, not the working tree, and says nothing about uncommitted work. This was
quoted as evidence once before it was caught.

Use `-BuildType Release` instead. It compiles the working tree:

```powershell
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Code -BuildType Release
```

Measured 3m 4s cold on `app_v2/Standard`, so background it per the 120 s rule above. It is refused with
`-Mode Assemble` (exit 2): packaging a release artifact needs the signing config and the release version
stamp, both of which belong to the release worktree, and an unsigned artifact stamped like a real one is
the S1873 failure.

### The version a check carries is not the version a build carries (S1873)

This is the difference that decides which of the two you should have reached for, and getting it
wrong is what started S1873 on 2026-08-21.

A **compile-only check** - every `f*` target on this page - packages nothing, so it deliberately
keeps the frozen constants from the module's build file. That is what keeps it fast: a moving
version changes `BuildConfig`, whose constants are inlined at every use site, so stamping a check
would recompile everything downstream of it and invalidate its configuration-cache entry. Measured:
3.3 s unstamped against 111 s stamped.

Anything that produces an **installable artifact** carries its own build time instead, whether or
not a wrapper script asked for it - the build stamps itself when the requested work packages
something. The full scheme, both gates and the three-way resolution order are in
[`DEV_OPS.md`](DEV_OPS.md) under "BUILD VERSIONING (S1873)".

**The shape of the defect, so it is recognisable next time:** a file timestamp from minutes ago and
a version string from days ago. On 2026-08-21 a `check-standard-fast -Mode Assemble` artifact was
installed on a Galaxy Watch 7 and **lowered** the on-device version from `2.60.8210.016` to
`2.60.8151.612`, requiring `adb install -d` - the owner believed he was testing fresh code for six
days. If you install something and the version reads older than the change you just made, do not
reason about it: run `scripts/quality/assert-artifact-version-fresh.ps1` against the artifact.

## Fast-path routing

### 1. Docs, comments, or non-runtime text only

Use grep-only proof.

```powershell
rg -n "expected text" docs dev <path>
```

Do not run Gradle for doc-only edits.

### 2. Kotlin or Java symbol edit, no resources touched

Use:

```powershell
.\a.ps1 fk
```

Examples:
- helper extraction
- ViewModel logic change
- repository/use-case edit
- DI wiring that does not need packaging proof

### 3. XML, manifest, navigation, or resources only

Use:

```powershell
.\a.ps1 fr
```

Examples:
- layout edits
- manifest flags
- drawables
- string/resource reshaping

### 4. Small mixed code + resource change

Use:

```powershell
.\a.ps1 fc
```

This is the default proof for small UI changes that touch both Kotlin and XML.

### 5. Focused logic fix with known tests

Run the narrowest relevant unit test first.

```powershell
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Unit -Tests "com.sza.fastmediasorter.SomeClassTest"
```

Prefer one class, one package, or one failure-focused test pattern before the full suite.

**`-Tests` is the default, not the exception (S1338).** 163 of 344 fast-check unit runs in one
month used the full suite while a single-class filter was available - the suite is minutes, one
class is seconds, and the suite has been observed to OOM part-way through and report a truncated
pass (S1244). Reach for `-Tests` unless the change is in the list under section 6 below.

```powershell
# one class
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Unit -Tests "com.sza.fastmediasorter.SomeClassTest"
# one package - the wildcard is a gradle --tests pattern
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Unit -Tests "com.sza.fastmediasorter.ui.*"
# one failing method
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Unit -Tests "com.sza.fastmediasorter.SomeClassTest.theOneCase"
```

### 6. Broad logic change or shared infrastructure change

Escalate to the full local unit suite.

```powershell
.\a.ps1 fu
```

Examples:
- shared utility used across features
- settings serialization model
- data-layer contract changes
- script changes that alter generated values consumed by tests

### 7. Need installable artifact or packaging proof

Use the fast reusable debug path.

```powershell
.\a.ps1 d
```

When the same loop also runs unit tests, package the APK in the test's own gradle invocation instead of a second call - configuration and daemon warm-up are paid once (S3514):

```powershell
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Unit -Tests "*YourThingTest" -AlsoAssemble
```

`-AlsoAssemble` is accepted only with `-Mode Unit` on a debug build type and keeps the checked-in version (`-Pfms.stableVersion=true`, S3513). The launcher form works too: `.\a.ps1 fu -Tests "*YourThingTest" -AlsoAssemble`. Repeating a preset on a launcher target (`.\a.ps1 fu -Mode Unit`) is dropped as a no-op; a contradicting value (`.\a.ps1 fu -Mode Code`) exits 2 and names the target that presets it (`fk`).

If ZIP output is not needed, prefer:

```powershell
.\a.ps1 db
```

If you want less console noise during repeated local loops, prefer:

```powershell
.\a.ps1 dq
```

### 8. Need assemble proof without the full wrapper path

Use:

```powershell
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Assemble
```

This is useful when compile/resources are not enough, but you still do not need the richer artifact handling of `.\a.ps1 d`.

### 9. Wear-only change

Use:

```powershell
.\a.ps1 fw                          # Kotlin under wear/
.\a.ps1 fwr                         # resources/manifest under wear/
.\a.ps1 fwu                         # unit tests under wear/src/test
.\a.ps1 faw                         # instrumented tests compile under wear/src/androidTest (S2355)
.\a.ps1 fwm                         # Room migration tests run on connected watch (S2355)
.\a.ps1 wd                          # only when packaging proof is the point (assembleStandardDebug)
```

**Never prove a wear change with `fk`/`fr`/`fc`/`fu` (S1807).** Those four check `app_v2` and exit 0 without compiling a single watch file, so the green they print is a verdict about the other module. Every fast check prints the module it checked in its own banner - read that line before quoting the exit code as proof.

**The subject line (S3440, contract BUILD-EVIDENCE rule 1).** Beside the banner every fast target prints one machine-readable line in the same form for the phone and the watch: `subject: module=wear flavor=Standard buildtype=Debug mode=Code`. Keys are `module`, `flavor`, `buildtype`, `mode`, `scope` and `files`; an axis a check does not have is omitted, never printed empty. It comes from `Write-CheckSubject` in `scripts/quality/lib/check-subject.ps1`. `scripts/quality/assert-check-subject.ps1` refuses a check script - `scripts/builders/check-*.ps1` or `scripts/quality/assert-*.ps1` - that prints no such line; the checks that predate the rule sit in the shrink-only `scripts/quality/check-subject-baseline.txt`, and a row is deleted the moment its check prints the line (`-List` prints the worklist).

**Exit 2 saying the build output is HELD is not your change (S2584).** A hung Gradle test worker can outlive the run that spawned it and keep that variant's `R.jar` open; every mode except `Code` starts by rewriting it, so the run cannot even begin. The check now probes the file, refuses with **exit 2** - "could not verify", never exit 1 - and prints the holder's pid, start time and CPU. Read it as "nothing was proven either way" and do not go looking for a defect in the code: two sessions on 2026-09-05 lost time editing working code over the raw `IOException: Couldn't delete .. R.jar` this replaces. `Build.Phone` will report FREE throughout and is not lying - it tracks the wrapper pid, while the holder is a worker outside the mechanism. **`fk` / `fkn` / `fw` still return a real verdict during such an incident**, because a Kotlin-only compile never rewrites the jar - they are the fallback while it lasts. Killing the holder is the owner's call (Rule 35); the reaper is `scripts/utils/agent-watchdog.ps1`.

Escalate only if the change also affects shared code used by `app_v2/`.

### 10. Device smoke after a local build

Use:

```powershell
.\a.ps1 adb install -Flavor standard
.\a.ps1 adb launch
.\a.ps1 adb log -Tail 400 -Grep "FATAL|ANR|FMSAND-####"
```

Prefer this for:
- startup sanity
- crash confirmation
- quick verification of user-visible behavior on a connected device

### 11. noLegal / Chaquopy path

Use the dedicated noLegal wrappers, not the standard fast-check assumptions.

```powershell
.\a.ps1 nd
.\a.ps1 nl
```

Reason: the noLegal graph intentionally avoids configuration-cache reuse.

### 12. Change touching flavor-visible resources or flavor source sets

Prove each affected flavor with the same fast check, selected by `-Flavor`. No dedicated letter exists or is needed.

```powershell
.\a.ps1 fc -Flavor Lite      # Standard | NoLegal | Lite | Photos | Legacy | Vr | Foss
.\a.ps1 fc -Flavor Legacy    # the only path that compiles against minSdk 23
.\a.ps1 fc -Flavor Vr        # the only path that compiles src/vr
```

`-Flavor` works on `fk` and `fr` too, and every call takes the build lock of the module it checks - `Build.Phone` here, since every phone flavor is one domain - so a spec demanding proof on "every affected variant" is satisfiable without a direct `gradlew` call. Run them one at a time: Rule 23 allows one gradle invocation per build domain, so proving the whole phone set is one sequential call per flavor, while a watch check may run beside any of them. Measured on a warm daemon: roughly 1-2.5 min per flavor, since each one owns its own configuration-cache entry.

Reason this is spelled out: the flag existed long before it was documented, and S1568 deferred its per-flavor validation on the assumption that no such command was available (S1589).

Moving a class INTO a flavor source set, rather than editing one already there, has its own failure mode - see route 14.

### 13. KAPT stall recovery

If a targeted Kotlin/unit task hangs around `kaptGenerateStubs...` or `kapt...Kotlin`, recover instead of wiping all caches.

```powershell
pwsh -NoProfile -File scripts/utils/recover-kapt-stall.ps1 -Task ":app_v2:testStandardDebugUnitTest"
```

Use full cache cleanup only as a last resort.

### 14. A class relocated between source sets (S2127)

A compile that fails on a `src/main` file nobody edited, saying it `Cannot access class 'X'. Check your module classpath for missing or conflicting dependencies.`, is reporting stale incremental state, not a defect. The class moved source root, so the incremental output lost it while its consumers' binaries still name it.

`fk`/`fkn`/`fc`/`fr`/`fu` and `d`/`db`/`dq`/`dav` repair this themselves: they repeat the run once with `-Pkotlin.incremental=false`. Budget one extra compile on that first red run, and read `not a source defect (S2127)` in the output as the repair working rather than as a second failure. Full mechanism and the by-hand confirmation: `docs/DEV_OPS.md`, "A class the incremental state lost".

## Escalation ladder

Move upward only when needed:

1. grep-only
2. `.\a.ps1 fk`
3. `.\a.ps1 fr`
4. `.\a.ps1 fc`
5. targeted `-Mode Unit -Tests "..."`
6. `.\a.ps1 fu`
7. `check-standard-fast.ps1 -Mode Assemble`
8. `.\a.ps1 d`
9. device smoke

## Recommended defaults by change type

| Change type | Default proof | Escalate when |
| --- | --- | --- |
| Docs only | grep | never, unless a script/doc generator changed |
| Kotlin-only symbol edits | `.\a.ps1 fk` | packaging or behavior needs proof |
| Resource/layout/manifest only | `.\a.ps1 fr` | mixed code also changed |
| Small UI fix | `.\a.ps1 fc` | behavior depends on runtime flow or packaging |
| Focused logic bug fix | targeted unit test | shared area or many tests affected |
| Shared model / serializer / infra | `.\a.ps1 fu` | install/runtime behavior also changed |
| Packaging/install concern | `.\a.ps1 d` | device-specific behavior matters |
| Wear-only Kotlin edit | `.\a.ps1 fw` | resources or tests also changed |
| Wear-only resource/manifest edit | `.\a.ps1 fwr` | Kotlin also changed |
| Wear-only logic change with tests | `.\a.ps1 fwu` | packaging proof needed - then `.\a.ps1 wd` |
| Wear-only instrumented test edit | `.\a.ps1 faw` | execution on watch needed - then `.\a.ps1 fwm` |
| Flavor-visible resources / flavor source sets | `.\a.ps1 fc -Flavor <name>` per affected flavor | packaging proof needed on that flavor |

## Anti-patterns

Avoid these habits:

- running `.\a.ps1 d` for every Kotlin change
- running `clean` to "be safe" in normal loops
- using `dav` during normal development
- jumping to the full unit suite before a targeted test. This line carried no price until S2851 measured one, and unpriced it did not hold: on 2026-09-10 several sessions ran the whole suite to check their own edit. It is 695 classes and 5033 tests, 429 s of wall clock (415.6 s of that test execution, 13.4 s Gradle), and it holds `Build.Phone` for the whole 429 s while siblings queue - two of them waited 11 minutes each, one of those to run a single filtered class. The same proof, filtered to the classes the change touches, measured 20 s.
- using standard fast checks for `noLegal` tasks
- proving a `wear/` change with `fk`/`fr`/`fc`/`fu` - they check `app_v2` and pass without touching the watch module (S1807)
- wiping all Gradle caches before trying targeted KAPT recovery

## Quick examples

### Change a ViewModel function

```powershell
.\a.ps1 fk
```

### Change a layout and its fragment code

```powershell
.\a.ps1 fc
```

### Fix one repository bug with existing tests

```powershell
pwsh -NoProfile -File scripts/builders/check-standard-fast.ps1 -Mode Unit -Tests "com.sza.fastmediasorter.data.SomeRepositoryTest"
```

### Verify the app still installs and launches

```powershell
.\a.ps1 db
.\a.ps1 adb install -Flavor standard
.\a.ps1 adb launch
```

## Decision summary

Use targeted checks by default, full builds only when the changed surface demands packaging or runtime proof, and full suites only when the blast radius is broad.
