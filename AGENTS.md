# FastMediaSorter v2 Agent Protocol

## 1. Source of Truth
- Codex and ZCode use **this file and the `dev/agent-rules/codex-*.md` files it names** as their repository contract. Do not read `CLAUDE.md`, `.github/copilot-instructions.md`, the other `dev/agent-rules/` files, or Claude-only lazy rules during ordinary work. Historical `CLAUDE.md` references in this contract identify the originating rule; they never require loading that file.
- Claude Code, Gemini CLI, and GitHub Copilot keep their own entry documents. Change a different runtime's contract only when that runtime is explicitly in scope.
- Universal conventions remain in the SZA canon. This repository is overlay B; change canon-owned rules in a canon session.
- **If you are not Claude Code, read §9 before acting.** Claude hooks do not protect your tool calls, and a pipeline named `/name` must be opened from `.claude/commands/<name>.md` before its first step.
- This page states every rule briefly; the full wording is part of the contract. **Read the matching file before touching its area:**

| Before touching | Sections here | Read |
|---|---|---|
| Kotlin, XML, UI, strings, settings, audit | §3, §8 | `dev/agent-rules/codex-code-and-ui.md` |
| tickets, statuses, queue, pipelines, chat | §3, §5 | `dev/agent-rules/codex-specs.md` |
| builds, tests, locks, closure, gates | §6, §7 | `dev/agent-rules/codex-build-and-locks.md` |
| shell calls, hooks, devices, identity, owned artifacts | §3, §9 | `dev/agent-rules/codex-runtime.md` |

## 2. Communication
- Language and tone: canon `rules/AUTHOR.md` "Language" + "Working style". House text style: canon `rules/DOCUMENTATION_CONCEPT.md` section 5; long dashes are banned in `.kt` too (CLAUDE.md Rule 19). No clock-time prefix.
- **Terse by default**: no narration of what was done or will be done between tool calls; an intermediate message is one line, only when the plan changes or a result is found; a final report uses the command's fixed form. Never shortens a gate refusal quoted verbatim or a report the owner asked for.
- **Owner statements are facts** (an agent is dead, a status, a free device, a passed build): act at once, never verify or ask to confirm; record `owner stated: <..>`. Limits: report a refusing gate verbatim; mention a contradiction met during the work in one line afterwards.

