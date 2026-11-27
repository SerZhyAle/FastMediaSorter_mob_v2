"""Record which product master a composed rendition was drawn from (PRODUCT-IDENTITY rule 35, `renderedFrom`).

A composer (the Meta listing images, the Play feature graphic, the splash drawables) calls stamp() with the files it
has just written. Each path is mapped to the `master.sha256` of assets/identity/identity-manifest.json in
assets/identity/composed-stamps.json, and scripts/identity/build_identity.py copies that value into the row's
`renderedFrom`, so the reference checker names a composition left from an earlier master.

Usage:
    python scripts/identity/composed_stamps.py <repo-relative path> [..]

Exit codes:
    0   every path stamped (or already stamped with the current master).
    2   the manifest or a named file is missing.
"""
import json
import os
import sys

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
MANIFEST = os.path.join(REPO, 'assets', 'identity', 'identity-manifest.json')
STAMPS = os.path.join(REPO, 'assets', 'identity', 'composed-stamps.json')


def _rel(path):
    return os.path.relpath(os.path.abspath(path), REPO).replace(os.sep, '/')


def stamp(paths):
    """Map every path to the current master SHA-256; write the stamp file only when it changes."""
    with open(MANIFEST, 'rb') as f:
        master = json.loads(f.read().decode('utf-8'))['master']['sha256']
    stamps = {}
    if os.path.exists(STAMPS):
        with open(STAMPS, 'rb') as f:
            stamps = json.loads(f.read().decode('utf-8'))
    updated = dict(stamps)
    for path in paths:
        if not os.path.exists(os.path.join(REPO, _rel(path))):
            raise FileNotFoundError(path)
        updated[_rel(path)] = master
    data = (json.dumps(dict(sorted(updated.items())), indent=2) + '\n').encode('utf-8')
    if updated != stamps or not os.path.exists(STAMPS):
        with open(STAMPS, 'wb') as f:
            f.write(data)


if __name__ == '__main__':
    try:
        stamp([os.path.join(REPO, p) if not os.path.isabs(p) else p for p in sys.argv[1:]])
    except (FileNotFoundError, KeyError) as e:
        print(f'composed-stamps: COULD NOT VERIFY (missing: {e})')
        sys.exit(2)
    sys.exit(0)
