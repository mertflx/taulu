<p align="right"><a href="android-backend.md">English</a> · <b>Türkçe</b></p>

# Mi Box içi arka uç (PC'siz mimari)

Hedef: Her şey Mi Box'taki `app.taulu.tv` uygulamasında çalışır. PC yalnızca geliştirme/yükleme için kullanılır.
`server/` (Node) artık yalnızca arayüz geliştirme aracıdır (mock); ürün değildir.

```
WebView ──http://127.0.0.1:8787──► HttpServer (NanoHTTPD, 0.0.0.0:8787, TauluService içinde)
                                      ├─ assets/ui/*  (repo'daki ui/ klasörü derlemede APK'ya kopyalanır)
                                      ├─ çekirdek uç noktalar (CoreRoutes)
                                      ├─ Apple Home push uç noktaları (HomeRoutes)  ◄── HomePod (ev merkezi) otomasyonları
                                      └─ SpotifySource (Route)
Hub (core/Hub.java) ◄── WeatherSource (Open-Meteo), SpotifySource, AirplayWatcher
```

- `TauluService`: ön plan servisi (Android 9: `FOREGROUND_SERVICE` izni + bildirim). Hub, HttpServer ve kaynakları barındırır.
  `MainActivity` ve `BootReceiver` servisi başlatır. Activity kapanınca sunucu çalışmaya devam eder.
- Durum biçimi: [music-contract.tr.md](music-contract.tr.md) + aşağıdaki ek alanlar. Arayüz kodu (ui/) aynı kalır, aynı kökenden konuşur.
- İş parçacığı modeli: `Hub` aktördür (tek "state" iş parçacığı). Ağ işi `hub.io()` havuzunda. Ayrıntı Hub.java başında.

## Durum ek alanları
```js
indoor:  { temp: 22.5|null, humidity: 45|null, updatedAt: ms|null }      // Apple Home push
weather: { temp, condition: 'Parçalı bulutlu', place: 'İstanbul', updatedAt,
           code (WMO int), isDay (bool), feelsLike (int °C), humidity (int %), wind (km/h int),
           high, low (int, bugün), sunrise, sunset (epoch ms, bugün),
           hourly: [{ t: epoch ms, temp: int, code: int, isDay: bool }] }   // sonraki 6 tam saat
           // Open-Meteo; eksik diziler ilgili alanı atlar. 15 dk yenileme, hata → 2 dk
devices: [{ id, name, room, type: 'light'|'outlet'|'sensor'|..., on: bool, brightness?: 0-100, updatedAt }]
airplay: { active: bool, receiver: 'Oturma Odası'|null, receivers: [{name, ip, model, flags, active}] }
serverNow                                                               // her yanıtta, Hub.serialize() ekler
```
`music.output` = ayar zorlaması varsa o, yoksa `airplay.active ? 'airplay' : 'direct'` (Hub hesaplar).

## Uç noktalar
Erişim kuralı (Android ve `server/` aynı):
- Cihazın kendisinden gelen istek (döngü adresi ve `Host` = `127.0.0.1`, `localhost` veya `[::1]`) erişim anahtarı istemez. Uç noktanın ayrıca istediği `k=` geçerlidir.
- Diğer bütün `/api/*` ve `/auth/*` istekleri `pushKey` ister: `k` sorgusu, `X-Taulu-Key` başlığı, `taulu_key` çerezi veya (yalnızca Android) JSON gövdede `k`. Yoksa ya da yanlışsa 403 `{ok:false,error:"key required"}`.
- `Origin` başlığının adresi `Host`'tan farklıysa, yerel istek de olsa 403 `{ok:false,error:"cross-origin"}`. `Access-Control-Allow-Origin` gönderilmez.
- Yerel olmayan tarayıcı `/?k=ANAHTAR` ile açar; anahtar `taulu_key` çerezine yazılır ve `/` adresine yönlendirilir. Anahtarsız `/` ve `/index.html` 403 döner, diğer statik dosyalar açıktır.

`pushKey` yeni kurulumlarda 32 onaltılık karakterdir; mevcut anahtarlar korunur.

Çekirdek (CoreRoutes):
- `GET /api/health` → anahtarsız da açık; yetkisiz istekte yalnızca `{ok:true}`, yetkili istekte `{ok:true, version}`
- `GET /api/state` → `hub.serialize()`
- `GET /api/events` → SSE. Bağlanınca hemen bir `state` olayı, her yayında `event: state\ndata: <hub.serialize()>\n\n`, 25 sn'de bir `: ping`.
- `POST /api/mode {mode}` → `hub.setForcedMode`
- `GET /api/settings` → `settings.snapshot()` (yerel değilse anahtar gerekir); `pushKey` YALNIZCA `req.isLocal()` ise dahil edilir.
- `POST /api/settings` (yalnızca yerel) → `hub.mergeSettings`
- `POST /api/latency {adjustMs}|{setMs}` → `hub.adjustLatency` / `hub.setLatency` (−1000..5000)
- `POST /api/output {output: null|'direct'|'airplay'}` → `hub.setOutputOverride`
- Diğer tüm GET → `assets/ui/` altından statik dosya (`/` → `index.html`), doğru MIME, `Cache-Control: no-cache`.

