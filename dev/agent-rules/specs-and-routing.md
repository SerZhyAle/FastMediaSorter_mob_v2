# Agent rules - Specs, queue and command routing

Part of the repository rules: the original wording of the `CLAUDE.md` statements for this area, verbatim as of 2026-11-25. `CLAUDE.md` states each rule briefly and keeps its number; the section and rule numbers below are the ones other files cite. Paths are repository-root relative. A change to a rule edits both places.

## Section 1 - Communication and Style

- **Language & tone**: one home, canon `rules/AUTHOR.md` "Language" + "Working style". Ask if ambiguous.
- **House text style** and its scope: one home, canon `rules/DOCUMENTATION_CONCEPT.md` section 5 "House text style". Repo extension past that scope: long dashes are banned in `.kt` too (Rule 19, gate `scripts/quality/assert-neuroslop.ps1`).
- **Timestamps** and **brevity on request**: one home, canon `rules/AI_USAGE.md` section 7 - no clock-time prefix, and `caveman` compresses prose only, never a check or a gate's reason. Repo trigger: `/caveman`.
- **Terse by default**: no narration of what was done or will be done between tool calls; an intermediate message is one line, only when the plan changes or a result is found; a final report uses the command's fixed form. Never shortens a gate refusal quoted verbatim or a report the owner asked for.
- **Owner statements are facts**: what the owner states about project state - an agent or session is dead, a ticket has a status, a device is free, a build passed - is acted on at once. Never verify it with a script, log, chat, process or catalog read, and never ask him to confirm it; if it is wrong, the responsibility is his. Two limits: a refusing gate is reported verbatim, not worked around; a contradiction met while doing the work itself is mentioned in one line after the request is done.
- **Spec Writing**: Lists over tables (tables only for 3+ columns). No pseudographics. No self-evident links. One idea per bullet. No section summaries. Draft specs exempt.
- **No self-cost estimates anywhere in planning output**: never write how long a change will take, how much effort it is, or how many lines it will add - no hours, no `~150 LOC`, no `Line budget` column, no "estimated phases", in a spec, a phase file, a plan or a chat reply. There is no budget these numbers feed, so each one is output nobody reads. Describe what a change **is** - which files, which layers, which gates it trips - never what it will **cost**. A size read off disk is untouched by this - it measures a real file rather than predicting one.

## Section 3 - Skill Routing

Every skill's own `description` is injected fresh each turn (see the "Available skills" system reminder) - do not restate it here. This section holds only what that injection cannot supply on its own: the owner's short aliases, and the size-tier ordering across commands whose descriptions overlap.

- **Short aliases are generated command files.** Fourteen hand-typed commands each answer to `/sd`, `/сд` and `/ыв` - real files under `.claude/commands/`, generated from `commands.aliases` in `.sza-profile.json` by `scripts/utils/generate-command-aliases.ps1`, never hand-written or hand-edited; `/arc` = `/spec-arc` is one of them. Why a file and not an alias field: `.claude/rules/command-authoring.md`.
- **Size tier, smallest first:** `/quick` (single string/typo/design tweak, no spec/build) -> `/skill-fix` (fast bug/UI fix, and the doc/config/script tweak that needs no gradle; skips doc/git/build/dev-log/spec) -> `/spec-next`/`/spec-do` (full ticket pipeline; `/spec-next [-m]` is `/spec-all [-m]` on the queue head, `/spec-do` loops the queue with no stop - it idles, re-checks, and runs until the operator stops it). Try the smallest tier first. Nudged by `.claude/hooks/nudge-small-task-tier.ps1` - advisory, not a process control.
- **Unattended batches run as processes, not as one long session.** `scripts/utils/run-spec-queue.ps1` runs `/spec-all` for the next `PLAN/RELEASE_QUEUE.md` ticket in a fresh child process and repeats; 2-3 instances may run in parallel (`-Instance b`); `-ModelPolicy shape` (every instance) picks the model from the spec's own `**Complexity:** light|medium|hard` line (`.claude/rules/spec-catalog.md` "Complexity level"). What each instance LAUNCHES is `runner.instances` in `.sza-profile.json`, never a script edit. Prefer it over `/spec-do` unattended; `/spec-do` stays interactive. `.\a.ps1 r0` is a pq worker here; MONO (`-m`): `.claude/reference/mono-mode.md`. Principle: canon `rules/AI_USAGE.md` section 3; mechanism: `.claude/rules/command-authoring.md`.
- **Device-free sibling of `/spec-all`:** pick `/spec-code` when no device is attached, the connected device belongs to another session, or the owner's phone must not be touched; pick `/spec-all` when a device is available and the ticket's acceptance is on-device.

