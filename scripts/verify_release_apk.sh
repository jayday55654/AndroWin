#!/usr/bin/env bash
# Compare the APK in a GitHub release with the APK the build checked.
# Exit 0 when the bytes match. When the published bytes are wrong, remove that
# asset so nobody can download it, and exit 1. When the download itself fails,
# leave the asset in place and exit 1.
#
# Env: REPO (owner/name), TAG (release tag), GITHUB_TOKEN (needs contents: write)
# Arg 1: path of the checked APK, default dist/AndroWin-Full-arm64-debug.apk
set -euo pipefail

APK="${1:-dist/AndroWin-Full-arm64-debug.apk}"
NAME="$(basename "$APK")"
REPO="${REPO:-}"
TAG="${TAG:-}"

[ -n "$REPO" ] || { echo "REPO is empty" >&2; exit 1; }
[ -n "$TAG" ] || { echo "TAG is empty" >&2; exit 1; }
[ -f "$APK" ] || { echo "missing $APK" >&2; exit 1; }

URL="https://github.com/${REPO}/releases/download/${TAG}/${NAME}"
API="https://api.github.com/repos/${REPO}/releases/tags/${TAG}"
WANT="$(sha256sum "$APK" | awk '{print $1}')"
TMP="$(mktemp)"
trap 'rm -f "$TMP"' EXIT
echo "checked APK sha256 $WANT"
echo "download           $URL"

# The upload and the release can lag a few seconds behind the action.
got=""
downloaded=0
for attempt in 1 2 3 4 5 6; do
  got=""
  if curl -fsSL --retry 2 --retry-delay 5 -o "$TMP" "$URL"; then
    downloaded=1
    got="$(sha256sum "$TMP" | awk '{print $1}')"
    if [ "$got" = "$WANT" ]; then
      echo "released APK sha256 $got matches the checked APK"
      exit 0
    fi
    echo "attempt $attempt: released sha256 $got, expected $WANT"
  else
    echo "attempt $attempt: download of the released APK failed"
  fi
  sleep 15
done

echo "released APK sha256 '${got}' does not match the checked APK '$WANT'" >&2
echo "release: https://github.com/${REPO}/releases/tag/${TAG}" >&2

# Only a file we could really read is a bad upload. A failed download says
# nothing about the asset, so leave it alone.
if [ "$downloaded" != 1 ]; then
  echo "could not read the released APK, so the asset is left in place" >&2
  exit 1
fi

# Do not check the download link for a 404 after the delete. That link can
# still answer 200 from a cached copy for a while, even after the asset is gone
# from the release. The release API is the truth here, not the link.
asset_id="$(curl -fsS -H "Authorization: Bearer ${GITHUB_TOKEN:-}" \
  -H "Accept: application/vnd.github+json" "$API" \
  | python3 -c 'import json, sys
d = json.load(sys.stdin)
print(next((a["id"] for a in d.get("assets", []) if a["name"] == sys.argv[1]), ""))' "$NAME")" || asset_id=""

if [ -z "$asset_id" ]; then
  echo "no $NAME asset found on $TAG, nothing to remove" >&2
else
  if curl -fsS -X DELETE -H "Authorization: Bearer ${GITHUB_TOKEN:-}" \
    -H "Accept: application/vnd.github+json" \
    "https://api.github.com/repos/${REPO}/releases/assets/${asset_id}"; then
    echo "removed asset $asset_id ($NAME) from $TAG" >&2
  else
    echo "could not remove asset $asset_id ($NAME) from $TAG" >&2
  fi
fi

exit 1
