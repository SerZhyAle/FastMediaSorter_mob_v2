"""Coordinate Google Play edits and record the outcome of each guarded commit."""

import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
from hashlib import sha256
from http.client import HTTPSConnection
import json
import os
from pathlib import Path
import re
import sys
import time
from urllib.parse import parse_qs, urlsplit


SCOPE = "https://www.googleapis.com/auth/androidpublisher"
GUARD = "ERROR_IF_IN_REVIEW"
API_NUM_RETRIES = 5
LOCK_POLL_SECONDS = 0.25
CONFIRM_WAIT_SECONDS = 900
PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
ERROR_ACCESS_DENIED = 5
STILL_ACTIVE = 259
REPO_ROOT = Path(__file__).resolve().parents[2]
_UTILS_DIR = str(Path(__file__).resolve().parents[1] / "utils")
if _UTILS_DIR not in sys.path:
    sys.path.insert(0, _UTILS_DIR)
from filedo_cli import list_files, wait_for  # noqa: E402
from ticket_id_grammar import get_ticket_id_exact_regex  # noqa: E402

GO_TICKET = get_ticket_id_exact_regex(REPO_ROOT)
GO_LINE = re.compile(
    r"^\s*(?:[-*]\s+)?Owner go:\s*(?P<package>[^|\s]+)\s*\|\s*(?P<targets>[^|]+?)\s*\|\s*"
    r"\d{4}-\d{2}-\d{2}\s*\|\s*(?!<)\S.*$"
)


class PlayStop(Exception):
    """The operator needs independent evidence before continuing."""


def package_id(value):
    if not re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+", value):
        raise ValueError(f"Invalid application id: {value}")
    return value


def external_key():
    value = os.environ.get("SZA_PLAY_SERVICE_ACCOUNT_JSON")
    if not value:
        raise PlayStop("Set SZA_PLAY_SERVICE_ACCOUNT_JSON to a key file outside all repositories.")
    path = Path(value).expanduser().resolve()
    if not path.is_file() or any((parent / ".git").exists() for parent in path.parents):
        raise PlayStop("SZA_PLAY_SERVICE_ACCOUNT_JSON must point to an existing file outside all repositories.")
    return path


def state_root():
    if os.name == "nt":
        return Path(os.environ["LOCALAPPDATA"]) / "sza" / "play-publishing"
    return Path.home() / ".local" / "state" / "sza" / "play-publishing"


def try_lock(lock):
    lock.seek(0)
    if os.name == "nt":
        import msvcrt
        msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
    else:
        import fcntl
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)


def holder_path(root, package):
    return root / f"{package}.holder.json"


def process_alive(pid):
    if os.name == "nt":
        import ctypes
        from ctypes import wintypes
        # os.kill(pid, 0) would terminate the process on Windows, so ask the process table instead.
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.OpenProcess.restype = wintypes.HANDLE
        handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
        if not handle:
            return ctypes.get_last_error() == ERROR_ACCESS_DENIED
        try:
            code = wintypes.DWORD()
            return bool(kernel32.GetExitCodeProcess(handle, ctypes.byref(code))) and code.value == STILL_ACTIVE
        finally:
            kernel32.CloseHandle(handle)
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


def format_age(seconds):
    seconds = max(int(seconds), 0)
    if seconds < 60:
        return f"{seconds} s"
    if seconds < 3600:
        return f"{seconds // 60} min"
    return f"{seconds // 3600} h {seconds % 3600 // 60} min"


def describe_holder(path):
    try:
        record = read_object(path)
        pid = record["pid"]
        if not isinstance(pid, int) or isinstance(pid, bool) or pid <= 0:
            raise ValueError("pid")
        command = " ".join(str(part) for part in record["argv"])
        age = (datetime.now(timezone.utc) - datetime.fromisoformat(record["acquiredAt"])).total_seconds()
    except (ValueError, KeyError, TypeError):
        return ("No usable holder record sits beside the lock, so the holder is unknown; the lock was taken "
                "by a process that predates holder records, or it was released a moment ago.")
    facts = f"pid {pid}, took the lock {format_age(age)} ago, command: {command}."
    if process_alive(pid):
        return f"Holder is running - {facts}"
    return (f"Holder record is stale - {facts} That process is no longer running, yet the lock is still held, "
            "so the real holder is unknown.")


