<sub class="doc-stamp">26.11.26 20:02</sub>

# Pointer - `DOC-INTERNAL-QUALITY`

| | |
| --- | --- |
| **Id** | `DOC-INTERNAL-QUALITY` |
| **Version** | 0.13, draft; wire carrier: file tree layout and check invariants. Owner: this product |
| **Home** | `documentation-quality/README.md` section 2, in the shared contracts catalog |
| **Role here** | owner and reference implementation |

## What this repository must do to stay conformant

- Maintain a machine-readable document registry (`docs/DOCUMENT_REGISTRY.jsonl`) with product areas, change triggers, and source/render roles.
- Keep the tracked registry forker-facing only: it indexes documents a fresh clone can open; the gitignored internal corpus (`GEMINI.md`, `.claude/**`, `docs/DEVICE_FLEET.md`, the noLegal showcases) is registered in the local `dev/DOCUMENT_REGISTRY.jsonl` (0.10 amendment, 2026-10-17; S4368).
- The optional `contract` field of a registry record (0.13, item X) names the contract id and the document or section a
  document describes; a registry without it conforms, no gate reads it, and neither `docs/DOCUMENT_REGISTRY.jsonl`
  nor `dev/DOCUMENT_REGISTRY.jsonl` carries it.
- Enforce reverse coverage: all maintained markdown documentation must be registered or listed as an explicit exclusion.
- Keep cross-links and anchors valid across all documentation files.
- Synchronize derived documentation (settings reference, script cheatsheets, icon legend) with code changes.
- Comply with house text style: plain hyphens, no `...`, proper language diacritics (`ё`/`Ё`), and English-only code comments.
- Keep image and screenshot bookmarks intact without dead references.
- Preserve offline safety and avoid unapproved third-party scripts or CDNs.

## Where it lives here

- Registry CLI: `scripts/document_registry/` (`query.ps1`, `validate.ps1`, `generate.ps1`).
- Local registry (gitignored): `dev/DOCUMENT_REGISTRY.jsonl`, declared as `paths.localDocumentRegistry` in `.sza-profile.json` and read by the harness registry validator and query (`HARNESS-PROFILE` rule 18, S4924). The canon request `dev/handoff/S4653_canon-harness-request.md` was answered by CANONR-0235.
- Enforced by `scripts/quality/assert-docs-crosslinks.ps1`, `scripts/quality/assert-neuroslop.ps1`, `scripts/quality/assert-settings-doc-sync.ps1`, `scripts/quality/assert-script-cheatsheet-sync.ps1`, `scripts/quality/assert-docs-screenshots.ps1`, `scripts/quality/assert-docs-external-content.ps1`.
