<p align="right"><b>English</b> · <a href="music-contract.tr.md">Türkçe</a></p>

# Music data contract (server ↔ TV interface)

The server keeps `state.music` in this format. SSE `state` events and `GET /api/state` carry it.

```js
music: {
  source: 'spotify' | 'homepod' | 'mock' | 'none',  // homepod: over HomePod MRP (AirPlay)
  isPlaying: boolean,
  trackId: string | null,          // the interface switches songs when this changes
  title: string, artist: string, album: string,
  coverUrl: string | null,         // SAME ORIGIN: '/api/art?u=<encoded i.scdn.co url>' (so the canvas can read colors)
  durationMs: number,
  progressMs: number,              // actual position at sampledAt (as reported by Spotify)
  sampledAt: number,               // when progressMs was valid, epoch ms on the SERVER clock
  device: { id, name, type, volume } | null,   // device playing Spotify (type: 'Computer' | 'Smartphone' | 'Speaker' | ...)
  output: 'direct' | 'airplay',    // airplay = sound goes to the HomePod
  offsetMs: number,                // total audio delay to apply (ms). The interface shows lyrics this much LATER
  lyrics: { synced: boolean, lines: [{ t: number /*ms*/, line: string }], source: 'lrclib' | 'mock' } | null,
  lyricsStatus: 'loading' | 'ok' | 'none',
  videoId: string | null,          // official YouTube clip (silent background scene); null if not found
  videoCandidates: string[] | null // fallback clips (the next one is tried when embedding is disabled)
}
```

Every SSE `state` message and `/api/state` response also carries a top-level `serverNow` (epoch ms, server clock).

## Position calculation in the interface

```
skew      = serverNow - Date.now()            // updated with every message (moving average)
serverT   = Date.now() + skew
position  = isPlaying ? progressMs + (serverT - sampledAt) - offsetMs : progressMs - offsetMs
```
`position` is clamped to 0..durationMs and recalculated on every animation frame (requestAnimationFrame).

## Latency settings

`data/settings.json` (ignored by Git):
```json
{ "latency": { "directMs": 0, "airplayMs": 2000, "devices": { "<Spotify device name>": 150 } }, "outputOverride": null }
```
- `offsetMs = (output === 'airplay' ? airplayMs : directMs) + (devices[device.name] || 0)`
- `outputOverride`: `null` (automatic) | `'direct'` | `'airplay'`. On the TV, automatic follows AirPlay detection (see [android-backend.md](android-backend.md)).

### Endpoints
- `GET  /api/settings` → contents of settings.json
- `POST /api/latency` `{ "adjustMs": 100 }` → raises or lowers the value of the CURRENT output (airplayMs or directMs), saves and broadcasts it. `{ "setMs": 1800 }` writes it directly.
- `POST /api/output` `{ "output": "airplay" | "direct" | null }` → outputOverride
- `GET  /api/art?u=<url>` → proxies `i.scdn.co` images only (cached)
- `GET  /auth/spotify` → redirects to Spotify sign-in (PKCE). `GET /auth/spotify/callback` → saves the token.
- `GET  /api/spotify/status` → `{ configured, authorized, user }`
