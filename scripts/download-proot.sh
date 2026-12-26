#!/usr/bin/env bash
set -euo pipefail

# Fetches the proot executable this app starts a distribution with.
#
#   scripts/download-proot.sh
#
# Output: jniLibs/arm64-v8a/libproot.so and jniLibs/arm64-v8a/libtalloc.so.2
#
# Why a download and not a build: proot does not build against Bionic on its own.
# It needs libtalloc, which is not in the NDK, and the patches that make it work
# on Android live in a Termux fork whose build also expects Termux's prefix. A
# build script here would be three builds deep before it produced a binary, and
# every one of them would be a source of drift this project would then have to
# maintain. The binary below is a prebuilt one that already has all of that: it
# is the proot UserLAnd ships, built for arm64 Bionic, linked against libtalloc
# and libtermux-exec, with its loader embedded in the executable rather than
# installed beside it.
#
# Pinned by commit rather than by tag, and verified by sha256 rather than by
# transport: a tag can be moved, and an asset on a branch can be replaced without
# the URL changing. The digests below were computed from the bytes at that commit.
#
# `libtalloc.so.2` is found through LD_LIBRARY_PATH by the launcher, because
# the package manager only extracts names ending in `.so` and proot's DT_NEEDED
# names the versioned file. It is placed beside the executable here so the two
# travel together, and ProotLauncher copies it into the app's own library
# directory on first use.
#
# The upstream repository is MIT licensed. NOTICE.md and docs/LEGAL_NOTICES.md
# have to name this binary before a release, which is what
# scripts/check-library-attribution.py enforces.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
OUT_DIR="${PROOT_OUT_DIR:-$ROOT_DIR/android/app/src/main/jniLibs/arm64-v8a}"

UPSTREAM="CypherpunkArmory/UserLAnd-Assets-Support"
COMMIT="abcf07ecb4ffe083ff4a226a86909f0c6368866d"
BASE="https://codeload.github.com/$UPSTREAM/tar.gz/$COMMIT"

PROOT_SHA256="6bb2cb176d4a617fc0c4cd1a948075bc5ff1ddaf9ece306df0f2f0b52dbc8547"
TALLOC_SHA256="81500585cc2dacbe1bdb687e0dd26e9c89cedbbcf0e609c5b905cc4705fabdd6"

WORK_DIR="${PROOT_WORK_DIR:-$ROOT_DIR/.build/proot}"

echo "=== proot executable ==="
echo "  source : $UPSTREAM@${COMMIT:0:12}"

mkdir -p "$OUT_DIR" "$WORK_DIR"

# sha256sum is coreutils, which a macOS host does not have under that name. shasum
# is the one macOS ships, and both print the digest first, so the argument is the
# only difference between them.
sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | cut -d' ' -f1
    else
        shasum -a 256 "$1" | cut -d' ' -f1
    fi
}

fetch() {
    local path="$1" expected="$2" target="$3"
    local archive="$WORK_DIR/support.tar.gz"

    if [ ! -f "$archive" ]; then
        curl --fail --silent --show-error --location --retry 3 "$BASE" --output "$archive"
    fi

    # No --wildcards: that is a GNU tar option, and a macOS build host has bsdtar,
    # which refuses it and reads the same pattern without being told it is one.
    tar -xzf "$archive" -C "$WORK_DIR" --strip-components=1 "*/assets/arm64/$path"
    if [ ! -f "$WORK_DIR/assets/arm64/$path" ]; then
        echo "  ERROR: $path is not in the archive at $COMMIT" >&2
        exit 1
    fi

    local actual
    actual="$(sha256_of "$WORK_DIR/assets/arm64/$path")"
    if [ "$actual" != "$expected" ]; then
        echo "  ERROR: sha256 mismatch for $path" >&2
        echo "    expected $expected" >&2
        echo "    actual   $actual" >&2
        exit 1
    fi

    install -m 0755 "$WORK_DIR/assets/arm64/$path" "$target"
    echo "  $path: ok ($(stat -c%s "$target" 2>/dev/null || stat -f%z "$target") bytes)"
}

# The executable keeps the .so name on purpose: the package manager extracts
# jniLibs into nativeLibraryDir with the execute bit, and that is the only
# directory this app may execve from.
fetch proot "$PROOT_SHA256" "$OUT_DIR/libproot.so"
fetch libtalloc.so.2 "$TALLOC_SHA256" "$OUT_DIR/libtalloc.so.2"

# The two copyleft notices, beside the binaries on the device. The texts come from
# licenses/, which is where this repository keeps the verbatim FSF texts it already
# redistributes, rather than from the archive above: the archive is MIT and its
# LICENSE answers for UserLAnd's packaging, not for proot's or talloc's code.
NOTICE_ROOT="${PROOT_NOTICE_DIR:-$ROOT_DIR/android/app/src/main/assets/usr/share/doc}"
for entry in proot:COPYING.GPLv2 libtalloc:COPYING.LGPLv3; do
    pkg="${entry%%:*}"
    text="${entry##*:}"
    mkdir -p "$NOTICE_ROOT/$pkg"
    cp "$ROOT_DIR/licenses/$text" "$NOTICE_ROOT/$pkg/COPYING"
    echo "  $pkg notice: licenses/$text -> usr/share/doc/$pkg/COPYING"
done

echo
echo "proot is installed in $OUT_DIR"
echo "Run scripts/build-all.sh or the download steps in CONTRIBUTING.md before building."
