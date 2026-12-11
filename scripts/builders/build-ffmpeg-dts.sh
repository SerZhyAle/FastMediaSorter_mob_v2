#!/usr/bin/env bash
# ==============================================================================
# build-ffmpeg-dts.sh - Custom FFmpeg build for FMS Android (DTS + extended codecs)
#
# Produces: app_v2/libs/fms-ffmpeg-dts.aar
#
# Run on: WSL2 Ubuntu 22.04+ (or native Linux x86-64)
# Prerequisites: run scripts/builders/compile-ffmpeg-classes.ps1 on Windows first
#   to stage classes.jar + AndroidManifest.xml into $WORK_DIR/stage-in.
#
# Usage:
#   pwsh -NoProfile -File scripts/builders/compile-ffmpeg-classes.ps1
#   wsl bash scripts/builders/build-ffmpeg-dts.sh /mnt/p/ANDROID/FastMediaSorter_mob_v2
#
# Environment overrides:
#   ANDROID_NDK     - default $HOME/android-ndk-r27c (fallback $HOME/android-ndk-r25c)
#   API_LEVEL       - default 23 (legacy flavor minSdk)
#   MEDIA3_TAG      - default 1.11.1, must match app's media3 pin
#   MEDIA3_DIR      - default $HOME/media3-$MEDIA3_TAG
#   FFMPEG_TAG      - default n9.1
#   WORK_DIR        - default $HOME/ffmpeg-android-build
#   FFMPEG_STAGE_IN - default $WORK_DIR/stage-in
#   OUT_DIR         - default $PROJECT_MOUNT/app_v2/libs
#   EVIDENCE_DIR    - default $PROJECT_MOUNT/temp/S5247
# ==============================================================================

set -euo pipefail

PROJECT_MOUNT="${1:-${FMS_PROJECT_MOUNT:-}}"
if [[ -z "$PROJECT_MOUNT" || ! -d "$PROJECT_MOUNT" ]]; then
    echo "ERROR: project mount path not supplied or missing." >&2
    echo "  Pass it as the first argument, e.g. /mnt/p/ANDROID/FastMediaSorter_mob_v2" >&2
    exit 1
fi

: "${ANDROID_NDK:=${HOME}/android-ndk-r27c}"
if [[ ! -d "$ANDROID_NDK" ]] && [[ -d "${HOME}/android-ndk-r25c" ]]; then
    ANDROID_NDK="${HOME}/android-ndk-r25c"
    echo "[INFO] NDK r27c not found; falling back to r25c at $ANDROID_NDK"
fi
: "${API_LEVEL:=23}"
: "${MEDIA3_TAG:=1.11.1}"
: "${MEDIA3_DIR:=${HOME}/media3-${MEDIA3_TAG}}"
: "${FFMPEG_TAG:=n9.1}"
: "${WORK_DIR:=${HOME}/ffmpeg-android-build}"
: "${FFMPEG_STAGE_IN:=${WORK_DIR}/stage-in}"
: "${OUT_DIR:=${PROJECT_MOUNT}/app_v2/libs}"
: "${EVIDENCE_DIR:=${PROJECT_MOUNT}/temp/S5247}"

FFMPEG_REPO="https://github.com/FFmpeg/FFmpeg.git"
FFMPEG_MODULE="${MEDIA3_DIR}/libraries/decoder_ffmpeg"
JNI_SRC_DIR="${FFMPEG_MODULE}/src/main/jni"
PROGUARD_SRC="${FFMPEG_MODULE}/proguard-rules.txt"

TOOLCHAIN="${ANDROID_NDK}/toolchains/llvm/prebuilt/linux-x86_64"
READELF="${TOOLCHAIN}/bin/llvm-readelf"
LLVM_NM="${TOOLCHAIN}/bin/llvm-nm"
LLVM_STRIP="${TOOLCHAIN}/bin/llvm-strip"

ABIS=("arm64-v8a" "armeabi-v7a" "x86" "x86_64")

