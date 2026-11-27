# Agent rules - Code, UI, strings, settings and features

Part of the repository rules: the original wording of the `CLAUDE.md` statements for this area, verbatim as of 2026-11-25. `CLAUDE.md` states each rule briefly and keeps its number; the section and rule numbers below are the ones other files cite. Paths are repository-root relative. A change to a rule edits both places.

## Rule 19 - Neuroslop avoidance

Neuroslop avoidance: no trivial comments, no broad/empty catch-blocks, no hex colors in layout XML (`?attr`/`@color`), no lifecycle-unsafe Flow collection (`collectOnLifecycle`), no `GlobalScope`, no non-Timber logging, no shipped `TODO()`/`NotImplementedError`, no typographic long dashes in `.kt`. Gate: `scripts/quality/assert-neuroslop.ps1` (ratchet baselines, in `post-change.ps1`); cures and the detekt-clean-first tips: `.claude/rules/android-source.md`. <!-- canon-ok: the canon scopes house text style to prose and user-visible UI only (DOCUMENTATION_CONCEPT.md section 5, its scope list is authoritative); banning long dashes inside .kt SOURCE is this repo's deliberate extension past that scope, enforced mechanically by scripts/quality/assert-neuroslop.ps1. Not a restatement - a delta. -->

## Rule 21 - Deprecated PackageManager flags

Deprecated PackageManager flags: no raw-int `getPackageInfo`/`getApplicationInfo`/`queryIntentActivities`/`resolveActivity` overloads in `src/main` (deprecated API 33) - use the `*Compat` helpers in `util/PackageManagerCompat.kt`. Gate: the `deprecated-pm-flags` dimension of `scripts/quality/assert-source-gates.ps1`.

## Rule 22 - Settings docs sync

Settings docs sync: any change to a setting - presence, behavior, position or naming, including one hosted in a dialog, bottom sheet or wizard page - regenerates `docs/settings/settings-manifest.json` and `docs/SETTINGS_REFERENCE*.md` and updates `docs/settings/settings-annotations.json`; a non-screen surface registers in `SettingsDocScopeCatalog`, never in `SettingsSearchLayoutCatalog`. Gate: `scripts/quality/assert-settings-doc-sync.ps1`.

## Rule 30 - Thirteen locales

Thirteen locales for a new UI string: author `en`/`ru`/`uk` in the same edit as the surface; the rest of `app_v2/src/main/res/xml/locales_config.xml` fans out at the release boundary, refused only by `scripts/quality/assert-new-lexemes-translated.ps1` at `/spec-prerelease` step 0.8 (producer `scripts/utils/list-new-lexemes.ps1`). Principle: canon `rules/DOCUMENTATION_CONCEPT.md` section 5; loop: `docs/DEV_OPS.md` "Thirteen locales".

## Rule 32 - Compose stays on the watch

Compose stays on the watch: `app_v2` is View + XML + ViewBinding, `wear` is Compose; a new `setContent { .. }` under `app_v2/src/main` is refused by the `compose-island` dimension of `scripts/quality/assert-source-gates.ps1` (baseline `scripts/quality/compose-island-baseline.txt`, lowered opportunistically, never raised without a boundary decision). An existing island obeys `docs/ARCHITECTURE.md` "Compose Island Theming".

## Section 11 - Feature and UI Policies

- **Feature inventory**: `docs/ALL_FEATURES.jsonl` is the EN-only developer inventory of every shipped capability (one JSONL record each), written via `scripts/all_features/add.ps1` and validated by `scripts/all_features/validate.ps1`. It replaced `dev/FUNCTIONALITY.log` (retired); chronology comes from git history + release diffs. `noLegal`-only records go to gitignored `docs/ALL_FEATURES_noLegal.jsonl`. Specs record their delivered capability here.
- **Features (showcase)**: `docs/FEATURES*.md` (EN/RU/UK) is the curated public showcase published to the site, populated ONLY by `/skill-release` from the `ALL_FEATURES` diff since the previous release - never edited per-spec. `noLegal` showcase items go to gitignored `docs/FEATURES_noLegal*.md`.
- **UI Comm**: `docs/COMMUNICATION_POLICY*.md` (EN/RU/UK). Read before modifying user-visible strings.
- **Dialog action pair**: every confirm/cancel pair in a dialog, bottom sheet or custom layout uses the named `Widget.FastMediaSorter.Button.DialogConfirm` / `DialogCancel` / `DialogDestructive` styles - never a one-off cancel button (icon-only/selection/scan dialogs exempt). Standard: `docs/ARCHITECTURE.md` "Button Taxonomy"; gate: `scripts/quality/assert-dialog-cancel-style.ps1`.
- **In-app help map**: every phone surface has a row in `app_v2/src/main/assets/help/help-map.json` (contract `CONTEXT-HELP` rule 17) - a page, or `inherit`/`none` with a reason; F1 and the `?` header action resolve through it. Gate: `scripts/quality/assert-help-map.ps1`.
