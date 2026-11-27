# Codex contract - code, UI and audit

Part of the Codex / ZCode contract: the original wording of the `AGENTS.md` statements for this area, verbatim as of 2026-11-25. `AGENTS.md` states each rule briefly; section numbers below are its own. `CLAUDE.md` references identify the originating rule and never require loading that file. Paths are repository-root relative. A change to a rule edits both places.

## Section 3 - code rules

- File size ceiling 2000 LOC (CLAUDE.md Rule 2): extract logic to `helpers/*Manager.kt` rather than growing a file past it.
- No Activity logic (CLAUDE.md Rule 3): delegate to `helpers/*Manager.kt`.
- Backup before a big edit (CLAUDE.md Rule 5): a file over 500 LOC gets a timestamped copy under `temp/Sxxxx/` (or `temp/scratch/`) first.
- Naming (CLAUDE.md Rule 6): `VerbNounUseCase`, `NounRepository`, `NounViewModel`, `NounVerbManager`.
- Lint (CLAUDE.md Rule 7): fix the warnings in the files you touched, not only the ones you introduced.
- Read before editing (CLAUDE.md Rule 8): the comments and KDoc already in the area are requirements - read them first and never override one silently.
- Comment discipline (CLAUDE.md Rule 9): EN-only, explain WHY not WHAT, no trivial comments, remove stale ones.
- Flavor isolation (CLAUDE.md Rule 14): no `BuildConfig.IS_*` flavor guards in `src/main/` - use an interface plus flavor source sets.
- Input coverage (CLAUDE.md Rule 16): every interactive surface supports keyboard, D-pad/TV and mouse - set `focusable`, `clickable`, `nextFocus*`.
- Lazy optimization (CLAUDE.md Rule 18): Hilt `dagger.Lazy<T>`, `<ViewStub>` for optional layouts, release player/media resources the moment playback pauses.
- Deprecated PackageManager flags (CLAUDE.md Rule 21): no raw-int `getPackageInfo`/`getApplicationInfo`/`queryIntentActivities`/`resolveActivity` in `src/main` - use the `*Compat` helpers in `util/PackageManagerCompat.kt`. Gate: the `deprecated-pm-flags` dimension of `scripts/quality/assert-source-gates.ps1`, run on every closure by `post-change.ps1`.

## Section 3 - UI, strings and settings rules

- Timber only (no `Log.d()`). `Sxxxx` ticket ids only in `BlockNeedUserTest` temporary debug logs.
- Strings: prefer `scripts/utils/set-android-string.ps1`.
- Layouts (CLAUDE.md Rule 11): a portrait edit requires the matching `res/layout-land/` edit.
- UI changes (CLAUDE.md Rule 10): run `/ui-clarify` and settle placement/visibility/fallback before implementation.
- WindowInsets (CLAUDE.md Rule 17): systemBars + displayCutout safe bounds (fitsSystemWindows not enough).
- Dialog action pair: confirm/cancel in any dialog, bottom sheet or custom layout uses the named styles - `DialogConfirm`, `DialogCancel`, `DialogDestructive`. Never a one-off cancel button. Gate: `scripts/quality/assert-dialog-cancel-style.ps1`.
- In-app help map: every phone surface has a row in `app_v2/src/main/assets/help/help-map.json` (CONTEXT-HELP rule 17); gate `scripts/quality/assert-help-map.ps1`.
- Settings docs sync (CLAUDE.md Rule 22): any change to a setting, including one hosted in a dialog, bottom sheet or wizard page, regenerates `docs/settings/settings-manifest.json` + `docs/SETTINGS_REFERENCE*.md` and updates `docs/settings/settings-annotations.json`. A non-screen surface registers in `SettingsDocScopeCatalog`, never in `SettingsSearchLayoutCatalog`. Gate: `scripts/quality/assert-settings-doc-sync.ps1`.
- Thirteen locales for a new UI string (CLAUDE.md Rule 30): author `en`/`ru`/`uk` with the surface; every other locale declared in `app_v2/src/main/res/xml/locales_config.xml` fans out at the release boundary. The refusal sits at `scripts/quality/assert-new-lexemes-translated.ps1`, step 0.8 of `/spec-prerelease`; the authoring call and the ticket close only name what is missing. Producer `scripts/utils/list-new-lexemes.ps1`; loop in `docs/DEV_OPS.md` "Thirteen locales".

## Section 6 - detekt and Compose

- Detekt-clean-first: author touched `.kt` to pass detekt on the first build - log/probe lines `<=120` chars, no bare numeric literals (`TimeUnit`/companion `const`/reuse a const), never `@Suppress` a method with a baselined finding. CLAUDE.md Rule 19.
- Compose boundary (CLAUDE.md Rule 32): `app_v2` is View + XML + ViewBinding, `wear` is Compose. A new `setContent { .. }` under `app_v2/src/main` is refused by the `compose-island` dimension of `scripts/quality/assert-source-gates.ps1` (baseline `scripts/quality/compose-island-baseline.txt`). Existing islands leave opportunistically, never as a campaign, and each removal lowers the baseline. The watch module is untouched by the gate.

## Section 8 - Code Audit Protocol

- Full protocol: `docs/CODE_AUDIT_PROTOCOL.md`. Apply it on any **audit trigger**: new screen/manager/worker/repository/long-lived helper; lifecycle/coroutine/Flow/listener/observer change; shared-state/dispatcher change; Room entity/DAO/query/migration/transaction change; player/image/cache/network change; startup change; DI scope/singleton change; build/manifest/R8/keep-rule change affecting profiling, startup or minification; reported crash/ANR/OOM/jank/leak; **phase boundary in a multi-phase task** - audit the phase just finished before starting the next.
- Phase-boundary audits are mandatory, not deferred to pipeline end: a defect costs one phase's rework when caught at the next boundary, versus every later phase's rework when it surfaces only at the final audit. `/spec-dev` runs it per phase; apply the same discipline outside it.
- Reflection, serialization, DI, manifest and dependency changes are proven on the minified release/target variant, not only debug - which extends dead-weight hygiene (CLAUDE.md Rule 20). The per-layer checklists behind this live only in `docs/CODE_AUDIT_PROTOCOL.md` Layers 1-8.
