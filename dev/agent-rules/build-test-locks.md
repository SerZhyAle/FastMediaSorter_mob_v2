# Agent rules - Builds, tests, locks, closure and audits

Part of the repository rules: the original wording of the `CLAUDE.md` statements for this area, verbatim as of 2026-11-25. `CLAUDE.md` states each rule briefly and keeps its number; the section and rule numbers below are the ones other files cite. Paths are repository-root relative. A change to a rule edits both places.

## Section 6 - Proactive Research and Parallelism

- **Web Search**: autonomy is canon (`rules/AI_USAGE.md` section 1). Repo's preferred sources: developer.android.com, kotlinlang.org, GitHub issues, StackOverflow.
- **Parallel Subagents**: Concurrently run independent tasks (e.g. a catalog query alongside a docs sweep, or two independent file searches). **Never more than one gradle-backed invocation at a time IN ONE BUILD DOMAIN** - a build, a compile check, detekt, the unit suite. Rule 23 orders the second one mechanically through that domain's lock; parallelise everything that does not touch gradle. Since S2109 the two modules are separate domains and their checks may genuinely run at once, so "one gradle call at a time" means one per module, not one per machine.
- **Background long jobs - the 120 s threshold**: the two-sided rule is canon (`rules/AI_USAGE.md` section 1); this repo pins the boundary to the Bash tool's own foreground timeout and names the targets. **Above it, background**: `d/db/dav/cd/nd/nl/r/fu` - a cold gradle daemon exceeds the timeout. **Below it, do not**: `fk/fkn/fc/fr/dq`, `assert-detekt`, `fg` and the three wear targets `fw/fwr/fwu` (`docs/BUILD_TEST_FAST_PATH.md`, "Foreground or background") - wait and read the verdict in the same turn. Enforced by Rule 26.
- **Cost discipline**: canon `rules/AI_USAGE.md` section 3. Repo playbook: `docs/AGENT_COST_PLAYBOOK.md` - `/compact` at task boundaries, `/clear` on task switch, raw artifacts to `temp/Sxxxx/` (or `temp/scratch/`), the Maestro MCP server only for exploratory UI walks (`adb.ps1`/Maestro flows first).
- **Subagent MCP isolation**: canon `rules/AI_USAGE.md` section 3 requires it; the repo mechanic is an explicit `tools:` frontmatter allowlist omitting every MCP tool name - omitting `tools:` entirely grants the parent's full set, MCP included. (`enable_mcp_tools` is not a real Claude Code option - do not use it.)

## Section 9 - Common Commands

