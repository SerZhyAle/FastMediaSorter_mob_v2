# Agent rules - Shell calls, hooks, the harness and devices

Part of the repository rules: the original wording of the `CLAUDE.md` statements for this area, verbatim as of 2026-11-25. `CLAUDE.md` states each rule briefly and keeps its number; the section and rule numbers below are the ones other files cite. Paths are repository-root relative. A change to a rule edits both places.

## Rule 1 - temp layout

No root writes; all scratch/artifacts under `temp/`, organized by ticket. **Ticket-bound work -> `temp/Sxxxx/`** (per-ticket subdir; replaces the old flat `temp/Sxxxx_*` prefix). **No active ticket -> `temp/scratch/`**. **Fixed infrastructure stays at `temp/` root, never nested - and the names are DECLARED, never listed in a rules file:** `scripts/utils/temp-root-inventory.ps1` is the one declaration, deriving what already has an authority; `scripts/utils/archive-temp.ps1` protects exactly what it declares; `scripts/quality/assert-temp-root-inventory.ps1` holds the root to it in the release scope, so "is the root clean" is a command and not a reading. Detail: `docs/DEV_OPS.md` "The temp/ root inventory".

## Section 7 - PowerShell Efficiency

- `-NoProfile` on every call, batching a multi-step chore into one process, and the fresh-interpreter-per-call model (only the working directory survives): one home, canon `rules/GITHUB_INTERACTION.md` section 6. Shipped as hooks by the `sza` plugin - see Rule 24.
- **Variables**: Write `$` literally, do not escape, avoid double-quoted Command wrappers.
- **Hot Rituals**: Use wrappers (e.g. `scripts/catalog_sync.ps1 -Module <app_v2|wear>` after `.kt` edits).
- **Reachable exit codes**: rule and rationale are canon (`rules/DEVELOPMENT.md` section 15). Repo gate: `scripts/quality/assert-exit-contract.ps1` (in `assert-fast-gates.ps1` / `.\a.ps1 fg`); a script's header must list the codes it returns.

## Section 8 - The process harness

- **The process harness is CONSUMED, not authored here.** The ticket journal with its closing gates, the domain locks, ticket leases, agent identity, the agent chat, the change journal, the document registry, the batch queue runner, the capability ledger and the alias generator ship with the `sza` canon plugin as `tools/harness/`; this repository is one of its consumers, exactly as Rule 24 already records for the guard hooks. **Every path in these rules still works and nothing you type changes** - each local script is a generated forwarder that resolves the shipped copy at run time. What this repository configures lives in **`.sza-profile.json`** at the root and nowhere else: the `PLAN/` and `temp/` roots, the `Sxxxx` grammar, the thirteen statuses, the lock domains with their path rules, the probe shape, the runner's model policy, the status -> command map, the ledger's `flavors` dimension, the site's locales. Editing a harness script body is wrong twice: the next plugin update overwrites it, and it never reaches the other projects. Mechanism, regeneration and the two-shape forwarder (dot-source vs invoke): `docs/DEV_OPS.md` "The process harness comes from the canon".

## Section 8 - Modules and flavors

- **Modules**: `app_v2/` (main app) and `wear/` (Wear OS) are both active Gradle modules (`settings.gradle.kts`); pass `-Module wear` to `catalog_sync.ps1`/`post-change.ps1` when touching it. Support: `dev/`, `docs/`, `scripts/`, `temp/`. Read-only: `V1/`, `v2_6/`, `spec_v2/`, `dev/archive/`.
- **Flavors**: standard, noLegal, lite, photos, legacy, vr, xr, foss. Gated via `BuildConfig` fields. Which capability is live in which flavor: `docs/FLAVOR_MATRIX.md` - generated from `productFlavors` by `scripts/docs/generate-flavor-matrix.ps1`, enforced against the docs by `scripts/quality/assert-flavor-matrix-docs.ps1`. Never restate the grid from memory.

## Section 9 - Device verbs

- Device (ad-hoc, ~0 tokens): `scripts/devtest/adb.ps1 <verb>` or `.\a.ps1 adb <verb>` for quick chores against a connected emulator/device - `devices`, `props`, `current`, `launch`, `stop`, `logcat-clear`, `install`, `shot`, `log -Tail N -Grep <regex>`, `tap/swipe/text/key`, `prefs`, `shell -Cmd`, and the UI-tree verbs `uidump` / `tap-id -ResourceId <s>` / `tap-label -Label <s>` / `clip-check`. Auto-discovers adb (not on PATH); supports `-DeviceId`/`-Release`/`-OutDir`/`-Json` with stable exit codes. **Tap by id, else by label, never by a remembered coordinate:** both tap verbs re-read the tree in the same call and exit 8 rather than tapping something else; `uidump` prints the id beside every label (`-Ids` adds the nodes with nothing else). Shortcuts: `adb-devices/-shot/-log/-current/-launch/-logcat-clear`. **Two verbs are one-way and refuse without `-Yes`: `wipe-data` and `uninstall`;** the verb once called `clear` is gone and refuses, naming both replacements - "clear the log" is `logcat-clear`, which touches no app state. Why each of those three is shaped that way, with its incident: `docs/DEV_OPS.md` "Tapping by label, and what clip-check calls a defect". Prefer over raw `adb` for one-off work; the Maestro MCP server stays for agent-driven UI walks, Maestro flows for repeatable ones. **What you may do to the device that answers is Rule 35 / `docs/DEVICE_FLEET.md`** - this bullet lists the verbs, never the permission to use one.

