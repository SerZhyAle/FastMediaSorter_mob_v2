<sub class="doc-stamp">26.11.26 19:43</sub>

# Pointer - `CHECK-VERDICT`

| | |
| --- | --- |
| **Id** | `CHECK-VERDICT` |
| **Version** | 0.15, draft; wire carrier: process exit code (0/1/2/3, plus the reserved non-verdict 4) plus one verdict line. Owner: this product |
| **Home** | `automated-checks/README.md` section 2, in the shared contracts catalog |
| **Role here** | owner and reference implementation |

## What this repository must do to stay conformant

- Four exit codes with fixed meanings; exit `2` prints `COULD NOT VERIFY` and is never collapsed into
  a pass (rules 1, 2, 5).
- `4` means only "queued on a lock domain, nothing looked at"; the closure facade converts it to `2`.
- Every `assert-*` check names itself on a `PASS` / `FAIL` verdict line; the two rows left in the
  shrink-only `scripts/quality/verdict-line-baseline.txt` are advisory-only checks with no failing path.
  Rule H of the gate also refuses an `exit 1`, `exit 2` or `exit 3` that has no verdict line of its own
  above it (rule 11).
- Every non-zero exit prints its reason, and every documented code is reachable.
- One machine-readable verdict line, the last line on stdout, owed on every path that sets a code,
  the failure path included; advisories are named, not counted (rules 5, 11).
- An empty determined change set is `0` with `PASS (0 file(s) inspected)`; an undetermined set, or a
  run that executed no tests, is `2` (rule 12). Rule I of `assert-exit-contract.ps1` holds checks with a change-set parameter to it.
- A wrapper over a runner that reports skips as passes counts the skips, prints the count, and makes
  a skip over a declared input `2` (rule 13). Rule J of `assert-exit-contract.ps1` refuses a script
  that starts such a runner and reads no skip counter or prints no `skipped=`; the exit `2` half is
  behaviour no static read proves, so the shared readers and their suites carry it. The wrappers that
  predate the rule are listed in the shrink-only `scripts/quality/runner-skip-baseline.txt` (S4934).
- Test count writers use `run=N skipped=M`; executed tests include failures and exclude skips
  (0.13). Rule G rejects new legacy writers and stale entries in `test-count-baseline.txt`.
- A reader of a test verdict line matches the tokens `run=N skipped=M` by name anywhere after the verdict word, inside
  the parenthesis or bare (0.15, item E); this product's writers are unchanged. Rule G also reads `maestro/`, whose
  runners print their flow counts as `run=N skipped=M`.
- A suite that skipped part of what it exists to inspect ends `COULD NOT VERIFY (run=N skipped=M, only <groups>)`
  with exit `2` (0.14, item A.5); an advisory verdict `PASS WITH ADVISORIES` exits `3` (rule 1).
- Open wording questions (the advisory word's exit pair, the separator before further count tokens) are filed
  as a proposal in the automated-checks folder of the catalog, dated 2026-11-26.
- An aggregator quotes its children's verdict lines and answers FAIL, then COULD NOT VERIFY, then
  PASS WITH ADVISORIES, then PASS (rule 14).
- A wrapper of a product command maps each of its outcomes to `0`, `1`, `2` or `3` on purpose
  (rule 15). Rule K of `assert-exit-contract.ps1` refuses an `exit` that hands a native tool's own code
  to the caller; a `.ps1` child already answers in this vocabulary and is not judged. The exits that
  predate the rule are listed in the shrink-only `scripts/quality/exit-forward-baseline.txt` (S4934).
- A check whose work the caller deliberately switched off exits `0` and ends `<subject>: NOT APPLICABLE`;
  one whose work was requested and did not run stays `2` (0.12, section 10 item A). An aggregator whose
  quoted children all answered it answers it, and counts such a child with the skipped. The release-scope
  runner declares an unbuilt VR or wear APK and an unreachable delivery release optional by passing the
  gate's `-AllowMissingArtifact` / `-AllowOffline`, and the fast-gates batch declares a clone with no
  contracts catalog or no `PLAN/` and `.claude/` acceptable by passing `-AllowNoCatalog` to the three
  catalog gates and `-AllowAbsentInput` to the twelve gates that read the gitignored roots; run plainly,
  the same gate is `2`.
- Only a change set the caller declared narrows a finding to the advisory class; a set a check derives
  for itself does not (0.12, section 10 item B).

## Where it lives here

- `scripts/post-change.ps1` and the checks under `scripts/quality/`.
- Enforced by `scripts/quality/assert-exit-contract.ps1` (the detectors of rules J and K in
  `scripts/quality/lib/runner-wrapper-contract.ps1`); the advisory class by
  `scripts/quality/lib/fixed-input-scope.ps1`.
