#!/usr/bin/env python3
"""Detect blank black frames and debug-build marks in published documentation PNG screenshots (S4993)."""

import argparse
import concurrent.futures
import io
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "utils"))
from filedo_cli import list_files  # noqa: E402

try:
    from PIL import Image, ImageOps, ImageStat
except ImportError as exc:
    print(f"docs_screenshots_clean: Pillow is required: {exc}", file=sys.stderr)
    sys.exit(2)


DEFAULT_TESSERACT_CANDIDATES = (
    r"C:\Program Files\Tesseract-OCR\tesseract.exe",
    r"C:\Program Files (x86)\Tesseract-OCR\tesseract.exe",
)

OVERLAY_RE = re.compile(
    r"(?:DEBUG|DEBG|DEBU|V2\.\d+.*?(?:9\d{3}|1\d{3}|0080|0086)|2\.6[01]\.\d{3,4}|9251|9012|1300|9110)",
    re.IGNORECASE,
)
DEBUG_TEXT_RE = re.compile(r"(?:-DEBUG\b|\bDEBUG\b)", re.IGNORECASE)
DEBUG_SETTINGS_PHRASES = (
    "DEBUG LOGS AND TEST TOOLS",
    "DEBUG LOGS AND TEST",
    "RUN INTEGRATION TESTS",
    "IMPORT TEST CREDENTIALS",
    "RELEASED TICKETS",
    "MIRROR SESSION LOG",
)
RELEASE_LOG_BUTTONS_ONLY_RE = re.compile(
    r"(?:SHARE\s+DEBUG\s+LOGS|SAVE\s+DEBUG\s+LOGS)", re.IGNORECASE
)
WEAR_TOP_RE = re.compile(r"(?:\d{2,4}\.\d{2,3}-DE|DEBUG|DEBG)", re.IGNORECASE)
# Clipped bottom-edge header of "Debug logs and test tools" on tablet Settings overview (480..500px)
CLIPPED_DEBUG_GROUP_RE = re.compile(
    r"(?:DEBUG\s+LOGS\s+AND\s+TEST|TEST\s+TOOLS|LANCE\s+AND\s+TACT\s+TANL|LANE\s+AND\s+TACT\s+TANL)",
    re.IGNORECASE,
)
# Named luminance thresholds separating blank / nearly uniform black frames from dark UI screens
BLANK_FRAME_MAX_MEAN = 10.0
BLANK_FRAME_MAX_STDDEV = 3.0
BLANK_FRAME_VISIBLE_LUMA = 24
BLANK_FRAME_MIN_VISIBLE_RATIO = 0.0005


def find_tesseract(explicit: str | None) -> str | None:
    if explicit:
        return explicit if Path(explicit).is_file() else None
    found = shutil.which("tesseract")
    if found:
        return found
    for candidate in DEFAULT_TESSERACT_CANDIDATES:
        if Path(candidate).is_file():
            return candidate
    return None


def ocr_image(tesseract_exe: str, img: Image.Image, psm: str) -> str:
    buf = io.BytesIO()
    img.convert("RGB").save(buf, format="PNG")
    proc = subprocess.run(
        [tesseract_exe, "stdin", "stdout", "--psm", psm],
        input=buf.getvalue(),
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        check=False,
    )
    return proc.stdout.decode("utf-8", "ignore")


def normalize_crop_for_ocr(crop: Image.Image, scale: int) -> Image.Image:
    gray = crop.convert("L")
    mean = ImageStat.Stat(gray).mean[0]
    prepared = ImageOps.invert(crop.convert("RGB")) if mean < 128 else crop.convert("RGB")
    return prepared.resize((prepared.width * scale, prepared.height * scale), Image.BICUBIC)


def detect_blank_frame(gray: Image.Image) -> str | None:
    total_pixels = gray.width * gray.height
    if total_pixels == 0:
        return "blank-frame: empty image"

    stat = ImageStat.Stat(gray)
    mean = stat.mean[0]
    stddev = stat.stddev[0]
    _, max_luma = gray.getextrema()
    visible_ratio = sum(gray.histogram()[BLANK_FRAME_VISIBLE_LUMA:]) / total_pixels

    if (
        mean <= BLANK_FRAME_MAX_MEAN
        and stddev <= BLANK_FRAME_MAX_STDDEV
        and (max_luma < BLANK_FRAME_VISIBLE_LUMA or visible_ratio < BLANK_FRAME_MIN_VISIBLE_RATIO)
    ):
        return (
            f"blank-frame: mean={mean:.2f}, stddev={stddev:.2f}, "
            f"max={max_luma}, visible={visible_ratio:.4%}"
        )
    return None