def describe_lock_refusal(root, package, lock_path):
    message = (f"Another process on this workstation holds the local publishing lock for {package} "
               f"({lock_path}); this is a local file lock, not a Play-side condition. "
               f"{describe_holder(holder_path(root, package))}")
    active = root / f"{package}.active.json"
    try:
        edit_id = read_object(active)["editId"]
    except (ValueError, KeyError):
        return message
    return f"{message} Open Play edit recorded in {active}: {edit_id}."


def record_holder(path):
    # Diagnostic only: a failed write must not stop the publishing step that the lock itself protects.
    try:
        save_record(path, {"pid": os.getpid(), "argv": [sys.executable, *sys.argv], "acquiredAt": utc_now()})
    except OSError:
        pass


@contextmanager
def app_lock(package, wait=0.0):
    root = state_root()
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    lock_path = root / f"{package_id(package)}.lock"
    holder = holder_path(root, package)
    deadline = time.monotonic() + wait
    while True:
        lock = None
        try:
            # Keep the lock file in place so waiters and future processes lock the same inode. A sibling that
            # holds it with no sharing makes the open itself fail on Windows, which is the lock being held too
            # (GOOGLE-PLAY 0.5 section 9 B).
            lock = lock_path.open("a+b")
            try_lock(lock)
            break
        except OSError as exc:
            if lock is not None:
                lock.close()
            if time.monotonic() >= deadline:
                raise PlayStop(describe_lock_refusal(root, package, lock_path)) from exc
        wait_for(LOCK_POLL_SECONDS)
    with lock:
        # The record sits beside the lock, never inside it: a Windows byte-range lock makes that byte unreadable.
        record_holder(holder)
        try:
            yield root
        finally:
            try:
                holder.unlink(missing_ok=True)
            except OSError:
                pass


def read_object(path):
    try:
        data = json.loads(Path(path).read_text(encoding="utf-8-sig"))
    except (OSError, ValueError) as exc:
        raise ValueError(f"Cannot read JSON from {path}: {exc}") from exc
    if not isinstance(data, dict):
        raise ValueError(f"{path} must contain a JSON object.")
    return data


def has_reference(value):
    return isinstance(value, str) and bool(value.strip())


def load_preflight(path, package, operations):
    if not path:
        raise PlayStop("Supply --preflight with the approved batch and first-use evidence before opening an edit.")
    try:
        evidence = read_object(path)
    except ValueError as exc:
        raise PlayStop(str(exc)) from exc
    if evidence.get("packageName") != package or evidence.get("operations") != operations:
        raise PlayStop("The approved preflight must match the application and its exact planned operations.")
    if not has_reference(evidence.get("authorization")):
        raise PlayStop("Record the owner's authorization for the exact Play operations.")
    if not has_reference(evidence.get("acceptedArtifact")):
        raise PlayStop("Record an accepted prior artifact for this application before using the API publisher.")
    if not has_reference(evidence.get("manifestComparison")):
        raise PlayStop("Record the manifest comparison or that this edit carries no artifact.")
    declarations = evidence.get("newForegroundServices")
    if not isinstance(declarations, dict) or any(
        not has_reference(kind) or not has_reference(saved) for kind, saved in declarations.items()
    ):
        raise PlayStop("Record a saved App content declaration for every new foreground-service type.")
    return evidence


def go_targets(operations):
    """Name what each planned operation changes, so a go for one version or channel covers no other."""
    targets = []
    for operation in operations:
        if "track" in operation:
            # A phone release carries two bundles; the go names both, so approval of one is not approval of the pair.
            artifacts = operation.get("artifacts") or [operation]
            targets.append(f"{operation['track']}@{'+'.join(str(item['versionCode']) for item in artifacts)}")
        elif "listing" in operation:
            targets.append("listing")
        elif "clearTrack" in operation:
            targets.append(f"clear:{operation['clearTrack']}")
        elif "clearImageType" in operation:
            targets.append(f"clear-images:{operation['clearImageType']}")
        else:
            raise PlayStop(f"No go target is defined for the planned operation: {operation}")
    return targets


def go_line_template(package, operations):
    return f"Owner go: {package} | {' '.join(go_targets(operations))} | <yyyy-MM-dd> | <the owner's words>"


