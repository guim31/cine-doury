#!/usr/bin/env bash
# Measures the tags TMDb gives to a few well-known Christmas and Halloween films (F1, the seasonal
# rows of the home): a throwaway library with the internet providers on, a scan, the tags of each
# film, then the library and its files are deleted. Needs the internet on the Jellyfin side (the
# CI has it; a cloud session does not) and ffmpeg. Prints a Markdown table, also written to
# $GITHUB_STEP_SUMMARY when set. Never fails the job on a missing answer: it says so.
#
# Usage: season-tags.sh BASE_URL MEDIA_DIR   (MEDIA_DIR is /media in the container)
set -euo pipefail

BASE="${1:?base url}"
MEDIA="${2:?media dir}"
MEDIA_ROOT="${JF_MEDIA_ROOT:-/media}"
NAME="Mesure saison"
FOLDER="saison-mesure"
AUTH='MediaBrowser Client="Cine Doury CI", Device="ci", DeviceId="cine-doury-ci-season-tags", Version="0.0.0"'

log() { printf '[season-tags] %s\n' "$*" >&2; }
api() {
  local header="$AUTH"
  [ -n "${TOKEN:-}" ] && header="$AUTH, Token=\"$TOKEN\""
  curl -fsS -X "$1" "$BASE$2" -H "Authorization: $header" -H 'Content-Type: application/json' \
    ${3:+--data "$3"}
}

TOKEN="$(api POST /Users/AuthenticateByName '{"Username":"admin","Pw":"cinedoury-test"}' | jq -r .AccessToken)"

# Season, title, year, TMDb id: the folder names `[tmdbid-…]` so that the match is certain.
FILMS=(
  "christmas|Home Alone|1990|771"
  "christmas|Elf|2003|10719"
  "christmas|Love Actually|2003|508"
  "christmas|The Polar Express|2004|5255"
  "christmas|Klaus|2019|508965"
  "christmas|Die Hard|1988|562"
  "christmas|The Nightmare Before Christmas|1993|9479"
  "christmas|How the Grinch Stole Christmas|2000|8871"
  "halloween|Halloween|1978|948"
  "halloween|Hocus Pocus|1993|10439"
  "halloween|Coraline|2009|14836"
  "halloween|Trick 'r Treat|2007|23202"
  "halloween|Beetlejuice|1988|4011"
  "halloween|The Addams Family|1991|2907"
  "halloween|Casper|1995|8839"
)

dir="$MEDIA/$FOLDER"
rm -rf "$dir"
mkdir -p "$dir"
clip="$dir/.clip.mkv"
ffmpeg -loglevel error -f lavfi -i color=c=black:s=320x180:r=1 -t 2 -c:v libx264 "$clip"
for film in "${FILMS[@]}"; do
  IFS='|' read -r _ title year id <<< "$film"
  name="$title ($year) [tmdbid-$id]"
  mkdir -p "$dir/$name"
  cp "$clip" "$dir/$name/$name.mkv"
done
rm -f "$clip"

cleanup() {
  api DELETE "/Library/VirtualFolders?name=$(jq -rn --arg v "$NAME" '$v|@uri')&refreshLibrary=false" || true
  rm -rf "$dir"
}
trap cleanup EXIT

options="$(jq -nc --arg p "$MEDIA_ROOT/$FOLDER" '{LibraryOptions:{Enabled:true, EnableInternetProviders:true,
  EnableRealtimeMonitor:false, EnableTrickplayImageExtraction:false, EnableChapterImageExtraction:false,
  AutomaticallyAddToCollection:false, PreferredMetadataLanguage:"fr", MetadataCountryCode:"FR",
  PathInfos:[{Path:$p}]}}')"
api POST "/Library/VirtualFolders?name=$(jq -rn --arg v "$NAME" '$v|@uri')&collectionType=movies&refreshLibrary=true" "$options"
library="$(api GET /Library/VirtualFolders | jq -r --arg n "$NAME" '.[] | select(.Name == $n) | .ItemId')"
log "library $library, waiting for the scan"

items() {
  api GET "/Items?ParentId=$library&Recursive=true&IncludeItemTypes=Movie&Fields=Tags,ProviderIds,Path&Limit=100"
}
for _ in $(seq 1 90); do
  answer="$(items)"
  total="$(jq '.Items | length' <<< "$answer")"
  tagged="$(jq '[.Items[] | select((.Tags // []) | length > 0)] | length' <<< "$answer")"
  running="$(api GET /ScheduledTasks | jq -r '[.[] | select(.Key == "RefreshLibrary") | .State] | first')"
  [ "$total" -ge "${#FILMS[@]}" ] && [ "$running" = "Idle" ] && [ "$tagged" -gt 0 ] && break
  sleep 2
done

report="$(jq -r '
  "| Film (dossier) | Titre TMDb | Étiquettes |", "|---|---|---|",
  (.Items | sort_by(.Path)[] |
    "| \(.Path | split("/") | .[-2]) | \(.Name) (\(.ProductionYear // "?")) | \((.Tags // []) | join(", ")) |")
' <<< "$answer")"
echo "$report"
echo "Tags, all films: $(jq -c '[.Items[].Tags // [] | .[]] | group_by(.) | map({t: .[0], n: length}) | sort_by(-.n) | map("\(.t)×\(.n)")' <<< "$answer")"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  { echo "### Étiquettes TMDb (F1)"; echo; echo "$report"; } >> "$GITHUB_STEP_SUMMARY"
fi
