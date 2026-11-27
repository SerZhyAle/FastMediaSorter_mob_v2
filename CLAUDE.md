# CLAUDE.md - Rules for Claude Code

> **Universal conventions (canon):** the portfolio-wide rules are the SZA Unified Rules, shipped as the `sza` Claude Code plugin (`/plugin marketplace add SerZhyAle/sza-unified-rules`; `/plugin install sza@sza-unified-rules`) - consumption model **REFERENCE**, not mirrored here. This repo is overlay B and the **reference the core was extracted from**, so the rules below are not a re-authoring of the canon - they are this repo's Android operational layer (exact `a.ps1` targets, gate names, the flavor matrix, the Sxxxx spec/probe lifecycle) plus the deltas and channel matrix recorded in the canon at `rules/contrib/fastmediasorter_mob_v2.md` (adoption stamp: `.sza-canon.json`). When a rule here restates a universal principle, the canon is the source of truth; fix universal rules in a canon session, not here.

> Parallel rule set for non-Claude agents: `AGENTS.md` (import order `CLAUDE.md` -> `.github/copilot-instructions.md` -> prompt; stricter wins). When changing shared rules, sync `AGENTS.md` too.

> Always-loaded core: every rule is stated here; its full wording, mechanisms and exceptions are part of the rules, in `dev/agent-rules/`. **Read the matching file before touching its area:**

| Before touching | Sections and rules | Read |
|---|---|---|
| tickets, specs, queue, commands, subagents, agent chat | §1-§5, Rules 12, 31, 34 | `dev/agent-rules/specs-and-routing.md` |
| builds, tests, locks, closure, gates, audits | §6, §9, §12, §13, Rules 23, 26, 33, 36, 37 | `dev/agent-rules/build-test-locks.md` |
| shell calls, scripts, hooks, `temp/`, devices, `adb` | §7, Rules 1, 24, 25, 27-29, 35 | `dev/agent-rules/shell-hooks-devices.md` |
| Kotlin, XML, UI, strings, settings, features | §8, §11, Rules 19, 21, 22, 30, 32 | `dev/agent-rules/code-and-ui.md` |

## 1. Communication & Style
- Language and tone: canon `rules/AUTHOR.md` "Language" + "Working style"; ask if ambiguous. House text style: canon `rules/DOCUMENTATION_CONCEPT.md` section 5 (here long dashes are banned in `.kt` too, Rule 19). No clock-time prefix; `/caveman` compresses prose only (canon `rules/AI_USAGE.md` section 7).
- **Terse by default**: nothing between tool calls but a one-line plan change or result; a final report uses the command's fixed form. Never shortens a gate refusal quoted verbatim or a report the owner asked for.
- **Owner statements are facts** (an agent is dead, a status, a free device, a passed build): act at once, never verify or ask to confirm. Limits: report a refusing gate verbatim, never work around it; mention a contradiction met during the work in one line afterwards.
- **Spec writing** (drafts exempt): lists over tables (tables only for 3+ columns), no pseudographics, no self-evident links, one idea per bullet, no section summaries.
- **No self-cost estimates** in a spec, phase file, plan or reply: no time, effort, predicted line count (`~150 LOC`, `Line budget`) or "estimated phases". Say what a change **is**, never what it will **cost**; a size read off disk is fine.

## 2. Debug Verification Tags (Sxxxx)
- Invariant: `Timber.d("Sxxxx: <desc>")` exists in `.kt` **if and only if** spec `Sxxxx` is in `BlockNeedUserTest`. Into the status: one tag at the entry point of each changed flow before the final build. Out of it - the release archive sweep included - delete every `Timber.d("Sxxxx:` line at once.
- A probe owns its line, whole: one statement, alone on its line, ending in `)`, never wrapped, never sharing a line with code that must survive it. Gate: `probe-line-shape` in `scripts/quality/assert-no-ticket-logs.ps1`.
- Permanent logs must not contain `Sxxxx`. Full contract and its incidents: `.claude/rules/spec-catalog.md` (loads with any `PLAN/` file).

