#!/usr/bin/env bash
# Signs the release APKs the build job left unsigned in dist/<app>/ (S2, SPEC.md § 4.33), in a job that
# runs no Gradle and no script of the code built: this script comes from the commit of the workflow.
# zipalign then apksigner, then the checks of verify-apk.sh again (version, package, one signer, never
# the debug key) and a new SHA-256. With SIGNED=true, the release key (RELEASE_KEYSTORE_FILE, PKCS12,
# RELEASE_KEYSTORE_PASSWORD, RELEASE_KEY_ALIAS, RELEASE_KEY_PASSWORD); otherwise (pull request, no
# secret) the debug key of the repository, so that the dry run signs too. Env: VERSION, SIGNED.
set -euo pipefail

: "${VERSION:?}"
tools="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

if [ "${SIGNED:-false}" = "true" ]; then
  keystore="${RELEASE_KEYSTORE_FILE:?}"
  : "${RELEASE_KEYSTORE_PASSWORD:?}" "${RELEASE_KEY_ALIAS:?}" "${RELEASE_KEY_PASSWORD:?}"
  alias="$RELEASE_KEY_ALIAS"
  store_password="env:RELEASE_KEYSTORE_PASSWORD"
  key_password="env:RELEASE_KEY_PASSWORD"
else
  keystore="app/tv/debug.keystore"
  export DEBUG_KEY_PASSWORD="android"
  alias="androiddebugkey"
  store_password="env:DEBUG_KEY_PASSWORD"
  key_password="env:DEBUG_KEY_PASSWORD"
fi

for app in tv mobile; do
  if [ "$app" = "tv" ]; then name="cine-doury-$VERSION.apk"; else name="cine-doury-$app-$VERSION.apk"; fi
  apk="dist/$app/$name"
  [ -f "$apk" ] || { echo "::error::No APK $apk from the build job"; ls -la "dist/$app" || true; exit 1; }
  # The build job leaves it unsigned: anything else did not come from the expected build.
  if "$tools/apksigner" verify "$apk" > /dev/null 2>&1; then
    echo "::error::$apk is signed already; the build job must leave it unsigned"
    exit 1
  fi
  "$tools/zipalign" -f -P 16 4 "$apk" "$work/aligned.apk"
  "$tools/apksigner" sign --ks "$keystore" --ks-pass "$store_password" --ks-key-alias "$alias" \
    --key-pass "$key_password" --out "$work/signed.apk" "$work/aligned.apk"
  mv "$work/signed.apk" "$apk"
  if [ "${SIGNED:-false}" = "true" ]; then
    APP="$app" SIGNED=true ci/release/verify-apk.sh "$apk"
  else
    # The dry run signs with the debug key, which verify-apk.sh refuses for a release.
    APP="$app" SIGNED=false ci/release/verify-apk.sh "$apk"
    "$tools/apksigner" verify --print-certs "$apk"
  fi
  (cd "dist/$app" && sha256sum "$name" > "$name.sha256" && cat "$name.sha256")
done
