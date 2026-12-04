# FastMediaSorter v2 - GitHub Copilot Instructions

**Read `docs/NON_CLAUDE_RUNTIME_RULES.md` first.** It holds the rules Claude Code refuses at the tool call and nothing refuses for you, plus the closure check that catches what you missed. Everything below assumes you have.

## 1. Browser / Web Access
- Browse via MCP playwright (`navigate` → `snapshot` / `take_screenshot`). Never `fetch_webpage`.

## 2. Style & Communication
- Chat: RU. Code/Docs/Logs/Commits: EN. Dry, concise.
- Owner statements are facts: what the owner states about project state - an agent or session is dead, a ticket has a status, a device is free, a build passed - is acted on at once. Never verify it with a script, log, chat, process or catalog read, and never ask him to confirm it; if it is wrong, the responsibility is his. Record it as evidence `owner stated: <..>`. Two limits: a refusing gate is reported verbatim, not worked around; a contradiction met while doing the work itself is mentioned in one line after the request is done.
- Ellipsis / Dash / Ё (documentation prose & user-visible UI text ONLY): use `..` (never `...`), plain hyphen `-` (never `-`, `–`, `―`), and RU Ё/ё where grammatically correct. Never enforce these typography rules in code, technical specs, commands, logs, or chat.
- Caveman Mode: trigger `/caveman` / `be brief`. RU chat, EN code, drop filler.
- Spec Writing: lists over tables (tables only 3+ columns); no pseudographics; no self-evident links; one idea per bullet; no section summaries; Draft specs exempt.
- No self-cost estimates in any planning output (CLAUDE.md section 1): no time, no effort, no predicted line count, in specs, phase files or chat. Sizes measured off a real file (2000-LOC ceiling, 500-LOC backup threshold) are not estimates and stay.

## 3. Skill Rules (Mandatory Slash Commands)
- Each `/name` is the file `.claude/commands/<name>.md` - that file is the whole procedure, so read it in full before the first step. Companions for the six largest pipelines: `.claude/reference/<name>.md`; verbatim skeletons: `.claude/templates/`. `.github/prompts/` was retired - the Copilot prompt mirrors had drifted beyond parity and were deleted.
- `/quick`: minor fix (design, typo, 1 string), skip spec/build; update `dev/CHANGELOG.md`.
- `/skill-fix`: fast bug/UI fix, and the doc/config/script tweak that needs no gradle; skip doc/git/build/dev-log/spec; local validation only.
- `/spec*`: spec lifecycle (`/spec`, `/spec-all`, `/spec-tech`, `/spec-update`, `/spec-dev`, `/spec-check`, `/spec-fix`, `/spec-arc`, `/spec-test-device`, `/spec-sweep`, `/spec-next`, `/spec-do`, `/spec-code`, `/spec-draft`, `/spec-quiz`, `/spec-prerelease`).
- `/ui-clarify`: resolve layout/UX ambiguity before design/impl.
- `/catalog`: class/feature queries; run `scripts/catalog_sync.ps1`.
- `/doc-update`: docs sync.
- `/log-reader`: logcat/log analysis.
- `/build`, `/git`, `/caveman`, `/caveman-commit`, `/caveman-review`.

## 4. Routing & Structure
- Entrypoints: `dev/PROJECT_OPERATIONS_INDEX.md` (workspace routing), `docs/ARCHITECTURE.md` (architecture), `docs/DEV_OPS.md` (PowerShell/build), `docs/TECH_STACK.md` + `dev/TECH_REQUIREMENTS.md` (dependencies).
- Document-registry loop: mandatory at task start, material scope change, phase boundary, and before final response - see `.claude/skills/document-registry/SKILL.md`.
- Topology: `app_v2/` (main), `wear/` (Wear OS), `dev/`, `docs/`, `scripts/`, `temp/`. Read-only zones, no exceptions (CLAUDE.md Rule 4): `V1/`, `v2_6/`, `spec_v2/`, `dev/archive/`.
- Packages: `ui/` (no business logic), `domain/`, `data/`, `di/`, `core/`, `util/`, `utils/`, `worker/`, `widget/`.