check_deps() {
    local missing=()
    for cmd in git python3 make gcc cmake; do
        command -v "$cmd" &>/dev/null || missing+=("$cmd")
    done
    if [[ ${#missing[@]} -gt 0 ]]; then
        echo "ERROR: Missing tools: ${missing[*]}" >&2
        exit 1
    fi
    if [[ ! -d "$ANDROID_NDK" || ! -x "$READELF" || ! -x "$LLVM_NM" || ! -x "$LLVM_STRIP" ]]; then
        echo "ERROR: NDK or LLVM tools missing under $ANDROID_NDK" >&2
        exit 1
    fi
    if [[ ! -d "$MEDIA3_DIR/.git" ]]; then
        echo "ERROR: media3 git checkout missing at $MEDIA3_DIR" >&2
        exit 1
    fi
    local mver
    mver="$(git -C "$MEDIA3_DIR" describe --tags --exact-match 2>/dev/null || echo unknown)"
    if [[ "$mver" != "$MEDIA3_TAG" ]]; then
        echo "ERROR: media3 checkout at $MEDIA3_DIR is '$mver', expected '$MEDIA3_TAG'" >&2
        exit 1
    fi
    if [[ ! -d "$JNI_SRC_DIR" || ! -f "$PROGUARD_SRC" ]]; then
        echo "ERROR: decoder_ffmpeg JNI or proguard-rules.txt missing under $FFMPEG_MODULE" >&2
        exit 1
    fi
    if [[ ! -f "$FFMPEG_STAGE_IN/classes.jar" || ! -f "$FFMPEG_STAGE_IN/AndroidManifest.xml" ]]; then
        echo "ERROR: staged classes.jar or AndroidManifest.xml missing in $FFMPEG_STAGE_IN" >&2
        echo "       Run first: pwsh -NoProfile -File scripts/builders/compile-ffmpeg-classes.ps1" >&2
        exit 1
    fi
    mkdir -p "$WORK_DIR" "$EVIDENCE_DIR" "$OUT_DIR"
    echo "[OK] All dependencies found. NDK=$ANDROID_NDK media3=$mver ffmpeg=$FFMPEG_TAG api=$API_LEVEL"
}

clone_sources() {
    mkdir -p "$WORK_DIR" && cd "$WORK_DIR"
    local stamp_file="$WORK_DIR/ffmpeg-build-tag.txt"
    local wanted_stamp="${FFMPEG_TAG}-api${API_LEVEL}"
    local current_tag=""

    if [[ -d ffmpeg/.git ]]; then
        current_tag="$(git -C ffmpeg describe --tags --exact-match 2>/dev/null || echo unknown)"
    fi

    if [[ "$current_tag" != "$FFMPEG_TAG" || ! -f ffmpeg/configure ]]; then
        echo "[CLONE] FFmpeg @ $FFMPEG_TAG (was '$current_tag') .."
        rm -rf ffmpeg "$WORK_DIR/ffmpeg-out" "$WORK_DIR/jni-build" "$stamp_file"
        local cloned=false
        for attempt in 1 2 3; do
            rm -rf ffmpeg
            git clone "$FFMPEG_REPO" --branch "$FFMPEG_TAG" --depth 1 ffmpeg && cloned=true && break \
                || echo "[WARN] Clone attempt $attempt failed, retrying.."
            sleep 5
        done
        if [[ "$cloned" != "true" ]]; then
            echo "ERROR: FFmpeg clone failed after 3 attempts." >&2
            exit 1
        fi
        current_tag="$(git -C ffmpeg describe --tags --exact-match 2>/dev/null || echo unknown)"
        if [[ "$current_tag" != "$FFMPEG_TAG" ]]; then
            echo "ERROR: FFmpeg checkout is '$current_tag', expected '$FFMPEG_TAG'" >&2
            exit 1
        fi
    else
        echo "[SKIP] FFmpeg already at $FFMPEG_TAG"
    fi

    if [[ ! -f "$stamp_file" ]] || [[ "$(cat "$stamp_file")" != "$wanted_stamp" ]]; then
        echo "[INFO] Build configuration changed ($wanted_stamp); cleaning stale ffmpeg-out and jni-build"
        rm -rf "$WORK_DIR/ffmpeg-out" "$WORK_DIR/jni-build"
    fi
}

build_ffmpeg_abi() {
    local abi="$1"
    local prefix="$WORK_DIR/ffmpeg-out/$abi"
    mkdir -p "$prefix"

    local host_triple arch extra_flags=""
    case "$abi" in
        arm64-v8a)
            host_triple="aarch64-linux-android"
            arch="aarch64"
            ;;
        armeabi-v7a)
            host_triple="armv7a-linux-androideabi"
            arch="arm"
            extra_flags="--cpu=armv7-a --enable-neon"
            ;;
        x86)
            host_triple="i686-linux-android"
            arch="i686"
            ;;
        x86_64)
            host_triple="x86_64-linux-android"
            arch="x86_64"
            ;;
        *)
            echo "ERROR: Unsupported ABI: $abi" >&2
            exit 1
            ;;
    esac

    local cross_prefix="${TOOLCHAIN}/bin/${host_triple}${API_LEVEL}-"
    local llvm_nm="${TOOLCHAIN}/bin/llvm-nm"
    local llvm_ar="${TOOLCHAIN}/bin/llvm-ar"
    local llvm_ranlib="${TOOLCHAIN}/bin/llvm-ranlib"
    local llvm_strip="${TOOLCHAIN}/bin/llvm-strip"

    echo ""
    echo "========================================"
    echo " FFmpeg configure: $abi ($FFMPEG_TAG, API $API_LEVEL)"
    echo "========================================"

    cd "$WORK_DIR/ffmpeg"
    make distclean 2>/dev/null || true
    ./configure \
        --cross-prefix="${cross_prefix}" \
        --sysroot="${TOOLCHAIN}/sysroot" \
        --target-os=android \
        --arch="$arch" \
        --enable-cross-compile \
        --prefix="$prefix" \
        --nm="${llvm_nm}" \
        --ar="${llvm_ar}" \
        --ranlib="${llvm_ranlib}" \
        --strip="${llvm_strip}" \
        --disable-everything \
        --disable-programs \
        --disable-doc \
        --disable-avdevice \
        --disable-avformat \
        --disable-swscale \
        --disable-avfilter \
        --disable-network \
        --disable-vulkan \
        \
        --enable-avcodec \
        --enable-avutil \
        --enable-swresample \
        --enable-small \
        \
        --enable-decoder=vorbis \
        --enable-decoder=opus \
        --enable-decoder=flac \
        --enable-decoder=alac \
        --enable-decoder=pcm_mulaw \
        --enable-decoder=pcm_alaw \
        --enable-decoder=pcm_s16le \
        --enable-decoder=pcm_s24le \
        --enable-decoder=dca \
        --enable-parser=dca \
        --enable-decoder=truehd \
        --enable-decoder=eac3 \
        --enable-decoder=ac3 \
        --enable-parser=ac3 \
        --enable-decoder=mp3 \
        --enable-decoder=aac \
        --enable-decoder=ape \
        --enable-decoder=wmav1 \
        --enable-decoder=wmav2 \
        --enable-decoder=wavpack \
        --enable-decoder=tta \
        --enable-decoder=dsd_lsbf \
        --enable-decoder=dsd_msbf \
        --enable-decoder=dsd_lsbf_planar \
        --enable-decoder=dsd_msbf_planar \
        --enable-decoder=mpc7 \
        --enable-decoder=mpc8 \
        --enable-parser=vorbis \
        --enable-parser=opus \
        --enable-parser=flac \
        --enable-parser=aac \
        --enable-parser=mpegaudio \
        \
        --disable-x86asm \
        --extra-cflags="-O2 -fPIC -DANDROID -ffunction-sections -fdata-sections" \
        --extra-ldflags="-lm -Wl,-z,max-page-size=16384" \
        $extra_flags

    echo "[BUILD] make -j$(nproc) for $abi .."
    make -j"$(nproc)"
    make install
    echo "[OK] FFmpeg $abi done -> $prefix"
    cd "$WORK_DIR"
}

