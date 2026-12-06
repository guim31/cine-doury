#!/usr/bin/env bash
# Bootstraps a fresh Jellyfin 12.3 for the tests: startup wizard, users (an administrator and a
# child profile), the libraries over the media of generate-media.sh, a library scan and a
# collection. Only the public API is used, as the app does.
#
# Usage: bootstrap.sh [BASE_URL]   (default http://localhost:8096)
# The media must be visible in the container under $JF_MEDIA_ROOT (default /media).
# These credentials only exist on a throwaway test server; they are not secrets.
set -euo pipefail

BASE="${1:-${JELLYFIN_URL:-http://localhost:8096}}"
HERE="$(cd "$(dirname "$0")" && pwd)"
MEDIA_ROOT="${JF_MEDIA_ROOT:-/media}"
ADMIN_USER="${JELLYFIN_ADMIN_USER:-admin}"
ADMIN_PASSWORD="${JELLYFIN_ADMIN_PASSWORD:-cinedoury-test}"
CHILD_USER="${JELLYFIN_CHILD_USER:-enfant}"
HIDDEN_USER="${JELLYFIN_HIDDEN_USER:-parent}"
HIDDEN_PASSWORD="${JELLYFIN_HIDDEN_PASSWORD:-cinedoury-parent}"
AUTH='MediaBrowser Client="Cine Doury CI", Device="ci", DeviceId="cine-doury-ci-bootstrap", Version="0.0.0"'

log() { printf '[bootstrap] %s\n' "$*" >&2; }

# api METHOD PATH [JSON_BODY]
api() {
  local header="$AUTH"
  [ -n "${TOKEN:-}" ] && header="$AUTH, Token=\"$TOKEN\""
  curl -fsS -X "$1" "$BASE$2" -H "Authorization: $header" -H 'Content-Type: application/json' \
    ${3:+--data "$3"}
}

# The server answers /System/Info/Public before it is ready (no version yet, then 503 on the
# startup wizard): wait for a version.
wait_ready() {
  log "waiting for $BASE"
  for _ in $(seq 1 90); do
    version="$(curl -fsS "$BASE/System/Info/Public" 2> /dev/null | jq -r '.Version // empty' 2> /dev/null || true)"
    [ -n "$version" ] && break
    sleep 2
  done
}
wait_ready
info="$(curl -fsS "$BASE/System/Info/Public")"
log "server $(jq -r .Version <<< "$info")"

if [ "$(jq -r .StartupWizardCompleted <<< "$info")" != "true" ]; then
  log "startup wizard"
  api POST /Startup/Configuration \
    '{"ServerName":"cine-doury-ci","UICulture":"fr","MetadataCountryCode":"FR","PreferredMetadataLanguage":"fr"}'
  api GET /Startup/User > /dev/null # creates the initial user record
  api POST /Startup/User "$(jq -nc --arg n "$ADMIN_USER" --arg p "$ADMIN_PASSWORD" '{Name:$n,Password:$p}')"
  api POST /Startup/RemoteAccess '{"EnableRemoteAccess":true}'
  api POST /Startup/Complete
fi

TOKEN="$(api POST /Users/AuthenticateByName \
  "$(jq -nc --arg n "$ADMIN_USER" --arg p "$ADMIN_PASSWORD" '{Username:$n,Pw:$p}')" | jq -r .AccessToken)"
log "authenticated as $ADMIN_USER"

# Chapter Segments Provider (J4), the official plugin that turns the chapters « Intro » and « Credits »
# into media segments, as Intro Skipper does on the real server. It comes from the plugin repository
# of jellyfin.org: without internet (a cloud session), it is skipped and the segment tests say so.
segments_plugin() {
  if api GET /Plugins | jq -e 'any(.[]; .Name | test("chapter segments"; "i"))' > /dev/null; then
    return 0
  fi
  local package name guid
  package="$(api GET /Packages 2> /dev/null | jq -c '[.[] | select(.name | test("chapter segments"; "i"))] | first // empty' || true)"
  if [ -z "$package" ]; then
    log "Chapter Segments Provider is not in the plugin repository (no internet?): no segments"
    return 1
  fi
  name="$(jq -r .name <<< "$package")"
  guid="$(jq -r .guid <<< "$package")"
  log "installing $name"
  api POST "/Packages/Installed/$(jq -rn --arg v "$name" '$v|@uri')?assemblyGuid=$guid" || return 1
  for _ in $(seq 1 60); do
    api GET /Plugins | jq -e 'any(.[]; .Name | test("chapter segments"; "i"))' > /dev/null && break
    sleep 2
  done
  log "restarting the server for the plugin"
  api POST /System/Restart || true
  sleep 10
  wait_ready
  api GET /Plugins | jq -e 'any(.[]; .Name | test("chapter segments"; "i"))' > /dev/null
}
SEGMENTS=false
segments_plugin && SEGMENTS=true

