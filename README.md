# PT Bridge

An Android app that hosts **two Stremio addons** on a spare phone at home —
no cloud service. Both run at the same time from the one app, and both
search your Usenet indexers (NZBFinder, Usenet-Crawler, Althub,
DrunkenSlug, or any
Newznab indexer you add) plus, optionally, Easynews itself:

1. **PT Bridge (local)** — provides Usenet streams for items from your
   source addons. Install it alongside them; open an item and Usenet
   streams (searched by that item's title) appear with the other
   sources. Two source addons are supported.
2. **Usenet Search (local)** — standalone search, no other addon needed.
   Search any title in NuVio/VyseTV's search bar and each source (each
   indexer, plus Easynews if enabled) answers as its own catalog row;
   every release is its own item, with a preview screenshot when the
   source provides one. Open a row to browse that source as a grid;
   tap a release and it plays. Each indexer also gets a **Browse
   catalog** (`<indexer> Browse`) in Discover/Home: pick a category
   from the genre dropdown — the indexer's own category tree, exactly
   as named there — and scroll that category's latest releases as a
   grid, tap to play.

Why a phone: NZBFinder blocks cloud/datacenter IPs, so a hosted addon
(Cloudflare Worker, VPS) can't reach it. Running on a spare phone at home,
requests to the indexers come from your home IP, which works. (Althub also
works from home and counts against its 2-IP limit — keep it to this phone —
but category `6000` is not available on Althub; see below.)

## Install / update

