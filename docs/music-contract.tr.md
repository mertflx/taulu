<p align="right"><a href="music-contract.md">English</a> · <b>Türkçe</b></p>

# Müzik veri sözleşmesi (sunucu ↔ TV arayüzü)

Sunucu `state.music` alanını bu biçimde tutar. SSE `state` olayları ve `GET /api/state` bunu taşır.

```js
music: {
  source: 'spotify' | 'homepod' | 'mock' | 'none',  // homepod: HomePod MRP (AirPlay) üzerinden
  isPlaying: boolean,
  trackId: string | null,          // değiştiğinde arayüz şarkı geçişi yapar
  title: string, artist: string, album: string,
  coverUrl: string | null,         // AYNI KÖKENDEN: '/api/art?u=<encoded i.scdn.co url>' (canvas renk okuma için)
  durationMs: number,
  progressMs: number,              // sampledAt anındaki gerçek konum (Spotify'ın bildirdiği)
  sampledAt: number,               // progressMs'in geçerli olduğu an, SUNUCU saatiyle epoch ms
  device: { id, name, type, volume } | null,   // Spotify çalan cihaz (type: 'Computer' | 'Smartphone' | 'Speaker' | ...)
  output: 'direct' | 'airplay',    // airplay = ses HomePod'a gidiyor
  offsetMs: number,                // uygulanacak toplam ses gecikmesi (ms). Arayüz şarkı sözlerini bu kadar GERİDEN gösterir
  lyrics: { synced: boolean, lines: [{ t: number /*ms*/, line: string }], source: 'lrclib' | 'mock' } | null,
  lyricsStatus: 'loading' | 'ok' | 'none',
  videoId: string | null,          // YouTube resmi klibi (sessiz arka plan sahnesi); bulunamazsa null
  videoCandidates: string[] | null // yedek klipler (yerleştirme kapalıysa sıradaki denenir)
}
```

Her SSE `state` mesajı ve `/api/state` yanıtı ayrıca üst düzeyde `serverNow` (epoch ms, sunucu saati) taşır.

## Arayüzde konum hesabı

```
skew      = serverNow - Date.now()            // her mesajda güncellenir (kayan ortalama)
serverT   = Date.now() + skew
position  = isPlaying ? progressMs + (serverT - sampledAt) - offsetMs : progressMs - offsetMs
```
`position` 0..durationMs aralığına kırpılır ve her animasyon karesinde yeniden hesaplanır (requestAnimationFrame).

## Gecikme (latency) ayarları

`data/settings.json` (gitignore'da):
```json
{ "latency": { "directMs": 0, "airplayMs": 2000, "devices": { "<Spotify cihaz adı>": 150 } }, "outputOverride": null }
```
- `offsetMs = (output === 'airplay' ? airplayMs : directMs) + (devices[device.name] || 0)`
- `outputOverride`: `null` (otomatik) | `'direct'` | `'airplay'`. TV'de otomatik seçim AirPlay algılamasını izler ([android-backend.tr.md](android-backend.tr.md)).

### Uç noktalar
- `GET  /api/settings` → settings.json içeriği
- `POST /api/latency` `{ "adjustMs": 100 }` → ŞU ANKİ çıkışın (airplayMs veya directMs) değerini artırır/azaltır, kaydeder, yayınlar. `{ "setMs": 1800 }` doğrudan yazar.
- `POST /api/output` `{ "output": "airplay" | "direct" | null }` → outputOverride
- `GET  /api/art?u=<url>` → yalnızca `i.scdn.co` görsellerini vekil olarak sunar (önbellekli)
- `GET  /auth/spotify` → Spotify girişine yönlendirir (PKCE). `GET /auth/spotify/callback` → token kaydeder.
- `GET  /api/spotify/status` → `{ configured, authorized, user }`