# library NAME COLLECTION_TYPE FOLDER. Internet providers are off: the scan stays offline and
# deterministic, and no outside artwork enters the test server. `EnableInternetProviders: false`
# alone is not enough: without TypeOptions, Jellyfin 12 still runs the TMDb and OMDb fetchers
# (CLAUDE.md, « Pièges »); empty fetcher lists turn them off, the local frame grabs stay.
library() {
  if api GET /Library/VirtualFolders | jq -e --arg n "$1" 'any(.[]; .Name == $n)' > /dev/null; then
    return
  fi
  log "library $1"
  local options
  options="$(jq -nc --arg p "$MEDIA_ROOT/$3" '{LibraryOptions:{
    Enabled:true, EnableInternetProviders:false, EnableRealtimeMonitor:false,
    EnableTrickplayImageExtraction:false, ExtractTrickplayImagesDuringLibraryScan:false,
    EnableChapterImageExtraction:false, ExtractChapterImagesDuringLibraryScan:false,
    AutomaticallyAddToCollection:false, PreferredMetadataLanguage:"fr", MetadataCountryCode:"FR",
    TypeOptions:([ "Movie", "Series", "Season", "Episode", "BoxSet", "Person" ] | map({Type:., MetadataFetchers:[],
      MetadataFetcherOrder:[], ImageFetchers:["Embedded Image Extractor", "Screen Grabber"],
      ImageFetcherOrder:["Embedded Image Extractor", "Screen Grabber"], ImageOptions:[]})),
    PathInfos:[{Path:$p}]}}')"
  api POST "/Library/VirtualFolders?name=$(jq -rn --arg v "$1" '$v|@uri')&collectionType=$2&refreshLibrary=false" "$options"
}
library "Films" movies films
library "Séries" tvshows series
library "Spectacles" movies spectacles

# generate-media.sh: 45 films and 2 shows (« Spectacles »), 11 episodes.
EXPECTED_MOVIES=47
EXPECTED_EPISODES=11
log "scanning"
api POST /Library/Refresh
# The scan runs as a scheduled task; wait until every expected item is indexed.
count() {
  api GET "/Items?Recursive=true&IncludeItemTypes=$1&CollapseBoxSetItems=false&Limit=0" | jq -r .TotalRecordCount
}
for _ in $(seq 1 120); do
  movies="$(count Movie)"
  episodes="$(count Episode)"
  running="$(api GET /ScheduledTasks | jq -r '[.[] | select(.Key == "RefreshLibrary") | .State] | first')"
  [ "$movies" -ge "$EXPECTED_MOVIES" ] && [ "$episodes" -ge "$EXPECTED_EPISODES" ] && [ "$running" = "Idle" ] && break
  sleep 2
done
log "indexed $movies films and $episodes episodes"
[ "$movies" -ge "$EXPECTED_MOVIES" ] && [ "$episodes" -ge "$EXPECTED_EPISODES" ] || { log "scan incomplete"; exit 1; }

if ! api GET /Users | jq -e --arg n "$CHILD_USER" 'any(.[]; .Name == $n)' > /dev/null; then
  log "child profile $CHILD_USER"
  child="$(api POST /Users/New "$(jq -nc --arg n "$CHILD_USER" '{Name:$n,Password:""}')")"
  child_id="$(jq -r .Id <<< "$child")"
  policy="$(jq -c '.Policy
    | .IsAdministrator = false | .EnableContentDeletion = false
    | .EnableCollectionManagement = false | .EnableSubtitleManagement = false
    | .MaxParentalRating = 10' <<< "$child")"
  api POST "/Users/$child_id/Policy" "$policy"
fi

# Public users (the profile picker lists them): Jellyfin 12 hides new users by default. The hidden
# user (below) stays hidden.
for id in $(api GET /Users | jq -r --arg h "$HIDDEN_USER" '.[] | select(.Policy.IsHidden and .Name != $h) | .Id'); do
  log "user $id made public"
  api POST "/Users/$id/Policy" "$(api GET "/Users/$id" | jq -c '.Policy | .IsHidden = false')"
