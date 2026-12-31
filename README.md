# BookSound

> [!WARNING]
> **This project is, at the moment, 100% AI-generated ("neuroslop") code.** Nearly every line
> was written by an LLM and has had little human review. Expect bugs, odd design decisions and
> code that may not hold up to scrutiny. Use it at your own risk and keep backups of your
> audiobooks.

A local-first audiobook player for Android and Wear OS. Import M4B/M4A files, folders of MP3s or
torrents, review and fix the metadata, and BookSound stores every book as a single M4B file
(chapters, cover, tags) in a folder you choose. No account and no cloud needed; an optional
self-hosted server adds a shared library, torrents converted at home, a web player and progress
sync between the phone, the watch and the browser.

## Screenshots

| Library | Series | Book |
|:---:|:---:|:---:|
| <img src="screenshots/library.png" width="250" alt="Library with series"> | <img src="screenshots/series.png" width="250" alt="Series screen"> | <img src="screenshots/detail.png" width="250" alt="Book details"> |

| Player | Narrator's voice | Sleep timer |
|:---:|:---:|:---:|
| <img src="screenshots/player.png" width="250" alt="Player"> | <img src="screenshots/eq.png" width="250" alt="Voice equalizer"> | <img src="screenshots/sleep.png" width="250" alt="Sleep timer"> |

| Import | Review import | Cover search |
|:---:|:---:|:---:|
| <img src="screenshots/import.png" width="250" alt="Import"> | <img src="screenshots/review.png" width="250" alt="Review import"> | <img src="screenshots/cover.png" width="250" alt="Cover search"> |

| Where to listen | Server |
|:---:|:---:|
| <img src="screenshots/cast.png" width="250" alt="Choosing the phone, Bluetooth or a Cast device"> | <img src="screenshots/server.png" width="250" alt="Server settings on the phone"> |

