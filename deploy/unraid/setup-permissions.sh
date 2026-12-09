#!/bin/sh
# Fix ownership of the Word Games appdata directories for the non-root container.
#
# Why: the server image runs as a PINNED non-root user, uid 1000, gid 1000
# (server/Dockerfile) and chowns /data, /images and /releases inside the image.
# Unraid bind-mounts /mnt/user/appdata/wordgames/{data,images,releases} OVER
# those directories, hiding the image's ownership, and dockerMan creates any
# missing host directory as root. The container user then cannot write the
# database, the daily artwork or the published APKs.
#
# Run it as root on the Unraid box, once, before the first container start:
#   * Unraid "User Scripts" plugin: add this script and run it once (or at
#     array start, which also covers a recreated appdata tree); or
#   * a root shell:  sh /mnt/user/appdata/wordgames/setup-permissions.sh
# Run it again after recreating the appdata directories (deleting and
# re-adding the container does not, on its own, change host ownership).
#
# Do NOT fix this by running the container as root.
#
# The appdata root can be overridden as the first argument or via APP_DIR;
# APP_UID/APP_GID must stay in step with server/Dockerfile (tests assert it).
set -eu

APP_DIR="${1:-${APP_DIR:-/mnt/user/appdata/wordgames}}"
APP_UID="${APP_UID:-1000}"
APP_GID="${APP_GID:-1000}"

mkdir -p "$APP_DIR/data" "$APP_DIR/images" "$APP_DIR/releases"
chown -R "$APP_UID:$APP_GID" "$APP_DIR/data" "$APP_DIR/images" "$APP_DIR/releases"

echo "wordgames: $APP_DIR/{data,images,releases} owned by $APP_UID:$APP_GID"
