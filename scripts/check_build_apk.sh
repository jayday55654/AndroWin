#!/usr/bin/env bash
# Check the built APK before anything is published.
# The run fails when the file name, the package, the minimum Android level,
# the target Android level, the release version or the arm64 libraries do not
# match what the README and the release notes promise.
#
# Env: EXPECTED_VERSION  release tag such as v1.0.7. Empty on a push, where the
#                       app version is not checked.
# Arg 1: path of the APK, default dist/AndroWin-Full-arm64-debug.apk
set -euo pipefail

APK="${1:-dist/AndroWin-Full-arm64-debug.apk}"
NAME="$(basename "$APK")"
EXPECTED_NAME="AndroWin-Full-arm64-debug.apk"
EXPECTED_PKG="com.jayday.androwin"
EXPECTED_MIN_SDK="26"
EXPECTED_TARGET_SDK="28"
EXPECTED_NOTES=".github/release-body.md"

fail() { echo "APK check failed: $*" >&2; exit 1; }

# 1. File name: the one the release notes and the README promise.
[ -f "$APK" ] || fail "missing $APK"
[ "$NAME" = "$EXPECTED_NAME" ] || fail "APK is named $NAME, notes promise $EXPECTED_NAME"
grep -qF "$EXPECTED_NAME" README.md || fail "README.md does not name $EXPECTED_NAME"
grep -qF "files: dist/$EXPECTED_NAME" .github/workflows/build-apk.yml \
  || fail "the release step does not attach dist/$EXPECTED_NAME"
[ -s "$EXPECTED_NOTES" ] || fail "$EXPECTED_NOTES is missing or empty"

# 2. Facts from the manifest inside the APK.
SDK_ROOT="${ANDROID_HOME:-/usr/local/lib/android/sdk}"
AAPT2="$(find "$SDK_ROOT/build-tools" -name aapt2 -type f 2>/dev/null | sort -V | tail -n 1)"
[ -n "$AAPT2" ] || fail "no aapt2 under $SDK_ROOT/build-tools"
echo "using $AAPT2"
BADGING="$("$AAPT2" dump badging "$APK")"
FIRST_LINE="$(printf '%s\n' "$BADGING" | sed -n '1p')"
echo "$FIRST_LINE"

pkg="$(printf '%s\n' "$FIRST_LINE" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
[ "$pkg" = "$EXPECTED_PKG" ] || fail "package is '$pkg', expected '$EXPECTED_PKG'"

apk_code="$(printf '%s\n' "$FIRST_LINE" | sed -n "s/.* versionCode='\([0-9]*\)'.*/\1/p")"
apk_version="$(printf '%s\n' "$FIRST_LINE" | sed -n "s/.* versionName='\([^']*\)'.*/\1/p")"

# Older aapt prints sdkVersion, newer aapt2 prints minSdkVersion.
min_sdk="$(printf '%s\n' "$BADGING" | sed -n "s/^\(minSdkVersion\|sdkVersion\):'\([^']*\)'.*/\2/p")"
[ "$min_sdk" = "$EXPECTED_MIN_SDK" ] || fail "minSdk is '$min_sdk', expected '$EXPECTED_MIN_SDK'"

# targetSdk 28 is on purpose: it keeps the untrusted_app SELinux rules.
target_sdk="$(printf '%s\n' "$BADGING" | sed -n "s/^targetSdkVersion:'\([^']*\)'.*/\1/p")"
[ "$target_sdk" = "$EXPECTED_TARGET_SDK" ] || fail "targetSdk is '$target_sdk', expected '$EXPECTED_TARGET_SDK'"

# 3. The version inside the APK must be the release tag.
EXPECTED_VERSION="${EXPECTED_VERSION:-}"
want_version="${EXPECTED_VERSION#v}"
if [ -n "$want_version" ]; then
  [[ "$want_version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] \
    || fail "release tag '$want_version' is not major.minor.patch"
  [ "$apk_version" = "$want_version" ] \
    || fail "APK versionName is '$apk_version', release tag is '$want_version'"
  IFS=. read -r v_major v_minor v_patch <<< "$want_version"
  want_code=$(( 10#$v_major * 10000 + 10#$v_minor * 100 + 10#$v_patch ))
  [ "$apk_code" = "$want_code" ] \
    || fail "APK versionCode is '$apk_code', expected '$want_code'"
elif [ "${GITHUB_EVENT_NAME:-}" = "workflow_dispatch" ]; then
  fail "this manual run has no version input"
else
  echo "no release tag, so the app version is not checked"
fi

# 4. The APK must carry arm64 native libraries, and every one of them must be
# an AArch64 ELF file. A wrong ABI here fails at install time on the phone, so
# the run stops before the release.
read -r libs bad < <(python3 - "$APK" <<'PY'
import struct
import sys
import zipfile

path = sys.argv[1]
EM_AARCH64 = 183
libs = 0
bad = []
with zipfile.ZipFile(path) as z:
    for name in z.namelist():
        if not (name.startswith("lib/arm64-v8a/") and name.endswith(".so")):
            continue
        libs += 1
        with z.open(name) as handle:
            head = handle.read(20)
        ok = (
            len(head) == 20
            and head[:4] == b"\x7fELF"
            and head[4] == 2          # 64-bit
            and head[5] == 1          # little endian
            and struct.unpack("<H", head[18:20])[0] == EM_AARCH64
        )
        if not ok:
            bad.append(name)
print(libs, " ".join(bad) if bad else "-")
PY
)

[ "${libs:-0}" -gt 0 ] || fail "no lib/arm64-v8a/*.so inside $APK"
[ "$bad" = "-" ] || fail "not an AArch64 ELF file: $bad"

echo "name:       $NAME"
echo "package:    $pkg"
echo "minSdk:     $min_sdk"
echo "targetSdk:  $target_sdk"
echo "version:    $apk_version ($apk_code)"
echo "arm64 libs: $libs (all AArch64)"
echo "all APK checks passed"