done

# picture USER_ID SEED: a generated picture for a user, unless it has one.
picture() {
  [ "$(api GET "/Users/$1" | jq -r '.PrimaryImageTag // empty')" = "" ] && command -v ffmpeg > /dev/null || return 0
  log "picture of user $1"
  local avatar
  avatar="$(mktemp --suffix=.png)"
  ffmpeg -loglevel error -y -f lavfi -i "gradients=s=256x256:c0=0x2e6f8e:c1=0xf2c14e:seed=$2" -frames:v 1 "$avatar"
  # Jellyfin 12 takes the image base64-encoded in the body.
  base64 -w0 "$avatar" | curl -fsS -X POST "$BASE/UserImage?userId=$1" \
    -H "Authorization: $AUTH, Token=\"$TOKEN\"" -H 'Content-Type: image/png' --data-binary @-
  rm -f "$avatar"
}

# A picture for the administrator (the child profile keeps the initial on a coloured disc).
admin_id="$(api GET /Users | jq -r --arg n "$ADMIN_USER" '.[] | select(.Name == $n) | .Id')"
picture "$admin_id" 7

# id_of TYPE NAME: the id of the item of that type and name.
id_of() {
  api GET "/Items?Recursive=true&IncludeItemTypes=$1&CollapseBoxSetItems=false" \
    | jq -r --arg n "$2" '.Items[] | select(.Name == $n) | .Id'
}

# collection NAME FILM...: a collection (TMDb Box Sets does this on a real server), then waited for.
# POST /Collections answers before the server links the collection to the library; two created in
# a row, the second was seen never linked (CI, 06/12/2026: « Films » listed one collection of two
# after 120 s, 44 titles instead of 42). Each collection is waited for, bounded, until « Films »
# lists it with all its films; missing, it is asked again (its films added again if the server
# made it elsewhere).
films_library() { api GET "/Library/VirtualFolders" | jq -r '.[] | select(.Name == "Films") | .ItemId'; }
in_films() {
  api GET "/Items?ParentId=$(films_library)&Recursive=true&IncludeItemTypes=BoxSet" \
    | jq -r --arg n "$1" '.Items[] | select(.Name == $n) | .Id'
}
collection() {
  local name="$1"
  shift
  local ids=() id
  for film in "$@"; do
    # The titles come from the .nfo files, which the server may still be reading: an empty id
    # would make a collection without that film.
    for _ in $(seq 60); do
      id="$(id_of Movie "$film")"
      [ -n "$id" ] && break
      sleep 1
    done
    [ -n "$id" ] || { log "film not found for the collection $name: $film"; exit 1; }
    ids+=("$id")
  done
  local joined boxset count
  joined="$(IFS=,; echo "${ids[*]}")"
  for attempt in 1 2 3 4; do
    boxset="$(id_of BoxSet "$name")"
    if [ -z "$boxset" ]; then
      log "collection $name"
      api POST "/Collections?name=$(jq -rn --arg v "$name" '$v|@uri')&ids=$joined" > /dev/null
    elif [ "$attempt" -gt 1 ]; then
      log "collection $name: its films again (attempt $attempt)"
      api POST "/Collections/$boxset/Items?ids=$joined" > /dev/null || true
    fi
    for _ in $(seq 30); do
      boxset="$(in_films "$name")"
      if [ -n "$boxset" ]; then
        count="$(api GET "/Items?ParentId=$boxset&Limit=0" | jq -r .TotalRecordCount)"
        [ "$count" = "$#" ] && return 0
      fi
      sleep 1
    done
  done
  log "collection $name not in Films with its $# films after 2 min: in Films '$(in_films "$name")'," \
    "anywhere '$(id_of BoxSet "$name")'"
  exit 1
}
collection "Le Phare : la saga" "Le Phare" "Retour au phare"
collection "Les Étoiles filantes : la trilogie" "Les Étoiles filantes" "Les Étoiles filantes 2" "Les Étoiles filantes 3"
# NAME:FILMS of each collection above, for the wait below.
COLLECTIONS=("Le Phare : la saga:2" "Les Étoiles filantes : la trilogie:3")

# Home preferences of the administrator (J2): libraries in the order Séries, Films, Spectacles (not
# the alphabetical one), and « Spectacles » excluded from the home and from « Ajouts récents ».
library_id() { api GET "/Library/VirtualFolders" | jq -r --arg n "$1" '.[] | select(.Name == $n) | .ItemId'; }
films_id="$(library_id Films)"