verify_decoder_symbols() {
    echo ""
    echo "[VERIFY] Checking libavcodec.a decoder symbols .."
    local missing=0
    local syms_file="$WORK_DIR/avcodec-syms.txt"
    for abi in "${ABIS[@]}"; do
        local lib="$WORK_DIR/ffmpeg-out/$abi/lib/libavcodec.a"
        if [[ ! -f "$lib" ]]; then
            echo "ERROR: $lib not found" >&2
            exit 1
        fi
        "$LLVM_NM" --defined-only "$lib" > "$syms_file" 2>/dev/null || true
        for sym in ff_dca_decoder ff_truehd_decoder ff_ac3_decoder ff_eac3_decoder \
                   ff_ape_decoder ff_wmav2_decoder ff_wavpack_decoder ff_tta_decoder \
                   ff_dsd_lsbf_decoder ff_mpc7_decoder; do
            if ! grep -Fwq "$sym" "$syms_file"; then
                echo "ERROR: $abi libavcodec.a missing $sym" >&2
                missing=$((missing + 1))
            fi
        done
    done
    rm -f "$syms_file"
    if (( missing > 0 )); then
        echo "ERROR: $missing required decoder symbol(s) missing" >&2
        exit 1
    fi
    echo "[OK] All required audio decoder symbols verified across all 4 ABIs."
}