The web app, served by the [server](#server):

| Library | Book |
|:---:|:---:|
| <img src="screenshots/web.png" width="420" alt="Web app library"> | <img src="screenshots/web-book.png" width="420" alt="Web app book page"> |

## Features

- **Your files, your folder.** The library is a folder you pick, laid out as
  `Author/Series/NN - Title.m4b`. Every book is one standard M4B that any other player can open.
- **Import from anywhere.** A single M4B/M4A, several MP3/M4A parts, a whole folder (including
  `CD1`, `CD2` sub-folders), or a torrent (magnet link, link to a `.torrent` file, or a `.torrent`
  file).
- **Review before converting.** Title, author, narrator, series and number, cover (from the file,
  your gallery or an online search) and name templates such as `%author% - %series% %number% - %title%`.
- **No needless re-encoding.** AAC sources are copied or joined as-is; everything else is
  converted to AAC. Several books can be imported side by side.
- **Safe imports.** Output is written to a temporary file, verified, and only then moved into
  the library. Cancelled, failed or interrupted imports clean up after themselves.
- **Torrents done carefully.** Only audiobook-shaped torrents are accepted, only the audio and
  cover files are downloaded, nothing is seeded, and downloads survive restarts and lost
  connections.
- **Series.** Books in a series are grouped together in the library and have their own screen
  that shows them in order and plays the next unfinished one.
- **A proper player.** Background playback with notification, lock screen and Bluetooth
  controls, chapters, per-book speed, sleep timer (minutes, end of chapter or book, with fade-out
  and shake to start it over), smart rewind after a pause, voice equalizer presets for the
  narrator, a volume boost for quiet recordings and skipping silence, all remembered per book, and
  "Listening starts": where each time you listened began, to go back there after falling asleep.
- **Where to listen.** The phone's speaker, Bluetooth headphones, or a Chromecast, TV or speaker
  with Google Cast on the same Wi-Fi; the phone lends the book to it over the local network.
- **Wear OS watch.** A watch app with its own player, a tile and a complication. The watch signs in to the
  server by itself (or with the phone's account) and downloads books over Wi-Fi or LTE without the
  phone. When sending a book from the phone, choose direct server download on the watch or transfer
  from the phone; the choice is remembered for the next book. The position follows you between the watch and the phone.
- **Rescans.** Each book carries an ID inside its M4B, so moved files are found again and books
  copied into the folder by hand are picked up.
- **Updates in the app.** Settings → *Check for updates* installs the latest GitHub release on the
  phone and then sends the watch app to the watch.
- Dark and light themes, AMOLED black, English and Russian UI.
- **Optional server.** A shared library for the family, torrents downloaded and converted on a home
  server, books for phones and watches, listening progress synced per user, and a web app to listen
  in the browser. The phone's library shows the server's books next to its own, with a filter for
  where they are. See [Server](#server).

## Requirements and installing

Android 13 (API 33) or newer; the watch app needs Wear OS 4 or newer. The phone app
(`BookSound-<version>.apk`), the watch app (`BookSound-Watch-<version>.apk`) and the server are
attached to each [release](https://github.com/HuTao1Love/BookSound/releases). Install the watch
app once by hand (e.g. `adb install`); after that the phone keeps it updated.

## Project layout

| Module | Contents |
|---|---|
| `:core` | Pure Kotlin/JVM, no Android: MP4/ID3/MP3 parsing, M4B tag and chapter writer, metadata guessing, file naming and library layout, search/sort/series grouping, torrent validation, sync contracts. |
| `:api` | The server's HTTP API types (kotlinx-serialization), shared by the server, phone and watch; generates the web app's TypeScript types. |
| `:torrent` | The libtorrent session wrapper used by the phone app and the server. |
| `:server` | The optional server: Ktor, SQLite, ffmpeg, libtorrent4j. Serves the web app. |
| `web/` | The web app: React, Vite, TypeScript, MUI. Built by Gradle (`:web`), which downloads its own Node. |
| `:shared` | Android code used by both the phone and the watch: the audiobook player, the server client and sync backend, APK installation. |
| `:app` | The Android app: Room, DataStore, Storage Access Framework, import pipeline (Media3 Transformer), torrents (libtorrent4j), playback (Media3 ExoPlayer + MediaSessionService), Google Cast, Jetpack Compose UI. |
| `:wear` | The Wear OS app: player, tile, complication, books from the phone over the Data Layer or from the server over Wi-Fi, Compose for Wear OS UI. |

## Server

The server is optional: the app works without it exactly as before. With it:

- **One library** in the same layout and M4B format as on the phone (`Author/Series/NN - Title.m4b`).
  A phone's library folder can simply be copied into the server's `library/` folder: books keep their ids.
- **Torrents and uploads converted on the server**, with the phone's rules: only audiobook-shaped torrents,
  only their audio and covers downloaded, nothing seeded, the same checks before a book enters the library.
- **Phones and watches** download books from it; watches can get a smaller copy made with a *watch profile*
  (bitrate, mono, sample rate, cover size), either when asked or ahead of time.
- **Progress per user**: several accounts share the library, each with their own positions and settings,
  synced between their phone, watch and browser.
- **Web app** at the server's address: library, player with chapters, speed, sleep timer and the narrator's
  voice presets, uploads, torrents, and administration.
- **Book details from audiobook sites** (akniga.org, knigavuhe.org): the server searches them and tells for
  each result whether it is the same recording (title, author, and the narrator or the length agree), the
  same book in another recording, or doubtful; the web app's edit dialog fills the chosen details and cover.
- **Books from knigavuhe.org**: paste a book's page on the web app's *Add* page; the server downloads its chapters
  (plain mp3 files the site's player lists with their lengths), checks them like a torrent's and makes one M4B with
  the site's details, cover and a chapter per file.

### Configure authentik before upgrading

BookSound requires SSO. Stop the old service and back up the entire data directory first.
The server refuses old credentials immediately. Password hashes and legacy sessions are cleared
only when the first verified administrator signs in successfully.
For rollback, restore the backup with the previous server version.

1. Create a confidential OAuth2/OpenID provider and application in authentik. Use the per-provider issuer,
   a stable subject mode (e.g. hashed user ID), scopes `openid profile` and an exact redirect URI
   `https://books.example.com/api/auth/callback`. Restrict access to the intended users.
   Select an RSA signing certificate (RS256, at least 2048 bits). Configure **Back-channel logout**
   with the URL `https://books.example.com/api/auth/backchannel-logout`. The authentik server must be able
   to POST to this URL over HTTPS without another login prompt. Keep the two servers' clocks synchronized.
2. Get the administrator's exact `sub` from the provider's claim preview for that user.
   Verify it before startup. Do not substitute a username or email.
3. Put the following in a private file (mode 600), `deploy/booksound.env` for Compose or
   `/etc/booksound.env` for systemd. The issuer must match discovery including the trailing slash.

```ini
BOOKSOUND_PUBLIC_URL=https://books.example.com
BOOKSOUND_ISSUER=https://auth.example.com/application/o/booksound/
BOOKSOUND_CLIENT_ID=replace-with-client-id
BOOKSOUND_CLIENT_SECRET=replace-with-secret
BOOKSOUND_ADMIN_SUB=replace-with-verified-sub
BOOKSOUND_ADMIN_CONFIRMATION=<generate-a-unique-secret>
# BOOKSOUND_ADMIN_NAME=exact-existing-admin-name
```

Generate a separate one-time owner confirmation with `openssl rand -hex 32` (minimum 32 characters).
Enter it on the BookSound login page before continuing to authentik. Never enter the OAuth client secret
in the browser. The confirmation alone cannot sign anyone in. A failed identity check leaves the original
account intact. Correct the configuration and restart if necessary.

On first confirmed sign-in the sole existing admin keeps their ID, name, permissions and progress. If there are multiple
admins, set `BOOKSOUND_ADMIN_NAME` to select one. An empty database gets a new admin.
After binding, remove all `BOOKSOUND_ADMIN_*` bootstrap variables and restart. Changing them does not reassign the account.
To link another legacy account, use *Server → New user* with the existing name and verified subject.
Its role is preserved. New names create new users. Unknown subjects are denied.

After the owner has been linked on the website, enter the HTTPS server address on the phone and choose
*Sign in with SSO*. The browser opens authentik and returns to BookSound. Keep the existing HTTPS
callback in authentik. Only BookSound redirects to `com.zyagodin.booksound:/oauth2redirect`.
The phone exchanges a single-use code (60 seconds) using its local PKCE verifier. No web session is
created by the phone flow. If you cancel, start sign-in again on the phone.

A paired Wear OS watch gets its own device tokens from the signed-in phone through the Wear Data Layer.
If it was offline, choose *Sign in via the phone* on the watch when both devices are reachable. It can
then download books over Wi-Fi or LTE without the phone. Existing sessions remain valid. Update older
clients before signing in again, as manual pairing codes have been removed.
A valid signed logout notification from authentik ends all BookSound sessions for the affected user,
including paired devices. If the notification cannot be delivered or only an access policy changes,
use *Server → Users → Sign out all devices*. This revokes sessions without deleting the user's data.
It does not prevent a new login while access is still allowed in authentik. Existing token lifetimes
are unchanged (one-hour access, rotating 180-day refresh, 30-day browser session).

Before relying on this setup, sign in with a non-admin test user on the website and phone. Terminate that
user's session in authentik. Verify both the browser and the device require sign-in on their next
authenticated request and the administrator remains signed in.

### Run it

**Docker** (amd64 and arm64; torrents need amd64, libtorrent has no arm64 Linux build):

```sh
sudo mkdir -p /srv/booksound && sudo chown 1001:1001 /srv/booksound   # the container runs as uid 1001
docker run --env-file deploy/booksound.env -d --name booksound -p 8080:8080 -p 6881:6881 -p 6881:6881/udp \
  -v /srv/booksound:/data ghcr.io/hutao1love/booksound-server:latest
```

or [`deploy/docker-compose.yml`](deploy/docker-compose.yml).

**LXC container or any Debian/Ubuntu machine with systemd** (installs Java and ffmpeg, the latest release,
and a `booksound` service; run again to update):

```sh
# Set TAG to the published release tag you trust before running this.
curl -fsSL "https://raw.githubusercontent.com/HuTao1Love/BookSound/${TAG:?set TAG}/deploy/lxc/install.sh" -o install.sh && sh install.sh
```

The installer checks the latest server download against that release's `SHA256SUMS` before extracting it.
This checks integrity and still requires trust in the release publisher. Local archives and explicit
source builds are operator-supplied. The updater runs the installer bundled in the installed release.

Open the configured HTTPS address and sign in with authentik. After upgrading from `bs_session`,
sign in once more to set the new `__Host-bs_session` cookie.

Settings are environment variables (`/etc/booksound.env` for LXC):

| Variable | Default | |
|---|---|---|
| `BOOKSOUND_DATA` | `/data` (Docker), `/var/lib/booksound` (LXC) | Library, database, covers, watch copies, downloads. |
| `BOOKSOUND_PORT` | `8080` | Web app and API. |
| `BOOKSOUND_TRUSTED_PROXIES` | none | Addresses allowed to pass the client address and scheme in `X-Real-IP` and `X-Forwarded-*` (the router). |
| `BOOKSOUND_TORRENTS` | on | `off` disables torrents. |
| `BOOKSOUND_METADATA_SEARCH` | on | `off` stops looking book details up on audiobook sites and downloading books from knigavuhe.org (the server then fetches no outside pages). |
| `BOOKSOUND_FFMPEG` | `ffmpeg` | Path to ffmpeg. |
| `BOOKSOUND_UPDATER` | `systemd` (LXC), none | What installs updates from the admin page: `systemd` or `watchtower`. |
| `BOOKSOUND_WATCHTOWER_URL`, `_TOKEN` | none | Watchtower's HTTP API, for `BOOKSOUND_UPDATER=watchtower`. |

Bitrate, parallel conversions, torrent limits and watch profiles are set on the *Server* page.

### Updating

The *Server* page shows the latest release and installs it with *Install update*:

- **LXC**: `install.sh` adds `booksound-update.path`, a root unit that installs the latest release when the
  page asks (the server itself runs as a user that can't replace its program). Servers installed before it
  need `install.sh` run once more to get it.
- **Docker**: uncomment the `watchtower` service and the `BOOKSOUND_UPDATER`/`BOOKSOUND_WATCHTOWER_*` lines in
  [`deploy/docker-compose.yml`](deploy/docker-compose.yml) (same token on both sides). Without Watchtower
  the page shows the command instead: `docker compose pull && docker compose up -d`.

### Reaching it from the internet

Put a TLS-terminating reverse proxy in front of BookSound.

1. Proxy your domain, e.g. `books.example.com`, to the server's address and port `8080` over HTTP, and leave
   the proxy's own authorization **off** (the apps can't pass it).
2. Set `BOOKSOUND_TRUSTED_PROXIES` to the proxy's address, so the server sees the real client addresses
   (for its login limits) and that requests came over HTTPS. Have the proxy overwrite `X-Real-IP`
   with the actual client IP, or strip it and append that IP to `X-Forwarded-For`. Never pass through
   a client-supplied `X-Real-IP`. With an HTTPS public URL, trusted proxy requests get HSTS even
   when the router omits `X-Forwarded-Proto`.
3. In the app and the browser use `https://books.example.com`.

Without a proxy, open port 8080 only inside your network.

### Develop

```sh
./gradlew :server:run -Pport=8095     # data in server/run-data, web app built into the jar
cd web && npm run dev                 # optional: live-reloading web app on :5173, API proxied to :8080
./gradlew :api:generateTs             # after changing the API types
./gradlew :core:test :api:test :server:test
```