1. On the **spare phone**, download the APK from the
   [latest release](https://github.com/Muse-amplifiyer/pt-bridge-app/releases)
   and install it (allow "install unknown apps" for your browser if asked).
   Updates install over the top; your settings and token carry over.
2. Open **PT Bridge** and set up:
   - **Indexers** — NZBFinder, Usenet-Crawler, Althub and DrunkenSlug
     are all listed
     on the main screen. Paste each one's API key in its row, then set
     it up **per addon**: the **Search addon** sub-row (switch +
     category; default category blank = all categories), the
     **PT Bridge** sub-row (switch + category; default `6000`), and
     the **Browse catalog** switch (on by default once a key is set;
     the indexer's category tree is loaded from its `t=caps` and
     cached for a day, with the standard category tree as fallback
     until caps answers), and the **Grab NZBs** switch (whether
     streams may grab from that indexer; on by default, except
     DrunkenSlug, which starts browse/search-only for its free
     tier). Then **Save settings**. Each sub-row has
     its own status line showing that addon's last outcome, so a zero
     in one addon never masks the other. Changing the Browse switch
     changes the Usenet Search manifest — restart the client or
     remove and re-add that addon once. Updating from an older
     version keeps your keys and URLs; both switches start from your
     old single switch, Search category starts blank, PT Bridge
     category starts at `6000`, Browse starts on, Grab starts on
     (DrunkenSlug starts browse-only). When a tapped search/browse
     release's own indexer has Grab off — or as extra options
     alongside it — the same release is resolved on your other
     grab-enabled indexers by exact title and those streams are
     offered, labelled by indexer. Browse DrunkenSlug, play via
     NZBFinder.
     **Category `6000` is not available on Althub** (its categories
     are Console/Movies/Audio/PC/TV/Books), so its PT Bridge searches
     return zero — leave Althub's PT Bridge switch off; Search with
     blank category covers other titles.
     **Add custom indexer** adds any other Newznab indexer (name, API
     URL — usually ends `/api` — key, and the same per-addon
     switches/categories). Edit changes name/URL and per-addon setup.
   - **Source addon manifest URL** — the same source addon URL you use
     in NuVio/VyseTV. Only the Bridge addon needs it; Usenet Search
     doesn't.
   - **Second source addon manifest URL** (optional) — a second source
     addon's manifest URL. If that addon is split into numbered parts
     (`…/p/1/`, `…/p/2/`, …), paste just one part's URL: the Bridge
     probes the sibling parts itself, reads what each manifest
     declares (item types/prefixes), and unions them into its own
     manifest, so items from every part route here. It then provides
     Usenet streams for those items, searched by each item's title.
     The app shows how many parts were found after saving. The URL
     may carry that addon's configuration; it is stored only on this
     phone and never logged (debug shows counts only). **After
     adding/changing this URL, restart the client or remove and
     re-add the Bridge addon in NuVio/VyseTV once** so the client
     refreshes the manifest and picks up the item families it now
     answers for.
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
     password and switch on **Search Easynews too**. Easynews releases
     then get their own Easynews catalog, with direct downloads (no NZB). This is separate from the NNTP provider list; the same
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
   - `http://192.168.1.50:8977/<token>/manifest.json` (Bridge)
   - `http://192.168.1.50:8977/<token>/search/manifest.json` (Usenet Search)

   NuVio: Settings → Addons → Add. VyseTV: Settings → Addons → Add an addon.

   **Same device:** if the client app runs on the same phone as
   PT Bridge, use the "Same device" loopback URLs shown in the app
   instead (`http://127.0.0.1:8977/<token>/manifest.json` and
   `…/search/manifest.json`) — no Wi-Fi address needed. A TV or
   another phone still uses the LAN address above.
7. Use it:
   - **Search**: type any title in the search bar → one row per
     source (source, size and date on each item, preview screenshot
     when the source provides one — Easynews items carry one) →
     tap a release to play. For the **poster grid** (mobile search
     rows have none): search first, then clear the query and open
     the catalog in Discover (inside the Search tab, catalog
     dropdown), or use its Home row's **View All** — the grid shows
     that source's last search results, served from cache without
     re-searching. The catalogs also appear as Home rows; hide or
     reorder them in the client's settings if unwanted. The catalog
     list follows your Search/Browse switches, so **after updating
     the app — or changing which sources are enabled — restart the
     client or remove and re-add the Usenet Search addon once** so
     the client refreshes its manifest (catalogs and item IDs).
   - **Browse**: open an indexer's **Browse catalog** in Discover
     (catalog dropdown) or from its Home row, pick a category or
     subcategory from the **genre dropdown** (the indexer's own
     category names; the `6000` section is the default where the
     indexer has one), and scroll the grid — it pages through that
     category's latest releases, newest first, tap to play. Pages
     cache for 15 minutes; browsing respects the same rate-limit
     cooldown as search. If that indexer's **Grab NZBs** switch is
     off (DrunkenSlug free tier), tapping a release resolves the
     same title on your grab-enabled indexers and plays from
     there.
   - **Bridge**: open an item from either source addon → Usenet
     streams from every enabled indexer appear, named by indexer,
     alongside that addon's own streams.

Tip: give the spare phone a **DHCP reservation** in your router settings so
its IP address never changes; otherwise the manifest URLs break when the IP
changes. The random token in the URLs keeps other devices on your Wi-Fi
from using the addons — don't share the URLs.

## Export / import settings

**Export settings** saves the complete setup to a JSON file you choose
through Android's file picker: every indexer (including API keys and
per-addon switches/categories), NNTP providers in fallback order
(including logins), Easynews search credentials, both source addon
URLs, token, port, and start-on-boot. **Import settings** reads such a
file, shows a counts-only summary, and replaces the current settings
only after you confirm. If the server is running it restarts with the
imported settings, and second-source part discovery runs again. A
malformed file changes nothing.

**Keep the export file private: it contains all keys and passwords.**
Set an export passphrase to encrypt it (AES-256-GCM with a
PBKDF2-HMAC-SHA256 derived key); leave the passphrase blank only for a
plain file you will store somewhere private. Importing an encrypted
file asks for its passphrase. Because the token is included, the same
manifest URLs keep working after moving to another phone (the IP
address part may differ).

## Relevance filtering

Indexers partial-match aggressively: search one scene and you get other
scenes that share a studio or a common word. So results are filtered by
term overlap before you see them — no results beats wrong-title results,
without demanding exact title equality (release names never match exactly):

- Query and release title are split into terms; quality/format words
  (`1080p`, `HEVC`, …) and function words (`the`, `with`,
  `my`, …) are ignored, numbers kept. Terms are Unicode-aware, so
  titles in any script (including CJK, which is chunked into short
  pieces for matching) search and filter properly instead of
  producing no query at all.
- A term matches if it appears in the title, including concatenated
  performer names both ways (`lulu chu` matches `LuluChu…`, `luluchu`
  matches `Lulu.Chu…`). If every Bridge query variant returns
  nothing at all, a broader second round (concatenated names, first
  token alone) is tried before giving up; debug marks those queries
  `round2:`.
- 1-term search: the term must match. 2 terms: both must match.
  3+ terms: at least 70% must match.