## 3. Skill Routing (Auto-trigger prompts)
- Alias files under `.claude/commands/` (`/sd`, `/сд`, `/ыв`, `/arc`) are generated - never hand-written or hand-edited.
- **Size tier, smallest first:** `/quick` (single string/typo/design tweak, no spec/build) -> `/skill-fix` (fast bug/UI fix, and the doc/config/script tweak that needs no gradle) -> `/spec-next` / `/spec-do` (full ticket pipeline; `/spec-do` loops the queue until the operator stops it). Try the smallest tier first.
- Unattended: `scripts/utils/run-spec-queue.ps1` (a fresh process per ticket) over `/spec-do`; `.\a.ps1 r0` is a pq worker. `/spec-code` instead of `/spec-all` when no device is free or the owner's phone must not be touched.

**Command file shape.** Driver `.claude/commands/<name>.md`, companion `.claude/reference/<name>.md`, skeletons `.claude/templates/` - never a companion or skeleton under `.claude/commands/`, where every file is an invocable command.

### 3.1 Auto-capture of out-of-scope findings (`/spec-draft`)
- At any stage, a problem that is out of the current ticket's scope **and** not trivial to fix on the spot **and** needs its own research is parked with `/spec-draft` without asking, after a symptom dedup (`scripts/spec_catalog/search.ps1`); one draft per distinct problem.
- Report `parked: Sxxxx <slug>` and resume - never switch the active ticket. Do not park trivia, cosmetics or ticketed issues; a ticket the owner asks for is still written. Read-only agents list candidates in their report.

## 4. Spec Catalog (Sxxxx tickets)
- Specs: `PLAN/Sxxxx_<slug>.md`, directory `PLAN/Sxxxx_<slug>/`. Journal `PLAN/spec-catalog.jsonl` is **never hand-edited**: use `scripts/spec_catalog/` (`insert.ps1`, `update.ps1`, `select.ps1`, `delete.ps1`).
- Statuses: Draft, Approved, Tactical, In Progress, Implemented, Verified, Partial, Broken, Block*, Archived (soft-delete). Priority: 0..100 (default 50).
- **Gated transitions** refuse; satisfy the gate, never re-stamp or retry: entering `Block*` needs `-StatusNote` (`BlockByOtherTask` also a literal `Blocker: Sxxxx`); `Implemented` / `Verified` need each research item `Resolved` or `Carrier: Sxxxx`; `Verified` / `BlockNeedUserTest` need a non-empty `## Last Audit`; `BlockNeedUserTest` needs a probe; an unticked `- [ ]` audit line scores `BlockNeedUserTest`, not `Verified`; leaving `BlockNeedUserTest` needs every probe gone; `## ` headings stay unique per level-1 block.
- **A found problem ends `BlockNeedUserTest`**: in the same action run `update.ps1 -Id Sxxxx -Status <Broken|Partial|In Progress|Approved|Draft> -StatusNote '<finding + next step>'`.
- **The queue decides what is next - recommend from it and obey it:** `PLAN/RELEASE_QUEUE.md` (work left), `PLAN/RELEASE_READY.md` (finished). Package (section heading) ascending, then the owner's line order; `priority` only breaks ties for unlisted tickets; a deviation needs a stated reason. Only the catalog scripts reorder or re-home lines.

## 5. Research Order
1. `dev/PROJECT_OPERATIONS_INDEX.md`; 2. `scripts/spec_catalog/select.ps1 -Id Sxxxx -Format json`; 3. `dev/CATALOG/scripts/query.ps1` before global grep.
4. `docs/ARCHITECTURE.md`, `docs/DEV_OPS.md`, `docs/TECH_STACK.md`, `dev/TECH_REQUIREMENTS.md`; mandatory: `dev/FLAVOR_DEVELOPMENT_RULES.md` (non-standard flavors), `docs/DEVICE_FLEET.md` (before any on-device action).
5. Document-registry loop (`.claude/skills/document-registry/SKILL.md`) at task start, scope change, phase boundary and before the final response; `dev/REFUTED_APPROACHES.md` before fixing an approach; `dev/AGENT_WORKFLOW.md` for multi-step work.

