<sub class="doc-stamp">26.12.12 19:00</sub>

# Maestro flows - repeatable device-test regression core (S0420)

Maestro YAML flows drive per-tap UI automation **out of the LLM loop**. Maestro matches
elements by id/text natively, so a flow runs at native speed and costs ~0 LLM tokens - the
agent only reads the compact pass/fail verdict. This is the execution engine for the stable,
re-tested subset of the `/spec-sweep` device-test backlog; Maestro's own MCP server
(`maestro mcp`, registered in `.mcp.json`) drives the exploratory and one-off tickets.

Strategic spec: `PLAN/S0420_maestro-device-test-flows.md`.

## Relationship to `maestro/` (repo root)

A separate, older Maestro setup lives at the repo root: `maestro/run-tests.ps1` with
`maestro/smoke/` + `maestro/critical/` feature-area E2E suites (run via
`scripts/utils/run-maestro-smoke.ps1`). That is **feature regression by capability** -
app_launch, media_play, file_operations - not keyed to any ticket.

This directory is different: **per-ticket** flows named `<FMSAND-####>.yaml`, driven by `maestro-run.ps1`,
feeding the `/spec-sweep` -> `/spec-test-device` device-test loop. The id-keyed name is the
Phase 2 auto-route key. The two are intentionally separate (different purpose, different runner);
do not merge a ticket flow into the root suites or vice versa.

## Layout

- `maestro-run.ps1` (parent dir) - the runner. Discovers the Maestro binary, runs a flow
  against the selected device, writes the full trace to `temp/scratch/maestro/<flow>_maestro_<TS>.log`
  (off-context), and emits a one-line verdict. Stable exit codes mirror `device-ready.ps1`.
- `scripts/devtest/maestro/<FMSAND-####>.yaml` - one flow per ticket, **named by ticket id**. The
  id-keyed name is what the Phase 2 `/spec-sweep` classifier matches on (auto-route when a
  flow exists).
- `_template.yaml` - annotated authoring template. Copy, rename to the ticket id, fill in.

## Install (local, pinned)

Maestro is a JVM CLI. Requirements: JDK 17+ on `PATH` (`java -version`) and `ANDROID_HOME`
pointing at the SDK (Maestro shells out to `adb`). Install via Git Bash (the repo's shell);
on Windows the binary lands in `%USERPROFILE%\.maestro\bin`, which `maestro-run.ps1`
discovers automatically.

```bash
# Pin deliberately. Confirm the current line at https://maestro.dev before bumping.
export MAESTRO_VERSION=2.6.1
curl -Ls "https://get.maestro.mobile.dev" | bash
maestro --version   # must print MAESTRO_VERSION
```

Do **not** pin below 2.x. Verified 2026-06-15 against an API-37 emulator: the older 1.39.0
line could not detect modern emulator images (API 35+/16KB-page) - its bundled dadb is too
old - and its generated `maestro.bat` listed every jar on one `-classpath` line, overflowing
cmd.exe's 8191-char command-line limit ("The input line is too long"). 2.x detects modern
devices and uses a `lib\*` classpath wildcard, so both faults are gone.

`maestro-run.ps1` resolves the binary from, in order: `PATH`, `MAESTRO_HOME\bin`,
`%USERPROFILE%\.maestro\bin`. If none resolve it exits `2` with a pointer back here.

If a run dies with a `KeyValueStore` / "another process has locked a portion of the file"
trace, a prior Maestro session left its lock behind: delete `%USERPROFILE%\.maestro\sessions`
(it is recreated) and re-run.

## Run

```powershell
# sole online device
pwsh -NoProfile -File scripts/devtest/maestro-run.ps1 -Flow scripts/devtest/maestro/S0398.yaml

# pin a device, machine-readable
pwsh -NoProfile -File scripts/devtest/maestro-run.ps1 -Flow scripts/devtest/maestro/S0398.yaml -DeviceId emulator-5554 -Json

# pass flow variables
pwsh -NoProfile -File scripts/devtest/maestro-run.ps1 -Flow scripts/devtest/maestro/S0398.yaml -Env "USERNAME=demo","PIN=0000"
```

Exit codes (see the runner header for the authoritative table):

- `0` - flow passed.
- `1` - bad args / flow file missing.
- `2` - Maestro CLI not found.
- `3` - flow failed (a step / assertion failed).
- `4` - Maestro execution error (no device, runtime/install error - flow never completed).

The full per-step trace is in the `temp/scratch/maestro/<flow>_maestro_<TS>.log` named in the verdict line;
read it only on a non-zero exit.

## Authoring a flow

1. Drive the scenario once manually (or through the Maestro MCP server) and capture stable
   element handles with `mcp__maestro__inspect_screen` - prefer the Android resource-id entry name
   (`id: "btnNext"` matches `...:id/btnNext`) or visible text. Avoid coordinates.
2. Copy `_template.yaml` to `<FMSAND-####>.yaml`, set `appId` to `com.sza.fastmediasorter.debug`,
   and script the steps with `launchApp`, `tapOn`, `assertVisible`, `inputText`,
   `assertNotVisible`, `repeat`.
3. `launchApp: { clearState: true }` resets app data for a deterministic start. System
   permission dialogs are **not** app UI - grant them with a `tapOn` against the dialog
   text, or pre-grant via adb in the harness, depending on the flow.
4. Run via `maestro-run.ps1`; iterate until green. Commit the YAML - it is reviewable in git.

## Scope note

This directory is the Phase 1 pilot of S0420 (engine + one example flow + docs). Phase 2
(deferred) wires `/spec-sweep` §4 classification to auto-route any ticket that has a flow
here, and feeds the runner output into the ticket's `## Last Audit` Manual block exactly as
`/spec-test-device` does. Author flows only for the regression core (tickets re-tested
often), not one-shot verifications - a flow file is upkeep.