- One exception, for longer searches only: if a 3+ term search would
  otherwise return nothing from a source, the closest titles matching
  at least half the terms are shown instead (best first, max 20; the
  status line says "closest matches … relaxed filter"). 1–2 term
  searches never relax.
- Survivors are ordered best match first; in the release list,
  titles that explicitly name a video container (`MP4`/`MKV`/`WMV`/
  `AVI`) come before those that don't, since they're likelier to
  stream directly. A source with no relevant results doesn't appear.

This applies to search results, Easynews results, and Bridge streams
(against the cleaned item title). The debug URL shows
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

- Each indexer's **status lines** in the app (one per addon) show its
  last outcome: results count, `error: …`, `rate limited`,
  `timed out …`, or `not configured — no key`. Check there first when
  a source is missing from NuVio results. The Start/Stop button and
  running status are pinned at the top of the app, always reachable.
- **Search results empty**: sources answer under a shared ~7-second
  deadline so one slow source can't blank the whole catalog in NuVio;
  a source that misses it is omitted that once (its status line says
  `timed out`). Empty results are only cached 2 minutes, so retrying
  a search re-asks the indexer.
- **"Part of this release is damaged" / "packed in a way that
  doesn't allow streaming"** in NuVio: that release is RAR/ZIP-packed
  with no direct video file. The app now classifies every NZB:
  Bridge streams hide packed releases when a streamable one
  exists, and any packed stream that is shown is labelled
  `📦 packed — may not stream`. In Usenet Search, tapping a packed
  release still returns it with that label — pick a release whose
  title names a container (`MP4`/`MKV`/…) instead.
- The app shows a **debug search URL** (with a **Copy debug search
  URL** button) like
  `http://192.168.1.50:8977/<token>/debug/search?q=example`
  (loopback address when the phone has no Wi-Fi IP).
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
  the key / indexer IP limits. Debug also reports both per-addon
  configs (`searchEnabled`/`searchCategory`/`bridgeEnabled`/
  `bridgeCategory`; the search it runs tests the Search config),
  per-source `latencyMs`, and `lastCatalogDeadlineCutOff`.
  `imageCount`/`relevantImageCount` per source say how many results
  carried a preview screenshot (counts only, never image URLs).
  Poster diagnostics in the same output: per indexer, `attrNames`
  histograms the extended-attribute names the indexer actually
  returns (names + counts, never values); a `census` section
  fetches the NZB file lists of the top NZBFinder results (file
  lists only, paced and cached) and counts loose image files
  inside them; for Easynews, `thumbUrlShape` shows the masked
  structure of its thumbnail base (scheme, masked host, segment
  lengths — never the address) plus per-variant attempt statuses
  (`imgVariantAttempts`). Easynews preview addresses are tried in
  several constructions (reference form first); the working one is
  remembered, and debug names it by index only (`imgVariant`). For
  Easynews it reports HTTP status, `rawCount` vs `parsedCount`,
  `resultsTotal`, the first item's field names (`itemKeys`, names
  only), and a redacted `shapeHint` when a 200 response
  parses to zero items.
  `/<token>/debug/movie/<item-id>.json` (or `/debug/Porn/<item-id>.json`
  for second-source items) shows the full item resolution per indexer,
  including which source it routed to and whether each source URL is
  configured (booleans only — counts and statuses, no secrets, no URLs).
  Item ids can be huge, so you don't have to type one: the app shows a
  **Last stream debug** summary (PT Bridge addon only — for Usenet
  Search use the debug search URL above) (routed source, where the title came
  from, the queries searched, per-indexer counts, and the reason when
  zero streams came back) with a **Copy last stream debug** button, and
  `/<token>/debug/last.json` serves the same diagnostics for the most
  recent item request. Some second-source item ids embed the title
  directly; the Bridge decodes and searches that without needing a
  title lookup from the source addon (`titleSource: "embedded"` in
  debug, versus `"meta"` when it asked the source addon).
- **Recent requests** in the app logs every addon request. Long item
  ids are truncated so lines stay readable, zero-stream lines carry
  the reason (e.g. `-> 0 streams (no indexer hits)`), search lines
  name the catalog (`search catalog usenet-nzbfinder q=…`), and
  poster/screenshot fetches are logged (`poster -> 200`,
  `img -> 200 (proxied screenshot)`) — first fetch per search, then
  every 25th, so the log doesn't flood. If a search shows no
  posters and no `poster`/`img` lines appear after it, the client
  isn't fetching the images at all. The log text is selectable, and
  **Copy log** copies the whole log.
