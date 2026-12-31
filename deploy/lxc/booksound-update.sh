#!/bin/sh
# Run as root by booksound-update.service: installs the latest release with install.sh, as running it by hand does,
# and leaves the outcome in update/status for the server's admin page ("installing", or "failed" and the log's end).
#
# Use the installed release's root-owned installer. The server controls only the update request.
set -eu

DIR=/var/lib/booksound/update

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

status() {
    printf '%s\n' "$@" > "$TMP/status"
    chmod 644 "$TMP/status"
    mv -fT "$TMP/status" "$DIR/status"
}

rm -f "$DIR/request"
status installing
if sh /opt/booksound/lxc/install.sh > "$TMP/log" 2>&1; then
    rm -f "$DIR/status"
else
    status failed "$(tail -n 20 "$TMP/log" 2>/dev/null)"
fi
cat "$TMP/log" 2>/dev/null