def detect_file(tesseract_exe: str, path: Path, repo_root: Path) -> tuple[str, list[str]]:
    try:
        rel = path.resolve().relative_to(repo_root.resolve()).as_posix()
    except ValueError:
        rel = path.as_posix()

    im = Image.open(path).convert("RGB")
    w, h = im.size
    gray = im.convert("L")

    # 0. Reject fully black or nearly uniform black frames before running OCR
    blank_reason = detect_blank_frame(gray)
    if blank_reason is not None:
        return rel, [blank_reason]

    reasons: list[str] = []

    # 1. Bottom-right VersionOverlayManager text (standard phone + wide tablet)
    br_h = max(28, int(h * 0.035))
    br_crop = im.crop((int(w * 0.52), max(0, h - br_h), w, h))
    br_lo, br_hi = br_crop.convert("L").getextrema()
    if br_lo != br_hi:
        scale = 5 if w >= 700 else 4
        br_text = ocr_image(tesseract_exe, normalize_crop_for_ocr(br_crop, scale), "6")
        br_clean = " | ".join(ln.strip() for ln in br_text.splitlines() if ln.strip())
        if OVERLAY_RE.search(br_clean):
            reasons.append(f"version-overlay: {br_clean}")
        elif w >= 700:
            # Narrow strip for small 8sp overlay on wide tablet frames
            narrow = im.crop((max(0, w - 180), max(0, h - 20), w, h))
            n_lo, n_hi = narrow.convert("L").getextrema()
            if n_lo != n_hi:
                n_text = ocr_image(tesseract_exe, normalize_crop_for_ocr(narrow, 5), "6")
                n_clean = " | ".join(ln.strip() for ln in n_text.splitlines() if ln.strip())
                if OVERLAY_RE.search(n_clean) or ("V2." in n_clean.upper() and any(ch.isdigit() for ch in n_clean)):
                    reasons.append(f"version-overlay: {n_clean}")

    # 2. Full-image OCR for -DEBUG version strings, Debug settings group, and Chucker
    f_mean = ImageStat.Stat(gray).mean[0]
    f_im = ImageOps.invert(im) if f_mean < 100 else im
    full_text = ocr_image(tesseract_exe, f_im, "11")
    full_lines = [ln.strip() for ln in full_text.splitlines() if ln.strip()]

    non_release_debug_lines = []
    for ln in full_lines:
        if DEBUG_TEXT_RE.search(ln):
            stripped = RELEASE_LOG_BUTTONS_ONLY_RE.sub("", ln).strip()
            if DEBUG_TEXT_RE.search(stripped):
                non_release_debug_lines.append(ln)
    if non_release_debug_lines:
        reasons.append("debug-version-text: " + " / ".join(non_release_debug_lines[:2]))

    settings_hits = [
        ln for ln in full_lines if any(phrase in ln.upper() for phrase in DEBUG_SETTINGS_PHRASES)
    ]
    if not settings_hits and h > 48:
        # Check half-clipped group header along bottom edge (e.g. tablet Settings overview)
        bottom_strip = im.crop((0, max(0, h - 48), w, h))
        bs_lo, bs_hi = bottom_strip.convert("L").getextrema()
        if bs_lo != bs_hi:
            bs_text = ocr_image(tesseract_exe, normalize_crop_for_ocr(bottom_strip, 3), "6")
            bs_lines = [ln.strip() for ln in bs_text.splitlines() if ln.strip()]
            settings_hits = [
                ln
                for ln in bs_lines
                if (
                    any(
                        phrase in ln.upper()
                        for phrase in ("DEBUG LOGS AND TEST", "DEBUG LOGS", "TEST TOOLS")
                    )
                    or CLIPPED_DEBUG_GROUP_RE.search(ln)
                )
                and not RELEASE_LOG_BUTTONS_ONLY_RE.search(ln)
            ]
        if not settings_hits and w >= 700:
            left_bottom = im.crop((40, max(0, h - 36), int(w * 0.48), h))
            lb_lo, lb_hi = left_bottom.convert("L").getextrema()
            if lb_lo != lb_hi:
                lb_text = ocr_image(tesseract_exe, normalize_crop_for_ocr(left_bottom, 3), "6")
                lb_lines = [ln.strip() for ln in lb_text.splitlines() if ln.strip()]
                if any(
                    CLIPPED_DEBUG_GROUP_RE.search(ln)
                    or ("ALL ABOUT THIS APPLICATION" in upper_full_check if False else False)
                    for ln in lb_lines
                ):
                    settings_hits = lb_lines
    if settings_hits:
        reasons.append("debug-settings-group: " + " / ".join(settings_hits[:2]))

    chucker_hits = [ln for ln in full_lines if "CHUCKER" in ln.upper()]
    if chucker_hits:
        reasons.append("chucker-notification: " + " / ".join(chucker_hits[:2]))

    # 3. Wear round/square top-clipped -DEBUG version line
    if abs(w - h) <= 4 and w <= 600:
        top_crop = im.crop((int(w * 0.15), 0, int(w * 0.85), min(75, h)))
        t_lo, t_hi = top_crop.convert("L").getextrema()
        if t_lo != t_hi:
            top_text = ocr_image(tesseract_exe, normalize_crop_for_ocr(top_crop, 3), "6")
            top_clean = " | ".join(ln.strip() for ln in top_text.splitlines() if ln.strip())
            # Release Wear About shows "Build: ..." without a -DEBUG version row above it
            has_clipped_wear_debug = (
                "BUILD:" in top_clean.upper()
                and any(ch.isdigit() for ch in top_clean.split("|")[0])
                and ("-" in top_clean.split("|")[0] or "1250" in top_clean.split("|")[0])
                and not top_clean.upper().startswith("BUILD:")
            )
            if WEAR_TOP_RE.search(top_clean) or has_clipped_wear_debug:
                reasons.append(f"wear-debug-version: {top_clean}")

    # 4. Android App Info screen showing the red debug launcher icon
    upper_full = full_text.upper()
    if "APP INFO" in upper_full and "FAST MEDIA SORTER" in upper_full:
        icon_box = im.crop((int(w * 0.40), int(h * 0.24), int(w * 0.60), int(h * 0.36)))
        red_pixels = sum(
            1 for r, g, b in icon_box.getdata() if r > 180 and g < 60 and b < 60
        )
        if red_pixels > 400:
            reasons.append(f"debug-launcher-icon: red_pixels={red_pixels}")

    # Deduplicate reasons preserving order
    unique_reasons: list[str] = []
    seen = set()
    for reason in reasons:
        key = reason.split(":", 1)[0]
        if key not in seen:
            seen.add(key)
            unique_reasons.append(reason)

    return rel, unique_reasons