- No releases from a source means it returned nothing relevant (or
  errored / rate-limited) for that title — check its status line. A 429
  puts that indexer in a 10-minute cooldown; the others keep working.
- **Althub shows 0 results**: category `6000` is not available on
  Althub — its caps list Console/Movies/Audio/PC/TV/Books — so
  searching it with category `6000` always returns 0. That is not
  your key and not IP slots. Leave Althub's PT Bridge switch off;
  with its category blank it helps for other titles. (Separately,
  Althub does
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
- Easynews releases missing from search: check its status line in the app —
  it now shows the actual failure (login rejected, HTTP error,
  timeout, unparseable response) instead of silently omitting
  Easynews. The debug URL gives Easynews a longer 20-second budget
  and warms the cache, so open it once if catalog searches keep
  timing Easynews out.
- If NuVio/VyseTV can't reach the addons: same Wi-Fi? Server running? IP
  changed (DHCP reservation)? Token regenerated (re-paste both URLs)?

## How it works

- Foreground service + wake/Wi-Fi locks keep the server alive; it restarts
  on boot if left running (toggle in the app).
- Bridge addon: item ID routed by type to its source addon (movie →
  first source, the second source's type → second source; shared ID
  prefixes fall back to the other source) → source meta title
  (cached 24h; for pack/series items, the requested video's own
  title from the meta videos list — exact ID, then season/episode
  numbers, retrying parent IDs — prefixed with the pack's studio
  token, never the pack name alone) → cleaned search queries
  (+ studio fallback) → every
  PT Bridge-enabled indexer searched in parallel (its PT Bridge
  category, default `6000`) → relevance floor against the item title
  → rank by title match → download top NZBs and
  classify them (direct video file → `fileIdx`, samples skipped,
  obfuscated dominant file recognised; archive-only = packed) →
  streamable streams preferred, packed hidden or labelled → Stremio
  NZB streams, named per indexer, carrying all enabled NNTP providers
  as fallbacks.
- Usenet Search addon: the manifest declares one search catalog per
  Search-enabled source (each indexer, plus Easynews if enabled)
  and one browse catalog per Browse-enabled indexer, built from
  your current settings; a search catalog query searches only
  that source (its Search category, default all categories) with
  your typed title and returns its relevant releases as movie items
  in relevance order, capped at 50. (The old merged catalog id is
  still answered for clients holding a stale manifest.) A browse
  catalog declares the indexer's category tree (from `t=caps`,
  cached 24h and persisted; standard tree until caps answers) as
  genre options with no search extra, so Discover/Home list it;
  a browse request fetches that category's latest releases
  (`t=search` with `cat`/`offset`, no query term, 100 per page,
  pages cached 15 minutes, requests paced, shared rate-limit
  cooldown) as the same release items search returns. Each
  item's poster is the source's preview screenshot
  when it provides one, fetched through the app's image proxy
  (`/{token}/img/{id}`) so upstream URLs — which can embed keys or
  need account auth — never reach the client; images cache in memory
  and on disk (bounded). Where a source's preview address has
  several plausible constructions, the proxy tries them in order
  and remembers the one that works (debug shows the variant, never
  the address). Releases without a screenshot get generated
  per-source art. Tapping an indexer release fetches that exact NZB
  (`t=get`), resolves `fileIdx`, and returns the stream; tapping an
  Easynews release returns its direct HTTPS download with auth
  headers.
- Search results cached 1h per source+category+query (empty results
  only 2 minutes), NZB classification cached 24h. Search catalog
  answers under a shared ~7s deadline.
- Indexer keys, provider logins, Easynews credentials and your source
  addon URLs are stored only in the app's private storage on the
  spare phone.
  Keys are sent only to their own indexer. Nothing is logged with secrets.
- Pure Kotlin, platform APIs only, no third-party dependencies.
  minSdk 26, targetSdk 34. One universal APK (no native libraries).

## Signing

`keystore/ptbridge.p12` is committed on purpose so every build has the
same signature and updates install over the top. Password/alias:
`ptbridge`. It protects nothing sensitive — don't reuse it for anything else.