## 3. Core Rules
- Stack: Android, Kotlin 2.2.10, Java 17, Hilt, Room, Media3, Timber. The authoritative pins are the generated block in `CLAUDE.md` section 8 - do not restate a version here that the generator owns.
- Directories: `app_v2/`, `wear/`, `dev/`, `docs/`, `scripts/`, `temp/` (scratch/logs). Read-only zones, no exceptions (CLAUDE.md Rule 4): `V1/`, `v2_6/`, `spec_v2/`, `dev/archive/`.
- Temp (CLAUDE.md Rule 1): `temp/Sxxxx/`, or `temp/scratch/` with no ticket; no root writes. Fixed `temp/`-root names are declared only in `scripts/utils/temp-root-inventory.ps1`.
- Code: 2000 LOC ceiling, extract to `helpers/*Manager.kt` (CLAUDE.md Rule 2); no Activity logic (CLAUDE.md Rule 3); back up a file over 500 LOC under `temp/` first (CLAUDE.md Rule 5); naming `VerbNounUseCase`, `NounRepository`, `NounViewModel`, `NounVerbManager` (CLAUDE.md Rule 6); fix all warnings in touched files (CLAUDE.md Rule 7); read comments/KDoc first, never override one silently (CLAUDE.md Rule 8); comments EN-only, WHY not WHAT (CLAUDE.md Rule 9).
- No self-cost estimates (CLAUDE.md section 1): never write how long a change takes, its effort or its added lines. A size read off a real file stays.
- Never hand-edit `PLAN/spec-catalog.jsonl`, never rename an `Sxxxx_` prefix; mutate through `scripts/spec_catalog/*.ps1` (CLAUDE.md Rule 12). Fix a buggy project script, never work around it (CLAUDE.md Rule 13).
- No `BuildConfig.IS_*` flavor guards in `src/main/` (CLAUDE.md Rule 14). Keyboard, D-pad/TV and mouse on every interactive surface (CLAUDE.md Rule 16). `dagger.Lazy<T>`, `<ViewStub>`, release player/media on pause (CLAUDE.md Rule 18).
- No raw-int `PackageManager` flag overloads in `src/main` - `util/PackageManagerCompat.kt` (CLAUDE.md Rule 21).
- UI: `/ui-clarify` before implementation (CLAUDE.md Rule 10); a portrait layout edit needs the `res/layout-land/` edit (CLAUDE.md Rule 11); systemBars + displayCutout safe bounds (CLAUDE.md Rule 17); dialog buttons use `DialogConfirm`, `DialogCancel`, `DialogDestructive`; every phone surface has a row in `app_v2/src/main/assets/help/help-map.json`.
- A setting change regenerates `docs/settings/settings-manifest.json` + `docs/SETTINGS_REFERENCE*.md` and updates `docs/settings/settings-annotations.json` (CLAUDE.md Rule 22). New UI string: author `en`/`ru`/`uk` with the surface (CLAUDE.md Rule 30); use `scripts/utils/set-android-string.ps1`.
- Timber only (no `Log.d()`). `Sxxxx` ticket ids only in `BlockNeedUserTest` temporary debug logs.
- Next work comes from `PLAN/RELEASE_QUEUE.md` (CLAUDE.md 4): release package (section heading) ascending, then the owner's line order; then `Implemented` rows in `PLAN/RELEASE_READY.md`, then `--` parked lines, then unlisted. Quote package and line; state any deviation.
- Shell (CLAUDE.md Rule 24): `find` needs a concrete start path and `-maxdepth N`. (CLAUDE.md Rule 25) never run a `.ps1` directly in Bash - it returns **exit 0** on failure; use `pwsh -NoProfile -File ./a.ps1 <cmd>`. (CLAUDE.md Rule 26) never background a gate, closure facade, catalog mutator or fast `a.ps1` target. (CLAUDE.md Rule 27) no `/command` argument value in a Bash-tool `pwsh` call - write `//spec-dev`. (CLAUDE.md Rule 28) no PowerShell cmdlet, `node`/`npm`/`npx` or `& { .. }` in the Bash tool.
- Hooks (CLAUDE.md Rule 29): inventory `docs/AGENT_HOOKS.md`; a hook change edits it and `docs/NON_CLAUDE_RUNTIME_RULES.md` in the same change.
- Release freeze (CLAUDE.md Rule 36): while `release-freeze.ps1 -Verb Status` (`-Scope phone` or `wear`) shows another session's freeze, do not claim a new ticket.
- One release train (CLAUDE.md Rule 38): a Play release sends the phone track, `wear:production` and the changed listing as one review submission and the watch face in the same sitting; never several submissions in a row.
- Devices (CLAUDE.md Rule 35): `docs/DEVICE_FLEET.md` is the **only** home of a per-device permission - read it and match the serial before the first `adb` call. Free hand: test phone, emulators; no wipe, uninstall, system role or settings change on the owner's personal phone and VR headset, nothing the owner installed touched; guest phone read-only; never shut down or reboot the workstation, never kill a process this session did not start. Never restate a permission.
- Closing gates (CLAUDE.md section 4) run in `update.ps1`, `close.ps1` and `bulk-update.ps1`; satisfy a refusal, never re-stamp or retry. Mechanisms: `.claude/rules/spec-catalog.md` section `## Closing gates`, which a runtime without path-scoped rule loading reads whole at start.
  - Block* note (S2581): entering `Block*` needs `-StatusNote`; `BlockByOtherTask` also a literal `Blocker: Sxxxx` token or `**Depends on:**` line.
  - Carried open item (S1607): `Implemented`/`Verified` need each research item `Resolved` or `Carrier: Sxxxx`.
  - Recorded audit (S2298): `Verified` needs a non-empty `## Last Audit`.
  - Present probe (S2324, S2934): `BlockNeedUserTest` needs a one-line `Timber.d("Sxxxx: ..")` probe or a baseline row.
  - Absent probe (S4270): leaving `BlockNeedUserTest` removes the probes and refuses while one remains.
  - Unique section heading (S2357): each `## ` heading unique inside its level-1 block.
  - Audit block (S2367): `BlockNeedUserTest` needs the `## Last Audit` block too.
  - Open manual check (S1899): an unticked `- [ ]` audit line scores `BlockNeedUserTest`, not `Verified`.
  - A found problem ends `BlockNeedUserTest`: in the same action `update.ps1 -Id Sxxxx -Status <Broken|Partial|In Progress|Approved|Draft> -StatusNote '<finding + next step>'`.