build_jni_bridge() {
    local abi="$1"
    local ffmpeg_src="$WORK_DIR/ffmpeg"
    local ffmpeg_out="$WORK_DIR/ffmpeg-out/$abi"
    local jni_dir="$WORK_DIR/decoder_ffmpeg_jni"
    local ffmpeg_jni_link="$jni_dir/ffmpeg"
    local android_libs="$ffmpeg_jni_link/android-libs/$abi"
    local build_dir="$WORK_DIR/jni-build/$abi"

    echo ""
    echo "========================================"
    echo " JNI bridge (CMake): $abi"
    echo "========================================"

    if [[ ! -d "$jni_dir" ]]; then
        cp -R "$JNI_SRC_DIR" "$jni_dir"
    fi
    if [[ ! -L "$ffmpeg_jni_link" && ! -d "$ffmpeg_jni_link" ]]; then
        ln -s "$ffmpeg_src" "$ffmpeg_jni_link"
    fi

    mkdir -p "$android_libs"
    cp "$ffmpeg_out/lib/libavcodec.a" \
       "$ffmpeg_out/lib/libavutil.a" \
       "$ffmpeg_out/lib/libswresample.a" \
       "$android_libs/"

    rm -rf "$build_dir" && mkdir -p "$build_dir"
    cmake -S "$jni_dir" \
        -B "$build_dir" \
        -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$abi" \
        -DANDROID_PLATFORM="android-${API_LEVEL}" \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
        -DCMAKE_C_COMPILER="${TOOLCHAIN}/bin/clang" \
        -DCMAKE_CXX_COMPILER="${TOOLCHAIN}/bin/clang++" \
        2>&1

    cmake --build "$build_dir" -j"$(nproc)" 2>&1

    local so_file
    so_file=$(find "$build_dir" -name "libffmpegJNI.so" | head -1)
    if [[ -z "$so_file" || ! -f "$so_file" ]]; then
        echo "ERROR: libffmpegJNI.so not produced for $abi" >&2
        exit 1
    fi
    local stripped="$build_dir/libffmpegJNI.stripped.so"
    "$LLVM_STRIP" --strip-unneeded -o "$stripped" "$so_file"
    local dyn_syms="$build_dir/dyn-syms.txt"
    "$LLVM_NM" -D --defined-only "$stripped" > "$dyn_syms"
    if ! grep -Fq "T JNI_OnLoad" "$dyn_syms"; then
        echo "ERROR: $abi stripped libffmpegJNI.so does not export JNI_OnLoad" >&2
        exit 1
    fi
    echo "[OK] JNI bridge $abi stripped + JNI_OnLoad verified -> $stripped"
}

