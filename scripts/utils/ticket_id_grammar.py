"""Shared reader for the repository's ticket-id grammar in .sza-profile.json (S4689)."""

from __future__ import annotations

import json
import os
import re
from pathlib import Path

_DEFAULT_PATTERN = r"^S\d{4}$"


def resolve_repo_root(repo_root: str | Path | None = None) -> Path:
    """Resolve the repository root for .sza-profile.json lookup."""
    if repo_root is not None and str(repo_root).strip():
        return Path(repo_root)
    env_root = os.environ.get("SZA_PROJECT_ROOT", "").strip()
    if env_root:
        return Path(env_root)
    return Path(__file__).resolve().parents[2]


def get_ticket_id_patterns(repo_root: str | Path | None = None) -> list[str]:
    """Return active and legacy ticket-id regex patterns from .sza-profile.json."""
    root = resolve_repo_root(repo_root)
    profile_path = root / ".sza-profile.json"
    patterns: list[str] = []
    if profile_path.is_file():
        try:
            data = json.loads(profile_path.read_text(encoding="utf-8"))
            grammar = data.get("grammar") if isinstance(data, dict) else None
            if isinstance(grammar, dict):
                primary = grammar.get("ticketIdPattern")
                if isinstance(primary, str) and primary.strip():
                    patterns.append(primary.strip())
                legacy = grammar.get("legacyTicketIdPatterns")
                if isinstance(legacy, list):
                    for item in legacy:
                        if isinstance(item, str) and item.strip() and item.strip() not in patterns:
                            patterns.append(item.strip())
        except (OSError, ValueError):
            pass
    if not patterns:
        patterns.append(_DEFAULT_PATTERN)
    return patterns


def get_ticket_id_fragment(repo_root: str | Path | None = None) -> str:
    """Return an unanchored, non-capturing regex fragment covering all active/legacy ids."""
    cores: list[str] = []
    for pattern in get_ticket_id_patterns(repo_root):
        core = re.sub(r"\$$", "", re.sub(r"^\^", "", pattern.strip()))
        if core and core not in cores:
            cores.append(core)
    if not cores:
        return r"S\d{4}"
    if len(cores) == 1:
        return cores[0]
    return "(?:" + "|".join(cores) + ")"


def get_ticket_id_exact_regex(
    repo_root: str | Path | None = None,
    *,
    flags: int = 0,
) -> re.Pattern[str]:
    """Compile an anchored regex matching one full ticket id."""
    fragment = get_ticket_id_fragment(repo_root)
    return re.compile(rf"^(?:{fragment})$", flags)


def get_ticket_id_token_regex(
    repo_root: str | Path | None = None,
    *,
    flags: int = 0,
) -> re.Pattern[str]:
    """Compile a boundary-delimited regex matching freestanding ticket ids in text."""
    fragment = get_ticket_id_fragment(repo_root)
    return re.compile(rf"(?<![A-Za-z0-9])(?:{fragment})(?![0-9A-Za-z])", flags)