## 4. Research Order
1. `dev/PROJECT_OPERATIONS_INDEX.md`
2. Specs: `scripts/spec_catalog/select.ps1 -Id Sxxxx -Format json`
3. Kotlin classes: `dev/CATALOG/scripts/query.ps1` before global grep.
4. Docs: `docs/ARCHITECTURE.md`, `docs/DEV_OPS.md`, `dev/TECH_REQUIREMENTS.md`, `dev/FLAVOR_DEVELOPMENT_RULES.md` - one call per document through `scripts/utils/read-window.ps1 -Id <Sxxxx> -Path <doc>`, never several combined in one call.
   Which capability is live in which flavor: `docs/FLAVOR_MATRIX.md` - generated from `productFlavors` by `scripts/docs/generate-flavor-matrix.ps1`, enforced by `scripts/quality/assert-flavor-matrix-docs.ps1`. Never restate the grid or the flavor list from memory.
5. Document-registry loop: mandatory at task start, material scope change, phase boundary, and before final response - see `.claude/skills/document-registry/SKILL.md`.

## 5. Skill Routing (command bodies live in `.claude/commands/<name>.md`)
- A `/name` is the file `.claude/commands/<name>.md`: **read it in full before the first step** and follow it literally; companions `.claude/reference/<name>.md` only when it says so, skeletons in `.claude/templates/`. Resolve any generated alias (Latin, Cyrillic, ЙЦУКЕН, `/arc`, `/арк`, `/фкс`) to its canonical command.
- Smallest first: `/quick` (tiny fix, no spec/build), `/skill-fix` (fast bug/UI fix or no-gradle tweak), then the `/spec*` lifecycle. `/release`, `/skill-release`, `/build`, `/git`, `/verify` and the rest: `dev/agent-rules/codex-specs.md`.
- Unattended batches: `scripts/utils/run-spec-queue.ps1`; MONO (`-m`): `.claude/reference/mono-mode.md`.

## 6. Workflow & PowerShell
- **Plateau workflow:** ordinary work proceeds from the current files, active ticket, and owner instruction. Do not inspect branch, commits, dirty-tree state, or history. Git is relevant only to an explicitly requested GitHub, CI, or release task.
- Multi-step: follow `dev/AGENT_WORKFLOW.md` (5 steps).
- After changes (except `/skill-fix`): run `.\scripts\add_to_dev_log.ps1`.
- Kotlin changes: sync catalog via `scripts/catalog_sync.ps1 -Module <app_v2|wear>`.
- Close with `scripts/post-change.ps1 -File <p> -Target <t> -Description <d> -ChangeType <Doc|Script|Config|Tooling|Kotlin|Xml|Mixed>`; on the always-dirty tree `-Files "a,b"` + `-ScopeToFile` (omit for release/CI).
- Locks (CLAUDE.md Rule 23): before a source edit run `scripts/utils/enter-code-lock.ps1 -Files "<paths>" -Reason "..."` (`PLAN/`, `temp/` exempt); the window is the edit only, release with `scripts/utils/exit-code-lock.ps1`. Exit **4** = queued: run `scripts/utils/wait-for-lock-turn.ps1 -Name <domain> -Reason "..." -Handoff <printed path>` in the background and edit only after the grant; drop an intent with `scripts/utils/withdraw-lock-ticket.ps1 -Name <domain>`. Gradle scripts take `Enter-BuildLockOrExit -Domain <..>`.
- Agent chat never decides a lock, ticket or verdict; post only phase start, stage boundary, abandonment.
- Detekt-clean-first: lines `<=120`, no bare numeric literals, never `@Suppress` a baselined finding (CLAUDE.md Rule 19).
- Background above 120 s (CLAUDE.md Rule 6): `a.ps1 d/db/dav/cd/nd/nl/r/fu`. In the foreground: `fk/fkn/fc/fr/dq` and `assert-detekt` run 14-21 s on a warm daemon, `fg` runs 47 s, `fw/fwr/fwu` 2 s / 1 s / 11 s - read the verdict in the same turn.
- PowerShell: `-NoProfile`, write `$` literally; before `exit N` use `Write-Error $msg -ErrorAction Continue` (`scripts/quality/assert-exit-contract.ps1`).
- Subagents: explicit `tools:` allowlist without MCP tools; model tier named (CLAUDE.md Rule 31). No new Compose `setContent { .. }` under `app_v2/src/main` (CLAUDE.md Rule 32). A new gate names its scope, per ticket or release (CLAUDE.md Rule 33).

