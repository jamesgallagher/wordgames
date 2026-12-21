#!/bin/sh
# Forced-command deploy script for the wordgames Unraid box (card DEPLOY-1).
#
# Installed on Unraid and wired as an SSH *forced command* (see
# deploy/DEPLOY.md), so the only thing this script ever runs is the verb that
# arrives in $SSH_ORIGINAL_COMMAND. The deploy orchestrator (deploy/deploy.ps1)
# drives it over SSH with a RESTRICTED key; nothing else can be executed.
#
# Design constraints (card DEPLOY-1, verified live on Unraid 2026-12-13):
#   * POSIX sh only (#!/bin/sh, no bashisms) — Unraid's /bin/sh and the test
#     harness (Git Bash / dash) must both run it. LF line endings (.gitattributes
#     forces *.sh eol=lf).
#   * `set -u`, never `set -x`, and NEVER print env values or the assembled
#     docker-run command — the container's env carries JWT_SECRET / SMTP_PASS.
#   * The container is targeted by NAME, never by ID (the ID changes on every
#     recreate). The name comes from an optional remote-deploy.conf next to this
#     script (CONTAINER=<name>), defaulting to "wordgames".
#   * Unraid's own docker "Update" button is a webGui include that pulls the
#     template's :latest tag and is not CLI-callable, so `update` pins the
#     commit-sha tag, recreates the container preserving the RUNNING config
#     captured from `docker inspect` (jq-parsed), and waits for /health. This is
#     a deliberate, documented deviation from the GUI updater.
#
# Verbs: ping | backup | current-image | update <sha> | publish <file> <code>
# <name> <sha256> | scrape-all | verify | rollback <sha> <backup>. Any other
# command (including the empty command a normal-shell attempt arrives as) is a
# usage error: exit 2.

set -u

# --- paths & endpoints (env-overridable so the tests can point them at a temp
# --- tree; the defaults are the live Unraid layout) --------------------------------
APP_DIR="${APP_DIR:-/mnt/user/appdata/wordgames}"
DB="${DB:-$APP_DIR/data/wordgames.db}"
BACKUPS="${BACKUPS:-$APP_DIR/backups}"
RELEASES="${RELEASES:-$APP_DIR/releases}"
IMAGE_REPO="${IMAGE_REPO:-ghcr.io/jamesgallagher/wordgames-server}"
HEALTH_URL="${HEALTH_URL:-http://localhost:8087/health}"

# --- container name: optional conf next to this script, else "wordgames" ----------
SCRIPT_DIR=$(dirname "$0")
CONTAINER=wordgames
CONF="$SCRIPT_DIR/remote-deploy.conf"
if [ -f "$CONF" ]; then
  _c=$(sed -n 's/^CONTAINER=//p' "$CONF" | tr -d '\r' | tail -n 1)
  [ -n "$_c" ] && CONTAINER="$_c"
fi

