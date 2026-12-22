package app.taulu.tv.spotify;

import android.util.Base64;
import android.util.Log;

import app.taulu.tv.BuildConfig;
import app.taulu.tv.core.Http;
import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Json;
import app.taulu.tv.core.Source;
import app.taulu.tv.lyrics.Lyrics;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Spotify: OAuth PKCE + oynatma yoklaması + söz + kapak vekili (server/sources/spotify.js portu).
 * Token dosyası filesDir/spotify-token.json: {"access_token","refresh_token","expires_at"(epoch ms)} — Node ile aynı biçim.
 */
public final class SpotifySource implements Source, Http.Route {
    private static final String TAG = "Taulu";
    private static final String SCOPES = "user-read-playback-state user-read-currently-playing";
    private static final String REDIRECT = "http://127.0.0.1:8787/auth/spotify/callback";
    private static final String ART_PREFIX = "https://i.scdn.co/";
    private static final int POLL_PLAYING = 2000, POLL_IDLE = 4000, POLL_THROTTLED = 6000, THROTTLE_MS = 10 * 60000, RESYNC_MS = 5000, SEEK_TOLERANCE = 1500;
    private static final int ART_MAX_BYTES = 4 * 1024 * 1024;

    private static final class ApiException extends IOException {
        final int status;
        ApiException(String m, int status) { super(m); this.status = status; }
    }
    private static final class Resp { int status; String body = ""; String retryAfter; byte[] raw; String contentType; }
    private static final class Pending { final String verifier; final long at; Pending(String v, long a) { verifier = v; at = a; } }
    private static final class Art { final String type; final byte[] buf; Art(String t, byte[] b) { type = t; buf = b; } }

    /** Anlık oynatma saati örneği (ses senkronizasyonu için monotonic nanoTime saatinde). */
    public static final class PlayerSample {
        public final String trackId;
        public final String title;
        public final String artist;
        public final long durationMs;
        public final long progressMs;
        public final boolean isPlaying;
        public final String deviceName;
        public final double sampledMonoMs;
        public final long rttMs;

        public PlayerSample(String trackId, String title, String artist, long durationMs, long progressMs,
                            boolean isPlaying, String deviceName, double sampledMonoMs, long rttMs) {
            this.trackId = trackId;
            this.title = title;
            this.artist = artist;
            this.durationMs = durationMs;
            this.progressMs = progressMs;
            this.isPlaying = isPlaying;
            this.deviceName = deviceName;
            this.sampledMonoMs = sampledMonoMs;
            this.rttMs = rttMs;
        }
    }

    private volatile Hub hub;
    private volatile boolean stopped = true;
    private Lyrics lyrics;
    private File tokenFile;

    private final Object tokenLock = new Object();
    private JSONObject token;                 // tokenLock ile korunur
    private volatile boolean unauthorized = false;
    private volatile String user;

    // Yoklama kendi tek iş parçacığında çalışır (ortak io havuzu tıkansa bile durmaz).
    // Bekçi (guard) ayrı bir iş parçacığında: yoklama zamanında çalışmazsa yürütücüyü yeniden kurar.
    private static final long WATCHDOG_MS = 10000, STALL_GRACE_MS = 45000;
    private static final int LYRICS_RETRIES = 3;
    private volatile ScheduledExecutorService pollExec;    // yazma: this altında
    private ScheduledExecutorService guardExec;   // this ile korunur
    private ScheduledFuture<?> timer;
    private volatile long nextDueAt;
    private volatile boolean resetRequested;
    // Tanılama (/api/spotify/status): son yoklama sonucu
    private volatile long lastPollAt;
    private volatile long throttleUntil;
    private volatile long rateLimitedUntil;  // Spotify Retry-After bitişi (UI'da gösterilir)
    private volatile int lastHttp;
    private volatile String lastError;
    private int failures = 0;

    // Son yayınlanan özet (yalnızca yoklama iş parçacığında)
    private boolean hasLast;
    private String lastTrackId, lastDevKey = "";
    private boolean lastPlaying;
    private long lastProgress, lastSampled, lastEmitAt;
    private volatile String currentTrackId;

