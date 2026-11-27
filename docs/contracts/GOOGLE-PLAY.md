<sub class="doc-stamp">26.11.26 21:34</sub>

# Pointer - `GOOGLE-PLAY`

| | |
| --- | --- |
| **Id** | `GOOGLE-PLAY` |
| **Version** | 0.6, draft. Owner: this product |
| **Home** | `google-play/README.md` in the shared contracts catalog |
| **Role here** | owner and publisher - the console apps `com.sza.fastmediasorter` (phone and watch app) and `com.sza.fastmediasorter.watchface` |

## What this repository must do to stay conformant

- Keep the phone and watch app on one application id and one app signing key; the watch face is its own console app and its own review batch (rule 1).
- Record the app signing and upload key fingerprints of each console app - certificate fingerprints only, never key material (rules 2-3).
- Never delete a ReTrace mapping row in the console; recover a mapping from the shipped bundle (rule 5).
- Before every upload, check versionCode, the current target-API floor, device reach and new foreground-service types (rules 6, 8, 9, 22). Apply the first-artifact and first-declaration stops in section 8C.
- Serialize publishers, edit-based probes and Console writes per app (rule 19 and section 8A). On one machine the serialization is the one lock file per application id of section 9; a failure to open it, as well as a failure to lock it, is the lock being held and stops with the lock refusal (0.5). An edit-based probe (`probe_edit` in `scripts/release/play_publishing.py`) tries the lock once and reports it; the publisher takes it with no wait (section 9 B). Apply the rule 18 commit modes with the rule 29 review guard in both requests. Reconcile an uncertain result by read-back.
- Record track data, lifecycle summaries, Console review and public serving as separate evidence (rule 20 and section 8B). Split the phone and the watch into separate review batches with "Save for later" when one must not hold the other (rules 16-17).
- Publish each same-app release in one edit with its tracks, release notes and changed listing. Commit once with the required guard while the app is clear of review. Escalate a review past seven days to Play support (rules 28-30).
- Publish the watch only when its sources changed materially since its last release (rule 31, `measure-wear-change.ps1`). This product takes the one salvo of 0.6: a phone release that carries the watch sends the phone track, `wear:production`, the notes and the changed listing in one edit, and the watch face in the same sitting (section 10; `/skill-release` Step 12a). `/skill-release-wear` covers a watch release between phone releases.
- Prove a watch quality claim on the store flavor at 192 and 227 dp, mid-gesture; capture the watch face's icons from the face itself (rules 24-25).
- A Play refusal no rule predicted is amended in the catalog first, as the owner.

## Where it lives here

- [Play publishing procedure](../../scripts/release/README.md#google-play-publishing-procedure) - operator preconditions, per-app release planning and evidence.
- The bundle and listing clients carry the review guard in both commit modes. S4811 tracks the owner-authorized live verification required before resuming API publication.
- Every committing client requires the recorded owner go (`-Go`) and takes the per-commit Publishing overview observation (rule 29, section 8E) through an answer file; none reads a console.
- `scripts/release/measure-wear-change.ps1` - the watch change since its last release (rule 31).
- `scripts/release/read-play-tracks.ps1`, `read-play-public-serve.ps1`, `refresh-play-publishing-state.ps1` - the read-back.
- `scripts/release/assert-play-review-batches.ps1` - the batch split plan.
- `scripts/release/assert-fgs-types-vs-previous.ps1`, `scripts/release/confirm-fgs-snapshot.ps1` - the foreground-service baseline.
- `scripts/release/assert-play-target-api-floor.ps1`, `scripts/release/assert-required-features-vs-previous.ps1` - the target-API floor and required-feature pre-upload gates (rules 8-9).
- `scripts/quality/assert-wear-phone-identity-parity.ps1`, `assert-orientation-implied-feature.ps1` - identity parity and the implied-feature class.
- `docs/PLAY_PUBLISHING_STATE.md` - the publishing record.
