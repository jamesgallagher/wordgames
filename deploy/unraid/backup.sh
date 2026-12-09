#!/bin/sh
# Nightly SQLite backup for wordgames (single-container deploy, D22).
#
# The container does no backing up itself, so run this as an Unraid user script
# or a cron job on the Unraid box:
#   * Unraid "User Scripts": paste this script, schedule it daily - e.g. 03:30,
#     after the 03:00 Melbourne scrape job (D2).
#   * Or cron on the server:  30 3 * * *  sh /mnt/user/appdata/wordgames/backup.sh
# Copy this file to /mnt/user/appdata/wordgames/backup.sh first.
#
# What it does: copies the SQLite database to
# /mnt/user/appdata/wordgames/backups/wordgames-<timestamp>.db, then deletes
# backups older than KEEP_DAYS days (default 14).
#
# Restore: stop the container, replace data/wordgames.db with the newest
# backup, start the container again.
set -eu

APP_DIR="${APP_DIR:-/mnt/user/appdata/wordgames}"
DB="${DB:-$APP_DIR/data/wordgames.db}"
BACKUP_DIR="$APP_DIR/backups"
KEEP_DAYS="${KEEP_DAYS:-14}"

if [ ! -f "$DB" ]; then
  echo "$(date -Iseconds) backup FAILED: no database at $DB" >&2
  exit 1
fi

mkdir -p "$BACKUP_DIR"
name="wordgames-$(date +%Y-%m-%d-%H%M).db"

# sqlite3's .backup takes a consistent snapshot even while the server runs;
# a plain cp can copy a half-written file. Unraid may not ship sqlite3, so
# fall back to a copy.
if command -v sqlite3 >/dev/null 2>&1; then
  sqlite3 "$DB" ".backup '$BACKUP_DIR/$name'"
else
  cp "$DB" "$BACKUP_DIR/$name"
fi

# Prune: keep the newest KEEP_DAYS days of backups.
find "$BACKUP_DIR" -name 'wordgames-*.db' -mtime +"$KEEP_DAYS" -print -delete |
  sed 's/^/removed old backup: /'

echo "$(date -Iseconds) backup ok: $name"