# --- jq programs (kept as named constants so the shape of the captured config is
# --- in one place). The container is targeted by name; the config is parsed from
# --- `docker inspect` with jq, and rebuilt as docker-run argv with `set --` so a
# --- value containing spaces (e.g. an env value "Word Games Admin") stays ONE argv
# --- element. Cmd/Entrypoint are deliberately NOT captured/passed: the image
# --- supplies them (verified live).
# --- Restart policy (review finding B3): Docker's inspect schema is
# --- HostConfig.RestartPolicy.Name (verified against the Docker Engine API
# --- reference) — the old filter read the non-existent HostConfig.Restart, so
# --- every recreate silently lost the template's `--restart unless-stopped`
# --- (docker defaulted to `no`). on-failure keeps its retry count as
# --- `on-failure:<MaximumRetryCount>` when the count is > 0.
CONFIG_FILTER='(.[0].Config.Env[]? | "env=" + .),
(.[0].HostConfig.Binds[]? | "bind=" + .),
(.[0].HostConfig.PortBindings // {} | to_entries[] | (.key | sub("/.*"; "")) as $cp | .value[]? | "port=" + .HostPort + ":" + $cp),
(.[0].HostConfig.RestartPolicy.Name // "") as $rn | select($rn != "") | ("restart=" + (if ($rn == "on-failure") and ((.[0].HostConfig.RestartPolicy.MaximumRetryCount // 0) > 0) then ("on-failure:" + (.[0].HostConfig.RestartPolicy.MaximumRetryCount | tostring)) else $rn end)),
(.[0].HostConfig.NetworkMode // "" | select(. != "") | "network=" + .),
(.[0].Config.User // "" | select(. != "") | "user=" + .),
(.[0].Config.Labels // {} | to_entries[] | "label=" + .key + "=" + .value)'

IMAGE_FILTER='.[0].Config.Image as $img
| (.[0].RepoDigests[0] // .[0].Image // "missing") as $digest
| ((.[0].Config.Labels // {})["org.opencontainers.image.revision"] // "missing") as $rev
| "image=\($img)\ndigest=\($digest)\nrevision=\($rev)"'

REGISTRY_FILTER='.games[] | [.key, (.endpoints.puzzle | sub("{date}"; "today"))] | @tsv'

ASSEMBLY_FILTER='{health: $health, version: $version, games: $games, puzzle_day: $puzzle_day, checks: $checks, ok: $ok}'

usage() {
  cat >&2 <<'EOF'
usage: remote-deploy.sh <verb> [args]
  ping
  backup
  current-image
  update <full-sha>
  publish <file> <versionCode> <versionName> <sha256>
  scrape-all
  verify
  rollback <full-sha> <backup-name>
EOF
}

# is_full_sha <s> — a full 40-char lowercase hex commit sha.
is_full_sha() {
  printf '%s' "$1" | grep -Eq '^[0-9a-f]{40}$'
}

# ping — liveness probe for the restricted key / forced command.
ping() {
  echo ok
}

# backup — a consistent SQLite snapshot into $BACKUPS, pruned to the last 10.
# Prefers the host sqlite3 (.backup takes a consistent snapshot even while the
# server runs); falls back to the sqlite3 backup API inside the container when
# the host has no sqlite3 (Unraid may not ship it).
backup() {
  if [ ! -f "$DB" ]; then
    echo "backup FAILED: no database at $DB" >&2
    exit 1
  fi
  mkdir -p "$BACKUPS"
  name="wordgames-$(date +%Y%m%d-%H%M%S).db"
  dest="$BACKUPS/$name"

  if command -v sqlite3 >/dev/null 2>&1; then
    sqlite3 "$DB" ".backup '$dest'"
  else
    # Container-side backup API, copied out, temp removed. The DB lives at
    # /data/wordgames.db inside the container (the /data bind mount).
    docker exec "$CONTAINER" python3 -c "import sqlite3; s=sqlite3.connect('/data/wordgames.db'); d=sqlite3.connect('/data/.wg-backup-tmp'); s.backup(d); d.close(); s.close()" >/dev/null 2>&1
    docker cp "$CONTAINER:/data/.wg-backup-tmp" "$dest" >/dev/null 2>&1
    docker exec "$CONTAINER" rm -f /data/.wg-backup-tmp >/dev/null 2>&1
  fi

  # Verify the copy actually landed (review finding N4): a failed `sqlite3
  # .backup` or `docker cp` must NOT report a backup name — the deploy would
  # record a name that cannot be restored. Fail loudly, print no name.
  if [ ! -s "$dest" ]; then
    echo "backup FAILED: the backup copy is missing or empty at $dest" >&2
    exit 1
  fi

  # Prune to the LAST 10 wordgames-*.db by mtime. Pure sh (no sort/find): an
  # insertion sort with the -nt (newer-than) test, newest first, then delete
  # everything past the 10th. Filenames are a fixed pattern (no spaces), so the
  # unquoted list is safe to word-split.
  keep=10
  sorted=""
  for f in "$BACKUPS"/wordgames-*.db; do
    [ -f "$f" ] || continue
    result=""
    placed=0
    for item in $sorted; do
      if [ "$placed" -eq 0 ] && [ "$f" -nt "$item" ]; then
        result="$result $f"
        placed=1
      fi
      result="$result $item"
    done
    [ "$placed" -eq 0 ] && result="$result $f"
    sorted="$result"
  done
  n=0
  for f in $sorted; do
    n=$((n + 1))
    if [ "$n" -gt "$keep" ]; then
      rm -f -- "$f"
      echo "pruned old backup: $f"
    fi
  done

  echo "backup $name"
}

# current-image — the three lines deploy.ps1 keeps for rollback + the log.
current_image() {
  INSPECT=$(docker inspect "$CONTAINER" 2>/dev/null)
  if [ $? -ne 0 ]; then
    echo "cannot inspect container '$CONTAINER'" >&2
    exit 1
  fi
  printf '%s\n' "$INSPECT" | jq -r "$IMAGE_FILTER"
}

# capture_config — capture the RUNNING config (typed lines) into $CONFIG. Must
# run BEFORE the container is stopped/removed (inspect fails once it is gone).
capture_config() {
  INSPECT=$(docker inspect "$CONTAINER" 2>/dev/null)
  if [ $? -ne 0 ]; then
    echo "cannot inspect container '$CONTAINER'" >&2
    exit 1
  fi
  CONFIG=$(printf '%s\n' "$INSPECT" | jq -r "$CONFIG_FILTER" 2>/dev/null)
  if [ $? -ne 0 ]; then
    echo "cannot parse the running config of container '$CONTAINER'" >&2
    exit 1
  fi
}

# stop_and_remove — stop (tolerating already-stopped) then remove the container.
stop_and_remove() {
  docker stop "$CONTAINER" >/dev/null 2>&1 || true
  if ! docker rm "$CONTAINER" >/dev/null 2>&1; then
    echo "could not remove container '$CONTAINER'" >&2
    exit 1
  fi
}

# recreate_from_config <image-ref> <revision-sha> — rebuild the container from
# the captured $CONFIG with a pinned image tag. The revision label is set to the
# sha being deployed (the captured value would name the PREVIOUS revision), so
# the running container always identifies the code it actually runs; every other
# captured label (dockerman, webui, icon, OCI source/title/version) is preserved.
recreate_from_config() {
  IMAGE_REF="$1"
  REVISION="$2"

  CFG_FILE=$(mktemp)
  printf '%s\n' "$CONFIG" > "$CFG_FILE"

  # Build the docker-run argv one element at a time so values with spaces stay
  # whole. A pipeline into the loop would run it in a subshell and lose the
  # positional parameters, hence the temp file + redirect.
  set -- -d --name "$CONTAINER"
  while IFS= read -r line; do
    case "$line" in
      env=*)     set -- "$@" -e "${line#env=}" ;;
      bind=*)    set -- "$@" -v "${line#bind=}" ;;
      port=*)    set -- "$@" -p "${line#port=}" ;;
      restart=*) set -- "$@" --restart "${line#restart=}" ;;
      network=*) set -- "$@" --network "${line#network=}" ;;
      user=*)    set -- "$@" --user "${line#user=}" ;;
      label=*)
        LBL="${line#label=}"
        case "$LBL" in
          org.opencontainers.image.revision=*) : ;;  # re-set below to the deployed sha
          *) set -- "$@" --label "$LBL" ;;
        esac
        ;;
    esac
  done < "$CFG_FILE"
  rm -f "$CFG_FILE"

  set -- "$@" --label "org.opencontainers.image.revision=$REVISION"
  # No Cmd/Entrypoint: the image supplies them (verified live on Unraid).
  set -- "$@" "$IMAGE_REF"

  if ! docker run "$@" >/dev/null 2>&1; then
    echo "container failed to start" >&2
    exit 1
  fi
}

