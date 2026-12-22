package app.taulu.tv.lyrics;

import app.taulu.tv.core.Json;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** LRCLIB'den şarkı sözü (senkronlu LRC öncelikli). Bellek LRU(50) + disk önbelleği filesDir/lyrics/. server/lyrics.js portu. */
public final class Lyrics {
    private static final String UA = "Taulu/0.1 (home dashboard)";
    private static final int LRU_MAX = 50;

    private static final long NEGATIVE_TTL_MS = 30 * 60000L; // "söz yok"/senkronsuz sonuç bellekte 30 dk; "söz yok" diske hiç yazılmaz
    private static final long UNSYNCED_RETRY_MS = 10 * 60000L; // diskteki senkronsuz kayıt 10 dk sonra senkronlu sürüm için yeniden aranır

    private static final class Holder {
        final JSONObject lyrics; final long at;
        Holder(JSONObject l) { lyrics = l; at = System.currentTimeMillis(); }
        boolean fresh() { return (lyrics != null && lyrics.optBoolean("synced")) || System.currentTimeMillis() - at < NEGATIVE_TTL_MS; }
    }

    private final File dir;
    private final LinkedHashMap<String, Holder> lru = new LinkedHashMap<String, Holder>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Holder> e) { return size() > LRU_MAX; }
    };

    public Lyrics(File filesDir) { this.dir = new File(filesDir, "lyrics"); }

    private File fileFor(String id) { return new File(dir, id.replaceAll("[^\\w-]", "_") + ".json"); }

    /** Bir şarkının bellek + disk önbelleğini siler (elle yenilemede sözler yeniden getirilsin). */
    public void forget(String trackId) {
        if (trackId == null || trackId.isEmpty()) return;
        synchronized (lru) { lru.remove(trackId); }
        //noinspection ResultOfMethodCallIgnored
        fileFor(trackId).delete();
    }

    /** Sonuç: {synced, lines:[{t,line}], source} ya da null (söz yok). Ağ hatasında IOException. Engelleyicidir (io havuzunda çağırın). */
    public JSONObject get(String trackId, String title, String artist, String album, long durationMs) throws IOException {
        if (trackId != null && !trackId.isEmpty()) {
            synchronized (lru) {
                Holder h = lru.get(trackId);
                if (h != null && h.fresh()) return h.lyrics;
            }
            String txt = Json.readFile(fileFor(trackId));
            if (txt != null) {
                try {
                    JSONObject j = new JSONObject(txt);
                    JSONObject ly = j.optJSONObject("lyrics");
                    // Eski "söz yok" kayıtları yok sayılır; senkronsuz kayıt 1 saatten eskiyse senkronlu sürüm için yeniden aranır
                    boolean staleUnsynced = ly != null && !ly.optBoolean("synced")
                            && System.currentTimeMillis() - fileFor(trackId).lastModified() > UNSYNCED_RETRY_MS;
                    if (ly != null && !staleUnsynced) {
                        synchronized (lru) { lru.put(trackId, new Holder(ly)); }
                        return ly;
                    }
                } catch (JSONException ignored) { /* bozuk önbellek: yeniden getir */ }
            }
        }
        JSONObject res = fetchRemote(title, artist, album, durationMs);
        if (trackId != null && !trackId.isEmpty()) {
            synchronized (lru) { lru.put(trackId, new Holder(res)); }
            if (res != null) Json.writeFileAtomic(fileFor(trackId), Json.obj("lyrics", res).toString());
        }
        return res;
    }

    private static JSONObject fromRecord(JSONObject rec) {
        if (rec == null) return null;
        String synced = rec.isNull("syncedLyrics") ? "" : rec.optString("syncedLyrics", "");
        if (!synced.isEmpty()) {
            List<LrcParser.Line> lines = LrcParser.parse(synced);
            if (!lines.isEmpty()) {
                JSONArray arr = new JSONArray();
                for (LrcParser.Line l : lines) arr.put(Json.obj("t", l.t, "line", l.line));
                return Json.obj("synced", true, "lines", arr, "source", "lrclib");
            }
        }
        String plain = rec.isNull("plainLyrics") ? "" : rec.optString("plainLyrics", "");
        if (!plain.isEmpty()) {
            JSONArray arr = new JSONArray();
            boolean any = false;
            for (String l : plain.split("\r?\n", -1)) {
                String s = l.trim();
                if (!s.isEmpty()) any = true;
                arr.put(Json.obj("t", 0, "line", s));
            }
            if (any) return Json.obj("synced", false, "lines", arr, "source", "lrclib");
        }
        return null;
    }

    /** 404 → null; diğer hata → IOException. */
    private static Object getJson(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", UA);
        try {
            int code = c.getResponseCode();
            if (code == 404) return null;
            if (code < 200 || code >= 300) throw new IOException("lrclib " + code);
            try (InputStream in = c.getInputStream()) {
                String body = Json.readAll(in).trim();
                try {
                    return body.startsWith("[") ? new JSONArray(body) : new JSONObject(body);
                } catch (JSONException e) { throw new IOException("lrclib json", e); }
            }
        } finally { c.disconnect(); }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (java.io.UnsupportedEncodingException e) { return ""; }
    }

    /** "UZI • Video Mevcut" / "UZI · Video available" gibi Spotify eklerini atar. */
    public static String cleanArtist(String a) {
        if (a == null) return "";
        String s = a;
        for (String sep : new String[]{" • ", " · "}) {
            int i = s.indexOf(sep);
            if (i > 0) s = s.substring(0, i);
        }
        return s.trim();
    }

    private static boolean hasSynced(JSONObject r) {
        return r != null && !r.isNull("syncedLyrics") && !r.optString("syncedLyrics", "").trim().isEmpty();
    }

    private static boolean hasPlain(JSONObject r) {
        return r != null && !r.isNull("plainLyrics") && !r.optString("plainLyrics", "").trim().isEmpty();
    }

    /** Listede süresi tutan (±gap sn) ilk senkronlu kayıt. */
    private static JSONObject firstSynced(Object list, long dur, int gap) {
        if (!(list instanceof JSONArray)) return null;
        JSONArray a = (JSONArray) list;
        for (int i = 0; i < a.length(); i++) {
            JSONObject r = a.optJSONObject(i);
            if (hasSynced(r) && durWithin(r, dur, gap)) {
                JSONObject res = fromRecord(r);
                if (res != null && res.optBoolean("synced")) return res;
            }
        }
        return null;
    }

    /**
     * Senkronlu söz HER ZAMAN önceliklidir; senkronsuz (düz) metin yalnızca hiçbir kaynakta senkronlu sürüm
     * yoksa döner. Sıra: LRCLIB get → LRCLIB parça+sanatçı araması → LRCLIB serbest arama → NetEase →
     * LRCLIB'de süresi biraz farklı (±6 sn) senkronlu kayıt → düz metin.
     * (Eskiden get'in düz metni bulununca hemen dönülüyordu; aramada senkronlu kayıt olsa bile görülmüyordu.)
     */
    private static JSONObject fetchRemote(String title, String artistRaw, String album, long durationMs) throws IOException {
        String artists = cleanArtist(artistRaw);
        String artist = artists.split(",")[0].trim();
        String q = "track_name=" + enc(title) + "&artist_name=" + enc(artist);
        long dur = Math.round(durationMs / 1000.0);
        String g = q;
        if (album != null && !album.isEmpty()) g += "&album_name=" + enc(album);
        if (dur > 0) g += "&duration=" + dur;

        JSONObject plain = null;
        IOException netErr = null;
        Object rec = null, list = null, free = null;

        try { rec = getJson("https://lrclib.net/api/get?" + g); } catch (IOException e) { netErr = e; }
        if (rec instanceof JSONObject) {
            JSONObject r = fromRecord((JSONObject) rec);
            if (r != null && r.optBoolean("synced")) return r;
            if (r != null) plain = r;
        }

        try { list = getJson("https://lrclib.net/api/search?" + q); } catch (IOException e) { netErr = e; }
        JSONObject res = firstSynced(list, dur, 3);
        if (res != null) return res;

        try { free = getJson("https://lrclib.net/api/search?q=" + enc(title + " " + artist)); } catch (IOException e) { netErr = e; }
        res = firstSynced(free, dur, 3);
        if (res != null) return res;

        res = Netease.find(title, artists, durationMs);
        if (res != null) return res;

        // Süresi birkaç saniye farklı sürüm (ör. radyo/klip kesimi) — düz metinden iyidir
        res = firstSynced(list, dur, 6);
        if (res == null) res = firstSynced(free, dur, 6);
        if (res != null) return res;

        if (plain == null && list instanceof JSONArray) {
            JSONArray a = (JSONArray) list;
            for (int i = 0; i < a.length() && plain == null; i++) {
                JSONObject r = a.optJSONObject(i);
                if (hasPlain(r) && durWithin(r, dur, 3)) plain = fromRecord(r);
            }
        }
        if (plain == null && netErr != null && rec == null && list == null && free == null) throw netErr;
        return plain;
    }

    private static boolean durWithin(JSONObject r, long dur, int gap) {
        return dur <= 0 || Math.abs(r.optDouble("duration", 0) - dur) <= gap;
    }

}