def main() -> int:
    parser = argparse.ArgumentParser(description="Scan documentation PNGs for blank black frames and debug-build marks.")
    parser.add_argument("--root", default=".", help="Repository root for relative paths.")
    parser.add_argument("--dir", action="append", help="Directory to scan recursively. May be repeated.")
    parser.add_argument("--files", nargs="*", help="Specific PNG file paths to scan.")
    parser.add_argument("--tesseract", default=None, help="Explicit path to tesseract executable.")
    parser.add_argument("--json", action="store_true", help="Emit JSON array to stdout.")
    args = parser.parse_args()

    repo_root = Path(args.root).resolve()
    tesseract_exe = find_tesseract(args.tesseract)
    if not tesseract_exe:
        print("docs_screenshots_clean: tesseract executable not found", file=sys.stderr)
        return 2

    targets: list[Path] = []
    if args.files is not None:
        for item in args.files:
            if not item.strip():
                continue
            p = Path(item)
            if not p.is_absolute():
                p = repo_root / p
            if not p.is_file():
                print(f"docs_screenshots_clean: file not found: {item}", file=sys.stderr)
                return 2
            targets.append(p)
    else:
        for directory in args.dir or ["documentation/assets/images"]:
            scan_dir = repo_root / directory
            if not scan_dir.is_dir():
                print(f"docs_screenshots_clean: directory not found: {scan_dir}", file=sys.stderr)
                return 2
            targets.extend(sorted(Path(found) for found in list_files(str(scan_dir), "*.png")))

    findings = []
    if len(targets) <= 1:
        results = [detect_file(tesseract_exe, p, repo_root) for p in targets]
    else:
        workers = min(8, len(targets))
        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
            results = list(pool.map(lambda p: detect_file(tesseract_exe, p, repo_root), targets))

    for rel, reasons in results:
        if reasons:
            findings.append({"file": rel, "reasons": reasons})

    if args.json:
        print(json.dumps(findings, ensure_ascii=True))
    else:
        for item in findings:
            print(f"{item['file']}: {'; '.join(item['reasons'])}")

    return 0


if __name__ == "__main__":
    sys.exit(main())