package_aar() {
    echo ""
    echo "========================================"
    echo " Packaging fms-ffmpeg-dts.aar"
    echo "========================================"

    local staging="$WORK_DIR/aar-staging"
    rm -rf "$staging" && mkdir -p "$staging/jni"

    cp "$FFMPEG_STAGE_IN/classes.jar" "$staging/classes.jar"
    cp "$FFMPEG_STAGE_IN/AndroidManifest.xml" "$staging/AndroidManifest.xml"
    cp "$PROGUARD_SRC" "$staging/proguard.txt"

    for abi in "${ABIS[@]}"; do
        local stripped="$WORK_DIR/jni-build/$abi/libffmpegJNI.stripped.so"
        if [[ ! -f "$stripped" ]]; then
            echo "ERROR: stripped libffmpegJNI.so missing for $abi" >&2
            exit 1
        fi
        mkdir -p "$staging/jni/$abi"
        cp "$stripped" "$staging/jni/$abi/libffmpegJNI.so"
        echo "[OK] Packed $abi: libffmpegJNI.so ($(stat -c%s "$stripped") bytes)"
    done

    local aar_path="$OUT_DIR/fms-ffmpeg-dts.aar"
    if [[ -f "$aar_path" ]]; then
        cp "$aar_path" "$EVIDENCE_DIR/fms-ffmpeg-dts_$(date +%Y%m%d-%H%M%S).aar.bak"
    fi
    rm -f "$aar_path"
    (cd "$staging" && python3 -m zipfile -c "$aar_path" .)
    [[ -s "$aar_path" ]] || { echo "ERROR: AAR packaging failed" >&2; exit 1; }
    {
        echo "fms-ffmpeg-dts.aar  $(stat -c%s "$aar_path") bytes (media3 $MEDIA3_TAG, ffmpeg $FFMPEG_TAG, api $API_LEVEL)"
        for abi in "${ABIS[@]}"; do
            echo "  $abi/libffmpegJNI.so  $(stat -c%s "$staging/jni/$abi/libffmpegJNI.so") bytes"
        done
    } > "$EVIDENCE_DIR/ffmpeg-aar-size.txt"
    cat "$EVIDENCE_DIR/ffmpeg-aar-size.txt"
}

verify_16kb_alignment() {
    local aar_path="$OUT_DIR/fms-ffmpeg-dts.aar"
    local verify_dir="$WORK_DIR/aar-verify-16kb"

    echo ""
    echo "========================================"
    echo " 16 KB alignment check (llvm-readelf -lW)"
    echo "========================================"

    rm -rf "$verify_dir" "$EVIDENCE_DIR"/readelf-ffmpeg-*.txt
    mkdir -p "$verify_dir"
    python3 -m zipfile -e "$aar_path" "$verify_dir"

    local violations=0
    for abi in "${ABIS[@]}"; do
        local so_path="$verify_dir/jni/$abi/libffmpegJNI.so"
        if [[ ! -f "$so_path" ]]; then
            echo "FAIL: $abi - libffmpegJNI.so missing from AAR." >&2
            violations=$((violations + 1))
            continue
        fi
        local evidence="$EVIDENCE_DIR/readelf-ffmpeg-$abi.txt"
        "$READELF" -lW "$so_path" > "$evidence" 2>&1
        while read -r align; do
            if (( 16#${align#0x} < 0x4000 )); then
                echo "ERROR: $so_path has a LOAD segment aligned $align (< 0x4000)" >&2
                violations=$((violations + 1))
            fi
        done < <("$READELF" -lW "$so_path" 2>/dev/null | awk '/LOAD/ { print $NF }')
        echo "[OK] $abi - evidence in $evidence"
    done

    rm -rf "$verify_dir"

    if (( violations > 0 )); then
        echo "FAIL: $violations non-compliant LOAD segment(s)" >&2
        exit 1
    fi
    echo "[OK] 16 KB alignment verified for all ${#ABIS[@]} ABI slices."
}

main() {
    echo "==========================================================="
    echo " FMS custom FFmpeg build (DTS + extended audio codecs)"
    echo " NDK:    $ANDROID_NDK"
    echo " API:    $API_LEVEL"
    echo " Media3: $MEDIA3_TAG"
    echo " FFmpeg: $FFMPEG_TAG"
    echo " Work:   $WORK_DIR"
    echo " Out:    $OUT_DIR"
    echo "==========================================================="

    check_deps
    clone_sources
    rm -rf "$WORK_DIR/decoder_ffmpeg_jni"

    for abi in "${ABIS[@]}"; do
        if [[ -f "$WORK_DIR/ffmpeg-out/$abi/lib/libavcodec.a" ]]; then
            echo "[SKIP] FFmpeg $abi .a files already present."
        else
            build_ffmpeg_abi "$abi"
        fi
    done

    echo "${FFMPEG_TAG}-api${API_LEVEL}" > "$WORK_DIR/ffmpeg-build-tag.txt"
    verify_decoder_symbols

    for abi in "${ABIS[@]}"; do
        build_jni_bridge "$abi"
    done

    package_aar
    verify_16kb_alignment

    echo ""
    echo "[DONE] Build complete: $OUT_DIR/fms-ffmpeg-dts.aar"
}

main "$@"
