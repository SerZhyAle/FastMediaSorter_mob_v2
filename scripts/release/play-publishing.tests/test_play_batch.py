import contextlib
import importlib.util
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(SCRIPTS), str(Path(__file__).resolve().parent)]
import play_publishing as play
from bundle_fixture import write_bundle

SPEC = importlib.util.spec_from_file_location("play_release", SCRIPTS / "publish-play-release.py")
release = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(release)


class BatchTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.package = release.PACKAGE_NAME
        self.phone = write_bundle(self.root / "phone.aab", 261222174, "2.61.2221.743", 26)
        self.legacy = write_bundle(self.root / "legacy.aab", 26122217, "2.61.2221.743-Legacy", 24)
        self.wear = self.root / "wear.aab"
        self.wear.write_bytes(b"wear")
        (self.root / "phone-notes.txt").write_text("<en-US>Phone notes</en-US>", encoding="utf-8")
        (self.root / "wear-notes.txt").write_text("<uk-UA>Wear notes</uk-UA>", encoding="utf-8")
        locale = self.root / "listing" / "en-US"
        (locale / "images").mkdir(parents=True)
        for file, text in {"title.txt": "New title", "short_description.txt": "Same",
                           "full_description.txt": "Same full"}.items():
            (locale / file).write_text(text, encoding="utf-8")
        self.icon = locale / "images" / "icon.png"
        self.icon.write_bytes(b"same image")
        self.releases = [
            {"track": "production", "notesFile": "phone-notes.txt", "artifacts": [
                {"aab": "phone.aab", "versionCode": 261222174, "versionName": "2.61.2221.743"},
                {"aab": "legacy.aab", "versionCode": 26122217, "versionName": "2.61.2221.743-Legacy"},
            ]},
            {"track": "wear:production", "aab": "wear.aab", "versionCode": 8,
             "versionName": "2.8 wear", "status": "draft", "notesFile": "wear-notes.txt"},
            {"track": "wear:internal", "aab": "wear.aab", "versionCode": 8,
             "versionName": "2.8 wear", "notesFile": "wear-notes.txt"},
        ]
        self.batch = self.root / "batch.json"
        self.preflight = self.root / "preflight.json"
        self.go = self.root / "release.md"
        self.argv = ["--batch", str(self.batch), "--preflight", str(self.preflight), "--go", str(self.go)]
        self.write_batch()
        with contextlib.redirect_stdout(io.StringIO()):
            *_, operations = release.prepare_plan(release.parse_args(self.argv))
        self.go.write_text(play.go_line_template(self.package, operations)
                           .replace("<yyyy-MM-dd>", "2026-11-26")
                           .replace("<the owner's words>", "publish this batch"), encoding="utf-8")
        self.api = MagicMock()
        self.edits = self.api.edits.return_value
        self.bundles = self.edits.bundles.return_value
        self.tracks = self.edits.tracks.return_value
        self.listings = self.edits.listings.return_value
        self.images = self.edits.images.return_value
        self.edits.insert.return_value.execute.return_value = {"id": "edit-batch"}
        self.edits.commit.return_value.execute.return_value = {"id": "edit-batch"}
        self.bundles.list.return_value.execute.return_value = {
            "bundles": [{"versionCode": 261222174, "sha256": play.file_sha256(self.phone)}]
        }
        self.legacy_uploaded = (None, {"versionCode": 26122217, "sha256": play.file_sha256(self.legacy)})
        self.wear_uploaded = (None, {"versionCode": 8, "sha256": play.file_sha256(self.wear)})
        self.next_chunk = self.bundles.upload.return_value.next_chunk
        self.next_chunk.side_effect = [self.legacy_uploaded, self.wear_uploaded]
        self.listings.list.return_value.execute.return_value = {"listings": [
            {"language": "en-US", "title": "Old", "shortDescription": "Same",
             "fullDescription": "Same full", "video": "existing video"}
        ]}
        self.images.list.return_value.execute.return_value = {
            "images": [{"sha256": play.file_sha256(self.icon)}]
        }

    def write_batch(self, **overrides):
        self.batch.write_text(json.dumps({
            "packageName": self.package, "releases": self.releases, "listingRoot": "listing",
            **overrides,
        }), encoding="utf-8")

    def run_release(self, argv=None, approve=True):
        argv = argv or self.argv
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            if approve:
                *_, operations = release.prepare_plan(release.parse_args(argv))
                self.preflight.write_text(json.dumps({
                    "packageName": self.package, "authorization": "offline owner order",
                    "acceptedArtifact": "prior accepted version 6", "manifestComparison": "checked",
                    "newForegroundServices": {}, "operations": operations,
                }), encoding="utf-8")
            with patch.object(play, "state_root", return_value=self.root / "state"), \
                    patch.object(play, "confirm_overview") as confirm, \
                    patch.object(release, "connect_publisher", return_value=(self.api, None)) as connect:
                result = release.main(argv)
        return result, stdout.getvalue(), stderr.getvalue(), connect, confirm

    def test_one_edit_one_commit_for_all_tracks_and_listing_delta(self):
        code, out, err, connect, confirm = self.run_release()
        self.assertEqual(code, 0, err)
        connect.assert_called_once_with(self.package)
        self.edits.insert.assert_called_once_with(packageName=self.package, body={})
        self.edits.commit.assert_called_once_with(packageName=self.package, editId="edit-batch",
                                                 changesInReviewBehavior=play.GUARD)
        self.edits.commit.return_value.execute.assert_called_once_with(http=None)
        confirm.assert_called_once()
        self.edits.delete.assert_not_called()
        # The standard bundle is already in the library and is attached; legacy and the watch are uploaded once.
        self.assertEqual(self.bundles.upload.call_count, 2)
        self.next_chunk.assert_called_with(num_retries=play.API_NUM_RETRIES)
        changes = [call.kwargs for call in self.tracks.update.call_args_list]
        self.assertEqual([call["track"] for call in changes], ["production", "wear:production", "wear:internal"])
        for update, expected in zip(changes, self.releases):
            self.assertEqual((update["packageName"], update["editId"]), (self.package, "edit-batch"))
            staged = update["body"]["releases"][0]
            artifacts = expected.get("artifacts", [expected])
            self.assertEqual(staged["versionCodes"], [str(artifact["versionCode"]) for artifact in artifacts])
            self.assertEqual(staged["name"], artifacts[0]["versionName"])
            self.assertEqual(staged["status"], expected.get("status", "completed"))
            notes = Path(self.root / expected["notesFile"])
            self.assertEqual(staged["releaseNotes"], release.read_notes_file(notes))
        self.listings.patch.assert_called_once_with(packageName=self.package, editId="edit-batch",
                                                   language="en-US", body={"title": "New title"})
        self.listings.update.assert_not_called()
        self.images.deleteall.assert_not_called()
        self.assertEqual(out.count("PLAY-COMMITTED"), 4)
        self.assertIn("PLAY-COMMITTED versionCode=26122217 versionName=2.61.2221.743-Legacy "
                      f"package={self.package} track=production status=completed held=0", out)

    def test_a_failed_second_phone_upload_leaves_the_edit_uncommitted(self):
        self.bundles.list.return_value.execute.return_value = {"bundles": []}
        phone_uploaded = (None, {"versionCode": 261222174, "sha256": play.file_sha256(self.phone)})
        self.next_chunk.side_effect = [phone_uploaded, ValueError("rejected legacy bundle")]
        code, out, err, _, _ = self.run_release()
        self.assertEqual(code, 1, err)
        self.assertEqual(self.bundles.upload.call_count, 2)
        self.tracks.update.assert_not_called()
        self.edits.commit.assert_not_called()
        self.edits.delete.assert_called_once_with(packageName=self.package, editId="edit-batch")
        self.assertNotIn("PLAY-COMMITTED", out)

    def test_anything_but_one_matching_pair_is_rejected_before_the_api(self):
        standard, legacy = self.releases[0]["artifacts"]
        write_bundle(self.root / "old-legacy.aab", 26122216, "2.61.2221.643-Legacy", 24)
        write_bundle(self.root / "renamed.aab", 26122217, "2.61.2221.643-Legacy", 24)
        write_bundle(self.root / "api26.aab", 26122217, "2.61.2221.743-Legacy", 26)
        write_bundle(self.root / "other-app.aab", 26122217, "2.61.2221.743-Legacy", 24, "com.other.app")
        flat = {"track": "production", "notesFile": "phone-notes.txt", **standard}
        cases = {
            "standard alone": ({"artifacts": [standard]}, "exactly two artifacts"),
            "duplicate": ({"artifacts": [standard, standard]}, "minSdk"),
            "reversed": ({"artifacts": [legacy, standard]}, "minSdk"),
            "three": ({"artifacts": [standard, legacy, legacy]}, "exactly two artifacts"),
            "plan names another code": ({"artifacts": [standard, {**legacy, "versionCode": 26122216}]}, "carries versionCode"),
            "legacy of an earlier hour": ({"artifacts": [standard, {
                "aab": "old-legacy.aab", "versionCode": 26122216, "versionName": "2.61.2221.643-Legacy"}]},
                "belongs with legacy 26122217"),
            "legacy of another build": ({"artifacts": [standard, {
                **legacy, "aab": "renamed.aab", "versionName": "2.61.2221.643-Legacy"}]}, "not one release"),
            "legacy raised to API 26": ({"artifacts": [standard, {**legacy, "aab": "api26.aab"}]}, "minSdk"),
            "another application": ({"artifacts": [standard, {**legacy, "aab": "other-app.aab"}]}, "built for com.other.app"),
            "missing file": ({"artifacts": [standard, {**legacy, "aab": "absent.aab"}]}, "AAB file not found"),
            "no bundle": ({"artifacts": [standard, {**legacy, "aab": "wear.aab"}]}, "Cannot read the package"),
        }
        for name, (change, reason) in {**cases, "flat entry": (None, "exactly two artifacts")}.items():
            with self.subTest(case=name):
                entry = flat if change is None else {**self.releases[0], **change}
                self.write_batch(releases=[entry])
                code, _, err, connect, _ = self.run_release(approve=False)
                self.assertEqual(code, 1, err)
                self.assertIn(reason, err)
                connect.assert_not_called()

    def test_a_watch_track_and_another_app_keep_the_single_bundle_shape(self):
        self.write_batch(releases=[{"track": "wear:production", "artifacts": self.releases[0]["artifacts"],
                                    "notesFile": "wear-notes.txt"}])
        code, _, err, connect, _ = self.run_release(approve=False)
        self.assertEqual(code, 1, err)
        self.assertIn("carries one bundle", err)
        connect.assert_not_called()

    def test_the_single_track_form_takes_the_pair_and_refuses_half_of_it(self):
        base = ["production", "completed", "--aab", str(self.phone), "--version-code", "261222174",
                "--notes-file", str(self.root / "phone-notes.txt"), "--dry-run"]
        code, _, err, _, _ = self.run_release(base, approve=False)
        self.assertEqual(code, 1, err)
        self.assertIn("pass --legacy-aab", err)
        code, out, err, _, _ = self.run_release([*base, "--legacy-aab", str(self.legacy)], approve=False)
        self.assertEqual(code, 0, err)
        self.assertIn("production@261222174+26122217", out)

    def test_library_mismatch_stops_before_any_payload(self):
        self.bundles.list.return_value.execute.return_value = {
            "bundles": [{"versionCode": 8, "sha256": "other bytes"}]
        }
        code, _, err, _, _ = self.run_release()
        self.assertEqual(code, 1, err)
        self.assertIn("does not match the planned AAB SHA-256", err)
        self.bundles.upload.assert_not_called()
        self.tracks.update.assert_not_called()
        self.edits.commit.assert_not_called()
        self.edits.delete.assert_called_once_with(packageName=self.package, editId="edit-batch")

    def test_upload_version_mismatch_stops_before_any_track_update(self):
        self.next_chunk.side_effect = [
            self.legacy_uploaded, (None, {"versionCode": 9, "sha256": play.file_sha256(self.wear)})
        ]
        code, _, err, _, _ = self.run_release()
        self.assertEqual(code, 1, err)
        self.assertIn("expects 8", err)
        self.tracks.update.assert_not_called()
        self.edits.commit.assert_not_called()

    def test_missing_first_use_evidence_and_dry_run_never_open_an_edit(self):
        code, _, err, connect, _ = self.run_release(approve=False)
        self.assertEqual(code, 2, err)
        connect.assert_not_called()
        code, out, err, connect, _ = self.run_release(self.argv + ["--dry-run"], approve=False)
        self.assertEqual(code, 0, err)
        self.assertIn("Planned operations", out)
        connect.assert_not_called()

    def test_a_publication_without_the_go_names_the_line_and_never_connects(self):
        code, out, err, connect, _ = self.run_release(self.argv[:-2])
        self.assertEqual(code, 2, err)
        self.assertIn("production@261222174+26122217 wear:production@8 wear:internal@8 listing", out)
        self.assertIn("Record the owner's go there as this line", err)
        connect.assert_not_called()

    def test_duplicate_tracks_and_cross_app_entries_are_rejected_locally(self):
        for new_entry in [self.releases[0], {**self.releases[0], "packageName": "com.other.app"}]:
            with self.subTest(entry=new_entry):
                self.write_batch(releases=[*self.releases, new_entry])
                code, _, err, connect, _ = self.run_release(approve=False)
                self.assertEqual(code, 1, err)
                connect.assert_not_called()


if __name__ == "__main__":
    unittest.main()