    private final Map<String, Pending> pending = new HashMap<>();
    private final LinkedHashMap<String, Art> artCache = new LinkedHashMap<String, Art>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Art> e) { return size() > 20; }
    };

    private static String clientId() { return BuildConfig.SPOTIFY_CLIENT_ID == null ? "" : BuildConfig.SPOTIFY_CLIENT_ID; }

    // ---------------------------------------------------------------- Source

    @Override public void start(Hub h) {
        hub = h;
        stopped = false;
        tokenFile = new File(h.dataDir(), "spotify-token.json");
        lyrics = new Lyrics(h.dataDir());
        loadToken();
        if (hasToken()) h.io().execute(this::fetchUser);
        synchronized (this) {
            pollExec = newPollExec();
            guardExec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "taulu-spotify-guard"); t.setDaemon(true); return t;
            });
            guardExec.scheduleWithFixedDelay(this::checkStall, WATCHDOG_MS, WATCHDOG_MS, TimeUnit.MILLISECONDS);
        }
        schedule(0);
    }

    @Override public synchronized void stop() {
        stopped = true;
        if (timer != null) timer.cancel(false);
        if (pollExec != null) pollExec.shutdownNow();
        if (guardExec != null) guardExec.shutdownNow();
    }

    private static ScheduledExecutorService newPollExec() {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "taulu-spotify"); t.setDaemon(true); return t;
        });
    }

    private synchronized void schedule(long ms) {
        if (stopped || hub == null || pollExec == null) return;
        if (timer != null) timer.cancel(false);
        nextDueAt = System.currentTimeMillis() + ms;
        final ScheduledExecutorService exec = pollExec;
        try { timer = exec.schedule(() -> poll(exec), ms, TimeUnit.MILLISECONDS); }
        catch (RejectedExecutionException ignored) { }
    }

    /** Yoklama yürütücüsünü baştan kurar: takılı iş parçacığı kesilir, yenisi hemen yoklar. */
    private synchronized void restartPolling(String reason) {
        if (stopped || hub == null) return;
        Log.w(TAG, "Spotify yoklaması yeniden başlatılıyor: " + reason);
        ScheduledExecutorService old = pollExec;
        pollExec = newPollExec();
        timer = null;
        if (old != null) old.shutdownNow();
        failures = 0;
        schedule(0);
    }

    /** Bekçi: yoklama planlanan zamandan çok sonra hâlâ bitmediyse (takıldı/öldü) yeniden başlat. */
    private void checkStall() {
        try {
            if (stopped) return;
            long late = System.currentTimeMillis() - nextDueAt;
            if (late > STALL_GRACE_MS) restartPolling("yoklama " + (late / 1000) + " sn gecikti");
        } catch (Throwable t) { Log.w(TAG, "Spotify bekçi hatası", t); }
    }

    /**
     * Elle "bağlantıyı yenile": yetki durumunu sıfırlar, jetonu yeniler, geçerli şarkının söz önbelleğini
     * temizler ve yoklamayı baştan başlatır (şarkı yeniden yayınlanır, sözler tekrar getirilir).
     */
    public void reconnect() {
        if (stopped || hub == null) return;
        unauthorized = false;
        resetRequested = true;
        throttleUntil = 0;
        String tid = currentTrackId;
        Lyrics ly = lyrics;
        if (tid != null && ly != null) ly.forget(tid);
        Thread t = new Thread(() -> {
            try { if (hasToken()) refresh(null); }
            catch (Throwable e) { Log.w(TAG, "Spotify jeton yenilenemedi: " + e.getMessage()); }
            fetchUser();
        }, "taulu-spotify-reconnect");
        t.setDaemon(true);
        t.start();
        restartPolling("elle yenileme");
    }

    // ---------------------------------------------------------------- Token deposu

    private boolean hasToken() { synchronized (tokenLock) { return token != null; } }

    private void loadToken() {
        String txt = Json.readFile(tokenFile);
        synchronized (tokenLock) {
            token = null;
            if (txt == null) return;
            try {
                JSONObject t = new JSONObject(txt);
                if (!t.optString("refresh_token", "").isEmpty()) token = t;
            } catch (JSONException ignored) { }
        }
    }

    private void saveTokenLocked() { Json.writeFileAtomic(tokenFile, token.toString()); }

    private static String form(Map<String, String> p) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : p.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=').append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }
        return sb.toString();
    }

    private static JSONObject tokenRequest(Map<String, String> params) throws IOException {
        Resp r = http("POST", "https://accounts.spotify.com/api/token", null, form(params), 10000, false);
        JSONObject j;
        try { j = new JSONObject(r.body.isEmpty() ? "{}" : r.body); } catch (JSONException e) { j = new JSONObject(); }
        if (r.status < 200 || r.status >= 300) throw new ApiException("spotify token " + r.status + " " + j.optString("error", ""), r.status);
        return j;
    }

    /** Spotify yanıtını token olarak uygular (refresh_token dönmezse eskisi korunur) ve hemen kalıcılaştırır. */
    private void applyTokenResponse(JSONObject j) {
        synchronized (tokenLock) {
            String oldRefresh = token == null ? "" : token.optString("refresh_token", "");
            String refresh = j.optString("refresh_token", "");
            if (refresh.isEmpty()) refresh = oldRefresh;
            JSONObject t = new JSONObject();
            Json.put(t, "access_token", j.optString("access_token", ""));
            Json.put(t, "refresh_token", refresh);
            Json.put(t, "expires_at", System.currentTimeMillis() + j.optLong("expires_in", 3600) * 1000L);
            token = t;
            saveTokenLocked();
        }
        unauthorized = false;
    }

    /** staleAccess: reddedilen/süresi dolan erişim jetonu; başka iş parçacığı zaten yenilediyse tekrar yenilemez. */
    private void refresh(String staleAccess) throws IOException {
        synchronized (tokenLock) {
            if (token == null || token.optString("refresh_token", "").isEmpty()) throw new ApiException("no refresh token", 400);
            if (staleAccess != null && !staleAccess.equals(token.optString("access_token", ""))) return;
            Map<String, String> p = new LinkedHashMap<>();
            p.put("grant_type", "refresh_token");
            p.put("refresh_token", token.optString("refresh_token"));
            p.put("client_id", clientId());
            applyTokenResponse(tokenRequest(p));
        }
    }

    private String accessToken() throws IOException {
        String access;
        long exp;
        synchronized (tokenLock) {
            if (token == null) return null;
            access = token.optString("access_token", "");
            exp = token.optLong("expires_at", 0);
        }
        if (access.isEmpty() || System.currentTimeMillis() > exp - 60000) {
            refresh(access);
            synchronized (tokenLock) { return token == null ? null : token.optString("access_token", ""); }
        }
        return access;
    }

    private void fetchUser() {
        try {
            String t = accessToken();
            if (t == null) return;
            Resp r = http("GET", "https://api.spotify.com/v1/me", t, null, 8000, false);
            if (r.status == 200) {
                JSONObject j = new JSONObject(r.body);
                String n = j.optString("display_name", "");
                if (n.isEmpty()) n = j.optString("id", "");
                user = n.isEmpty() ? null : n;
            }
        } catch (IOException | JSONException ignored) { }
    }

    // ---------------------------------------------------------------- Anlık saat örneği

    /** Spotify playback endpoint'ine taze bir istek atıp mono saatte örnek döner. */
    public PlayerSample fetchFreshSample() throws IOException {
        if (!hasToken() || unauthorized) return null;
        String t = accessToken();
        if (t == null) return null;
        long n0 = System.nanoTime();
        Resp r = http("GET", "https://api.spotify.com/v1/me/player?additional_types=episode", t, null, 5000, false);
        if (r.status == 401) {
            refresh(t);
            synchronized (tokenLock) { t = token == null ? "" : token.optString("access_token", ""); }
            n0 = System.nanoTime();
            r = http("GET", "https://api.spotify.com/v1/me/player?additional_types=episode", t, null, 5000, false);
            if (r.status == 401) { unauthorized = true; return null; }
        }
        long n1 = System.nanoTime();
        if (r.status == 204) return null;
        if (r.status < 200 || r.status >= 300) throw new ApiException("spotify player HTTP " + r.status, r.status);
        JSONObject body;
        try { body = new JSONObject(r.body); } catch (JSONException e) { return null; }
        JSONObject it = body.optJSONObject("item");
        if (it == null) return null;

        boolean isEp = "episode".equals(it.optString("type"));
        JSONObject show = it.optJSONObject("show");
        String artist;
        if (isEp) artist = show != null ? show.optString("publisher", "") : "";
        else {
            StringBuilder sb = new StringBuilder();
            JSONArray as = it.optJSONArray("artists");
            if (as != null) for (int i = 0; i < as.length(); i++) {
                JSONObject a = as.optJSONObject(i);
                if (a == null) continue;
                if (sb.length() > 0) sb.append(", ");
                sb.append(a.optString("name", ""));
            }
            artist = sb.toString();
        }
        String id = it.optString("id", "");
        if (id.isEmpty()) id = it.optString("uri", "");
        JSONObject devO = body.optJSONObject("device");
        String devName = devO == null ? null : devO.optString("name", "");
        if (devName != null && devName.isEmpty()) devName = null;

        double sampledMonoMs = (n0 + n1) / 2_000_000.0;
        long rttMs = Math.max(0L, (n1 - n0) / 1_000_000L);
        return new PlayerSample(
                id,
                it.optString("name", ""),
                artist,
                it.optLong("duration_ms", 0),
                body.optLong("progress_ms", 0),
                body.optBoolean("is_playing", false),
                devName,
                sampledMonoMs,
                rttMs);
    }

    // ---------------------------------------------------------------- Sıradaki şarkılar (ön yükleme için)

    /**
     * Spotify kuyruğundaki ilk n şarkı: {id, title, artist, album, durationMs}. Yoklama DEĞİL — şarkı değişiminde
     * bir kez çağrılır. Kısıtlı/yetkisizken ağa hiç çıkmadan boş döner. Engelleyicidir.
     */
    public java.util.List<JSONObject> fetchQueue(int n) {
        java.util.List<JSONObject> out = new java.util.ArrayList<>();
        long now = System.currentTimeMillis();
        if (!hasToken() || unauthorized || now < rateLimitedUntil || now < throttleUntil) return out;
        try {
            String t = accessToken();
            if (t == null) return out;
            Resp r = http("GET", "https://api.spotify.com/v1/me/player/queue", t, null, 8000, false);
            if (r.status == 429) {
                long ra = 60;
                try { ra = Long.parseLong(r.retryAfter.trim()); } catch (Exception ignored) { }
                rateLimitedUntil = System.currentTimeMillis() + ra * 1000;
                throttleUntil = System.currentTimeMillis() + THROTTLE_MS;
                noteResult(429, "HTTP 429 Retry-After=" + r.retryAfter + " (kuyruk)");
                return out;
            }
            if (r.status != 200) return out;
            JSONArray q = new JSONObject(r.body).optJSONArray("queue");
            if (q == null) return out;
            for (int i = 0; i < q.length() && out.size() < n; i++) {
                JSONObject it = q.optJSONObject(i);
                if (it == null || !"track".equals(it.optString("type", "track"))) continue;
                StringBuilder sb = new StringBuilder();
                JSONArray as = it.optJSONArray("artists");
                if (as != null) for (int k = 0; k < as.length(); k++) {
                    JSONObject a = as.optJSONObject(k);
                    if (a == null) continue;
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(a.optString("name", ""));
                }
                JSONObject al = it.optJSONObject("album");
                out.add(Json.obj("id", it.optString("id", ""), "title", it.optString("name", ""), "artist", sb.toString(),
                        "album", al == null ? "" : al.optString("name", ""), "durationMs", it.optLong("duration_ms", 0)));
            }
        } catch (Exception e) {
            Log.i(TAG, "Spotify kuyruğu alınamadı: " + e.getMessage());
        }
        return out;
    }

    // ---------------------------------------------------------------- Yoklama

    /**
     * Tek yoklama turu. Yalnızca kendi yürütücüsünde çalışır; her çıkış yolunda (Error dahil) bir sonraki tur
     * planlanır. Yürütücü bu arada yenilendiyse (bekçi/elle yenileme) eski tur sessizce bırakılır.
     */
    private void poll(ScheduledExecutorService exec) {
        if (stopped || exec != pollExec) return;
        long next = POLL_IDLE;
        try {
            if (resetRequested) {
                resetRequested = false;
                hasLast = false; lastTrackId = null; lastDevKey = "";
            }
            if (!hasToken() || unauthorized) { next = 5000; return; }
            Hub hh = hub;
            if (hh != null && hh.musicOwnedByHomePod()) {
                // Şarkı bilgisi HomePod'dan geliyor: Spotify API'yi hiç çağırma (kısıtlamayı tetiklemesin)
                hasLast = false; lastTrackId = null; lastDevKey = "";
                next = 5000;
                return;
            }
            String t = accessToken();
            long t0 = System.currentTimeMillis();
            Resp r = http("GET", "https://api.spotify.com/v1/me/player?additional_types=episode", t, null, 8000, false);
            if (r.status == 401) {
                refresh(t); // tek deneme; başarısızsa ApiException → yetkisiz
                synchronized (tokenLock) { t = token == null ? "" : token.optString("access_token", ""); }
                t0 = System.currentTimeMillis();
                r = http("GET", "https://api.spotify.com/v1/me/player?additional_types=episode", t, null, 8000, false);
                if (r.status == 401) { unauthorized = true; next = 5000; return; }
            }
            long t1 = System.currentTimeMillis();
            if (exec != pollExec) return; // bu sırada yeniden başlatıldı: sonucu yayınlama
            noteResult(r.status, r.status >= 300 ? "HTTP " + r.status
                    + (r.status == 429 ? " Retry-After=" + r.retryAfter : " " + snippet(r.body)) : null);
            if (r.status == 429) {
                // Eskiden Retry-After kadar (saatler olabilir) hiç yoklanmıyordu → şarkı donuyordu. Artık en fazla 2 dk.
                long ra = 5;
                try { ra = Long.parseLong(r.retryAfter.trim()); } catch (Exception ignored) { }
                long now = System.currentTimeMillis();
                // Uzun yasakta (ör. saatlerce) 5 dk'da bir dene; kısa sınırda süresi kadar (min 5 sn) bekle.
                next = Math.max(5000, Math.min(ra > 600 ? 300000 : 120000, ra * 1000 + 250));
                throttleUntil = now + THROTTLE_MS;
                rateLimitedUntil = now + ra * 1000;
                return;
            }
            rateLimitedUntil = 0;
            if (r.status >= 500) throw new ApiException("spotify player HTTP " + r.status, r.status);
            failures = 0;
            if (r.status == 204) emitIdle();
            else if (r.status >= 200 && r.status < 300) {
                JSONObject body = null;
                try { body = new JSONObject(r.body); } catch (JSONException ignored) { }
                JSONObject item = body == null ? null : body.optJSONObject("item");
                if (item == null) emitIdle();
                else {
                    JSONObject m = mapBody(body, item, Math.round((t0 + t1) / 2.0));
                    emit(m, t1);
                    boolean throttled = System.currentTimeMillis() < throttleUntil;
                    next = m.optBoolean("isPlaying") ? (throttled ? POLL_THROTTLED : POLL_PLAYING) : (throttled ? POLL_THROTTLED : POLL_IDLE);
                }
            }
        } catch (ApiException e) {
            noteResult(e.status, e.getMessage());
            if (e.status == 400 || e.status == 401) { unauthorized = true; Log.w(TAG, "Spotify yetkisiz: " + e.getMessage()); next = 5000; }
            else { failures++; next = backoff(); }
        } catch (Throwable e) {
            // IOException, RuntimeException ve Error (ör. OutOfMemoryError): yoklama asla sessizce ölmesin
            noteResult(0, e.getClass().getSimpleName() + ": " + e.getMessage());
            failures++;
            next = backoff();
            if (!(e instanceof IOException)) Log.w(TAG, "Spotify yoklama hatası", e);
        } finally {
            lastPollAt = System.currentTimeMillis();
            if (!stopped && exec == pollExec) schedule(next);
        }
    }

    /** Hata durumu değişince bir kez loglar (her saniye log basmamak için). */
    private void noteResult(int http, String err) {
        lastHttp = http;
        String prev = lastError;
        lastError = err;
        if (err != null && !err.equals(prev)) Log.w(TAG, "Spotify yoklama: " + err);
        else if (err == null && prev != null) Log.i(TAG, "Spotify yoklama düzeldi (HTTP " + http + ")");
    }

    private static String snippet(String body) {
        if (body == null) return "";
        String b = body.replaceAll("\\s+", " ").trim();
        return b.length() > 160 ? b.substring(0, 160) : b;
    }

    private long backoff() { return Math.min(30000, POLL_IDLE * (1L << Math.min(failures, 4))); }

    private static JSONObject mapBody(JSONObject body, JSONObject it, long sampledAt) {
        boolean isEp = "episode".equals(it.optString("type"));
        JSONObject album = it.optJSONObject("album"), show = it.optJSONObject("show");
        JSONArray imgs = isEp ? it.optJSONArray("images") : (album != null ? album.optJSONArray("images") : null);
        if (imgs == null && show != null) imgs = show.optJSONArray("images");
        String best = null;
        int bestW = -1;
        if (imgs != null) for (int i = 0; i < imgs.length(); i++) {
            JSONObject im = imgs.optJSONObject(i);
            if (im == null) continue;
            int w = im.optInt("width", 0);
            if (best == null || w > bestW) { best = im.optString("url", null); bestW = w; }
        }
        String artist;
        if (isEp) artist = show != null ? show.optString("publisher", "") : "";
        else {
            StringBuilder sb = new StringBuilder();
            JSONArray as = it.optJSONArray("artists");
            if (as != null) for (int i = 0; i < as.length(); i++) {
                JSONObject a = as.optJSONObject(i);
                if (a == null) continue;
                if (sb.length() > 0) sb.append(", ");
                sb.append(a.optString("name", ""));
            }
            artist = sb.toString();
        }
        String albumName = isEp ? (show != null ? show.optString("name", "") : "") : (album != null ? album.optString("name", "") : "");
        String id = it.optString("id", "");
        if (id.isEmpty()) id = it.optString("uri", "");
        JSONObject devO = body.optJSONObject("device");
        Object device = null;
        if (devO != null) {
            device = Json.obj("id", devO.isNull("id") ? null : devO.optString("id"), "name", devO.optString("name", ""),
                    "type", devO.optString("type", ""), "volume", devO.isNull("volume_percent") ? null : (Object) devO.optInt("volume_percent"));
        }
        return Json.obj(
                "source", "spotify",
                "trackId", id,
                "title", it.optString("name", ""),
                "artist", artist,
                "album", albumName,
                "coverUrl", best == null ? null : "/api/art?u=" + enc(best),
                "durationMs", it.optLong("duration_ms", 0),
                "isPlaying", body.optBoolean("is_playing", false),
                "progressMs", body.optLong("progress_ms", 0),
                "sampledAt", sampledAt,
                "device", device);
    }

    private static String devKey(JSONObject m) {
        JSONObject d = m.optJSONObject("device");
        return d == null ? "" : d.opt("id") + "|" + d.opt("name") + "|" + d.opt("volume");
    }

    private void emit(JSONObject m, long now) {
        String trackId = m.optString("trackId");
        boolean playing = m.optBoolean("isPlaying");
        long progress = m.optLong("progressMs"), sampled = m.optLong("sampledAt");
        String dk = devKey(m);
        boolean trackChanged = !hasLast || lastTrackId == null || !lastTrackId.equals(trackId);
        boolean emit = false;
        if (trackChanged) emit = true;
        else if (lastPlaying != playing) emit = true;
        else if (!lastDevKey.equals(dk)) emit = true;
        else {
            long expected = lastProgress + (lastPlaying ? sampled - lastSampled : 0);
            if (Math.abs(expected - progress) > SEEK_TOLERANCE) emit = true;
            else if (playing && now - lastEmitAt >= RESYNC_MS) emit = true;
        }
        if (!emit) return;
        if (trackChanged) {
            Json.put(m, "lyrics", null);
            Json.put(m, "lyricsStatus", "loading");
            Json.put(m, "videoId", null);
            currentTrackId = trackId;
        }
        hub.patchMusic(m);
        hasLast = true; lastTrackId = trackId; lastPlaying = playing; lastDevKey = dk;
        lastProgress = progress; lastSampled = sampled; lastEmitAt = now;
        if (trackChanged) loadLyrics(m);
    }

    private void emitIdle() {
        if (hasLast && !lastPlaying) return;
        if (!hasLast) {
            hub.patchMusic(Json.obj("source", "spotify", "isPlaying", false));
            hasLast = true; lastTrackId = null; lastPlaying = false; lastDevKey = ""; lastProgress = 0; lastSampled = 0; lastEmitAt = System.currentTimeMillis();
            return;
        }
        hub.patchMusic(Json.obj("isPlaying", false));
        lastPlaying = false;
    }

    private void loadLyrics(final JSONObject m) {
        final String id = m.optString("trackId");
        final String title = m.optString("title"), artist = m.optString("artist"), album = m.optString("album");
        final long dur = m.optLong("durationMs");
        fetchLyrics(id, title, artist, album, dur, 1);
    }

    /**
     * Her söz isteği kendi kısa ömürlü iş parçacığında: yavaş/takılan bir LRCLIB isteği yoklamayı veya
     * sonraki şarkıların sözlerini bekletemez. Ağ hatasında artan aralıklarla yeniden dener.
     */
    private void fetchLyrics(final String id, final String title, final String artist, final String album,
                             final long dur, final int attempt) {
        final Lyrics ly = lyrics;
        final Hub h = hub;
        if (ly == null || h == null) return;
        Thread t = new Thread(() -> {
            JSONObject res = null;
            boolean failed = false;
            try { res = ly.get(id, title, artist, album, dur); }
            catch (Throwable e) { failed = true; Log.i(TAG, "söz getirilemedi (" + attempt + "): " + e.getMessage()); }
            if (stopped || !id.equals(currentTrackId)) return; // yarış: şarkı değişti
            if (failed && attempt < LYRICS_RETRIES) {
                ScheduledExecutorService g;
                synchronized (SpotifySource.this) { g = guardExec; }
                try {
                    if (g != null) {
                        g.schedule(() -> {
                            if (!stopped && id.equals(currentTrackId)) fetchLyrics(id, title, artist, album, dur, attempt + 1);
                        }, 5000L * attempt, TimeUnit.MILLISECONDS);
                        return;
                    }
                } catch (RejectedExecutionException ignored) { }
            }
            h.patchMusic(Json.obj("lyrics", res, "lyricsStatus", res != null ? "ok" : "none"));
        }, "taulu-lyrics");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- HTTP yardımcıları

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (java.io.UnsupportedEncodingException e) { return ""; }
    }

    private static Resp http(String method, String url, String bearer, String formBody, int timeoutMs, boolean binary) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
            if (formBody != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                byte[] b = formBody.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream o = c.getOutputStream()) { o.write(b); }
            }
            Resp r = new Resp();
            r.status = c.getResponseCode();
            r.retryAfter = c.getHeaderField("Retry-After");
            r.contentType = c.getContentType();
            InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                try (InputStream i = in) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = i.read(buf)) > 0) {
                        bo.write(buf, 0, n);
                        if (bo.size() > ART_MAX_BYTES) throw new IOException("response too large");
                    }
                    if (binary) r.raw = bo.toByteArray(); else r.body = new String(bo.toByteArray(), StandardCharsets.UTF_8);
                }
            }
            return r;
        } finally { c.disconnect(); }
    }

    // ---------------------------------------------------------------- Uç noktalar

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static Http.Res page(int status, String title, String bodyHtml) {
        return Http.Res.html(status, "<!doctype html><html lang=\"tr\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + esc(title) + "</title><style>body{font:22px system-ui,sans-serif;background:#111;color:#eee;padding:48px}code{background:#222;padding:2px 6px;border-radius:4px}a{color:#1db954}</style></head><body><h1>"
                + esc(title) + "</h1>" + bodyHtml + "</body></html>");
    }

    private static String b64url(byte[] b) { return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING); }

    private String authUrl() throws Exception {
        SecureRandom rnd = new SecureRandom();
        byte[] v = new byte[48], s = new byte[16];
        rnd.nextBytes(v); rnd.nextBytes(s);
        String verifier = b64url(v), state = b64url(s);
        String challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        long now = System.currentTimeMillis();
        synchronized (pending) {
            Iterator<Pending> it = pending.values().iterator();
            while (it.hasNext()) if (now - it.next().at > 600000) it.remove();
            pending.put(state, new Pending(verifier, now));
        }
        return "https://accounts.spotify.com/authorize?client_id=" + enc(clientId()) + "&response_type=code&redirect_uri=" + enc(REDIRECT)
                + "&scope=" + enc(SCOPES) + "&code_challenge_method=S256&code_challenge=" + enc(challenge) + "&state=" + enc(state);
    }

    private void kick() {
        Hub h = hub;
        if (h == null) return;
        h.io().execute(this::fetchUser);
        schedule(0);
    }

    @Override public Http.Res handle(Http.Req req) {
        String p = req.path;
        boolean get = "GET".equals(req.method);
        if (get && "/auth/spotify".equals(p)) {
            if (clientId().isEmpty()) return page(500, "Spotify yapılandırılmadı",
                    "<p>Uygulama derlenirken <code>SPOTIFY_CLIENT_ID</code> (.env) tanımlı değildi.</p><p>Redirect URI: <code>" + esc(REDIRECT) + "</code></p>");
            try { return Http.Res.redirect(authUrl()).header("Cache-Control", "no-store"); }
            catch (Exception e) { return page(500, "Hata", "<p>" + esc(String.valueOf(e.getMessage())) + "</p>"); }
        }
        if (get && "/auth/spotify/callback".equals(p)) {
            String err = req.q("error");
            if (err != null) return page(400, "Spotify yetkilendirme reddedildi", "<p>" + esc(err) + "</p>");
            String code = req.q("code"), state = req.q("state");
            Pending pd;
            synchronized (pending) { pd = state == null ? null : pending.remove(state); }
            if (pd == null || code == null) return page(400, "Spotify bağlantısı başarısız", "<p>Geçersiz veya süresi dolmuş state</p><p><a href=\"/auth/spotify\">Tekrar dene</a></p>");
            try {
                Map<String, String> m = new LinkedHashMap<>();
                m.put("grant_type", "authorization_code");
                m.put("code", code);
                m.put("redirect_uri", REDIRECT);
                m.put("client_id", clientId());
                m.put("code_verifier", pd.verifier);
                applyTokenResponse(tokenRequest(m));
            } catch (IOException e) {
                return page(400, "Spotify bağlantısı başarısız", "<p>" + esc(e.getMessage()) + "</p><p><a href=\"/auth/spotify\">Tekrar dene</a></p>");
            }
            kick();
            return page(200, "Spotify bağlandı", "<p>Spotify bağlandı, bu sekmeyi kapatabilirsin.</p>");
        }
        if (get && "/api/spotify/status".equals(p)) {
            return Http.Res.json(Json.obj("configured", !clientId().isEmpty(), "authorized", hasToken() && !unauthorized, "user", user,
                    "lastPollAt", lastPollAt == 0 ? null : (Object) lastPollAt, "lastHttp", lastHttp, "lastError", lastError,
                    "rateLimitedUntil", rateLimitedUntil > System.currentTimeMillis() ? (Object) rateLimitedUntil : null).toString());
        }
        if ("POST".equals(req.method) && "/api/spotify/token".equals(p)) return importToken(req);
        if ("POST".equals(req.method) && "/api/spotify/reconnect".equals(p)) {
            reconnect();
            return Http.Res.json("{\"ok\":true}");
        }
        if (get && "/api/art".equals(p)) return art(req.q("u"));
        return null;
    }

    private Http.Res importToken(Http.Req req) {
        Hub h = hub;
        if (h == null) return Http.Res.error(503, "not started");
        JSONObject body;
        try { body = new JSONObject(req.body.trim().isEmpty() ? "{}" : req.body); }
        catch (JSONException e) { return Http.Res.error(400, "invalid json"); }
        String k = req.q("k");
        if (k == null) k = body.optString("k", null);
        String key = h.settings().pushKey();
        if (k == null || key.isEmpty() || !constEq(k, key)) return Http.Res.error(403, "forbidden");
        String refreshTok = body.optString("refresh_token", "");
        if (refreshTok.isEmpty()) return Http.Res.error(400, "refresh_token required");
        JSONObject t = new JSONObject();
        Json.put(t, "access_token", body.optString("access_token", ""));
        Json.put(t, "refresh_token", refreshTok);
        Json.put(t, "expires_at", body.optLong("expires_at", 0));
        synchronized (tokenLock) { token = t; saveTokenLocked(); }
        unauthorized = false;
        kick();
        return Http.Res.json("{\"ok\":true}");
    }

    private static boolean constEq(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private Http.Res art(String u) {
        if (u == null || !u.startsWith(ART_PREFIX)) return Http.Res.error(400, "only i.scdn.co allowed");
        Art hit;
        synchronized (artCache) { hit = artCache.get(u); }
        if (hit == null) {
            try {
                Resp r = http("GET", u, null, null, 10000, true);
                if (r.status < 200 || r.status >= 300 || r.raw == null) return Http.Res.error(502, "upstream " + r.status);
                hit = new Art(r.contentType == null ? "image/jpeg" : r.contentType, r.raw);
            } catch (IOException e) { return Http.Res.error(502, "upstream error"); }
            synchronized (artCache) { artCache.put(u, hit); }
        }
        return Http.Res.bytes(hit.type, hit.buf).header("Cache-Control", "max-age=86400");
    }
}
