# PT Bridge

An Android app that hosts **two Stremio addons** on a spare phone at home —
no cloud service. Both run at the same time from the one app, and both
search your Usenet indexers (NZBFinder, Usenet-Crawler, Althub, or any
Newznab indexer you add):

1. **PornTube Usenet (local)** — resolves PornTube items (`pt:` / `porndb:`
   IDs) to NZB streams. Install it alongside your PornTube addon; open a
   PornTube item and Usenet streams appear with the other sources.
2. **Usenet Search (local)** — standalone search, no other addon needed.
   Search any title in NuVio/VyseTV's search bar and you get **one item
   per indexer**; open it to see all of that indexer's releases (listed
   like episodes), tap a release and it plays.

Why a phone: NZBFinder blocks cloud/datacenter IPs, so a hosted addon
(Cloudflare Worker, VPS) can't reach it. Running on a spare phone at home,
requests to the indexers come from your home IP, which works. (Althub also
works from home, but counts against its 2-IP limit — keep it to this phone.)

## Install / update

1. On the **spare phone**, download the APK from the
   [latest release](https://github.com/Muse-amplifiyer/pt-bridge-app/releases)
   and install it (allow "install unknown apps" for your browser if asked).
   Updates install over the top; your settings and token carry over.
2. Open **PT Bridge** and set up:
   - **Indexers** — tap Edit on NZBFinder (or Usenet-Crawler / Althub),
     paste that indexer's API key, switch it on, Save. **Add indexer**
     adds the other presets or a custom Newznab indexer (name, API URL —
     usually ends `/api` — key, category; `6000` = XXX). Both addons
     search every enabled indexer; results are grouped/named per indexer.
   - **PornTube manifest URL** — the same PornTube addon URL you use in
     NuVio/VyseTV. Only the PornTube addon needs it; Usenet Search doesn't.
   - **NNTP server** — needed if you play in **NuVio** (it doesn't fall
     back to its own Usenet provider for addon streams, so the server has
     to travel with the stream). Leave empty for **VyseTV**, which falls
     back to its own provider. See [NNTP server format](#nntp-server-format)
     below, and tap **Test NNTP** after entering it.
   - Port can stay `8977`.
3. Tap **Save settings**, then **Start server**. Allow notifications if asked.
4. Tap **Allow unrestricted battery use** and approve it, so Android
   doesn't put the server to sleep.
5. Keep the spare phone **plugged in** and on your home Wi-Fi.
6. In **NuVio and/or VyseTV** (main phone / Fire TV, same Wi-Fi), install
   **both** manifest URLs shown in PT Bridge:
   - `http://192.168.1.50:8977/<token>/manifest.json` (PornTube Usenet)
   - `http://192.168.1.50:8977/<token>/search/manifest.json` (Usenet Search)

   NuVio: Settings → Addons → Add. VyseTV: Settings → Addons → Add an addon.
7. Use it:
   - **Search**: type any title in the search bar → one item per indexer
     (e.g. "NZBFinder: HouseHumpers") → open it → releases listed like
     episodes → tap one to play.
   - **PornTube**: open a PornTube item → Usenet streams from every enabled
     indexer appear, named by indexer.

Tip: give the spare phone a **DHCP reservation** in your router settings so
its IP address never changes; otherwise the manifest URLs break when the IP
changes. The random token in the URLs keeps other devices on your Wi-Fi
from using the addons — don't share the URLs.

## NNTP server format

```
nntps://user:pass@news.example.com:563/5
└─┬─┘  └──┬──┘ └───────┬────────┘ └┬┘ └┬┘
scheme  login       hostname     port connections
```

- **Scheme/port**: `nntps://` is SSL, port **563**. `nntp://` is plain,
  port **119**. They must match — `nntp://…:563` or `nntps://…:119` is
  the classic typo, and the player reports it as "NNTP provider
  exhausted". The app fixes that pairing automatically and tells you.
- **Hostname**: the `news.…` address your provider gave you, exactly as
  given (the TLS certificate is checked against it).
- **Login**: your provider username/password. Email-style usernames and
  special characters (`@`, `:`, `/`, `#`…) in the password are handled —
  the app encodes them correctly when saving.
- **Connections** (`/5`): how many simultaneous connections the player
  may open. Don't exceed your plan's limit — asking for more than the
  plan allows also looks like exhaustion. The app caps it at 20.
  Missing pieces are filled in (scheme, port, `/5` default) and reported
  under the field when you save.
- **Test NNTP** button: connects to the server from the spare phone,
  logs in, and reports the exact stage that fails (DNS, connection,
  TLS, login) — or confirms the login works. Use it before blaming the
  player: if the test passes, the saved string is good and NuVio should
  be able to use it; if it fails, the message says what to fix. The
  password is never shown or logged.

## Troubleshooting

- The app shows a **debug URL** like
  `http://192.168.1.50:8977/<token>/search/debug/search?q=HouseHumpers`.
  Open it in a browser: per indexer, `capsStatus: 200` plus search results
  means that indexer is reachable from home and the key works.
  `/<token>/debug/movie/pt:prt:1164858.json` shows the full PornTube-item
  resolution per indexer (counts and statuses only, no secrets).
- **Recent requests** in the app logs every addon request.
- No search item for an indexer means it returned nothing (or errored /
  rate-limited) for that title — check the debug URL. A 429 puts that
  indexer in a 10-minute cooldown; the others keep working.
- Streams listed but won't play in NuVio: fill in the **NNTP server** in
  the app (see above), tap **Test NNTP**, then Save.
- **"NNTP provider exhausted"** when tapping a stream in NuVio: the
  player couldn't open a working connection with the server string it
  was given. In order:
  1. In PT Bridge, tap **Test NNTP**. It checks the exact saved string
     against the real server and names the failing stage.
  2. Format: `nntps://user:pass@news.example.com:563/5` — SSL is
     `nntps` + port 563, plain is `nntp` + port 119. The app repairs a
     mismatched pairing on save and says so under the field.
  3. Credentials: username/password exactly as on your provider account
     (the test's "login rejected" message shows the server's reply).
  4. Connections vs plan: the `/5` at the end must not exceed your
     plan's connection limit; lower it (e.g. `/3`) if in doubt, and
     close other Usenet apps using the same account.
  5. Hostname: exactly the `news.…` address from your provider.
  If the test passes but NuVio still errors, the string and account are
  proven good from the spare phone — check NuVio is on the same Wi-Fi
  and retry the stream (a fresh tap re-requests it).
- If NuVio/VyseTV can't reach the addons: same Wi-Fi? Server running? IP
  changed (DHCP reservation)? Token regenerated (re-paste both URLs)?

## How it works

- Foreground service + wake/Wi-Fi locks keep the server alive; it restarts
  on boot if left running (toggle in the app).
- PornTube addon: PornTube meta → cleaned search queries (+ studio
  fallback) → every enabled indexer searched in parallel → rank by title
  match → download top NZBs, parse out `fileIdx` (largest video file) →
  Stremio NZB streams, named per indexer.
- Usenet Search addon: search catalog queries every enabled indexer with
  your typed title; each indexer with results becomes one series item
  whose episodes are its releases; tapping a release fetches that exact
  NZB (`t=get`), resolves `fileIdx`, and returns the stream.
- Search results cached 1h per indexer+query, NZB file resolution cached
  24h. Poster art for the per-indexer items is generated in the app.
- Indexer keys and your PornTube URL are stored only in the app's private
  storage on the spare phone. Keys are sent only to their own indexer.
  Nothing is logged with secrets.
- Pure Kotlin, platform APIs only, no third-party dependencies.
  minSdk 26, targetSdk 34. One universal APK (no native libraries).

## Signing

`keystore/ptbridge.p12` is committed on purpose so every build has the
same signature and updates install over the top. Password/alias:
`ptbridge`. It protects nothing sensitive — don't reuse it for anything else.