## Rule 24 - Bash find safety

Bash `find` safety: one home, canon `rules/GITHUB_INTERACTION.md` section 6, refused by the plugin's `guard-bash.ps1`. A `find` with a disk-wide start path, or with no `-maxdepth`, is refused before bash spawns. Give a concrete start path **and** `-maxdepth N`, or prefer the `Glob`/`Grep` tools or `dev/CATALOG/scripts/query.ps1`. Inventory and escape hatches: `docs/AGENT_HOOKS.md` (Rule 29). (External: the guard hook ships with the sza plugin, outside this repository.)

## Rule 25 - No .ps1 as a Bash command head

No `.ps1` as a Bash command head (`./a.ps1 fk`, `scripts/foo.ps1`): one home, canon `rules/GITHUB_INTERACTION.md` section 6, refused by the plugin's `guard-bash.ps1`, whose refusal gives the reason. Route through the interpreter: `pwsh -NoProfile -File ./a.ps1 <cmd>` from the repo root. (External: the guard hook ships with the sza plugin, outside this repository. `foo` is a placeholder name.)

## Rule 27 - No slash-command name as an argument value

No slash-command name as an argument value in a Bash-tool `pwsh` call (`-Reason "/spec-dev .."`): one home, canon `rules/GITHUB_INTERACTION.md` section 6, refused by the plugin's `guard-bash.ps1`, which states the silent-rewrite mechanism on refusal. Accepted forms: `//spec-dev ..`, `MSYS2_ARG_CONV_EXCL='*'`, or the PowerShell tool. (External: the guard hook ships with the sza plugin, outside this repository.)

## Rule 28 - No command that cannot exist in the Bash tool

No command in the Bash tool that cannot exist there - a **PowerShell cmdlet** in command-head position (`ls | Select-Object -First 3`), an **uninstalled interpreter** (`node`, `npm`, `npx`), or the **`& { .. }` batching idiom**: one home, canon `rules/GITHUB_INTERACTION.md` section 6, refused by the plugin's `guard-bash.ps1`, which names the mechanism and the carve-outs on refusal. Run the pipeline in the PowerShell tool, or pass it to `pwsh -NoProfile -Command "<pipeline>"`. `python3` is deliberately NOT refused. (External: the guard hook ships with the sza plugin, outside this repository.)

## Rule 29 - Hooks

Hooks intercept your tool calls, and one may **refuse** a call, **rewrite** its input, **observe** its result or **warn** you. `docs/AGENT_HOOKS.md` is the complete inventory - of MCP servers too, with the admission rule for a new one: every registered hook, its event, its verdict shape, its escape hatch, and whether it is global (per-machine, absent on a fresh checkout) or project (travels with the repository). A refusal is self-sufficient - it names its hook and rule on stderr, which is shown to you - so read the inventory when a call is refused or a result looks altered. Two live hooks are named in no rule above and are worth knowing before you act: `guard-catalog-before-kt-search` **refuses** an unnarrowed `.kt` search until the class catalogue was queried this session, and `guard-uncapped-read` **rewrites** a `Read` that carries no explicit window, so a long file you did not window is only partly read. Registering, removing or re-registering a hook requires editing the inventory in the same change: `scripts/quality/assert-hook-inventory.ps1` (in `.\a.ps1 fg`) fails on any divergence.

## Rule 35 - Device fleet

Device fleet - **which device is attached decides what you may do to it**, and `docs/DEVICE_FLEET.md` is the roster plus the only home of a per-device permission. Read it and match the serial before the first `adb` call of a task: authorization is per device, never per "a device is attached", and the `pm clear` that is routine on the test phone destroys irreplaceable content on the row above it. Four danger classes, and the file says which device is in each: **free hand** - the dedicated test phone and every emulator, created and deleted without asking; **irreplaceable content** - the owner's personal phone and the VR headset, so no wipe, no uninstall, no system role, no device settings change, and nothing touched that the owner installed; **read-only** - a guest phone attached for one ticket; **the workstation** - never shut it down or reboot it, and never kill a process this session did not start. Default target when a ticket needs "some device": emulator -> test phone -> owner's phone, a deviation stated - except immersive XR, which only the headset can judge. No command, skill or agent may restate a per-device permission - point at the file instead, because a restated permission goes stale silently and the stale copy is the one that gets read.