def go_files(reference):
    if get_ticket_id_exact_regex(REPO_ROOT).fullmatch(reference):
        plan = REPO_ROOT / "PLAN"
        return sorted(Path(found) for folder in (plan, plan / "archive")
                      for found in list_files(folder, f"{reference}_*.md", depth=1))
    path = Path(reference).expanduser().resolve()
    return [path] if path.is_file() else []


def unfenced_lines(text):
    # A line inside a code block is an example of the format, never the owner's go.
    fenced = False
    for line in text.splitlines():
        if line.lstrip().startswith(("```", "~~~")):
            fenced = not fenced
        elif not fenced:
            yield line


def load_go(reference, package, operations):
    """Find the owner's go for this application and these targets in a release ticket or plan file."""
    remedy = f"Record the owner's go there as this line: {go_line_template(package, operations)}"
    if not has_reference(reference):
        raise PlayStop("A commit needs the owner's recorded go. Pass -Go <Sxxxx or release plan file>. " + remedy)
    files = go_files(reference.strip())
    if not files:
        raise PlayStop(f"-Go {reference} names no release ticket under PLAN/ and no release plan file. {remedy}")
    required = set(go_targets(operations))
    for path in files:
        try:
            text = path.read_text(encoding="utf-8-sig")
        except (OSError, UnicodeDecodeError) as exc:
            raise PlayStop(f"Cannot read the release record {path}: {exc}") from exc
        for line in unfenced_lines(text):
            found = GO_LINE.match(line)
            if (found and found["package"] == package
                    and required <= set(re.split(r"[\s,]+", found["targets"]))):
                return {"file": str(path), "line": line.strip()}
    searched = ", ".join(str(path) for path in files)
    raise PlayStop(f"No owner go for {package} covering {' '.join(sorted(required))} in {searched}. {remedy}")


def file_sha256(path):
    with open(path, "rb") as stream:
        digest = sha256()
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
        return digest.hexdigest()


def json_sha256(value):
    return sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()


def utc_now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def save_record(path, record):
    staged = path.with_suffix(".tmp")
    with staged.open("w", encoding="utf-8") as stream:
        json.dump(record, stream, indent=2, ensure_ascii=False)
        stream.flush()
        os.fsync(stream.fileno())
    staged.replace(path)


def pending_path(root, package):
    return root / f"{package}.pending.json"


def receipt_path(root, package, record):
    batch = json_sha256([record["authorization"], record["operations"]])
    return root / f"{package}.{batch}.committed.json"


def ensure_writes_allowed(root, package, evidence=None):
    pending = pending_path(root, package)
    if pending.exists():
        raise PlayStop(f"{package} has an unresolved commit in {pending}. Read the result back before any write.")
    if evidence is not None and receipt_path(root, package, evidence).exists():
        raise PlayStop(f"This authorized batch for {package} already has a commit receipt.")


def reconcile(package, edit_id, outcome, reference):
    if outcome not in ("committed", "not-committed") or not has_reference(reference):
        raise ValueError("Record a confirmed outcome and reference to independent read-back.")
    with app_lock(package) as root:
        pending = pending_path(root, package)
        record = read_object(pending)
        if record["editId"] != edit_id or record["packageName"] != package:
            raise PlayStop("The observation must match the pending application and edit.")
        record.update(outcome=outcome, readBack=reference, reconciledAt=utc_now())
        save_record(pending, record)
        destination = receipt_path(root, package, record) if outcome == "committed" else (
            root / f"{package}.{sha256(edit_id.encode()).hexdigest()}.not-committed.json"
        )
        pending.replace(destination)
        return destination