**Command file shape.** Driver at `.claude/commands/<name>.md`, companion at `.claude/reference/<name>.md`, verbatim skeletons in `.claude/templates/` - neither of the last two under `.claude/commands/`, where every file is an invocable command. Detail: `.claude/rules/command-authoring.md` (loads with any file under `.claude/commands/`).

## Section 3.1 - Auto-capture of out-of-scope findings

- At **any** stage - research, development, audit, code review, device test, log analysis - when you discover a problem meeting ALL three conditions, invoke the `/spec-draft` procedure to park it, without asking:
  1. Unrelated to the current task/ticket (out of scope).
  2. Not trivial enough to fix on the spot (more than a one-liner, or fixing now would derail current work).
  3. Requires its own research and execution.
- Before creating: dedup-check by symptom (`scripts/spec_catalog/search.ps1`); if an open ticket already covers it, reference that id instead of drafting a duplicate.
- Batch discovery: a general log analysis / audit / review surfacing several qualifying problems → one `/spec-draft` per distinct problem (after dedup).
- Non-disruptive: park it, report `parked: Sxxxx <slug>` in chat, then resume the original task. Never switch the active ticket because of a parked finding.
- Do NOT park: in-scope work, trivial fixes (do them inline - a change confined to one script or one rule line whose fix is known counts as trivial), cosmetic nitpicks not worth a ticket, or already-ticketed issues. A ticket the owner asks for is still written.
- Read-only contexts (e.g. `android-solution-researcher`) cannot mutate the catalog: instead list the qualifying findings as `/spec-draft` candidates in the report for the caller to capture.

## Section 4 - Spec Catalog

- Specs: `PLAN/Sxxxx_<slug>.md`. Directory: `PLAN/Sxxxx_<slug>/`.
- Journal: `PLAN/spec-catalog.jsonl` (never hand-edit). CLI: `insert.ps1`, `update.ps1`, `select.ps1`, `delete.ps1`.
- Status header sync: catalog mutators update the first `**Status:**` line in spec file automatically.
- **Gated transitions** (`Assert-ClosingGates` in `_lib.ps1`, run by `update.ps1`, `close.ps1` and `bulk-update.ps1`): every entry INTO a `Block*` status needs `-StatusNote '<reason>'`, and `BlockByOtherTask` a literal `Blocker: Sxxxx` token; `Implemented` / `Verified` need every research item `Resolved` or carrying `Carrier: Sxxxx`; `Verified` and `BlockNeedUserTest` need a non-empty `## Last Audit` block; `BlockNeedUserTest` needs a probe in `app_v2`/`wear` or a row in `scripts/quality/blockneedusertest-probe-baseline.txt`, each probe alone on its own line, and leaving that status needs every one of them gone from source; every gated transition needs each section heading unique inside its level-1 block; an unticked `- [ ]` line in the audit is `MANUAL` and scores `BlockNeedUserTest`, not `Verified`. Gates: `scripts/spec_catalog/check-*.ps1`. Each gate's incident, measurement and exact fix: `.claude/rules/spec-catalog.md` (loads with any `PLAN/` file).
- **A found problem ends `BlockNeedUserTest`**: that status means "the verdict is not in yet", never "a known defect is parked here". On any finding move the ticket in the same action - `update.ps1 -Id Sxxxx -Status <Broken|Partial|In Progress|Approved|Draft> -StatusNote '<the finding, and what must happen next>'` - so it returns to `PLAN/RELEASE_QUEUE.md`; never write the finding into the spec and leave the status alone, and never re-close for a re-test while the finding is open.
- Statuses: Draft, Approved, Tactical, In Progress, Implemented, Verified, Partial, Broken, Block*, Archived (soft-delete).
- Priority: 0..100 (default 50).
- **Release plan - two files, split by "is there work left".** `PLAN/RELEASE_QUEUE.md` = work still left (every status below `Implemented`, blocked included). `PLAN/RELEASE_READY.md` = finished content (`Implemented`, `Verified`, `BlockNeedUserTest`); all three archive at the release. The package is a **section heading**, never a column on the row.
- **The queue decides what gets worked on next - always recommend from it, and obey it.** Package ascending, then the owner's line order inside it; catalog `priority` is only a tiebreak for tickets neither file lists. A deviation needs a stated reason. Catalog owns STATUS, the two files own ASSIGNMENT + ORDER - every catalog write reconciles both; no other script may reorder lines or re-home a row. Enforcing scripts: `scripts/spec_catalog/spec-next-preflight.ps1`, `release-plan.ps1`, `release-queue.ps1` (`-Reconcile`/`-Validate`/`-List`/`-SetCurrent`/`-Ship`).