- Build: `.\a.ps1 d` (fast reusable debug APK), `db` (fast debug no-zip), `dav` (debug APK with timestamped app version), `dq` (quiet), `cd` (clean debug), `nd`/`nl` (noLegal debug/release), `r` (release AAB - builds in a dedicated git worktree, not the main checkout; driven by `/skill-release`), `bf` (build failure structured digest).
- Checks: `.\a.ps1 fk` (Kotlin compile, standard), `fkn` (Kotlin compile, noLegal), `fr` (resources/manifest), `fc` (code + resources), `fg` (fast static gates batch in one process, `-IncludeDetekt` opt-in; pass `-Files "<your set>"` - a bare run judges every session's work), `ch` (typos & lint), `ss` (unresolved specs), `ivn` (install noLegal debug APK).
- Tests: `.\a.ps1 fu` (full unit suite - takes the `Build.Phone` domain per Rule 23; never call `gradlew.bat` directly). kapt recovery: `scripts/utils/recover-kapt-stall.ps1`.
- **Your own change, your own test classes:** `fu` / `-Mode Unit` with no `-Tests` runs the whole suite and holds `Build.Phone` throughout while siblings queue; `-Tests "*YourThingTest"` is an order of magnitude cheaper. Price and per-change-type map: `docs/BUILD_TEST_FAST_PATH.md`.
- **Wear module has its own three targets, and the phone ones do not cover it:** `fw` (Kotlin compile), `fwr` (resources/manifest), `fwu` (unit suite). `fk`/`fkn`/`fr`/`fc`/`fu` all check `app_v2` and exit 0 without compiling a single watch file, so quoting one under a `wear/` change records a verdict about the other module. Every fast check prints a `subject: module=.. flavor=..` line; read it before quoting the exit code.

## Section 9 - Fast tier only between releases

- **Fast tier only between releases (Rule 37).** In an agent shell `a.ps1` refuses every build, compile, test and lint target below with exit 6; the release run sets `FMS_TIER=Release`. The check for your change is `.\a.ps1 ff -Files "<paths>"`.

## Rule 23 - Concurrent-agent build and code locks

Concurrent-agent build/code locks, **split by domain**: the design has one home, canon `rules/DEVELOPMENT.md` section 10. This repo owns the scripts, the codes and the domain set, `locks.domains` in `.sza-profile.json`: `Build.Phone`, `Build.Wear`, `Code.Phone`, `Code.Wear`, `Code.Scripts`, `Code.Fixture` (lock tests). Never declare a domain - pass the changed set and let it map: `enter-code-lock.ps1 -Files "<paths>" -Reason "<ticket/skill>"`; a gradle entry point acquires via `Enter-BuildLockOrExit -Domain <..>` and releases after success or failure. Hand-edited trees all need the lock; `PLAN/` and `temp/` are the two exemptions, so a set confined to them exits 0 with nothing to release. Exit **4** = queued, not your turn: run `scripts/utils/wait-for-lock-turn.ps1 -Name <domain> -Reason "<why>"` as a **background** task with the printed `-Handoff <path>`, keep doing lock-free work (reading, research, specs, catalog, log analysis), and edit only after the grant. A short fast check answers a busy `Build.*` domain the same way (`FMS_LOCK_BLOCK=1` opts out). **The window is the edit and nothing else:** open it immediately before a step's first edit and release it with your own `exit-code-lock.ps1` at that step's last file - verification, builds, the unit suite, the `post-change.ps1` batch, the dev log and the catalog all run unlocked. Withdrawing a dropped intent (`withdraw-lock-ticket.ps1`, `.\a.ps1 uqb` / `uqc`) and inspecting the order (`lock-status.ps1 -Queue`), the per-path domain table and every measurement behind these choices: `docs/DEV_OPS.md` "Concurrent-agent locks" and its "Rule 23 history" section.

## Rule 26 - No fire-and-forget verdict

No fire-and-forget verdict: one home, canon `rules/AI_USAGE.md` section 1, refused by the plugin's `guard-fire-and-forget.ps1`. Never pass `run_in_background` to a gate, a closure facade or a catalog mutator - `post-change.ps1`, `close-and-log.ps1`, any `assert-*.ps1`, the `spec_catalog`/`document_registry`/`all_features` CLIs, `add_to_dev_log.ps1`, `catalog_sync.ps1`, or a fast `a.ps1` target (`fk/fkn/fc/fr/fg/dq/ch/ss/bf`). A long job on the same command line (`gradlew`, `a.ps1 d/db/dav/cd/nd/nl/r/fu`) overrides the block, because backgrounding *that* is required by Rule 6. Coverage limit: `docs/AGENT_HOOKS.md` (Rule 29). (External: the guard hook ships with the sza plugin, outside this repository.)

## Rule 33 - Gate placement

Gate placement - per ticket or per release scope: one home, canon `rules/DEVELOPMENT.md` section 15 ("Place a gate by its subject") - the four-part test, both corollaries, and the rule that a new gate names its scope class at birth. Repo wiring: **release scope** is `scripts/quality/assert-release-scope-gates.ps1`, step 0.4 of `/spec-prerelease`; **per ticket** is `scripts/post-change.ps1` and `.\a.ps1 fg`. Unnamed still means per-ticket here; the release-scope runner's refusal carries the measurement that created the two classes. A `basis: seeded` registry record names an open owner ticket (`scripts/quality/assert-gate-placement.ps1`).

## Rule 36 - Release freeze

Release freeze - a sweep judges the whole tree (Rule 33), and Rule 23's per-edit domains cannot hold one still. `scripts/utils/release-freeze.ps1` (`-Scope phone|wear`: one freeze per sweep, so the two sweeps run side by side) marks the `temp/` root and stops the queue until the sweep's verdict; `.claude/hooks/guard-release-freeze.ps1` then refuses one thing - claiming a ticket not already in flight. Never refused: the holder, a ticket under way, `PLAN/`, `temp/`; with no marker nothing changes. It ends on release, on the owner session dying, or at its expiry. Mechanism and measurement: `docs/DEV_OPS.md` "Release freeze".

## Rule 37 - Fast tier between releases

Fast tier between releases: canon `rules/TESTING_AND_QA.md` section 2 (owner order). No full build and no check over 5 s: check a ticket by inspection, `a.ps1 ff` (also `post-change.ps1` here) and a direct call of what changed; report "not built, not tested until the release" and list each skipped rung as a `RELEASE` audit item with its command. One exception, unattended queue passes only: the profile's `commands.compileCheck`, once (`.claude/runner/silent-mode.md`). A check's class is `scripts/quality/gate-tiers.json` (`generate-gate-tiers.ps1`, from the gate journal; no recorded time = release). The release runs everything: `FMS_TIER=Release` or `-Tier Release`, `/spec-prerelease` step 0.4 (`assert-release-scope-gates.ps1` incl. `assert-release-tier-closure.ps1`), the full build, `fu`, `fl`. Measured times: `docs/BUILD_TEST_FAST_PATH.md`.

## Section 12 - Validation and Post-Change

- The evidence rule has one home, canon `rules/DEVELOPMENT.md` section 5 / `rules/INVARIANTS.md` 7. Repo form: record `expected: X | actual: Y` for all checks. Red-flag words that mean you are about to claim without proof: "should", "probably", "seems", "looks fixed", "I think it passes" - stop and run the check first.
- Mechanical closure: `pwsh -NoProfile -File scripts/post-change.ps1 -File "<path>" -Target "<target>" -Description "<desc>" -ChangeType <Doc|Script|Config|Tooling|Kotlin|Xml|Mixed> [-Module <app_v2|wear>]`. Use `Tooling` for one set spanning build/config files and repo scripts; source-specific gates require matching files in the set. Skills SHOULD route mechanical closure through this facade instead of hand-rolling each step.
- Dirty-tree closure: name the **whole** changed set - `-Files "a.kt,b.kt"`, or `-File` for one - then add `-ScopeToFile` so every scoped gate judges that set. detekt fails only on findings in the set, and the count-ratchet gates judge a FATAL per-file delta against HEAD, not a project-wide count. Only repo-wide re-renders stay advisory. A **fixed-input** gate is the third shape: FATAL when a file it declares as an input is in the set, advisory (child exit 3) when none is. Which gate is in which class: `docs/DEV_OPS.md`. Omit `-ScopeToFile` for release/CI. Naming one file while changing four certifies one file.
- Closure verdict and exit codes: `post-change: PASS (..)` is printed only when every gate passed; an advisory gate that found something prints `PASS WITH ADVISORIES (n)` and names each one - read it, `PASS` followed only by its parenthesis of counts is the only clean verdict. Exit codes: **0** passed, **1** a gate failed, **2** could not verify (invalid, absent or unexpanded file argument; missing tooling). A caller must distinguish 1 from 2. The gates run before the mutating steps, so a failed closure writes no changelog row and re-running after a fix produces exactly one; re-running a closure that passed with advisories also leaves exactly one row. The dev-log guard's reuse conditions: `docs/DEV_OPS.md`.
- Journaling granularity: one dev-log entry per logical change/ticket, not per touched file (batch multi-file changes via `close-and-log.ps1 -DevLogs`); run `catalog_sync.ps1` once per ticket, not per `.kt` edit.
- Validation Ladder (a rung over 5 s is release-tier, Rule 37: between releases it is a `RELEASE` item, not a run):
  - Doc: Grep for content.
  - Script: Run it, exit 0, when it takes 5 s or less.
  - Config: Target build passes - at the release.
  - Kotlin/Java: `.\a.ps1 ff -Files "<paths>"` plus a direct call of what changed; `fk`, `fc`, `--tests`, `d` are release-tier.
  - Python: Syntax check + test.
  - Layout/manifest: the `resource-link-gate` (canon `rules/DEVELOPMENT.md` section 15) links the changed resources in the release closure, `assert-release-tier-closure.ps1`.

## Section 13 - Code Audit Protocol

- Full protocol: `docs/CODE_AUDIT_PROTOCOL.md` (layered audit, evidence ladder, per-layer checklists) - apply it whenever an audit trigger fires, do not re-derive the checks; use the cheapest evidence rung that matches the risk.
- Triggers: any new long-lived component, any lifecycle / coroutine / shared-state / Room / player / startup / DI / build change, any reported crash, ANR, OOM, jank or leak, and **every phase boundary in a multi-phase task** - audit the finished phase before starting the next (`/spec-dev` does it per phase; do it by hand outside it). The full trigger list and why the boundary audit is mandatory: `.claude/rules/android-source.md` (loads with any `app_v2/` or `wear/` file).
- Recurring finding -> mechanical gate (`scripts/quality/assert-*.ps1`), per Rule 19/20 and Layer 8. Authoring a rule, gate, command or skill: `dev/RULE_AND_SKILL_AUTHORING.md`.
