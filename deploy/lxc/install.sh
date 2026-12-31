#!/bin/sh
# Installs or updates the BookSound server in a Debian/Ubuntu LXC container (or any systemd machine).
#
#   sh install.sh                                     # use the script from a trusted release tag
#   sh install.sh /path/to/booksound-server.tar.gz      # a local archive instead of the latest release
#   sh install.sh --source claude/server                # build a branch from GitHub (needs ~2 GB RAM)
#
# Data lives in /var/lib/booksound (library, database, covers); settings in /etc/booksound.env.
# Running it again updates the program and keeps the data.
set -eu

REPO="HuTao1Love/BookSound"
PREFIX=/opt/booksound
DATA=/var/lib/booksound

if [ "$(id -u)" -ne 0 ]; then
    echo "Run as root." >&2
    exit 1
fi

ARCHIVE=
BRANCH=
if [ "${1:-}" = "--source" ]; then
    BRANCH=${2:-main}
else
    ARCHIVE=${1:-}
fi

echo "Installing Java and ffmpeg..."
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq ffmpeg curl ca-certificates gnupg >/dev/null
# The server needs Java 21 or newer. Distributions without it (Debian 12 ships 17) get Eclipse Temurin.
# Building from source takes a JDK (Gradle then fetches the JDK it builds with by itself).
KIND=jre
[ -n "$BRANCH" ] && KIND=jdk
JAVA=
for candidate in "openjdk-25-$KIND-headless" "openjdk-21-$KIND-headless" "temurin-25-$KIND" "temurin-21-$KIND"; do
    if apt-cache show "$candidate" >/dev/null 2>&1; then JAVA=$candidate; break; fi
done
if [ -z "$JAVA" ]; then
    echo "Adding the Eclipse Temurin repository (packages.adoptium.net)..."
    CODENAME=$(. /etc/os-release && echo "${VERSION_CODENAME:-}")
    if [ -z "$CODENAME" ]; then
        echo "Can't tell the distribution release; install Java 21+ and run this again." >&2
        exit 1
    fi
    curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public | gpg --dearmor --yes -o /usr/share/keyrings/adoptium.gpg
    echo "deb [signed-by=/usr/share/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $CODENAME main" \
        > /etc/apt/sources.list.d/adoptium.list
    apt-get update -qq
    JAVA=temurin-21-$KIND
fi
apt-get install -y -qq "$JAVA" >/dev/null
[ -n "$BRANCH" ] && apt-get install -y -qq git >/dev/null

if ! id booksound >/dev/null 2>&1; then
    useradd --system --home-dir "$DATA" --shell /usr/sbin/nologin booksound
fi
mkdir -p "$DATA"
chown booksound:booksound "$DATA"

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
if [ -n "$BRANCH" ]; then
    echo "Building branch $BRANCH from GitHub (several minutes)..."
    git clone -q --depth 1 --branch "$BRANCH" "https://github.com/$REPO.git" "$TMP/src"
    VERSION="$(sed -n 's/^appVersion=//p' "$TMP/src/gradle.properties" | tr -d '[:space:]')-$(git -C "$TMP/src" rev-parse --short HEAD)"
    # Without the Android parts (no SDK needed); memory kept low for a small container.
    (cd "$TMP/src" && ./gradlew --no-daemon -q -PserverOnly=true -PversionName="$VERSION"         -Pkotlin.compiler.execution.strategy=in-process "-Dorg.gradle.jvmargs=-Xmx1g" :server:distTar)
    ARCHIVE="$TMP/src/server/build/distributions/booksound-server.tar.gz"
elif [ -z "$ARCHIVE" ]; then
    echo "Downloading the latest release..."
    URL=$(curl -fsSL "https://api.github.com/repos/$REPO/releases/latest" \
        | grep -o '"browser_download_url": *"[^"]*BookSound-Server-[^"]*\.tar\.gz"' | head -n 1 | cut -d '"' -f 4)
    if [ -z "$URL" ]; then
        echo "The latest release has no server archive." >&2
        exit 1
    fi
    NAME=${URL##*/}
    case "$NAME" in
        *[!A-Za-z0-9._+-]*) echo "Invalid archive name." >&2; exit 1 ;;
    esac
    ARCHIVE="$TMP/$NAME"
    curl --proto '=https' -fsSL -o "$TMP/SHA256SUMS" "${URL%/*}/SHA256SUMS"
    curl --proto '=https' -fsSL -o "$ARCHIVE" "$URL"
    # Check only the selected asset. Never let a downloaded list select local paths.
    awk -v file="$NAME" 'NF == 2 && $2 == file && length($1) == 64 && $1 ~ /^[a-fA-F0-9]+$/ {
        print $1 "  " file; count++
    } END { if (count != 1) exit 1 }' "$TMP/SHA256SUMS" > "$TMP/check"
    (cd "$TMP" && sha256sum --strict -c check)
fi

echo "Installing to $PREFIX..."
tar -xzf "$ARCHIVE" -C "$TMP"
SOURCE=$(find "$TMP" -maxdepth 2 -type d -name 'booksound-server*' | head -n 1)
if [ -z "$SOURCE" ] || [ ! -x "$SOURCE/bin/booksound-server" ]; then
    echo "Unexpected archive layout." >&2
    exit 1
fi
for file in booksound.service booksound-update.service booksound-update.path booksound-update.sh install.sh; do
    test -f "$SOURCE/lxc/$file" || { echo "Missing lxc/$file" >&2; exit 1; }
done
systemctl stop booksound 2>/dev/null || true
rm -rf "$PREFIX.new"
cp -a "$SOURCE" "$PREFIX.new"
rm -rf "$PREFIX"
mv "$PREFIX.new" "$PREFIX"

deploy_file() {
    install -o root -g root -m 644 "$PREFIX/lxc/$1" "$2"
}
deploy_file booksound.service /etc/systemd/system/booksound.service
deploy_file booksound-update.service /etc/systemd/system/booksound-update.service
deploy_file booksound-update.path /etc/systemd/system/booksound-update.path
mkdir -p /usr/local/lib/booksound
# Replace by rename so an update cannot truncate the running shell script.
deploy_file booksound-update.sh /usr/local/lib/booksound/update.sh.new
chmod 755 /usr/local/lib/booksound/update.sh.new
mv -f /usr/local/lib/booksound/update.sh.new /usr/local/lib/booksound/update.sh
mkdir -p "$DATA/update"
chown booksound:booksound "$DATA/update"

if [ ! -f /etc/booksound.env ]; then
    install -m 600 /dev/null /etc/booksound.env
    cat > /etc/booksound.env <<'ENV'
# BookSound server settings; restart with `systemctl restart booksound` after changes.
# Configure authentik before starting. See README for the required BOOKSOUND_* variables.
# BOOKSOUND_PORT=8080
# The reverse proxy's address, so the server sees real client addresses and https:
# BOOKSOUND_TRUSTED_PROXIES=192.168.1.1
# BOOKSOUND_TORRENTS=off
ENV
fi

systemctl daemon-reload
systemctl enable booksound
systemctl enable --now booksound-update.path
echo
chown root:root /etc/booksound.env
chmod 600 /etc/booksound.env
if grep -q '^BOOKSOUND_ISSUER=https://' /etc/booksound.env; then
    systemctl restart booksound
else
    echo "Configure authentik in /etc/booksound.env (see README), then systemctl restart booksound."
fi