GitHub Copilot reads [the runtime rules](../dev/agent-rules/copilot-runtime.md) before the first change, gate, or ticket mutation. That file holds the strict constraints, closing gates, engineering stages, audit protocol, and script references.

## 5. Rule digest

- **Rule 1** Put scratch under `temp/<ticket>/` or `temp/scratch/`. Only the temp inventory declares fixed root names.
- **Rule 2** Keep files within 2,000 lines. Extract substantial logic to a manager.
- **Rule 3** Keep activities thin and delegate logic.
- **Rule 4** Treat `V1/`, `v2_6/`, `spec_v2/`, and `dev/archive/` as read-only.
- **Rule 5** Back up files over 500 lines in the ticket scratch directory before editing.
- **Rule 6** Use `VerbNounUseCase`, `NounRepository`, `NounViewModel`, and `NounVerbManager`.
- **Rule 7** Fix warnings in touched files.
- **Rule 8** Read existing comments and KDoc before editing.
- **Rule 9** Use English comments that explain the reason for the code.
- **Rule 10** Resolve UI placement and fallback through `/ui-clarify` before implementation.
- **Rule 11** Match portrait layout edits in their landscape counterparts.
- **Rule 12** Use the catalog CLI for ticket records and retain the `Sxxxx_` filename prefix.
- **Rule 13** Fix project scripts that block their intended workflow.
- **Rule 14** Use flavor source sets and interfaces. Keep flavor guards out of shared source.
- **Rule 15** Record the command, expected result, observed result, and exit code.
- **Rule 16** Support keyboard, D-pad, and mouse on interactive controls.
- **Rule 17** Respect system bar and display cutout insets.
- **Rule 18** Lazy-load optional dependencies and views. Release media on pause.
- **Rule 19** Follow the neuroslop and detekt checks. Use Timber and lifecycle-safe collection.
- **Rule 20** Remove orphaned code, resources, and keep rules. Verify release-sensitive changes on the target variant.
- **Rule 21** Use `PackageManagerCompat` helpers for typed flags.
- **Rule 22** Update settings annotations and regenerate the manifest and references for settings changes.
- **Rule 23** Acquire the code domain lock for the edit window and release it when the files are written.
- **Rule 24** Give Bash `find` a concrete start directory and a depth limit.
- **Rule 25** Run PowerShell scripts with `pwsh -NoProfile -File`.
- **Rule 26** Keep checks and closure commands in the foreground. Long build jobs may run in the background.
- **Rule 27** Use `//command` for slash-command arguments passed from Git Bash.
- **Rule 28** Use PowerShell for PowerShell cmdlets and the required runtime for Node tools.
- **Rule 29** Consult the hook inventory, query the Kotlin catalog first, and read long files in windows.
- **Rule 30** Author new UI strings in English, Russian, and Ukrainian with the surface.
- **Rule 31** Name the subagent model tier and use an explicit tool allowlist.
- **Rule 32** Keep new Compose entry points out of the phone main source set.
- **Rule 33** Declare whether a gate applies to a ticket or the release.
- **Rule 34** Use a session identity and post phase starts, boundaries, and abandonment through agent chat.
- **Rule 35** Match the device serial to `docs/DEVICE_FLEET.md` before a device command.
- **Rule 36** Check the release freeze before claiming a new ticket.
- **Rule 37** Run the fast tier between releases and record deferred build and test commands.
- **Rule 38** Send a Play release in one volley: the phone track, `wear:production` and the changed listing as one review submission, and the watch face in the same sitting.

## 6. Closing gate digest

- S2581. Enter a blocked status with a status note. A dependency block also needs an explicit blocker ID.
- S1607. Resolve or assign a carrier to each research item before closing as implemented or verified.
- S2298 and S2367. Record a non-empty Last Audit for `Verified` and `BlockNeedUserTest`.
- S2324 and S2934. Enter `BlockNeedUserTest` with a standalone probe or a documented baseline row.
- S4270. The status writer removes probes when leaving `BlockNeedUserTest` and refuses if any remain.
- S2357. Keep level-two headings unique within each level-one block.
- S1899. An open manual audit checkbox requires `BlockNeedUserTest`. Move a ticket with a known defect back to active work.
