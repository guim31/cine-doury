#!/usr/bin/env bash
# Checks a release APK (SPEC.md § 4.18): the version Gradle wrote from the tag, the package of its app,
# and, when SIGNED=true, its signature: one signer, never the debug key of the repository. Called by
# package.sh (build job) and sign.sh (signing job, S2). Usage: verify-apk.sh APK. Env: VERSION (X.Y.Z or
# X.Y.Z-essai.N), APP (tv, the default, or mobile), SIGNED, ANDROID_HOME.
set -euo pipefail

apk="${1:?APK}"
: "${VERSION:?}"
app="${APP:-tv}"
tools="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"

# versionName X.Y.Z (or X.Y.Z-essai.N, a trial build), versionCode X × 1000000 + Y × 10000 + Z × 100 + N
# (N = 0 for a release).
trial=0
case "$VERSION" in *-essai.*) trial="${VERSION##*-essai.}" ;; esac
IFS=. read -r major minor patch <<< "${VERSION%%-essai.*}"
code=$((10#$major * 1000000 + 10#$minor * 10000 + 10#$patch * 100 + 10#$trial))
badging="$("$tools/aapt2" dump badging "$apk" | sed -n 1p)"
echo "$badging"
grep -q "versionCode='$code'" <<< "$badging" || { echo "::error::versionCode is not $code"; exit 1; }
grep -q "versionName='$VERSION'" <<< "$badging" || { echo "::error::versionName is not $VERSION"; exit 1; }
# Two apps that may live side by side on a device: never the TV's package in the phone's APK.
if [ "$app" = "tv" ]; then package="fr.guim.cinedoury"; else package="fr.guim.cinedoury.$app"; fi
grep -q "package: name='$package'" <<< "$badging" || { echo "::error::package is not $package"; exit 1; }

if [ "${SIGNED:-false}" = "true" ]; then
  certificate="$(dirname "$apk")/certificate.txt"
  "$tools/apksigner" verify --print-certs "$apk" | tee "$certificate"
  # One distinct signing certificate, whatever apksigner's wording: « Signer #1 certificate … » (APK
  # signed by Gradle) or « V3.0 Signer: certificate … » (apksigner 37 on an APK it signed itself).
  signers="$(grep -E 'certificate SHA-256 digest: ' "$certificate" | sed 's/.*digest: //' | sort -u | grep -c . || true)"
  [ "$signers" = "1" ] || { echo "::error::The release APK has $signers signers, not one"; exit 1; }
  # Never the debug key of the repository.
  debug="$(keytool -list -v -keystore app/tv/debug.keystore -storepass android -alias androiddebugkey | grep 'SHA256:' | sed 's/.*SHA256: //; s/://g' | tr 'A-F' 'a-f')"
  if grep -qi "$debug" "$certificate"; then
    echo "::error::The release APK is signed with the debug key"
    exit 1
  fi
fi
