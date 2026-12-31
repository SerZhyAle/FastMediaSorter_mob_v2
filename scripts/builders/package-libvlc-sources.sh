#!/usr/bin/env bash
# package-libvlc-sources.sh
# ==============================================================================
# FMSAND-6026 - packs the corresponding source of a libVLC revision hosted on the
# delivery release: libvlcjni, VLC with its Android patches applied, and every
# third-party ("contrib") source archive linked into the static libvlc.so.
#
# Why the contribs are packed and not only named: the hosted libvlc.so is built
# with VLC's default --license g, so GPL parts (x264, libpostproc, dvdnav,
# dvdread, dvdcss) are linked into it, and the source offer covers the whole
# binary. Upstream mirrors move and disappear; the hosted binary does not.
#
# Every pin (commits, asset names, hashes, disclosed GPL parts) is read from
# scripts/builders/libvlc-delivery.json, shared with publish-libvlc-so.ps1 and
# scripts/quality/assert-libvlc-delivery.ps1.
#
# Runs inside WSL2 / Linux, needs no root and compiles nothing.
#
# Usage (from the project root, PowerShell):
#   wsl bash scripts/builders/package-libvlc-sources.sh 3.7.8 <libvlc.so> <out dir>
#
#   <libvlc.so>  the exact hosted binary; its embedded version and configure line
#                are checked against the pins and copied into the build config.
#
# Output in <out dir>:
#   libvlc-<version>-sources-<rev>.tar
#   libvlc-<version>-build-config-<rev>.txt
#
# Environment overrides:
#   WORK_DIR     - default $HOME/libvlc-sources
#   ANDROID_NDK  - default $HOME/android-ndk-r25c; only names a compiler for the
#                  contrib makefiles to query, nothing is built with it
#
# Exit codes:
#   0  both files were written
#   1  bad arguments
#   2  a required input or tool is missing
#   3  the binary does not match the pinned source revisions, or its GPL modules
#      differ from the disclosed list in libvlc-delivery.json
#   4  a source could not be fetched or failed its upstream checksum
# ==============================================================================

set -euo pipefail

VERSION="${1:-}"
SO_PATH="${2:-}"
OUT_DIR="${3:-}"

MANIFEST="$(cd "$(dirname "$0")" && pwd)/libvlc-delivery.json"
[[ -f "$MANIFEST" ]] || { echo "ERROR: missing $MANIFEST" >&2; exit 2; }
command -v python3 >/dev/null || { echo "ERROR: missing tool: python3" >&2; exit 2; }

# pin <python expression over r, the manifest row of this version>
pin() {
    python3 -I - "$MANIFEST" "$VERSION" "$1" <<'PY'
import json, sys
doc = json.load(open(sys.argv[1], encoding="utf-8"))
rows = [row for row in doc["revisions"] if row["version"] == sys.argv[2]]
if not rows:
    sys.exit(1)
print(eval(sys.argv[3], {"r": rows[0], "doc": doc}))
PY
}

# libvlcjni commit: the AAR's own `build_libvlc_revision` resource.
# VLC commit: VLC_TESTED_HASH in that libvlcjni commit's buildsystem/get-vlc.sh.
if ! REV="$(pin 'r["rev"]')"; then
    echo "ERROR: pass a libvlc-all version listed in $MANIFEST as the first argument" >&2
    exit 1
fi
JNI_COMMIT="$(pin 'r["libvlcjniCommit"]')"
PINNED_SHA="$(pin 'r["files"][0]["sha256"]')"
GPL_LIBS="$(pin '", ".join(g["name"] for g in doc["gplLibraries"])')"
if [[ -z "$SO_PATH" || -z "$OUT_DIR" ]]; then
    echo "ERROR: usage: package-libvlc-sources.sh <version> <libvlc.so> <out dir>" >&2
    exit 1
fi
[[ -f "$SO_PATH" ]] || { echo "ERROR: no such file: $SO_PATH" >&2; exit 2; }

: "${WORK_DIR:=$HOME/libvlc-sources}"
: "${ANDROID_NDK:=$HOME/android-ndk-r25c}"
export ANDROID_NDK
for tool in git curl make xz sha512sum sha256sum strings tar; do
    command -v "$tool" >/dev/null || { echo "ERROR: missing tool: $tool" >&2; exit 2; }
done
[[ -d "$ANDROID_NDK" ]] || { echo "ERROR: no NDK at $ANDROID_NDK" >&2; exit 2; }