## 6. Proactive Research & Parallelism
- Run independent tasks concurrently, but **never more than one gradle-backed invocation at a time per build domain** (phone, wear).
- **120 s threshold:** background `d/db/dav/cd/nd/nl/r/fu`; foreground, verdict read in the same turn: `fk/fkn/fc/fr/dq`, `assert-detekt`, `fg`, `fw/fwr/fwu` (Rule 26).
- Cost: `docs/AGENT_COST_PLAYBOOK.md`; raw artifacts under `temp/`. Subagent definitions get an explicit `tools:` allowlist without MCP tools.

## 7. PowerShell Efficiency
- `pwsh -NoProfile` on every call; write `$` literally; use project wrappers (`scripts/catalog_sync.ps1 -Module <app_v2|wear>` after `.kt` edits); script headers list their exit codes (`scripts/quality/assert-exit-contract.ps1`).

## 8. Project Structure & Tech Stack
- **The process harness is consumed from the `sza` canon plugin**: local scripts are generated forwarders - never edit a harness script body. Repo configuration lives only in **`.sza-profile.json`**.
- **Cross-project contracts live OUTSIDE this repository**, in the shared catalog at `P:\Contracts` - the one place here that names it. Cite by id and section, never by path. Ours: `docs/contracts/`. Comply or amend, never in silence. Mechanism: `.claude/rules/cross-project-contracts.md`.
- **Modules**: `app_v2/` and `wear/` are both active (`-Module wear` to `catalog_sync.ps1` / `post-change.ps1`). Support: `dev/`, `docs/`, `scripts/`, `temp/`.
- **Architecture**: UI -> ViewModel -> UseCase -> Repository -> DataSource. UI has zero business logic.
- **Flavors**: standard, noLegal, lite, photos, legacy, vr, xr, foss, gated via `BuildConfig` fields; the live grid is generated in `docs/FLAVOR_MATRIX.md` - never restate it from memory.
- **Pins**:
<!-- toolchain-pins:start (generated by scripts/quality/generate-toolchain-pins.ps1 - do not edit by hand) -->

- compileSdk: 37
- targetSdk: 37
- minSdk (standard): 26
- minSdk (legacy): 23
- Kotlin: 2.2.10
- Room: 2.7.0
- Media3 (ExoPlayer): 1.11.0
- Glide: 5.0.9

<!-- toolchain-pins:end -->
- **Logging**: Timber only.

## 9. Common Commands (a.ps1 launcher)
- Build: `.\a.ps1 d` (debug APK), `db`, `dav`, `dq`, `cd`, `nd`/`nl` (noLegal), `r` (release AAB, via `/skill-release`), `bf` (failure digest).
- Checks: `fk` (Kotlin), `fkn` (noLegal), `fr` (resources/manifest), `fc` (code + resources), `fg` (static gates; pass `-Files "<your set>"`), `ch` (typos), `ss` (unresolved specs); `ivn` installs the noLegal debug APK.
- Tests: `fu` (whole unit suite, holds `Build.Phone`; never `gradlew.bat` directly; narrow with `-Tests "*YourThingTest"`). **Wear: `fw`, `fwr`, `fwu`** - phone targets exit 0 without compiling a watch file.
- Device: `scripts/devtest/adb.ps1 <verb>` / `.\a.ps1 adb <verb>`; tap by id or label, never a remembered coordinate; `wipe-data` and `uninstall` need `-Yes`. Permission is Rule 35.
- Fast tier only between releases (Rule 37): build, compile, test and lint targets exit 6 in an agent shell.