class SingleRequestHttp:
    """Use an authenticated connection that does not replay a commit on a broken socket."""

    def __init__(self, credentials):
        self.credentials = credentials

    def request(self, uri, method="GET", body=None, headers=None, **_options):
        from google_auth_httplib2 import Request
        from httplib2 import Http, Response

        url = urlsplit(uri)
        if (url.scheme, url.netloc, method) != ("https", "androidpublisher.googleapis.com", "POST"):
            raise ValueError("Unexpected endpoint for a Google Play commit.")
        # The generated request advertises gzip and this raw connection decompresses nothing: a compressed
        # answer to an accepted commit failed to parse, and a compressed refusal hid the text that selects
        # the held mode.
        headers = {key: value for key, value in (headers or {}).items() if key.lower() != "accept-encoding"}
        headers["accept-encoding"] = "identity"
        self.credentials.before_request(Request(Http(timeout=120)), method, uri, headers)
        target = url.path + ("?" + url.query if url.query else "")
        connection = HTTPSConnection(url.hostname, timeout=120)
        try:
            connection.request(method, target, body=body, headers=headers)
            response = connection.getresponse()
            response_headers = dict(response.getheaders())
            response_headers["status"] = str(response.status)
            return Response(response_headers), response.read()
        finally:
            connection.close()


def connect_publisher(package):
    from google.auth.exceptions import GoogleAuthError
    from google.oauth2 import service_account
    from googleapiclient.discovery import build

    key = external_key()
    try:
        credentials = service_account.Credentials.from_service_account_file(str(key), scopes=[SCOPE])
    except (GoogleAuthError, OSError, ValueError) as exc:
        raise PlayStop("The configured service-account key could not be loaded.") from exc
    service = build("androidpublisher", "v3", credentials=credentials, static_discovery=True)
    # Discovery can lag the REST API. Check argument support before the publisher opens an edit.
    try:
        uri = service.edits().commit(
            packageName=package, editId="discovery-check", changesInReviewBehavior=GUARD
        ).uri
        if parse_qs(urlsplit(uri).query).get("changesInReviewBehavior") != [GUARD]:
            raise ValueError("missing guard in request URI")
    except (AttributeError, TypeError, ValueError) as exc:
        raise PlayStop("Install a Google Play API client with changesInReviewBehavior support.") from exc
    return service, SingleRequestHttp(credentials)


def connect_reader(legacy_key):
    from google.oauth2 import service_account
    from googleapiclient.discovery import build

    key = external_key() if os.environ.get("SZA_PLAY_SERVICE_ACCOUNT_JSON") else Path(legacy_key)
    credentials = service_account.Credentials.from_service_account_file(str(key), scopes=[SCOPE])
    return build("androidpublisher", "v3", credentials=credentials, cache_discovery=False)


def status_code(exc):
    status = getattr(getattr(exc, "resp", None), "status", None)
    return status if isinstance(status, int) else None


def is_edit_invalidated(exc):
    # S4818: a committed edit answers every later call with "already been successfully committed",
    # which is the same fact as "deleted" for every caller here - the edit is closed and cannot be
    # discarded. Without this arm, a lost commit response leaves the active record naming an edit
    # that discard_edit can never close, so open_edit refuses forever and even a track READ is
    # impossible. Observed 2026-11-24 after a dropped response to a committed internal-track edit.
    return status_code(exc) in (400, 404, 409) and bool(
        re.search(r"\b(?:this |the )?edit (?:has been|was) deleted\b", str(exc), re.IGNORECASE)
        or re.search(r"\b(?:this |the )?edit has already been successfully committed\b",
                     str(exc), re.IGNORECASE)
    )


def error_reason(exc, reason):
    try:
        error = json.loads(exc.content)["error"]
    except (AttributeError, TypeError, ValueError, KeyError):
        return False
    details = error.get("details") if isinstance(error, dict) else None
    return isinstance(details, list) and any(
        detail.get("reason") == reason for detail in details if isinstance(detail, dict)
    )


def hold_required(exc):
    message = str(exc).lower()
    return (status_code(exc) == 400 and "changesnotsentforreview" in message
            and ("cannot be sent for review automatically" in message
                 or bool(re.search(r"changesnotsentforreview (?:must be set to|is required to be) true", message))))


def validate_edit(service, package, edit_id):
    try:
        service.edits().validate(packageName=package, editId=edit_id).execute(num_retries=API_NUM_RETRIES)
        return True
    except Exception as exc:
        if not hold_required(exc):
            raise
        print("Play requires the held mode. This edit could not be validated through the API.")
        return False


def confirm_path(package):
    target = os.environ.get("SZA_PLAY_CONFIRM_FILE")
    return Path(target).expanduser().resolve() if target else state_root() / f"{package}.confirm.txt"


