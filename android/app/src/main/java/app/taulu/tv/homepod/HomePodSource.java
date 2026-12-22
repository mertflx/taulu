package app.taulu.tv.homepod;

import android.util.Log;

import app.taulu.tv.core.Http;
import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Json;
import app.taulu.tv.core.Source;
import app.taulu.tv.lyrics.Lyrics;
import app.taulu.tv.video.VideoFinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * "Şimdi çalıyor" bilgisini doğrudan HomePod'dan alır (AirPlay MRP tüneli, Spotify Web API'ye gerek yok).
 * HomePod'a kalıcı bir uzaktan kontrol oturumu açar, MRP mesajlarını MrpState'e verir ve
 * docs/music-contract.md alanlarıyla Hub.patchMusic yapar. Kapak: Spotify oEmbed (kimlik doğrulamasız),
 * söz: LRCLIB (Lyrics). Bu kaynak geçerli bir şarkı bildirdiği sürece Hub.musicOwnedByHomePod() true olur
 * ve SpotifySource yoklamayı durdurur.
 */
public final class HomePodSource implements Source, Http.Route {
    private static final String TAG = "Taulu";
    private static final int PORT = 7000;
    private static final long TICK_MS = 1000, RESYNC_MS = 5000, OWN_MS = 15000;
    private static final long SEEK_TOLERANCE_MS = 1500;
    /** YouTube klibi arka planı kapalı (TV'de kastırıyordu): klip aranmaz, music.videoId hep null. */
    private static final boolean VIDEO_FEATURE = false;

    private final app.taulu.tv.spotify.SpotifySource spotify; // yalnızca sıradaki şarkıyı öğrenmek için (şarkı başına 1 istek)
    private volatile Hub hub;
    private volatile boolean stopped = true;
    private ScheduledExecutorService exec;
    private Lyrics lyrics;

    // Yalnızca exec iş parçacığında
    private HomePodSession session;
    private String sessionHost;
    private long nextConnectAt;
    private int failures;
    private MrpState state = new MrpState();   // stateLock ile korunur
    private final Object stateLock = new Object();
    private volatile boolean dirty;

    private boolean hasLast;
    private String lastKey;
    private boolean lastPlaying;
    private long lastProgress, lastSampled, lastEmitAt;
    private volatile String currentKey;
    private String lastCoverFor;

    // Tanılama
    private volatile String status = "başlamadı";
    private volatile long lastMessageAt;

    public HomePodSource(app.taulu.tv.spotify.SpotifySource spotify) { this.spotify = spotify; }

