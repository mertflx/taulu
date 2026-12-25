<p align="right"><b>English</b> · <a href="android-backend.tr.md">Türkçe</a></p>

# Backend inside the Mi Box (no PC needed)

Goal: everything runs in the `app.taulu.tv` app on the Mi Box. A PC is used only for development and installation.
`server/` (Node) is now only an interface development tool (mock), not the product.

```
WebView ──http://127.0.0.1:8787──► HttpServer (NanoHTTPD, 0.0.0.0:8787, inside TauluService)
                                      ├─ assets/ui/*  (the repo's ui/ folder is copied into the APK at build time)
                                      ├─ core endpoints (CoreRoutes)
                                      ├─ Apple Home push endpoints (HomeRoutes)  ◄── HomePod (home hub) automations
                                      └─ SpotifySource (Route)
Hub (core/Hub.java) ◄── WeatherSource (Open-Meteo), SpotifySource, AirplayWatcher
```

- `TauluService`: foreground service (Android 9: `FOREGROUND_SERVICE` permission + notification). Hosts the Hub, the HttpServer and the sources.
  `MainActivity` and `BootReceiver` start the service. The server keeps running when the activity closes.
- State format: [music-contract.md](music-contract.md) + the extra fields below. The interface code (ui/) stays the same and talks to the same origin.
- Threading model: `Hub` is an actor (a single "state" thread). Network work runs in the `hub.io()` pool. Details are at the top of Hub.java.

## Extra state fields
```js
indoor:  { temp: 22.5|null, humidity: 45|null, updatedAt: ms|null }      // Apple Home push
weather: { temp, condition: 'Parçalı bulutlu', place: 'İstanbul', updatedAt,   // condition is Turkish text
           code (WMO int), isDay (bool), feelsLike (int °C), humidity (int %), wind (km/h int),
           high, low (int, today), sunrise, sunset (epoch ms, today),
           hourly: [{ t: epoch ms, temp: int, code: int, isDay: bool }] }   // next 6 full hours
           // Open-Meteo; missing arrays skip the related field. Refresh every 15 min, on error → 2 min
devices: [{ id, name, room, type: 'light'|'outlet'|'sensor'|..., on: bool, brightness?: 0-100, updatedAt }]
airplay: { active: bool, receiver: 'Living Room'|null, receivers: [{name, ip, model, flags, active}] }
serverNow                                                               // in every response, added by Hub.serialize()
```
`music.output` = the settings override if there is one, otherwise `airplay.active ? 'airplay' : 'direct'` (computed by Hub).

## Endpoints
Access rule (the same on Android and in `server/`):
- A request from the device itself (loopback address and `Host` = `127.0.0.1`, `localhost` or `[::1]`) needs no access key. Any `k=` an endpoint asks for separately still applies.
- All other `/api/*` and `/auth/*` requests need `pushKey`: the `k` query parameter, the `X-Taulu-Key` header, the `taulu_key` cookie or (Android only) `k` in the JSON body. If it is missing or wrong: 403 `{ok:false,error:"key required"}`.
- If the address in the `Origin` header differs from `Host`, the answer is 403 `{ok:false,error:"cross-origin"}`, even for local requests. `Access-Control-Allow-Origin` is not sent.
- A non-local browser opens `/?k=KEY`; the key is written to the `taulu_key` cookie and the browser is redirected to `/`. Without a key, `/` and `/index.html` return 403; other static files are open.

`pushKey` is 32 hex characters on new installs; existing keys are kept.

Core (CoreRoutes):
- `GET /api/health` → open without a key too; `{ok:true}` only for unauthorized requests, `{ok:true, version}` for authorized ones
- `GET /api/state` → `hub.serialize()`
- `GET /api/events` → SSE. One `state` event right after connecting, `event: state\ndata: <hub.serialize()>\n\n` on every broadcast, `: ping` every 25 s.
- `POST /api/mode {mode}` → `hub.setForcedMode`
- `GET /api/settings` → `settings.snapshot()` (needs the key when not local); `pushKey` is included ONLY if `req.isLocal()`.
- `POST /api/settings` (local only) → `hub.mergeSettings`
- `POST /api/latency {adjustMs}|{setMs}` → `hub.adjustLatency` / `hub.setLatency` (−1000..5000)
- `POST /api/output {output: null|'direct'|'airplay'}` → `hub.setOutputOverride`
- All other GETs → static file under `assets/ui/` (`/` → `index.html`), correct MIME type, `Cache-Control: no-cache`.