def read_answer_file(path, challenge):
    deadline = time.monotonic() + CONFIRM_WAIT_SECONDS
    while True:
        try:
            answer = path.read_text(encoding="utf-8-sig", errors="replace").strip()
        except OSError:
            answer = ""
        # A leading part of the challenge is a write still in progress, not a wrong answer.
        if answer and (answer == challenge or not challenge.startswith(answer)):
            try:
                path.unlink(missing_ok=True)
            except OSError:
                pass  # The next prompt clears the file again and stops if it cannot.
            return answer
        if time.monotonic() >= deadline:
            raise PlayStop(f"No Publishing overview confirmation arrived in {path} within "
                           f"{format_age(CONFIRM_WAIT_SECONDS)}. This commit request was not sent.")
        wait_for(LOCK_POLL_SECONDS)


def confirm_overview(package, edit_id, mode, evidence):
    """Take the exact challenge from the answer file written after reading Publishing overview.

    No console is read: whoever runs the release, an agent included, answers through the file.
    """
    challenge = f"{package} {edit_id} {mode}"
    answer_file = confirm_path(package)
    # Cleared before the prompt, so only an answer written for this request can be read.
    try:
        answer_file.unlink(missing_ok=True)
    except OSError as exc:
        raise PlayStop(f"Could not clear the confirmation file {answer_file}.") from exc
    sys.stdout.flush()
    print(f"Confirm Publishing overview is clear of review and contains only the approved batch "
          f"({evidence['authorization']}). Write '{challenge}' into {answer_file} to commit.",
          file=sys.stderr, flush=True)
    if read_answer_file(answer_file, challenge) != challenge:
        raise PlayStop("Commit stopped. The Publishing overview confirmation did not match.")


def discard_edit(edits, package, edit_id):
    try:
        edits.delete(packageName=package, editId=edit_id).execute(num_retries=API_NUM_RETRIES)
    except Exception as exc:
        if status_code(exc) != 404 and not is_edit_invalidated(exc):
            raise PlayStop(f"Could not close Play edit {edit_id}. Its closure must be verified before a new edit.") from exc


@contextmanager
def open_edit(service, package, root):
    edits = service.edits()
    active = root / f"{package}.active.json"
    pending = pending_path(root, package)
    if active.exists():
        discard_edit(edits, package, read_object(active)["editId"])
        active.unlink()
    edit_id = edits.insert(packageName=package, body={}).execute()["id"]
    try:
        save_record(active, {"editId": edit_id})
    except OSError as exc:
        discard_edit(edits, package, edit_id)
        raise PlayStop(f"Could not persist the open Play edit {edit_id}. It was closed.") from exc
    edit = {"id": edit_id, "committed": False}
    try:
        yield edit
    except Exception as exc:
        if is_edit_invalidated(exc):
            raise PlayStop("The Play edit was invalidated. Check other edit users and Console activity.") from exc
        raise
    finally:
        if not pending.exists() or read_object(pending)["editId"] != edit_id:
            if not edit["committed"]:
                discard_edit(edits, package, edit_id)
            active.unlink()


def ensure_probe_allowed(service, root, package):
    pending = pending_path(root, package)
    if not pending.exists():
        return
    edit_id = read_object(pending)["editId"]
    try:
        service.edits().get(packageName=package, editId=edit_id).execute(num_retries=API_NUM_RETRIES)
    except Exception as exc:
        if status_code(exc) == 404 or is_edit_invalidated(exc):
            return
        raise PlayStop(f"Could not verify whether unresolved edit {edit_id} is closed.") from exc
    raise PlayStop(f"Unresolved edit {edit_id} is still open. Inspect Publishing overview without opening another edit.")


@contextmanager
def probe_edit(package, legacy_key):
    # GOOGLE-PLAY 0.5 section 9 B: a probe tries the lock once and reports it rather than waiting.
    with app_lock(package) as root:
        service = connect_reader(legacy_key)
        ensure_probe_allowed(service, root, package)
        with open_edit(service, package, root) as edit:
            yield service, edit["id"]


def is_forbidden(exc):
    # The refusal may arrive wrapped: a failed edit cleanup raises over the original 403.
    while exc is not None:
        if status_code(exc) == 403:
            return True
        exc = exc.__cause__ or exc.__context__
    return False