SO_PATH="$(realpath "$SO_PATH")"
mkdir -p "$OUT_DIR" "$WORK_DIR"
OUT_DIR="$(realpath "$OUT_DIR")"
NAME="$(pin 'r["sources"]["asset"].removesuffix(".tar")')"
CONFIG_NAME="$(pin 'r["buildConfig"]["asset"]')"
if [[ "$(sha256sum "$SO_PATH" | cut -d' ' -f1)" != "$PINNED_SHA" ]]; then
    echo "ERROR: $SO_PATH is not the libvlc.so pinned for $VERSION" >&2
    exit 3
fi
TREE="$WORK_DIR/$NAME"
JNI="$TREE/libvlcjni"

echo "== libvlcjni $JNI_COMMIT"
rm -rf "$TREE"
mkdir -p "$TREE"
git clone -q https://code.videolan.org/videolan/libvlcjni.git "$JNI" || exit 4
git -C "$JNI" -c advice.detachedHead=false checkout -q "$JNI_COMMIT" || exit 4
VLC_COMMIT="$(sed -n 's/^VLC_TESTED_HASH=//p' "$JNI/buildsystem/get-vlc.sh")"
if [[ "$VLC_COMMIT" != "$(pin 'r["vlcCommit"]')" ]]; then
    echo "ERROR: libvlcjni $JNI_COMMIT names VLC $VLC_COMMIT, the manifest another commit" >&2
    exit 3
fi

echo "== vlc $VLC_COMMIT"
VLC_MIRROR="$WORK_DIR/vlc-3.0.git"
if [[ ! -d "$VLC_MIRROR" ]]; then
    git clone -q --bare --single-branch -b 3.0.x https://code.videolan.org/videolan/vlc.git "$VLC_MIRROR" || exit 4