# The server links a new collection to the library a moment after POST /Collections answers: until
# then « Films » neither lists it nor groups its films (on main, where the heavy jobs share the
# runner, JellyfinBrowseIntegrationTest saw 1 collection of 2, and 44 titles instead of 42). Wait,
# bounded, until the library shows what the tests read: every collection with all its films, and
# the films grouped by collection.
wait_collections() {
  local names=() grouped_films=0 expected=0 total listed grouped name films count
  for entry in "${COLLECTIONS[@]}"; do
    names+=("${entry%:*}")
    grouped_films=$((grouped_films + ${entry##*:}))
  done
  for _ in $(seq 1 120); do
    total="$(api GET "/Items?ParentId=$films_id&Recursive=true&IncludeItemTypes=Movie&CollapseBoxSetItems=false&Limit=0" | jq -r .TotalRecordCount)"
    expected=$((total - grouped_films + ${#COLLECTIONS[@]}))
    listed="$(api GET "/Items?ParentId=$films_id&Recursive=true&IncludeItemTypes=BoxSet" | jq -c '[.Items[] | {Name, Id}]')"
    grouped="$(api GET "/Items?ParentId=$films_id&Recursive=true&IncludeItemTypes=Movie&CollapseBoxSetItems=true&Limit=0" | jq -r .TotalRecordCount)"
    local ready=true
    for entry in "${COLLECTIONS[@]}"; do
      name="${entry%:*}"
      films="${entry##*:}"
      id="$(jq -r --arg n "$name" '.[] | select(.Name == $n) | .Id' <<< "$listed")"
      if [ -z "$id" ]; then ready=false; break; fi
      count="$(api GET "/Items?ParentId=$id&Limit=0" | jq -r .TotalRecordCount)"
      [ "$count" = "$films" ] || { ready=false; break; }
    done
    if $ready && [ "$grouped" = "$expected" ]; then
      log "collections ready: ${#COLLECTIONS[@]} in Films, $grouped titles grouped"
      return 0
    fi
    sleep 1
  done
  log "the collections are not in Films after 120 s: listed $listed, $grouped titles grouped (expected $expected)"
  exit 1
}
wait_collections
series_id="$(library_id Séries)"
shows_id="$(library_id Spectacles)"
config="$(api GET "/Users/$admin_id" | jq -c --arg f "$films_id" --arg s "$series_id" --arg x "$shows_id" \
  '.Configuration | .OrderedViews = [$s, $f, $x] | .MyMediaExcludes = [$x] | .LatestItemsExcludes = [$x]')"
api POST "/Users/Configuration?userId=$admin_id" "$config"

# What the administrator watched (J2), set through the API as a player would: « Reprendre » gets a
# film and an episode, « À suivre » gets « Une saison » (recent) but not « Brume » (two months ago).
# ago DAYS: an ISO date DAYS days ago.
ago() { date -u -d "$1 days ago" +%Y-%m-%dT%H:%M:%S.0000000Z; }
episode_id() {
  api GET "/Items?Recursive=true&IncludeItemTypes=Episode" | jq -r --arg n "$1" --argjson s "$2" --argjson e "$3" \
    '.Items[] | select(.SeriesName == $n and .ParentIndexNumber == $s and .IndexNumber == $e) | .Id'
}
# user_data ID JSON
user_data() { api POST "/UserItems/$1/UserData?userId=$admin_id" "$2" > /dev/null; }
# watched ID DAYS_AGO [PLAY_COUNT]
watched() {
  user_data "$1" "$(jq -nc --arg d "$(ago "$2")" --argjson c "${3:-1}" '{Played:true,PlayCount:$c,LastPlayedDate:$d,PlaybackPositionTicks:0}')"
}
# in_progress ID DAYS_AGO MINUTES
in_progress() {
  user_data "$1" "$(jq -nc --arg d "$(ago "$2")" --argjson t "$(($3 * 600000000))" \
    '{Played:false,PlaybackPositionTicks:$t,LastPlayedDate:$d}')"
}
if [ "$(api GET "/Items?Recursive=true&IncludeItemTypes=Episode&IsPlayed=true&userId=$admin_id&Limit=0" | jq -r .TotalRecordCount)" = "0" ]; then
  log "watch history of $ADMIN_USER"
  for film in "Le Phare" "Bleu acier" "Givre" "Orage"; do watched "$(id_of Movie "$film")" 20; done
  watched "$(id_of Movie "Le Cerf-volant")" 30 3
  in_progress "$(id_of Movie "Fréquences")" 1 40
  in_progress "$(id_of Movie "Marée basse")" 4 25
  watched "$(episode_id "Les Marées" 1 1)" 3
  in_progress "$(episode_id "Les Marées" 1 2)" 2 18
  watched "$(episode_id "Une saison" 1 1)" 5
  watched "$(episode_id "Brume" 1 1)" 61
  watched "$(episode_id "Brume" 1 2)" 60
  for film in "Zéphyr" "L'Odyssée des sables"; do
    api POST "/UserFavoriteItems/$(id_of Movie "$film")?userId=$admin_id" > /dev/null
  done
fi

# A hidden user, as the administrator created by the startup wizard of a real server is (Jellyfin 12
# hides new users): absent from /Users/Public, it signs in through « Autre compte ». A picture, a
# full policy (some libraries only, tags, schedule, limits) and preferences give its answers the
# shape of a real server's (real-device trial of 25/10/2026, CLAUDE.md « Pièges »).
if ! api GET /Users | jq -e --arg n "$HIDDEN_USER" 'any(.[]; .Name == $n)' > /dev/null; then
  log "hidden user $HIDDEN_USER"
  hidden="$(api POST /Users/New "$(jq -nc --arg n "$HIDDEN_USER" --arg p "$HIDDEN_PASSWORD" '{Name:$n,Password:$p}')")"
  hidden_id="$(jq -r .Id <<< "$hidden")"
  policy="$(jq -c --arg f "$films_id" --arg s "$series_id" '.Policy
    | .IsHidden = true | .IsAdministrator = false
    | .EnableAllFolders = false | .EnabledFolders = [$f, $s]
    | .BlockedTags = ["horreur"] | .AllowedTags = ["famille"] | .BlockUnratedItems = ["Book"]
    | .MaxParentalRating = 16 | .LoginAttemptsBeforeLockout = 5 | .MaxActiveSessions = 4
    | .RemoteClientBitrateLimit = 8000000 | .SyncPlayAccess = "JoinGroups"
    | .AccessSchedules = [{DayOfWeek: "Everyday", StartHour: 0, EndHour: 24}]' <<< "$hidden")"
  api POST "/Users/$hidden_id/Policy" "$policy"
  config="$(api GET "/Users/$hidden_id" | jq -c --arg f "$films_id" --arg s "$series_id" '.Configuration
    | .AudioLanguagePreference = "fre" | .SubtitleLanguagePreference = "fre" | .SubtitleMode = "Smart"
    | .OrderedViews = [$f, $s] | .LatestItemsExcludes = [$s] | .GroupedFolders = [$s]
    | .PlayDefaultAudioTrack = false | .RememberAudioSelections = true')"
  api POST "/Users/Configuration?userId=$hidden_id" "$config"
  picture "$hidden_id" 11
fi

# Generated artwork for a few films, series and people (J3): posters, backdrops, logos, photos.
if command -v ffmpeg > /dev/null; then
  "$HERE/images.sh" "$BASE" "$TOKEN"
fi

# The segments of the chapters (J4): the task of the server that asks the segment providers.
if [ "$SEGMENTS" = "true" ]; then
  task="$(api GET /ScheduledTasks | jq -r '[.[] | select(((.Key // "") + " " + .Name) | test("segment"; "i")) | .Id] | first // empty')"
  if [ -n "$task" ]; then
    log "media segment scan"
    api POST "/ScheduledTasks/Running/$task" || true
    sleep 3
    for _ in $(seq 1 60); do
      [ "$(api GET /ScheduledTasks | jq -r --arg t "$task" '.[] | select(.Id == $t) | .State')" = "Idle" ] && break
      sleep 2
    done
  fi
  phare="$(id_of Movie "Le Phare")"
  count="$(api GET "/MediaSegments/$phare" | jq -r '.Items | length')"
  log "segments of Le Phare: $count"
  [ "$count" -gt 0 ] || SEGMENTS=false
fi
# The integration tests check the segments only when the server has them.
[ -n "${GITHUB_ENV:-}" ] && echo "JELLYFIN_SEGMENTS=$SEGMENTS" >> "$GITHUB_ENV"

log "done"