## 7. Validation
- Record `expected: X | actual: Y` with command and exit code (CLAUDE.md Rule 15); "should", "probably", "seems", "looks fixed" mean run the check first.
- **Between releases only the fast tier** (CLAUDE.md Rule 37): **set `FMS_TIER=Fast` first**; check with `.\a.ps1 ff -Files "<paths>"` and a direct call. Every build, test and lint target is release-tier. Report "not built, not tested until the release" and list each skipped rung as a `RELEASE` audit item with its command. Only exception: an unattended queue pass runs `commands.compileCheck` once.
- A `wear/` change needs `fw`, `fwr`, `fwu` at the release - phone targets exit 0 without compiling it. Flaky tests are quarantined, never retried to green.

## 8. Code Audit Protocol
- Apply `docs/CODE_AUDIT_PROTOCOL.md` on any **audit trigger**: a new long-lived component; lifecycle, coroutine, shared-state, Room, player, network, startup, DI or build/manifest/R8 change; reported crash/ANR/OOM/jank/leak; every **phase boundary** of a multi-phase task, before the next phase.
- Delete orphaned code and resources in the same change and prove reflection, serialization, DI, manifest and dependency changes on the minified variant (CLAUDE.md Rule 20).

## 9. Non-Claude Runtimes (Codex, Gemini, Copilot, ZCode)
No Claude hook, command injection or subagent runs for you; you owe that half by hand.

### 9.1 What does not run for you
- **Read `docs/NON_CLAUDE_RUNTIME_RULES.md` first** - the only home of the rules no hook will enforce for you; mechanisms in `docs/AGENT_HOOKS.md`.
- Open each command file yourself (§5). No subagents: work inline and keep the role file's limits (researcher and device operator never edit product code).
- Builds, flavors, gates, devices or release: read `.claude/agent-memory/android-rd-specialist/MEMORY.md` first.
- **Identity first** (CLAUDE.md Rule 34): set `FMS_AGENT_ID` once for the whole session, plus `FMS_AGENT_RUNTIME` and `FMS_AGENT_MODEL`, in your process only (`$env:FMS_AGENT_ID = '<id>'`), **never** `setx` or a User/Machine-scope write. Check: `scripts/utils/agent-chat.ps1 -Verb Whoami`.
- Post your own chat lines: `pwsh -NoProfile -File scripts/utils/agent-chat.ps1 -Verb Post -Kind session -Note "session started (<your runtime>)"` and `-Note "session ended (<reason>)"`.
- Pass `-NonInteractive` or close stdin, and wait for every child process.
- Document registry: use it when a task changes maintained documentation or a public page.

### 9.2 The development artifacts, and the script that owns each
Never hand-edit a generated or script-owned file. Tickets, release plan - `scripts/spec_catalog/`; class catalogue `dev/CATALOG/` - `scripts/catalog_sync.ps1`; registry - `scripts/document_registry/`; `docs/ALL_FEATURES.jsonl` - `scripts/all_features/add.ps1` (`docs/FEATURES*.md` only by the release pipeline); `dev/CHANGELOG.md` - `scripts/add_to_dev_log.ps1`. Never edit a harness script body (configure `.sza-profile.json`). Full list: `dev/agent-rules/codex-runtime.md`.

### 9.3 Session kickoff

Paste this at the start of a Codex, Gemini or ZCode session, or when the runtime has been reset:

```text
Read, in this order, before doing anything: AGENTS.md (this is the complete Codex/ZCode contract; open
the dev/agent-rules/codex-*.md file its table names before touching an area),
docs/NON_CLAUDE_RUNTIME_RULES.md (the rules nothing will enforce for you),
dev/PROJECT_OPERATIONS_INDEX.md. You have no hooks, no slash commands and no subagents: a pipeline
named /name is the file .claude/commands/<name>.md and you must read it in full before its first step
of THAT stage - not every stage's driver up front. Cap every exec_command at max_output_tokens 2000,
read only what your path needs, and check the context at each stage boundary (NON_CLAUDE_RUNTIME_RULES
rules 17-19); one read-window.ps1 read per exec command, never chained with `;`. Wait for a build, lock or gate in ONE blocking call - never a
Start-Sleep or Wait-Process -Timeout loop across turns.
If you are resuming a named ticket Sxxxx, check temp/Sxxxx/handoff/ first: read only the newest file
there instead of rebuilding the ticket's state from the research-order list below.
Run every PowerShell script as `pwsh -NoProfile -File <path>` and read its exit code before claiming
anything. Chat with me in Russian; write files, code, comments and commit messages in English.
Start from the owner's stated ticket or task; use the release queue only when the owner asks what to do next.
```

The closing instruction is deliberate: it ends in a cheap, checkable answer, so a runtime that skipped the reading is visible immediately.