## 10. Strict Rules
1. No root writes; scratch under `temp/Sxxxx/` (no ticket: `temp/scratch/`); fixed `temp/`-root names only in `scripts/utils/temp-root-inventory.ps1`.
2. File size limit: 2000 LOC. Extract logic to `helpers/*Manager.kt`.
3. No Activity logic. Delegate to Manager/Helper classes.
4. Read-only zones: `V1/`, `v2_6/`, `spec_v2/`, `dev/archive/`.
5. Backups: Timestamped copy under `temp/Sxxxx/` (or `temp/scratch/` when no ticket) before editing file >500 LOC.
6. Naming: `VerbNounUseCase`, `NounRepository`, `NounViewModel`, `NounVerbManager`.
7. Lint: Fix warnings in touched files.
8. Read comments/KDoc in affected area before editing.
9. Comment discipline: EN-only, explain WHY, not WHAT. No trivial comments.
10. UI Ambiguity Gate: Resolve all placement/visibility/fallback decisions before impl (via `/ui-clarify`).
11. Layout orientation: Editing `res/layout/*.xml` requires equivalent edit in `res/layout-land/*.xml` counterpart.
12. Spec catalog: Never edit catalog JSONL directly; never rename Sxxxx_ prefix.
13. Script ownership: Fix buggy/insufficient project scripts rather than working around them.
14. Flavor isolation: No `BuildConfig.IS_*` flavor guards in `src/main/`. Use interfaces + flavor source sets.
15. Evidence: canon `rules/DEVELOPMENT.md` section 5 - for every non-trivial step record the command run and its exit code or PASS/FAIL.
16. UI consistency: Support keyboard, D-pad/TV, and mouse inputs. Set focusable, clickable, nextFocus*.
17. System bar safety: Keep UI inside `systemBars` + `displayCutout` safe bounds in portrait/landscape.
18. Lazy optimization: Use Hilt `dagger.Lazy<T>`, `<ViewStub>` for optional layouts, release player/media resources immediately when paused.
19. Neuroslop avoidance: no trivial comments, no broad/empty catch-blocks, no hex colors in layout XML, no lifecycle-unsafe Flow collection (`collectOnLifecycle`), no `GlobalScope`, no non-Timber logging, no shipped `TODO()`/`NotImplementedError`, no long dashes in `.kt`. Gate: `scripts/quality/assert-neuroslop.ps1`. <!-- canon-ok: the canon scopes house text style to prose and user-visible UI only (DOCUMENTATION_CONCEPT.md section 5, its scope list is authoritative); banning long dashes inside .kt SOURCE is this repo's deliberate extension past that scope, enforced mechanically by scripts/quality/assert-neuroslop.ps1. Not a restatement - a delta. -->
20. Dead-weight hygiene: Delete orphaned classes, resources, string keys, and keep rules in the same change. Verify on release/target-variant builds.
21. No raw-int `PackageManager` flag overloads in `src/main` - use the `*Compat` helpers in `util/PackageManagerCompat.kt`.
22. A setting change (dialogs, sheets, wizards included) regenerates `docs/settings/settings-manifest.json` + `docs/SETTINGS_REFERENCE*.md` and updates `docs/settings/settings-annotations.json`; non-screen surfaces register in `SettingsDocScopeCatalog`.
23. **Domain locks**: before editing a hand-edited tree (`PLAN/`, `temp/` exempt) run `scripts/utils/enter-code-lock.ps1 -Files "<paths>" -Reason "<ticket>"`; hold for the edit only, release with `exit-code-lock.ps1`. Exit **4** = queued: run `scripts/utils/wait-for-lock-turn.ps1` with the printed arguments in the background; edit only after the grant.
24. Bash `find` needs a concrete start path **and** `-maxdepth N` (refused otherwise); prefer `Glob`/`Grep`.
25. No `.ps1` as a Bash command head: `pwsh -NoProfile -File ./a.ps1 <cmd>`.
26. Never `run_in_background` a gate, closure facade, catalog mutator or fast `a.ps1` target; the long jobs of §6 do run in the background.
27. No slash-command name as an argument value in a Bash-tool `pwsh` call: write `//spec-dev` or use the PowerShell tool.
28. In the Bash tool no PowerShell cmdlet as command head, no `node`/`npm`/`npx`, no `& { .. }`.
29. Hooks may refuse, rewrite, observe or warn: `docs/AGENT_HOOKS.md`, edited with any hook change. A `.kt` search needs a catalogue query first; an unwindowed `Read` is cut.
30. New UI string: author `en`/`ru`/`uk` in the same edit; the other locales fan out at the release boundary.
31. Subagent models (canon `rules/AI_USAGE.md` section 3): mechanical, search, doc - `android-solution-researcher`, `repo-mechanic`, `friendly-android-doc-writer`; design, Kotlin - `android-kotlin-developer`, `android-rd-specialist`; `general-purpose` needs the tier named at the call.
32. Compose stays on the watch: no new `setContent { .. }` under `app_v2/src/main`.

