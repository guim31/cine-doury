#!/usr/bin/env bash
# Names the release APK of an app, checks it (version, signature: verify-apk.sh), writes its SHA-256 and
# the changelog into dist/<app>/ (SPEC.md § 4.18 and § 4.26). The release workflow runs it unsigned,
# without any secret; sign.sh signs it in another job (S2). Env: VERSION (X.Y.Z or X.Y.Z-essai.N), TAG
# (vX.Y.Z…), SIGNED, ROLLBACK_OF (optional), APP (tv, the default, or mobile).
# The TV keeps the name of every release, cine-doury-X.Y.Z.apk; the phone's is cine-doury-mobile-X.Y.Z.apk
# (each app takes its own by name, AppTarget in :core:update).
set -euo pipefail

: "${VERSION:?}" "${TAG:?}"
app="${APP:-tv}"
out="app/$app/build/outputs/apk/release"
dist="dist/$app"
mkdir -p "$dist"
if [ "${SIGNED:-false}" = "true" ]; then
  apk="$out/$app-release.apk"
  [ -f "$apk" ] || apk="$( (ls "$out"/*-release.apk 2>/dev/null || true) | head -1)"
else
  apk="$( (ls "$out"/*-release-unsigned.apk "$out"/*-release.apk 2>/dev/null || true) | head -1)"
fi
[ -f "$apk" ] || { echo "::error::No release APK in $out"; ls -la "$out" || true; exit 1; }
if [ "$app" = "tv" ]; then name="cine-doury-$VERSION.apk"; else name="cine-doury-$app-$VERSION.apk"; fi
cp "$apk" "$dist/$name"

# Version, package and (signed) signature: the checks the signing job runs again (S2).
APP="$app" ci/release/verify-apk.sh "$dist/$name"

(cd "$dist" && sha256sum "$name" > "$name.sha256" && cat "$name.sha256")

# The changelog: docs/releases/vX.Y.Z.md when the maintainer wrote one, else the commits since the
# previous version tag.
if [ -f "docs/releases/$TAG.md" ]; then
  cp "docs/releases/$TAG.md" "$dist/notes.md"
else
  {
    if [ -n "${ROLLBACK_OF:-}" ]; then
      echo "Retour à la version ${ROLLBACK_OF#v} : le code de cette version, publié sous un numéro plus haut pour qu'Android l'installe."
      echo
    fi
    previous="$(git describe --tags --abbrev=0 --match 'v*' HEAD^ 2>/dev/null || true)"
    echo "## Changements"
    echo
    if [ -n "$previous" ]; then
      git log --no-merges --format='- %s' "$previous..HEAD"
    else
      git log --no-merges --format='- %s' -n 30
    fi
  } > "$dist/notes.md"
fi
cat "$dist/notes.md"
