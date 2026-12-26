"""FileDO file and folder steps for the repository's Python tools, with a native fallback.

The Python side of scripts/utils/filedo-cli.ps1: the same environment switches (FILEDO_CLI_DISABLE, FILEDO_CLI_EXE,
FILEDO_CLI_STATS, FILEDO_CLI_STATE_DIR) and the same step records, which filedo-step-stats.ps1 reports.

    from filedo_cli import delete_folder, list_files, list_folders
    for path in list_files(root, "*.jsonl"): ..
"""

import datetime
import fnmatch
import json
import os
import shutil
import subprocess
import sys
import time

_REPO_ROOT = os.path.normcase(os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..")))


def _state_dir():
    chosen = os.environ.get("FILEDO_CLI_STATE_DIR")
    if chosen:
        return chosen
    base = os.environ.get("LOCALAPPDATA")
    return os.path.join(base, "filedo-cli") if base else None


def _record(operation, way, milliseconds, exit_code=0, reason="", arguments=(), count=-1, answered_by=""):
    if os.environ.get("FILEDO_CLI_STATS") == "0" or os.environ.get("CI"):
        return
    state = _state_dir()
    if not state:
        return
    # The step is the line outside this module that asked; the helper is the function here that it asked.
    frame = sys._getframe(1)
    helper = ""
    while frame.f_back and frame.f_code.co_filename == __file__:
        helper = frame.f_code.co_name
        frame = frame.f_back
    script = os.path.abspath(frame.f_code.co_filename)
    if os.path.normcase(script).startswith(_REPO_ROOT + os.sep):
        script = script[len(_REPO_ROOT) + 1:]
    now = datetime.datetime.now(datetime.timezone.utc)
    row = {
        "at": now.isoformat(), "step": f"{script}:{frame.f_lineno}".replace("\\", "/"), "helper": f"filedo_cli.{helper}",
        "operation": operation, "way": way, "ms": round(milliseconds, 1), "exitCode": exit_code, "reason": reason,
        "answeredBy": answered_by, "count": count, "arguments": list(arguments),
    }
    try:
        folder = os.path.join(state, "steps")
        os.makedirs(folder, exist_ok=True)
        with open(os.path.join(folder, now.strftime("%Y%m%d") + ".jsonl"), "a", encoding="utf-8", newline="\n") as log:
            log.write(json.dumps(row, ensure_ascii=False) + "\n")
    except OSError:
        # A lost record never fails the caller.
        pass


def _find_exe():
    if os.environ.get("FILEDO_CLI_DISABLE") == "1":
        return None, "disabled"
    for candidate in (os.environ.get("FILEDO_CLI_EXE"), shutil.which("filedo.exe")):
        if candidate and os.path.isfile(candidate):
            return candidate, ""
    return None, "filedo-absent"


def _ask(arguments):
    """The exit code and the answer of one filedo call, or a reason why there is none."""
    exe, reason = _find_exe()
    if not exe:
        return None, {}, 0, reason
    started = time.perf_counter()
    run = subprocess.run([exe, *arguments, "nohist", "--json"], capture_output=True, encoding="utf-8", errors="replace", check=False)
    spent = (time.perf_counter() - started) * 1000
    try:
        answer = json.loads(run.stdout.strip().splitlines()[-1])
    except (IndexError, ValueError):
        answer = {}
    return run.returncode, answer, spent, ""


def _walk(root, pattern, depth):
    found = []
    for base, folders, names in os.walk(root):
        found += [os.path.join(base, name) for name in names if fnmatch.fnmatch(name, pattern)]
        level = 1 if base == root else 1 + len(os.path.relpath(base, root).split(os.sep))
        if depth and level >= depth:
            folders.clear()
    return found


def _list(root, arguments, field, native):
    """The sorted paths of one listing. filedo's answer is used only when it is complete; anything else falls back to
    the native walk and says why in the step record."""
    arguments = ["list", root, *arguments]
    code, answer, spent, reason = _ask(arguments)
    if code is not None:
        data = answer.get("data") or {}
        whole = not (data.get("truncated") or data.get("incomplete") or (answer.get("numbers") or {}).get("unreadableEntries"))
        if code == 0 and data and whole:
            found = sorted(os.path.join(root, *entry["path"].split("/")) for entry in data.get(field) or [])
            _record("list", "filedo", spent, arguments=arguments, count=len(found), answered_by=data.get("answeredBy", ""))
            return found
        reason = "incomplete" if code == 0 else f"exit-{code}"
        _record("list", "filedo", spent, exit_code=code, reason=reason, arguments=arguments)
    started = time.perf_counter()
    found = sorted(native())
    _record("list", "native", (time.perf_counter() - started) * 1000, reason=reason, arguments=[root], count=len(found))
    return found


def list_files(root, pattern="*", depth=None):
    """Absolute paths of the files under root whose name matches pattern, hidden ones included, sorted.

    depth counts folder levels, 1 being root alone. A missing root is an empty answer, as it is for os.walk.
    """
    root = os.path.abspath(root)
    if not os.path.isdir(root):
        return []
    arguments = ["--type", "file"]
    if pattern != "*":
        arguments += ["--name", pattern]
    if depth:
        arguments += ["--depth", str(depth)]
    return _list(root, arguments, "files", lambda: _walk(root, pattern, depth))


def list_folders(root):
    """Absolute paths of the folders directly in root, links to folders included, sorted.

    A missing root raises, as it does for os.listdir.
    """
    root = os.path.abspath(root)
    if not os.path.isdir(root):
        raise FileNotFoundError(root)
    return _list(root, ["--type", "dir", "--links", "--depth", "1"], "entries",
                 lambda: [entry.path for entry in os.scandir(root) if entry.is_dir()])


def delete_folder(path):
    """Removes a folder with everything in it, past the Recycle Bin. A missing folder is no error; what will not go
    raises, as it does for shutil.rmtree."""
    path = os.path.abspath(path)
    if not os.path.isdir(path):
        return
    arguments = ["delete", path, "--yes", "--permanent"]
    code, _, spent, reason = _ask(arguments)
    if code is not None:
        reason = "" if code == 0 else f"exit-{code}"
        _record("delete", "filedo", spent, exit_code=code, reason=reason, arguments=arguments)
        if not os.path.exists(path):
            return
    started = time.perf_counter()
    shutil.rmtree(path)
    _record("delete", "native", (time.perf_counter() - started) * 1000, reason=reason, arguments=[path])


def wait_for(seconds):
    """Pauses like time.sleep, answered by `filedo wait --for`; an older build or no filedo sleeps natively."""
    if seconds <= 0:
        return
    arguments = ["wait", "--for", f"{int(round(seconds * 1000))}ms"]
    code, _, spent, reason = _ask(arguments)
    if code == 0:
        _record("wait", "filedo", spent, arguments=arguments)
        return
    if code is not None:
        reason = f"exit-{code}"
    time.sleep(max(0.0, seconds - spent / 1000))
    _record("wait", "native", seconds * 1000, reason=reason, arguments=arguments)


def which(name):
    """The program shutil.which finds, answered by `filedo query path`. On Windows shutil.which looks in the current
    folder first, which the query does not, so a name present there is answered natively."""
    local = any(os.path.isfile(name + ext) for ext in ["", *os.environ.get("PATHEXT", "").split(os.pathsep)])
    if not local:
        arguments = ["query", "path", name]
        code, answer, spent, reason = _ask(arguments)
        data = answer.get("data") or {}
        if code == 0 and data and not data.get("incomplete"):
            _record("query path", "filedo", spent, arguments=arguments)
            return next((match["path"] for match in data.get("matches") or [] if match.get("wins")), None)
    return shutil.which(name)