    @Override public synchronized void start(Hub h) {
        hub = h;
        stopped = false;
        lyrics = new Lyrics(h.dataDir());
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "taulu-homepod"); t.setDaemon(true); return t;
        });
        exec.scheduleWithFixedDelay(this::tick, 500, TICK_MS, TimeUnit.MILLISECONDS);
    }

    @Override public synchronized void stop() {
        stopped = true;
        if (exec != null) exec.shutdownNow();
        HomePodSession s = session;
        if (s != null) s.close();
    }

    public String status() { return status; }
    public long lastMessageAt() { return lastMessageAt; }

    /** Elle yenileme: oturumu kapatıp hemen yeniden bağlanır. */
    public void reconnect() {
        ScheduledExecutorService e = exec;
        if (e == null) return;
        e.execute(() -> {
            closeSession("elle yenileme");
            nextConnectAt = 0;
            failures = 0;
            hasLast = false;
            String k = currentKey;
            if (k != null && lyrics != null) lyrics.forget(k);
        });
    }

    @Override public Http.Res handle(Http.Req req) {
        if ("POST".equals(req.method) && "/api/homepod/reconnect".equals(req.path)) {
            reconnect();
            return Http.Res.json("{\"ok\":true}");
        }
        if ("GET".equals(req.method) && "/api/lyrics/lookup".equals(req.path)) {
            // Tanılama: önbelleği kullanmadan söz araması (?title=&artist=&dur=sn)
            try {
                String t = req.q("title"), ar = req.q("artist");
                long d = 0;
                try { d = Long.parseLong(req.q("dur")) * 1000L; } catch (Exception ignored) { }
                JSONObject r = new Lyrics(hub.dataDir()).get(null, t, ar, "", d);
                JSONArray ls = r == null ? null : r.optJSONArray("lines");
                return Http.Res.json(Json.obj("found", r != null, "synced", r != null && r.optBoolean("synced"),
                        "source", r == null ? null : r.optString("source"), "lines", ls == null ? 0 : ls.length()).toString());
            } catch (Exception e) {
                return Http.Res.error(502, String.valueOf(e.getMessage()));
            }
        }
        if ("GET".equals(req.method) && "/api/homepod/status".equals(req.path)) {
            long at = lastMessageAt;
            return Http.Res.json(Json.obj("status", status, "host", sessionHost,
                    "lastMessageAt", at == 0 ? null : (Object) at).toString());
        }
        return null;
    }

    // ------------------------------------------------------------------ Döngü

    private void tick() {
        try {
            if (stopped) return;
            String host = findHomePod();
            if (session != null && (session.isClosed() || host == null || !host.equals(sessionHost))) {
                closeSession(session.isClosed() ? "bağlantı koptu" : "alıcı değişti");
            }
            if (session == null) {
                if (host == null) { status = "HomePod bulunamadı"; return; }
                if (System.currentTimeMillis() >= nextConnectAt) connect(host);
                return;
            }
            publish();
        } catch (Throwable t) {
            Log.w(TAG, "HomePod döngü hatası", t);
        }
    }

    private void connect(String host) {
        status = "bağlanıyor " + host;
        synchronized (stateLock) { state = new MrpState(); }
        final HomePodSession s = new HomePodSession(host, PORT, "Taulu", new HomePodSession.Listener() {
            @Override public void onMessage(byte[] m) {
                lastMessageAt = System.currentTimeMillis();
                try { synchronized (stateLock) { state.handle(m); } dirty = true; }
                catch (IOException ignored) { }
            }
            @Override public void onClosed(Exception e) {
                if (e != null) Log.i(TAG, "HomePod oturumu kapandı: " + e.getMessage());
            }
        });
        try {
            s.open();
            session = s;
            sessionHost = host;
            failures = 0;
            status = "bağlı " + host;
            Log.i(TAG, "HomePod MRP bağlandı: " + host);
        } catch (IOException e) {
            failures++;
            long wait = Math.min(60000L, 3000L * (1L << Math.min(failures, 5)));
            nextConnectAt = System.currentTimeMillis() + wait;
            status = "bağlanamadı: " + e.getMessage();
            Log.w(TAG, "HomePod bağlanamadı (" + failures + "): " + e.getMessage());
        }
    }

    private void closeSession(String why) {
        HomePodSession s = session;
        session = null;
        sessionHost = null;
        if (s != null) {
            s.close();
            Log.i(TAG, "HomePod oturumu kapatıldı: " + why);
        }
        nextConnectAt = System.currentTimeMillis() + 2000;
        Hub h = hub;
        if (h != null) h.setMusicOwnedByHomePod(0);
        if (hasLast && lastPlaying && h != null) h.patchMusic(Json.obj("isPlaying", false));
        hasLast = false;
    }

    /** Hub durumundaki AirPlay alıcıları arasından HomePod'un IP'si (önce etkin olan). */
    private String findHomePod() {
        Hub h = hub;
        if (h == null) return null;
        try {
            JSONObject st = new JSONObject(h.serialize());
            JSONObject a = st.optJSONObject("airplay");
            JSONArray rs = a == null ? null : a.optJSONArray("receivers");
            if (rs == null) return sessionHost;
            String any = null;
            for (int i = 0; i < rs.length(); i++) {
                JSONObject r = rs.optJSONObject(i);
                if (r == null) continue;
                String ip = r.optString("ip", "");
                if (ip.isEmpty()) continue;
                boolean homepod = r.optString("model", "").startsWith("AudioAccessory");
                if (!homepod) continue;
                if (r.optBoolean("active")) return ip;
                if (any == null) any = ip;
            }
            return any != null ? any : sessionHost;
        } catch (Exception e) {
            return sessionHost;
        }
    }

    // ------------------------------------------------------------------ Yayın

    private void publish() {
        MrpState.Snapshot s;
        synchronized (stateLock) { s = state.snapshot(); }
        dirty = false;
        Hub h = hub;
        if (h == null) return;
        long now = System.currentTimeMillis();
        if (!s.valid || s.title == null || s.title.isEmpty()) {
            h.setMusicOwnedByHomePod(0);
            if (hasLast && lastPlaying) {
                h.patchMusic(Json.obj("isPlaying", false));
                lastPlaying = false;
            }
            return;
        }
        // Spotify kaynağını sustur (aynı veriyi ikinci kez, kısıtlanan API'den çekmesin)
        h.setMusicOwnedByHomePod(now + OWN_MS);

        String spotifyId = spotifyTrackId(s.contentIdentifier);
        String artist = Lyrics.cleanArtist(s.artist);
        String key = spotifyId != null ? spotifyId : "hp-" + Integer.toHexString((s.title + "|" + s.artist + "|" + s.album).hashCode());
        long progress = Double.isNaN(s.positionSec) ? 0 : Math.max(0, Math.round(s.positionSec * 1000));
        long duration = Double.isNaN(s.durationSec) ? 0 : Math.round(s.durationSec * 1000);
        boolean playing = s.playing;

        boolean trackChanged = !hasLast || !key.equals(lastKey);
        boolean emit = trackChanged || playing != lastPlaying;
        if (!emit) {
            long expected = lastProgress + (lastPlaying ? now - lastSampled : 0);
            if (Math.abs(expected - progress) > SEEK_TOLERANCE_MS) emit = true;
            else if (playing && now - lastEmitAt >= RESYNC_MS) emit = true;
        }
        if (!emit) return;

        JSONObject m = Json.obj(
                "source", "homepod",
                "trackId", key,
                "title", s.title,
                "artist", artist,
                "album", s.album == null ? "" : s.album,
                "durationMs", duration,
                "isPlaying", playing,
                "progressMs", progress,
                "sampledAt", now);
        if (trackChanged) {
            Json.put(m, "coverUrl", null);
            Json.put(m, "lyrics", null);
            Json.put(m, "lyricsStatus", "loading");
            Json.put(m, "videoId", null);
            Json.put(m, "videoCandidates", null);
            Json.put(m, "videoStatus", VIDEO_FEATURE ? "loading" : "none");
            Json.put(m, "device", Json.obj("id", null, "name", "HomePod", "type", "Speaker", "volume", null));
            currentKey = key;
        }
        h.patchMusic(m);
        hasLast = true; lastKey = key; lastPlaying = playing;
        lastProgress = progress; lastSampled = now; lastEmitAt = now;
        if (trackChanged) {
            loadLyrics(key, s.title, artist, s.album, duration);
            if (VIDEO_FEATURE) loadVideo(key, s.title, artist, duration);
            prefetchNext();
            if (spotifyId != null && !spotifyId.equals(lastCoverFor)) { lastCoverFor = spotifyId; loadCover(key, spotifyId); }
        }
    }

    /** "spotify:track:09nTES713tbfeOh5BQWF61#86AD..." → "09nTES713tbfeOh5BQWF61" */
    static String spotifyTrackId(String contentId) {
        if (contentId == null) return null;
        String p = "spotify:track:";
        int i = contentId.indexOf(p);
        if (i < 0) return null;
        String rest = contentId.substring(i + p.length());
        int end = 0;
        while (end < rest.length() && Character.isLetterOrDigit(rest.charAt(end))) end++;
        return end >= 10 ? rest.substring(0, end) : null;
    }

    // ------------------------------------------------------------------ Kapak + söz (kendi iş parçacıklarında)

    private void loadCover(final String key, final String spotifyId) {
        Thread t = new Thread(() -> {
            String url = null;
            try {
                String body = httpGet("https://open.spotify.com/oembed?url=" + URLEncoder.encode("spotify:track:" + spotifyId, "UTF-8"));
                String thumb = new JSONObject(body).optString("thumbnail_url", "");
                // .../image/ab67616d00001e02<hash> → i.scdn.co/image/ab67616d0000b273<hash> (640 px, kapak vekiline uygun)
                int i = thumb.indexOf("/image/");
                String img = i < 0 ? "" : thumb.substring(i + 7);
                if (img.startsWith("ab67616d0000") && img.length() > 16) {
                    url = "https://i.scdn.co/image/ab67616d0000b273" + img.substring(16);
                } else if (!img.isEmpty()) {
                    url = "https://i.scdn.co/image/" + img;
                }
            } catch (Exception e) {
                Log.i(TAG, "kapak alınamadı: " + e.getMessage());
            }
            Hub h = hub;
            if (url == null || h == null || stopped || !key.equals(currentKey)) return;
            try { h.patchMusic(Json.obj("coverUrl", "/api/art?u=" + URLEncoder.encode(url, "UTF-8"))); }
            catch (java.io.UnsupportedEncodingException ignored) { }
        }, "taulu-hp-cover");
        t.setDaemon(true);
        t.start();
    }

    /** YouTube'da resmi klibi arar; bulunursa music.videoId (+ yedek adaylar) yayınlanır. */
    private void loadVideo(final String key, final String title, final String artist, final long dur) {
        Thread t = new Thread(() -> {
            JSONArray ids = new JSONArray();
            try {
                java.util.Locale tr = new java.util.Locale("tr");
                String want = title.toLowerCase(tr).replaceAll("\\s*[(\\[].*$", "").trim();
                for (VideoFinder.Candidate c : VideoFinder.find(title, artist, dur)) {
                    // ilk aday her zaman; yedekler yalnızca aynı şarkının klibiyse (başka şarkının videosu oynamasın)
                    if (ids.length() == 0 || (!want.isEmpty() && c.title.toLowerCase(tr).contains(want))) ids.put(c.id);
                }
            } catch (Exception e) {
                Log.i(TAG, "klip aranamadı: " + e.getMessage());
            }
            Hub h = hub;
            if (h == null || stopped || !key.equals(currentKey)) return;
            if (ids.length() == 0) { h.patchMusic(Json.obj("videoStatus", "none")); return; }
            h.patchMusic(Json.obj("videoId", ids.optString(0), "videoCandidates", ids, "videoStatus", "ok"));
        }, "taulu-hp-video");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Sıradaki 2 şarkının sözlerini ve klibini şimdiden arar (Lyrics + VideoFinder önbelleğe alır); o şarkı
     * başladığında ikisi de anında hazır olur. Spotify kısıtlıyken sessizce hiçbir şey yapmaz.
     */
    private void prefetchNext() {
        final app.taulu.tv.spotify.SpotifySource sp = spotify;
        final Lyrics ly = lyrics;
        if (sp == null || ly == null) return;
        Thread t = new Thread(() -> {
            for (JSONObject n : sp.fetchQueue(2)) {
                if (stopped) return;
                String id = n.optString("id"), title = n.optString("title"), artist = Lyrics.cleanArtist(n.optString("artist"));
                long dur = n.optLong("durationMs");
                if (title.isEmpty()) continue;
                if (VIDEO_FEATURE) try { VideoFinder.find(title, artist, dur); } catch (Exception ignored) { }
                try { if (!id.isEmpty()) ly.get(id, title, artist, n.optString("album"), dur); } catch (Exception ignored) { }
                Log.i(TAG, "ön yüklendi: " + title + " / " + artist);
            }
        }, "taulu-hp-prefetch");
        t.setDaemon(true);
        t.start();
    }

    private void loadLyrics(final String key, final String title, final String artist, final String album, final long dur) {
        fetchLyrics(key, title, artist, album, dur, 1);
    }

    private void fetchLyrics(final String key, final String title, final String artist, final String album,
                             final long dur, final int attempt) {
        final Lyrics ly = lyrics;
        if (ly == null) return;
        Thread t = new Thread(() -> {
            JSONObject res = null;
            boolean failed = false;
            try { res = ly.get(key, title, artist, album, dur); }
            catch (Throwable e) { failed = true; Log.i(TAG, "söz getirilemedi (" + attempt + "): " + e.getMessage()); }
            Hub h = hub;
            if (stopped || h == null || !key.equals(currentKey)) return;
            if (failed && attempt < 3) {
                ScheduledExecutorService e = exec;
                if (e != null) {
                    try {
                        e.schedule(() -> { if (key.equals(currentKey)) fetchLyrics(key, title, artist, album, dur, attempt + 1); },
                                5000L * attempt, TimeUnit.MILLISECONDS);
                        return;
                    } catch (RuntimeException ignored) { }
                }
            }
            h.patchMusic(Json.obj("lyrics", res, "lyricsStatus", res != null ? "ok" : "none"));
        }, "taulu-hp-lyrics");
        t.setDaemon(true);
        t.start();
    }

    private static String httpGet(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", "Taulu/0.1");
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) {
                    bo.write(b, 0, n);
                    if (bo.size() > 1024 * 1024) throw new IOException("yanıt çok büyük");
                }
                return new String(bo.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally { c.disconnect(); }
    }
}