fi
VLC="$JNI/vlc"
git clone -q --shared --no-checkout "$VLC_MIRROR" "$VLC" || exit 4
git -C "$VLC" -c advice.detachedHead=false checkout -q "$VLC_COMMIT" || exit 4
git -C "$VLC" -c user.name=libvlc-sources -c user.email=libvlc-sources@localhost \
    am -q --message-id "$JNI"/libvlc/patches/*.patch || exit 4

# `git am` stamps the committer, so the abbreviated hash VLC embeds can never be
# reproduced; the tag and the commit count in front of it can.
BUILT_REV="$(strings "$SO_PATH" | grep -m1 -E '^[0-9]+\.[0-9]+\.[0-9]+(-[0-9]+)?-[0-9]+-g[0-9a-f]+$' || true)"
OUR_REV="$(git -C "$VLC" describe --tags --long)"
echo "   binary $BUILT_REV | tree $OUR_REV"
if [[ -z "$BUILT_REV" || "${BUILT_REV%-g*}" != "${OUR_REV%-g*}" ]]; then
    echo "ERROR: the binary was not built from this VLC revision" >&2
    exit 3
fi
# ~4 KB in one line: grep reads it whole, `strings` does not split it.
CONFIGURE_LINE="$(strings "$SO_PATH" | grep -m1 -E "^\.\./configure .*--with-contrib=" || true)"
[[ -n "$CONFIGURE_LINE" ]] || { echo "ERROR: no configure line in the binary" >&2; exit 3; }

echo "== GPL modules"
# VLC licenses each source file in its own header, so the GPL part of the binary
# is read off the files the binary names, not off a remembered list.
python3 -I - "$MANIFEST" "$VERSION" "$SO_PATH" "$VLC" "$WORK_DIR/$NAME-gpl.txt" <<'PY' || exit 3
import json, os, re, sys
manifest, version, so, vlc, out = sys.argv[1:6]
doc = json.load(open(manifest, encoding="utf-8"))
disclosed = next(r for r in doc["revisions"] if r["version"] == version)["gplModules"]
blob = open(so, "rb").read()
named = {os.path.normpath(m.decode()[6:]) for m in
         re.findall(rb"\.\./\.\./modules/[\w/.+-]+\.(?:cpp|c|h|m)(?=\0)", blob)}
gpl = []
for path in sorted(named):
    head = open(os.path.join(vlc, path), encoding="latin1").read(3500)
    if re.search(r"General\s+(\*\s+)?Public", head) and not re.search(r"Lesser|Library General", head):
        gpl.append(path)
print(f"   {len(gpl)} of {len(named)} named module files carry a GPL header")
if gpl != sorted(disclosed):
    print("ERROR: gplModules in the manifest differ:", sorted(set(gpl) ^ set(disclosed)), file=sys.stderr)
    sys.exit(1)
open(out, "w", newline="\n").write("".join(f"  {p}\n" for p in gpl))
PY

echo "== contribs"
# The option list is taken from the pinned build script, never copied here.
eval "$(sed -n '/^VLC_CONTRIB_ARGS="/,/^"/p' "$JNI/buildsystem/compile-libvlc.sh")"
CONTRIB_BUILD="$VLC/contrib/contrib-android-aarch64-linux-android"
mkdir -p "$CONTRIB_BUILD"
CLANG="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android21-clang"
(
    cd "$CONTRIB_BUILD"
    # shellcheck disable=SC2086
    ANDROID_ABI=arm64-v8a ANDROID_API=21 \
        ../bootstrap --host=aarch64-linux-android $VLC_CONTRIB_ARGS --enable-gettext
    { echo "CC=$CLANG"; echo "CXX=$CLANG++"; } >> config.mak
    make list | tee "$TREE/contrib-packages.txt"
    # -k: one dead mirror must not hide the state of the others.
    make -k fetch
) > "$WORK_DIR/$NAME-fetch.log" 2>&1 || { tail -40 "$WORK_DIR/$NAME-fetch.log"; exit 4; }
rm -rf "$CONTRIB_BUILD"
# Bare clones a git-based contrib leaves next to the archive made from it.
find "$VLC/contrib/tarballs" -mindepth 1 -maxdepth 1 -type d -name '*.git' -exec rm -rf {} +

echo "== build config"
{
    echo "libVLC for Android $VERSION - build configuration of arm64-v8a-libvlc-$REV.so and arm64-v8a-libvlcjni-$REV.so"
    echo
    echo "The two hosted files are the unmodified jni/arm64-v8a/ entries of the Maven Central artifact"
    echo "org.videolan.android:libvlc-all:$VERSION, built by VideoLAN. FastMediaSorter changes nothing in them."
    echo "$NAME.tar holds the corresponding source."
    echo
    echo "Effective licence: GPL-3.0-or-later. The libVLC core and most modules are LGPL-2.1-or-later; the build"
    echo "uses VideoLAN's default '--license g', which links the GPL libraries $GPL_LIBS,"
    echo "and the VLC module files listed under 'GPL module files' below are GPL-2.0-or-later themselves."
    echo
    echo "libvlc.so sha256:  $(sha256sum "$SO_PATH" | cut -d' ' -f1)"
    echo "libvlcjni commit:  $JNI_COMMIT (https://code.videolan.org/videolan/libvlcjni)"
    echo "VLC commit:        $VLC_COMMIT (https://code.videolan.org/videolan/vlc, branch 3.0.x)"
    echo "VLC patches:       libvlcjni/libvlc/patches/*.patch, already applied to libvlcjni/vlc"
    echo "VLC revision string in the binary: $BUILT_REV"
    echo "Compiler in the binary: $(strings "$SO_PATH" | grep -m1 -E '^Android \(.*clang version' || echo 'not recorded')"
    echo
    echo "Build (Linux, ANDROID_NDK pointing at NDK 29.0.14206865, run in libvlcjni/):"
    echo "  ./buildsystem/compile-libvlc.sh -a arm64-v8a"
    echo "The source archives of all contribs are in libvlcjni/vlc/contrib/tarballs, where that script expects them."
    echo
    echo "VLC configure line, as embedded in the binary:"
    echo "$CONFIGURE_LINE"
    echo
    echo "GPL module files compiled into libvlc.so (by source header):"
    cat "$WORK_DIR/$NAME-gpl.txt"
    echo
    echo "Contrib packages of this configuration:"
    cat "$TREE/contrib-packages.txt"
    echo
    echo "Contrib source archives (sha256):"
    (cd "$VLC/contrib/tarballs" && find . -maxdepth 1 -type f -printf '%f\n' | sort | xargs -d '\n' sha256sum)
} > "$TREE/BUILD-CONFIG.txt"
rm -f "$TREE/contrib-packages.txt"
cp "$TREE/BUILD-CONFIG.txt" "$OUT_DIR/$CONFIG_NAME"

echo "== archive"
# Fixed order, owner and time: the same pins give the same bytes on every run.
rm -rf "$JNI/.git" "$VLC/.git"
tar --sort=name --owner=0 --group=0 --numeric-owner --mtime='2026-01-01 00:00:00Z' \
    -C "$WORK_DIR" -cf "$OUT_DIR/$NAME.tar" "$NAME"
sha256sum "$OUT_DIR/$NAME.tar" "$OUT_DIR/$CONFIG_NAME"
ls -l "$OUT_DIR"