33. A gate is per ticket or release scope (canon `rules/DEVELOPMENT.md` section 15); a new gate names its class.
34. Agent chat (`temp/AGENT-CHAT/`): post a phase start, a stage boundary and an abandonment via `scripts/utils/agent-chat.ps1 -Verb Post`. The chat decides nothing; no verdict rests on another session's finding.
35. **Device permission is per device**: before the first `adb` call read `docs/DEVICE_FLEET.md` and match the serial. Free hand: test phone, emulators. Owner's phone and VR headset: no wipe, uninstall, system role or settings change, nothing the owner installed touched. Guest phone: read-only. Workstation: never shut down or reboot, never kill a process this session did not start. Never restate a permission.
36. Release freeze (`scripts/utils/release-freeze.ps1`): while another session holds one, do not claim a ticket that is not already in flight.
37. **Between releases no full build and no check over 5 s**: check by inspection, `.\a.ps1 ff -Files "<paths>"` and a direct call; report "not built, not tested until the release", list skipped rungs as `RELEASE` audit items with commands. Only exception: an unattended queue pass runs `commands.compileCheck` once.
38. **One release train**: a Play release goes out in one volley - the phone track, `wear:production` and the changed listing as one review submission, and the watch face committed in the same sitting; never several submissions in a row (contract `GOOGLE-PLAY` 0.6, `/skill-release` Step 12a).

## 11. Feature & UI Policies
- **Inventory** `docs/ALL_FEATURES.jsonl` (EN; `scripts/all_features/add.ps1`), `noLegal`-only in gitignored `docs/ALL_FEATURES_noLegal.jsonl`; specs record delivered capability there. **Showcase** `docs/FEATURES*.md`: written only by `/skill-release`; `noLegal` items only in the gitignored `docs/FEATURES_noLegal*.md`.
- Read `docs/COMMUNICATION_POLICY*.md` before modifying user-visible strings.
- **Dialog action pair**: `Widget.FastMediaSorter.Button.DialogConfirm` / `DialogCancel` / `DialogDestructive`, never a one-off cancel button (icon-only/selection/scan dialogs exempt).
- Every phone surface has a row in `app_v2/src/main/assets/help/help-map.json`.

## 12. Validation & Post-Change
- Evidence: `expected: X | actual: Y` for all checks; "should", "probably", "seems", "looks fixed" mean stop and run the check first.
- Close with `pwsh -NoProfile -File scripts/post-change.ps1 -File "<path>" -Target "<target>" -Description "<desc>" -ChangeType <Doc|Script|Config|Tooling|Kotlin|Xml|Mixed> [-Module <app_v2|wear>]`. Dirty tree: name the **whole** set (`-Files "a.kt,b.kt"`) with `-ScopeToFile`; omit it for release/CI.
- Exit **0** passed, **1** gate failed, **2** could not verify; read every `PASS WITH ADVISORIES` item. One dev-log entry and one `catalog_sync.ps1` run per ticket.
- Ladder: Doc - grep; Script - run if 5 s or less; Kotlin - `ff` + direct call; Python - syntax + test; config, layout, manifest - release (Rule 37).

## 13. Code Audit Protocol
- Apply `docs/CODE_AUDIT_PROTOCOL.md` on a new long-lived component, a lifecycle / coroutine / shared-state / Room / player / startup / DI / build change, a reported crash, ANR, OOM, jank or leak, and **every phase boundary of a multi-phase task**.
- Recurring finding -> mechanical gate; authoring rules, gates, commands, skills: `dev/RULE_AND_SKILL_AUTHORING.md`.
