#!/usr/bin/env bash
# The fallback after an audio error is heard (SPEC.md § 4.38): on the running TV emulator, the audio
# output of a first stream dies under it (as the HDMI of the Shield at a change of mode), then the
# fallback of the server — HLS in fMP4 then in MPEG-TS segments, the video copied and the audio encoded
# again — must have an audio track chosen and taken by the output, on the same player and on a new one
# (app/tv/src/androidTest, AudioFallbackOnDeviceTest).
#
# The film (« Ressac », 30 s, H.264 1080p 25 fps and E-AC3 2.0 384 kb/s, as on the Shield) is added to
# the test Jellyfin only in this job, after the other tests of the emulator: the integration tests count
# the films of the catalogue.
#
# Usage: emulator-audio.sh SERVER_URL (as the host sees it) MEDIA_DIR JELLYFIN_URL (as the emulator sees it)
set -euo pipefail

server="${1:?usage: emulator-audio.sh SERVER_URL MEDIA_DIR JELLYFIN_URL}"
media="${2:?}"
url="${3:?}"
title="Ressac"
auth='MediaBrowser Client="Cine Doury CI", Device="ci", DeviceId="cine-doury-ci-audio", Version="0.0.0"'

log() { printf '[audio] %s\n' "$*" >&2; }

dir="$media/films/$title (2026)"
if [ ! -f "$dir/$title (2026).mkv" ]; then
  log "MKV, H.264 1080p 25 fps and E-AC3 2.0 at 384 kb/s, 30 s"
  mkdir -p "$dir"
  ffmpeg -loglevel error -y -f lavfi -i "testsrc2=size=1920x1080:rate=25:duration=30" \
    -f lavfi -i "sine=frequency=440:duration=30:sample_rate=48000" \
    -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 50 -bf 2 \
    -c:a eac3 -b:a 384k -ac 2 -metadata:s:a:0 language=fra "$dir/$title (2026).mkv"
  printf '<?xml version="1.0" encoding="utf-8" standalone="yes"?>\n<movie>\n  <title>%s</title>\n  <year>2026</year>\n</movie>\n' \
    "$title" > "$dir/movie.nfo"
fi

token="$(curl -fsS -X POST "$server/Users/AuthenticateByName" -H "Authorization: $auth" \
  -H 'Content-Type: application/json' -d '{"Username":"admin","Pw":"cinedoury-test"}' | jq -r .AccessToken)"
api() { curl -fsS -X "$1" "$server$2" -H "Authorization: $auth, Token=\"$token\"" -H 'Content-Type: application/json' ${3:+--data "$3"}; }

api POST /Library/Refresh > /dev/null
found=0
for _ in $(seq 1 60); do
  found="$(api GET "/Items?recursive=true&includeItemTypes=Movie&searchTerm=Ressac" | jq '.TotalRecordCount')"
  [ "$found" -ge 1 ] && break
  sleep 3
done
log "« $title » in the library: $found"

# The debug APK and its instrumented tests (the optimised one cannot be driven by them).
app="$(find apk -name '*.apk' | head -n 1)"
tests="$(find app/tv/build/outputs/apk/androidTest/debug -name '*.apk' | head -n 1)"
adb uninstall fr.guim.cinedoury > /dev/null 2>&1 || true
adb install -r "$app"
adb install -r -t "$tests"

adb logcat -c || true
set +e
# Bounded: a test stuck on the device must not hold the job.
timeout 600 adb shell am instrument -w -r -e jellyfinUrl "$url" \
  -e class fr.guim.cinedoury.tv.AudioFallbackOnDeviceTest \
  fr.guim.cinedoury.test/androidx.test.runner.AndroidJUnitRunner 2>&1 | tee emulator-audio.txt
set -e
# The lines of the audio (« audio … »): what the player saw and did, as on a Shield.
adb logcat -d -s CineDoury:V AndroidRuntime:E > emulator-audio-logcat.txt || true
if grep -q -E "FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed" emulator-audio.txt \
  || ! grep -q "OK (2 tests)" emulator-audio.txt; then
  adb logcat -d -b crash || true
  adb logcat -d | grep -E "ExoPlayer|MediaCodec|AudioTrack|AndroidRuntime|cinedoury|CineDoury" | tail -n 150 || true
  echo "::error::the fallback after an audio error was not heard on the emulator"
  exit 1
fi
