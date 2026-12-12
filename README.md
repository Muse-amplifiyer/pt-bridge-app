# PT Bridge

An Android app that hosts **two Stremio addons** on a spare phone at home —
no cloud service. Both run at the same time from the one app, and both
search your Usenet indexers (NZBFinder, Usenet-Crawler, Althub for
mainstream titles, or any Newznab indexer you add) plus, optionally,
Easynews itself:

1. **PornTube Usenet (local)** — resolves PornTube items (`pt:` / `porndb:`
   IDs) to NZB streams. Install it alongside your PornTube addon; open a
   PornTube item and Usenet streams appear with the other sources.
2. **Usenet Search (local)** — standalone search, no other addon needed.
   Search any title in NuVio/VyseTV's search bar and you get **one item
   per source** (each indexer, plus Easynews if enabled); open it to see
   all of that source's releases (listed like episodes), tap a release
   and it plays.

Why a phone: NZBFinder blocks cloud/datacenter IPs, so a hosted addon
(Cloudflare Worker, VPS) can't reach it. Running on a spare phone at home,
requests to the indexers come from your home IP, which works. (Althub also
works from home and counts against its 2-IP limit — keep it to this phone —
but Althub has no adult category at all; see below.)

## Install / update

1. On the **spare phone**, download the APK from the
   [latest release](https://github.com/Muse-amplifiyer/pt-bridge-app/releases)
   and install it (allow "install unknown apps" for your browser if asked).
   Updates install over the top; your settings and token carry over.
2. Open **PT Bridge** and set up:
   - **Indexers** — NZBFinder, Usenet-Crawler and Althub are all listed
     on the main screen. Paste each one's API key in its row, switch on
     the ones you use, then **Save settings**. The status line under each
     indexer shows its last search outcome (results count, error, rate
     limited, not configured), so if an indexer is missing from NuVio
     results you can see why right in the app. **Althub has no adult
     category** (its categories are Console/Movies/Audio/PC/TV/Books —
     no `6000`/XXX), so leave Althub off for adult searches; its preset
     category is blank for mainstream titles. **Add custom indexer**
     adds any other Newznab indexer (name, API URL — usually ends `/api`
     — key, category; `6000` = XXX where the indexer has it). Edit
     changes name/URL.
   - **PornTube manifest URL** — the same PornTube addon URL you use in
     NuVio/VyseTV. Only the PornTube addon needs it; Usenet Search doesn't.
   - **NNTP providers** — your Usenet provider login(s), in fallback
     order (first = primary, use ↑ ↓ to reorder). Needed if you play in
     **NuVio** (it doesn't fall back to its own provider for addon
     streams, so the servers have to travel with the stream; the player
     tries them in order). Leave the list empty for **VyseTV**, which
     falls back to its own provider. **Add NNTP provider** offers
     Tweaknews and Easynews templates — replace `user:pass` with your
     login — or a custom entry. Tap **Edit** on a provider to test its
     login. See [NNTP server format](#nntp-server-format) below.
   - **Easynews search** (optional) — enter your Easynews username and
     password and switch on **Search Easynews too**. Easynews then
     appears as its own item in search results, with direct downloads
     (no NZB). This is separate from the NNTP provider list; the same
     account can be in both (search here, NZB fallback there).
     Credentials stay on this phone; playback auth travels in the
     stream's headers to your player, never in the download URL.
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
   - **Search**: type any title in the search bar → one item per source
     (e.g. "NZBFinder: HouseHumpers", "Easynews: HouseHumpers") → open
     it → releases listed like episodes → tap one to play.
   - **PornTube**: open a PornTube item → Usenet streams from every enabled
     indexer appear, named by indexer.

Tip: give the spare phone a **DHCP reservation** in your router settings so
its IP address never changes; otherwise the manifest URLs break when the IP
changes. The random token in the URLs keeps other devices on your Wi-Fi
from using the addons — don't share the URLs.

## Relevance filtering

Indexers partial-match aggressively: search one scene and you get other
scenes that share a studio or a common word. So results are filtered by
term overlap before you see them — no results beats wrong-title results,
without demanding exact title equality (release names never match exactly):

- Query and release title are split into terms; quality/format words
  (`1080p`, `HEVC`, `XXX`, …) are ignored, numbers kept.
- A term matches if it appears in the title, including concatenated
  performer names both ways (`lulu chu` matches `LuluChu…`, `luluchu`
  matches `Lulu.Chu…`).
- 1-term search: the term must match. 2 terms: both must match.
  3+ terms: at least 70% must match.
- Survivors are ordered best match first. A source whose results all
  get filtered out doesn't appear in search at all.

This applies to search results, Easynews results, and PornTube-item
streams (against the cleaned scene title). The debug URL shows
`rawCount` vs `filteredCount` and sample dropped titles per source, and
each indexer's status line in the app shows e.g. "12 relevant of 40".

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
  given (the TLS certificate is checked against it). Presets:
  Tweaknews `news.tweaknews.eu`, Easynews `news.easynews.com`.
- **Login**: your provider username/password. Email-style usernames and
  special characters (`@`, `:`, `/`, `#`…) in the password are handled —
  the app encodes them correctly when saving.
- **Connections** (`/5`): how many simultaneous connections the player
  may open on that provider. Don't exceed your plan's limit — asking
  for more than the plan allows also looks like exhaustion. The app
  caps it at 20. Missing pieces are filled in (scheme, port, `/5`
  default) and reported when you save.
- **Multiple providers**: streams carry all enabled providers in list
  order; the player uses the first that can serve the release and
  falls back to the next. A provider still holding the template login
  `user:pass` is left out until you enter real credentials.
- **Test this provider** (in each provider's Edit dialog): connects to
  the server from the spare phone, logs in, and reports the exact stage
  that fails (DNS, connection, TLS, login) — or confirms the login
  works. The password is never shown or logged.

## Troubleshooting

- Each indexer's **status line** in the app shows its last outcome:
  results count, `error: …`, `rate limited`, or `not configured — no
  key`. Check there first when a source is missing from NuVio results.
- The app shows a **debug URL** like
  `http://192.168.1.50:8977/<token>/search/debug/search?q=HouseHumpers`.
  Open it in a browser: per indexer, `capsStatus: 200` plus
  `rawCount` (everything returned, up to `searchLimit: 100`) and
  `relevantCount`/`count` (what survived relevance filtering) means
  that indexer is reachable from home and the key works. `titles`
  lists only the first 10 relevant titles (`titlesShown` says how
  many are listed — it is not the total), and `droppedTitles` samples
  what filtering removed. If a categorized search returns 0, debug
  automatically probes once without the category and reports
  `countNoCat` + `titlesNoCat`: results there mean the category may
  not exist on that indexer or has no matches; 0 both ways points at
  the key / indexer IP limits.
  `/<token>/debug/movie/pt:prt:1164858.json` shows the full PornTube-item
  resolution per indexer (counts and statuses only, no secrets).
- **Recent requests** in the app logs every addon request.
- No search item for a source means it returned nothing relevant (or
  errored / rate-limited) for that title — check its status line. A 429
  puts that indexer in a 10-minute cooldown; the others keep working.
- **Althub shows 0 results**: Althub has no adult category — its caps
  list Console/Movies/Audio/PC/TV/Books, no `6000`/XXX — so searching
  it with category `6000` always returns 0. That is not your key and
  not IP slots. Leave Althub off for adult searches; with its category
  blank it only helps for mainstream titles. (Separately, Althub does
  limit each key to 2 IP addresses, so keep the key to this phone; if
  even blank-category searches return 0, check the key and IP slots.)
- Streams listed but won't play in NuVio: add an **NNTP provider** in
  the app (see above), test it, then Save.
- **"NNTP provider exhausted"** when tapping a stream in NuVio: the
  player couldn't open a working connection with any server it was
  given. In order:
  1. In PT Bridge, Edit the provider and tap **Test this provider**. It
     checks the exact saved string against the real server and names
     the failing stage.
  2. Format: `nntps://user:pass@news.example.com:563/5` — SSL is
     `nntps` + port 563, plain is `nntp` + port 119. The app repairs a
     mismatched pairing on save and says so.
  3. Credentials: username/password exactly as on your provider account
     (the test's "login rejected" message shows the server's reply).
  4. Connections vs plan: the `/5` at the end must not exceed your
     plan's connection limit; lower it (e.g. `/3`) if in doubt, and
     close other Usenet apps using the same account.
  5. Hostname: exactly the `news.…` address from your provider.
  If the test passes but NuVio still errors, the string and account are
  proven good from the spare phone — check NuVio is on the same Wi-Fi
  and retry the stream (a fresh tap re-requests it).
- Easynews item missing from search: check its status line in the app —
  login rejected means the username/password; 0 relevant means nothing
  matched the title closely enough.
- If NuVio/VyseTV can't reach the addons: same Wi-Fi? Server running? IP
  changed (DHCP reservation)? Token regenerated (re-paste both URLs)?

## How it works

- Foreground service + wake/Wi-Fi locks keep the server alive; it restarts
  on boot if left running (toggle in the app).
- PornTube addon: PornTube meta → cleaned search queries (+ studio
  fallback) → every enabled indexer searched in parallel → relevance
  floor against the scene title → rank by title match → download top
  NZBs, parse out `fileIdx` (largest video file) → Stremio NZB streams,
  named per indexer, carrying all enabled NNTP providers as fallbacks.
- Usenet Search addon: search catalog queries every enabled indexer
  (and Easynews, if enabled) with your typed title; each source with
  relevant results becomes one series item whose episodes are its
  releases; tapping an indexer release fetches that exact NZB (`t=get`),
  resolves `fileIdx`, and returns the stream; tapping an Easynews
  release returns its direct HTTPS download with auth headers.
- Search results cached 1h per source+query, NZB file resolution cached
  24h. Poster art for the per-source items is generated in the app.
- Indexer keys, provider logins, Easynews credentials and your PornTube
  URL are stored only in the app's private storage on the spare phone.
  Keys are sent only to their own indexer. Nothing is logged with secrets.
- Pure Kotlin, platform APIs only, no third-party dependencies.
  minSdk 26, targetSdk 34. One universal APK (no native libraries).

## Signing

`keystore/ptbridge.p12` is committed on purpose so every build has the
same signature and updates install over the top. Password/alias:
`ptbridge`. It protects nothing sensitive — don't reuse it for anything else.