def describe_refused_identity(http):
    account = getattr(getattr(http, "credentials", None), "service_account_email", None) or "unknown"
    key = os.environ.get("SZA_PLAY_SERVICE_ACCOUNT_JSON") or "not set"
    return (f"Google Play answered HTTP 403 to service account {account} (SZA_PLAY_SERVICE_ACCOUNT_JSON: {key}). "
            "A read-only account can pass the upload and be refused later; a missing App content declaration "
            "answers 403 too, so read the Play message.")


@contextmanager
def publishing_edit(package, operations, preflight, connector=None, *, go=None, commits=True):
    approval = load_go(go, package, operations) if commits else None
    # Assigned after the load: a preflight file can never supply the go that commit_edit requires.
    evidence = {**load_preflight(preflight, package, operations), "go": approval}
    with app_lock(package) as root:
        ensure_writes_allowed(root, package, evidence)
        service, http = (connector or connect_publisher)(package)
        try:
            with open_edit(service, package, root) as edit:
                yield service, edit, root, evidence, http
        except Exception as exc:
            if is_forbidden(exc):
                print(describe_refused_identity(http), file=sys.stderr, flush=True)
            raise


def commit_edit(service, package, edit, root, evidence, http=None, confirm=None):
    if not evidence.get("go"):
        raise PlayStop("This edit carries no recorded owner go. No commit was sent.")
    confirm = confirm or confirm_overview
    edit_id = edit["id"]
    pending = pending_path(root, package)
    record = {"packageName": package, "editId": edit_id, **{
        key: evidence[key] for key in ("authorization", "operations", "go")
    }}

    def send(mode):
        held = mode == "held"
        confirm(package, edit_id, mode, evidence)
        request = service.edits().commit(
            packageName=package, editId=edit_id, changesInReviewBehavior=GUARD,
            **({"changesNotSentForReview": True} if held else {})
        )
        record.update(mode=mode, attemptedAt=utc_now(), outcome="unknown")
        try:
            save_record(pending, record)
        except OSError as exc:
            raise PlayStop("Could not persist the pending commit. No commit was sent.") from exc
        try:
            response = request.execute(http=http)
            if not isinstance(response, dict) or response.get("id") != edit_id:
                raise ValueError("Commit response did not identify the edit.")
        except Exception as exc:
            status = status_code(exc)
            if (error_reason(exc, "CHANGES_ALREADY_IN_REVIEW")
                    or (status == 400 and "already have changes in review" in str(exc).lower())):
                pending.unlink()
                raise PlayStop("Google Play reports changes already in review. Wait for that review.") from exc
            if is_edit_invalidated(exc) or (status and 400 <= status < 500 and status not in (408, 409, 429)):
                pending.unlink()
                raise
            raise PlayStop(f"Commit outcome unknown for {package}, edit {edit_id} "
                           f"({type(exc).__name__}: {exc}). "
                           f"Use independent read-back before any further write. Record: {pending}") from exc
        edit["committed"] = True
        record.update(outcome="committed", committedAt=utc_now())
        try:
            save_record(pending, record)
            pending.replace(receipt_path(root, package, record))
        except OSError as exc:
            raise PlayStop(f"Play accepted edit {edit_id}, but its receipt could not be saved. "
                           f"Reconcile the pending record: {pending}") from exc

    try:
        send("automatic")
    except Exception as exc:
        if not hold_required(exc):
            raise
        print("Play requires the held mode. Recheck Publishing overview before the second request.")
        send("held")
        return True
    return False


def main(argv=None):
    parser = argparse.ArgumentParser(description="Record the read-back of an uncertain Play commit.")
    parser.add_argument("command", choices=["reconcile"])
    parser.add_argument("--package", required=True)
    parser.add_argument("--edit-id", required=True)
    parser.add_argument("--outcome", required=True, choices=["committed", "not-committed"])
    parser.add_argument("--evidence", required=True, help="Reference to independently observed Play state.")
    args = parser.parse_args(argv)
    try:
        path = reconcile(args.package, args.edit_id, args.outcome, args.evidence)
    except (OSError, PlayStop, ValueError) as exc:
        print(f"Reconciliation stopped: {exc}", file=sys.stderr)
        return 2
    print(f"Read-back recorded: {path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
