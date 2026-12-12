# PT Bridge

An Android app that hosts a Stremio addon on a spare phone at home — no
cloud service. It resolves PornTube items (`pt:` / `porndb:` IDs) to Usenet
NZB streams by searching NZBFinder, and serves them to VyseTV (or any
Stremio-addon client) over your home Wi-Fi.

Why a phone: NZBFinder blocks cloud/datacenter IPs, so a hosted addon
(Cloudflare Worker, VPS) can't reach it. Running on a spare phone at home,
requests to NZBFinder come from your home IP, which works.

## Install

1. On the **spare phone**, download the APK from the
   [latest release](https://github.com/Muse-amplifiyer/pt-bridge-app/releases)
   and install it (allow "install unknown apps" for your browser if asked).
2. Open **PT Bridge** and enter:
   - **NZBFinder API key** — your key from nzbfinder.ws.
   - **PornTube manifest URL** — the same PornTube addon URL you use in
     VyseTV/NuVio (the full `https://ptube.ers.pw/…/manifest.json` link).
   - **NNTP server** — leave empty. VyseTV falls back to its own
     configured Usenet provider.
   - Port can stay `8977`.
3. Tap **Save settings**, then **Start server**. Allow notifications if asked.
4. Tap **Allow unrestricted battery use** and approve it, so Android
   doesn't put the server to sleep.
5. Keep the spare phone **plugged in** and on your home Wi-Fi.
6. In **VyseTV** (main phone / Fire TV, same Wi-Fi):
   Settings → Addons → Add an addon → paste the **manifest URL** shown in
   PT Bridge, e.g. `http://192.168.1.50:8977/<token>/manifest.json`.
7. Open a PornTube item in VyseTV — Usenet streams from NZBFinder should
   appear alongside the other sources.

Tip: give the spare phone a **DHCP reservation** in your router settings so
its IP address never changes; otherwise the manifest URL in VyseTV breaks
when the IP changes. The random token in the URL keeps other devices on
your Wi-Fi from using the addon — don't share the URL.

## Troubleshooting

- The app shows a **debug URL** like
  `http://192.168.1.50:8977/<token>/debug/search?q=HouseHumpers`.
  Open it in a browser: `capsStatus: 200` plus search results means
  NZBFinder is reachable from home and the key works.
  `/debug/movie/pt:prt:1164858.json` shows the full resolution for one item
  (counts and statuses only, no secrets).
- **Recent requests** in the app logs every addon request and how many
  streams it returned.
- No streams for an item usually means the scene isn't on NZBFinder under
  those words — try another/older item.
- If VyseTV can't reach the addon: same Wi-Fi? Server running? IP changed
  (DHCP reservation)? Token regenerated (re-paste the URL)?

## How it works

- Foreground service + wake/Wi-Fi locks keep the server alive; it restarts
  on boot if left running (toggle in the app).
- Stream logic is a port of the earlier Cloudflare Worker bridge:
  PornTube meta → cleaned search queries (+ studio fallback) → NZBFinder
  Newznab search (`cat=6000`) → rank by title match → download top NZBs,
  parse out `fileIdx` (largest video file) → Stremio NZB streams.
  Search results cached 1h, NZB file resolution cached 24h.
- Your NZBFinder key and PornTube URL are stored only in the app's private
  storage on the spare phone. The key is sent only to nzbfinder.ws.
  Nothing is logged with secrets.
- Pure Kotlin, platform APIs only, no third-party dependencies.
  minSdk 26, targetSdk 34. One universal APK (no native libraries).

## Signing

`keystore/ptbridge.p12` is committed on purpose so every build has the
same signature and updates install over the top. Password/alias:
`ptbridge`. It protects nothing sensitive — don't reuse it for anything else.