Apple Home push (HomeRoutes). Hepsi `k=<pushKey>` ister (sorgu ya da JSON gövde), yoksa 403.
Hem GET (sorgu parametreleri) hem POST (JSON veya form) kabul edilir — Kestirmeler "URL İçeriğini Al" ikisini de yapabilir.
Sayılar Türkçe yerel ayarla gelebilir: `"22,5"` → 22.5. `on` için `1/0, true/false, açık/kapalı, on/off, evet/hayır` kabul.
Kurulum adımları: [apple-home-automations.tr.md](apple-home-automations.tr.md).
- `/api/home/indoor?k=&temp=22,5&humidity=45` → `hub.patchIndoor`
- `/api/home/device?k=&id=salon-isik&name=Salon%20Işık&room=Salon&type=light&on=1&brightness=80` → `hub.patchDevice` (id yoksa name'den slug üret)
- `/api/home/device/remove?k=&id=` → `hub.removeDevice`
- `/api/home/indoor/clear?k=` → `hub.clearIndoor` (sıcaklık/nem "—")
- `/api/home/presence?k=&state=home|away` → TV'yi uyandırır veya beklemeye alır (deneysel); erişilebilirlik hizmeti kapalıysa 503
- `/api/home/ping?k=` → `{ok:true}` (otomasyonu test etmek için)
- `/api/home/log?k=` → `{ok, events}`: son 50 push isteği, anahtar olmadan

Yanıt: `{ok:true}`. Hata: `{ok:false,error}`.

Spotify (SpotifySource.handle):
- `GET /auth/spotify` → PKCE yönlendirmesi. Redirect URI: `http://127.0.0.1:8787/auth/spotify/callback` (Spotify panosunda kayıtlı; TV'nin kendi tarayıcısında 127.0.0.1 = TV).
- `GET /auth/spotify/callback` → token kaydı, Türkçe başarı sayfası.
- `GET /api/spotify/status` → `{configured, authorized, user}`
- `POST /api/spotify/token?k=<pushKey>` gövde: `{"access_token","refresh_token","expires_at"}` (PC'deki `data/spotify-token.json` biçimi) → içe aktar, yoklamayı başlat. PC'den tek seferlik oturum taşıma için.
- `POST /api/spotify/reconnect` → yeniden bağlanır.
- `GET /api/art?u=` → yalnızca `https://i.scdn.co/` vekili (bellek önbelleği 20).

Client ID: `BuildConfig.SPOTIFY_CLIENT_ID` (app/build.gradle.kts, `.env` ile aynı değer). Gizli anahtar yok (PKCE).

HomePod (`homepod/HomePodSource.java`):
- `GET /api/homepod/status` → `{status, host, lastMessageAt}`
- `POST /api/homepod/reconnect` → oturumu kapatıp yeniden bağlanır.
- `GET /api/lyrics/lookup?title=&artist=&dur=<saniye>` → tanılama amaçlı söz araması: `{found, synced, source, lines}` (`lines` satır sayısıdır).

Ses eşitleme (`sync/AudioSyncSource.java`), ses gecikmesini mikrofonla ölçer:
- `GET /api/sync/status` → `running`, `phase` (`idle|checking|listening|matching|done|error`), `target`, `message`, `progress` ve mikrofon bilgisi
- `POST /api/sync/start` `{target?: 'airplay'|'direct'}` → başlatır; hedef yoksa o anki çıkış kullanılır. Mikrofon izni yoksa `needPermission:true` döner.
- `POST /api/sync/cancel` → iptal eder.

Hava temizleyici (`purifier/PurifierSource.java`, Xiaomi miIO):
- `POST /api/purifier?k=<pushKey>` `{ip?, token?, model?}` → bağlantı ayarlarını kaydeder (`token` 32 onaltılık karakter).
- `GET /api/purifier/status?k=<pushKey>` → `{ok, configured, online, model, ip, lastError, values, helloOk, ...}`

PC Telemetri (`pc/PcSource.java`):
- `POST /api/pc/metrics?k=<pushKey>` → `{host, cpu:{percent,temp,name}, memory:{percent,usedGb,totalGb}, gpu:{percent,temp,vramUsedGb,vramTotalGb,name}}` → `state.pc` (`online:true`, 20 sn veri gelmezse otomatik `online:false`).
- `POST /api/pc/offline?k=<pushKey>` → anında `pc.online=false`.
- `GET /api/pc/status` → `{ok, online, host, lastSeen}`.
- Windows arka plan ajanı: `pc-agent/` (`install-task.ps1` ile Görev Zamanlayıcı'ya kurulur).

Claude & Codex Kullanımı (`usage/UsageSource.java`, PC kapalıyken de Mi Box'tan doğrudan):
- `GET /api/usage/status` → `{ok, claude:{configured,ok,plan,source,error,updatedAt}, codex:{...}}`
- `POST /api/usage/token?k=<pushKey>` → `{claude?:{...}, codex?:{...}}` bağımsız Mi Box OAuth tokenlarını kaydeder (`filesDir/usage-tokens.json`) ve hemen yoklar. Kurulum: `node tools/auth-usage.mjs`.
- `POST /api/usage/push?k=<pushKey>` → PC ajanından yedek/senkron kullanım verisi.
- `POST /api/usage/refresh?k=<pushKey>` → hemen yenile (yerelde anahtarsız).
- `POST /api/usage/clear?k=<pushKey>` → `{provider:"claude"|"codex"|"all"}` token ve önbelleği siler.