# wait_healthy — poll /health (~2s interval, 120s cap) after a recreate.
wait_healthy() {
  i=0
  while [ "$i" -lt 60 ]; do
    if curl -sf "$HEALTH_URL" >/dev/null 2>&1; then
      return 0
    fi
    i=$((i + 1))
    sleep 2
  done
  return 1
}

# update <full-sha> — pull the pinned sha tag, recreate preserving the running
# config, wait for health. deploy.ps1 owns rollback on any failure.
update() {
  if [ $# -ne 1 ]; then
    usage >&2
    exit 2
  fi
  SHA="$1"
  if ! is_full_sha "$SHA"; then
    echo "update: sha must be 40 lowercase hex characters" >&2
    exit 2
  fi
  if ! docker pull "$IMAGE_REPO:$SHA" >/dev/null 2>&1; then
    echo "update: docker pull failed for $IMAGE_REPO:$SHA" >&2
    exit 1
  fi
  capture_config
  stop_and_remove
  recreate_from_config "$IMAGE_REPO:$SHA" "$SHA"
  if ! wait_healthy; then
    echo "update: container did not become healthy within 120s" >&2
    exit 1
  fi
  # recreate_from_config set the revision label to the deployed sha, so the
  # running container's revision is now this sha.
  echo "revision=$SHA"
}

# publish <file> <versionCode> <versionName> <sha256> — APK bytes arrive on
# stdin. APK first, manifest last, older APKs removed only after the manifest is
# in place (D32): a manifest-write failure must leave the old manifest naming a
# file that still exists.
publish() {
  if [ $# -ne 4 ]; then
    usage >&2
    exit 2
  fi
  FILE="$1"
  VERSION_CODE="$2"
  VERSION_NAME="$3"
  SHA256="$4"

  if ! printf '%s' "$FILE" | grep -Eq '^[A-Za-z0-9._-]+\.apk$'; then
    echo "publish: file must be a bare .apk filename" >&2
    exit 2
  fi
  if [ "$FILE" != "wordgames-$VERSION_CODE.apk" ]; then
    echo "publish: file must be wordgames-$VERSION_CODE.apk" >&2
    exit 2
  fi
  if ! printf '%s' "$VERSION_CODE" | grep -Eq '^[1-9][0-9]*$'; then
    echo "publish: versionCode must be a positive integer" >&2
    exit 2
  fi
  if ! printf '%s' "$VERSION_NAME" | grep -Eq '^[A-Za-z0-9.+-]{1,50}$'; then
    echo "publish: versionName must be 1-50 chars of [A-Za-z0-9.+-]" >&2
    exit 2
  fi
  if ! is_sha256 "$SHA256"; then
    echo "publish: sha256 must be 64 lowercase hex characters" >&2
    exit 2
  fi

  mkdir -p "$RELEASES"
  UPLOAD="$RELEASES/$FILE.upload"
  cat > "$UPLOAD"

  COMPUTED=$(sha256sum "$UPLOAD")
  if [ $? -ne 0 ]; then
    echo "publish: could not hash the uploaded file" >&2
    rm -f "$UPLOAD"
    exit 1
  fi
  # sha256sum prints "<hash>  <filename>"; take the first field. Works whether
  # the tool prints the filename or (a stub) prints only the hash.
  COMPUTED="${COMPUTED%%[[:space:]]*}"
  if [ "$COMPUTED" != "$SHA256" ]; then
    echo "publish: sha256 mismatch — uploaded bytes do not match the manifest" >&2
    rm -f "$UPLOAD"
    exit 1
  fi

  # APK first, manifest last, then tidy up (D32 ordering).
  mv "$UPLOAD" "$RELEASES/$FILE"
  MANIFEST="$RELEASES/wordgames.json.new"
  SIZE=$(wc -c < "$RELEASES/$FILE" 2>/dev/null)
  SIZE="${SIZE%%[[:space:]]*}"
  printf '{"versionCode":%s,"versionName":"%s","file":"%s","sha256":"%s","sizeBytes":%s}' \
    "$VERSION_CODE" "$VERSION_NAME" "$FILE" "$SHA256" "$SIZE" > "$MANIFEST"
  mv "$MANIFEST" "$RELEASES/wordgames.json"

  # Only the published APK stays: remove older ones — ONLY after the manifest is
  # live, so a failure here never leaves the manifest naming a missing file.
  for apk in "$RELEASES"/*.apk; do
    [ -f "$apk" ] && [ "$apk" != "$RELEASES/$FILE" ] && rm -f -- "$apk"
  done

  echo "published $FILE ($VERSION_CODE) $SHA256"
}

# is_sha256 <s> — 64 lowercase hex characters.
is_sha256() {
  printf '%s' "$1" | grep -Eq '^[0-9a-f]{64}$'
}

# scrape-all — run the committed CLI inside the container; propagate output +
# exit code so deploy.ps1 sees the per-game summary and the 0/1 result.
scrape_all() {
  docker exec "$CONTAINER" python -m app.cli scrape --all
  exit $?
}

# verify — one JSON object describing the day's state (card DEPLOY-1). Exits 0
# iff health is ok AND puzzle_day is non-null AND every game's today matches it.
verify() {
  BASE="${HEALTH_URL%/health}"

  HEALTH_OK=false
  if HEALTH=$(curl -sf "$HEALTH_URL" 2>/dev/null); then
    if printf '%s' "$HEALTH" | grep -q '"status"[[:space:]]*:[[:space:]]*"ok"'; then
      HEALTH_OK=true
    fi
  else
    HEALTH=null
  fi

  # /api/app/version tolerates a 404 (no release yet) -> null.
  if VERSION=$(curl -sf "$BASE/api/app/version" 2>/dev/null); then
    :
  else
    VERSION=null
  fi

  if GAMES=$(curl -sf "$BASE/api/games" 2>/dev/null); then
    :
  else
    GAMES=null
  fi

  REGISTRY=""
  if [ "$GAMES" != null ]; then
    REGISTRY=$(printf '%s\n' "$GAMES" | jq -r "$REGISTRY_FILTER" 2>/dev/null)
  fi

  REG_FILE=$(mktemp)
  printf '%s\n' "$REGISTRY" > "$REG_FILE"

  # puzzle_day = the date field of the connections today payload (the server
  # computes the Melbourne day; all games share it, D35).
  PUZZLE_DAY=null
  while read -r GAME GAME_PATH; do
    [ -n "$GAME" ] || continue
    if [ "$GAME" = "connections" ]; then
      if BODY=$(curl -sf "$BASE$GAME_PATH" 2>/dev/null); then
        PUZZLE_DAY=$(printf '%s\n' "$BODY" | jq -r '.date' 2>/dev/null)
      fi
    fi
  done < "$REG_FILE"

  # Per-game checks: fetch each game's today payload and compare its date.
  CHECKS=""
  ALL_MATCH=true
  while read -r GAME GAME_PATH; do
    [ -n "$GAME" ] || continue
    if BODY=$(curl -sf "$BASE$GAME_PATH" 2>/dev/null); then
      TODAY=$(printf '%s\n' "$BODY" | jq -r '.date' 2>/dev/null)
    else
      TODAY=null
    fi
    [ -n "$TODAY" ] || TODAY=null

    MATCH=false
    if [ "$TODAY" != "null" ] && [ "$TODAY" = "$PUZZLE_DAY" ]; then
      MATCH=true
    else
      ALL_MATCH=false
    fi

    if [ -n "$TODAY" ] && [ "$TODAY" != "null" ]; then
      TODAY_JSON="\"$TODAY\""
    else
      TODAY_JSON=null
    fi
    CHECK_OBJ=$(printf '{"game":"%s","path":"%s","today":%s,"match":%s}' \
      "$GAME" "$GAME_PATH" "$TODAY_JSON" "$MATCH")
    if [ -z "$CHECKS" ]; then
      CHECKS="$CHECK_OBJ"
    else
      CHECKS="$CHECKS,$CHECK_OBJ"
    fi
  done < "$REG_FILE"
  rm -f "$REG_FILE"

  # puzzle_day as a JSON value (quoted date, or null).
  if [ -n "$PUZZLE_DAY" ] && [ "$PUZZLE_DAY" != "null" ]; then
    PUZZLE_DAY_JSON="\"$PUZZLE_DAY\""
  else
    PUZZLE_DAY_JSON=null
  fi

  OK=false
  if [ "$HEALTH_OK" = true ] && [ -n "$PUZZLE_DAY" ] && [ "$PUZZLE_DAY" != "null" ] && [ "$ALL_MATCH" = true ]; then
    OK=true
  fi

  jq -n \
    --argjson health "$HEALTH" \
    --argjson version "$VERSION" \
    --argjson games "$GAMES" \
    --argjson puzzle_day "$PUZZLE_DAY_JSON" \
    --argjson checks "[$CHECKS]" \
    --argjson ok "$OK" \
    "$ASSEMBLY_FILTER"

  if [ "$OK" = true ]; then
    exit 0
  fi
  exit 1
}

# rollback <full-sha> <backup-name> — restore a previous image + DB snapshot.
rollback() {
  if [ $# -ne 2 ]; then
    usage >&2
    exit 2
  fi
  SHA="$1"
  BACKUP_NAME="$2"
  if ! is_full_sha "$SHA"; then
    echo "rollback: sha must be 40 lowercase hex characters" >&2
    exit 2
  fi
  if ! printf '%s' "$BACKUP_NAME" | grep -Eq '^wordgames-[0-9]{8}-[0-9]{6}\.db$'; then
    echo "rollback: backup name must be wordgames-YYYYmmdd-HHMMSS.db" >&2
    exit 2
  fi
  if [ ! -f "$BACKUPS/$BACKUP_NAME" ]; then
    echo "rollback: no such backup: $BACKUP_NAME" >&2
    exit 2
  fi

  capture_config
  if ! docker pull "$IMAGE_REPO:$SHA" >/dev/null 2>&1; then
    echo "rollback: docker pull failed for $IMAGE_REPO:$SHA" >&2
    exit 1
  fi
  stop_and_remove
  # Restore the DB host-side while the container is stopped.
  if ! cp "$BACKUPS/$BACKUP_NAME" "$DB"; then
    echo "rollback: could not restore the database from $BACKUP_NAME" >&2
    exit 1
  fi
  recreate_from_config "$IMAGE_REPO:$SHA" "$SHA"
  if ! wait_healthy; then
    echo "rollback: container did not become healthy within 120s" >&2
    exit 1
  fi
  echo "revision=$SHA"
  echo "restored=$BACKUP_NAME"
}

# --- dispatch --------------------------------------------------------------------
# The forced command arrives in $SSH_ORIGINAL_COMMAND. Word-split it safely
# (globbing off so a '*' in the command is not expanded), then dispatch. An
# empty command (a normal-shell attempt) is a usage error.
SSH_ORIGINAL_COMMAND="${SSH_ORIGINAL_COMMAND:-}"
set -f
set -- $SSH_ORIGINAL_COMMAND
set +f
VERB="${1:-}"
if [ $# -gt 0 ]; then
  shift
fi

case "$VERB" in
  ping)          ping ;;
  backup)        backup ;;
  current-image) current_image ;;
  update)        update "$@" ;;
  publish)       publish "$@" ;;
  scrape-all)    scrape_all ;;
  verify)        verify ;;
  rollback)      rollback "$@" ;;
  *)             usage >&2; exit 2 ;;
esac