Apple Home push (HomeRoutes). All need `k=<pushKey>` (query or JSON body), otherwise 403.
Both GET (query parameters) and POST (JSON or form) are accepted, because "Get Contents of URL" in Shortcuts can do either.
Numbers may use the Turkish locale: `"22,5"` → 22.5. `on` accepts `1/0, true/false, açık/kapalı, on/off, evet/hayır`.
Setup steps: [apple-home-automations.md](apple-home-automations.md).
- `/api/home/indoor?k=&temp=22,5&humidity=45` → `hub.patchIndoor`
- `/api/home/device?k=&id=salon-isik&name=Salon%20Işık&room=Salon&type=light&on=1&brightness=80` → `hub.patchDevice` (without an id, a slug is made from the name)
- `/api/home/device/remove?k=&id=` → `hub.removeDevice`
- `/api/home/indoor/clear?k=` → `hub.clearIndoor` (temperature/humidity show "—")
- `/api/home/presence?k=&state=home|away` → wakes the TV or puts it on standby (experimental); 503 when the accessibility service is off
- `/api/home/ping?k=` → `{ok:true}` (for testing an automation)
- `/api/home/log?k=` → `{ok, events}`: the last 50 push requests, without the key

Response: `{ok:true}`. Error: `{ok:false,error}`.

Spotify (SpotifySource.handle):
- `GET /auth/spotify` → PKCE redirect. Redirect URI: `http://127.0.0.1:8787/auth/spotify/callback` (registered in the Spotify dashboard; in the TV's own browser 127.0.0.1 = the TV).
- `GET /auth/spotify/callback` → saves the token, shows a success page in Turkish.
- `GET /api/spotify/status` → `{configured, authorized, user}`
- `POST /api/spotify/token?k=<pushKey>` body: `{"access_token","refresh_token","expires_at"}` (the format of `data/spotify-token.json` on the PC) → imports it and starts polling. For moving a session from the PC once.
- `POST /api/spotify/reconnect` → reconnects.
- `GET /api/art?u=` → proxies `https://i.scdn.co/` only (memory cache of 20).

Client ID: `BuildConfig.SPOTIFY_CLIENT_ID` (app/build.gradle.kts, same value as `.env`). There is no secret key (PKCE).

HomePod (`homepod/HomePodSource.java`):
- `GET /api/homepod/status` → `{status, host, lastMessageAt}`
- `POST /api/homepod/reconnect` → closes the session and connects again.
- `GET /api/lyrics/lookup?title=&artist=&dur=<seconds>` → diagnostic lyrics search: `{found, synced, source, lines}` (`lines` is a count).

Audio sync (`sync/AudioSyncSource.java`), measures the audio delay with the microphone:
- `GET /api/sync/status` → `running`, `phase` (`idle|checking|listening|matching|done|error`), `target`, `message`, `progress` and microphone info
- `POST /api/sync/start` `{target?: 'airplay'|'direct'}` → starts; without a target the current output is used. Returns `needPermission:true` when microphone permission is missing.
- `POST /api/sync/cancel` → cancels.

Air purifier (`purifier/PurifierSource.java`, Xiaomi miIO):
- `POST /api/purifier?k=<pushKey>` `{ip?, token?, model?}` → saves the connection settings (`token` is 32 hex characters).
- `GET /api/purifier/status?k=<pushKey>` → `{ok, configured, online, model, ip, lastError, values, helloOk, ...}`

PC telemetry (`pc/PcSource.java`):
- `POST /api/pc/metrics?k=<pushKey>` → `{host, cpu:{percent,temp,name}, memory:{percent,usedGb,totalGb}, gpu:{percent,temp,vramUsedGb,vramTotalGb,name}}` → `state.pc` (`online:true`; becomes `online:false` by itself after 20 s without data).
- `POST /api/pc/offline?k=<pushKey>` → sets `pc.online=false` immediately.
- `GET /api/pc/status` → `{ok, online, host, lastSeen}`.
- Windows background agent: `pc-agent/` (installed in Task Scheduler with `install-task.ps1`).

Claude & Codex usage (`usage/UsageSource.java`, directly from the Mi Box, even when the PC is off):
- `GET /api/usage/status` → `{ok, claude:{configured,ok,plan,source,error,updatedAt}, codex:{...}}`
- `POST /api/usage/token?k=<pushKey>` → `{claude?:{...}, codex?:{...}}` saves separate OAuth tokens for the Mi Box (`filesDir/usage-tokens.json`) and polls right away. Setup: `node tools/auth-usage.mjs`.
- `POST /api/usage/push?k=<pushKey>` → backup/synced usage data from the PC agent.
- `POST /api/usage/refresh?k=<pushKey>` → refreshes now (no key needed locally).
- `POST /api/usage/clear?k=<pushKey>` → `{provider:"claude"|"codex"|"all"}` deletes the token and cache.