## Section 5 - Research Order

1. `dev/PROJECT_OPERATIONS_INDEX.md` (Workspace routing & Feature-to-Path Map).
2. Specs: `scripts/spec_catalog/select.ps1 -Id Sxxxx -Format json`.
3. Kotlin classes: `dev/CATALOG/scripts/query.ps1` before global grep.
4. Docs: `docs/ARCHITECTURE.md`, `docs/DEV_OPS.md`, `docs/TECH_STACK.md`, `dev/TECH_REQUIREMENTS.md`, `dev/FLAVOR_DEVELOPMENT_RULES.md` (mandatory for non-standard flavors), `docs/DEVICE_FLEET.md` (mandatory before any on-device action).
5. Document-registry loop: mandatory at task start, material scope change, phase boundary, and before final response - see `.claude/skills/document-registry/SKILL.md`. Before fixing an approach, consult `dev/REFUTED_APPROACHES.md`.
6. Multi-step: read `dev/AGENT_WORKFLOW.md`.

## Rule 31 - Subagent model routing

Subagent model routing: one home, canon `rules/AI_USAGE.md` section 3 - the built-in `general-purpose` agent has no definition file and so cannot be pinned at all; name the tier at the call site. Repo's pre-pinned agents: `android-solution-researcher` / `repo-mechanic` / `friendly-android-doc-writer` for mechanical, search, doc and lookup work; `android-kotlin-developer` / `android-rd-specialist` for design and Kotlin.

## Rule 34 - Agent chat

Agent chat - the descriptive layer beside the locks, under `temp/AGENT-CHAT/`. The scripts write most of it on their own; the model owes exactly three lines, all through `scripts/utils/agent-chat.ps1 -Verb Post`: a phase start (`/spec-dev`), a stage boundary (`/spec-all`) and giving work up with a reason (`-Kind abandon`). `-Verb Read|Find|Status` (`..ps1 chat ..`) is the explicit look. **Trust rule:** the chat decides nothing - no lock, queue or lease branches on it, and no verdict that reaches a spec or a gate may rest on a finding someone else wrote; a finding relieves you of repeating cheap idempotent WORK, never of reporting. **Every agent speaks under a nickname** (`agent-chat.ps1 -Verb Whoami`) over an identity that is never empty and is inherited by subagents; the owner reads names, scripts compare ids only. What the chat holds, where it is read, the identity chain, the hookless-runtime setup, the five liveness signals, retention and the contract suite: `.claude/rules/agent-chat.md` (loads with the chat files) and `docs/DEV_OPS.md` "Agent chat".
