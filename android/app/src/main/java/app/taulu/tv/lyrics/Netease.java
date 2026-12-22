package app.taulu.tv.lyrics;

import app.taulu.tv.core.Json;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * NetEase Cloud Music (resmi olmayan web API'si) — LRCLIB'de senkronlu söz yoksa ikinci kaynak.
 * 3th Spotify / AestheticsLyrics netease.ts'in sadeleştirilmiş portu: arama → süresi tutan en fazla 3 aday →
 * /api/song/lyric/v1 içindeki satır zamanlı LRC. Hata olursa sessizce null (LRCLIB sonucu kullanılır).
 */
final class Netease {
    private Netease() { }

    private static final String BASE = "https://music.163.com";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36";
    private static final int MAX_GAP_S = 3, MAX_CANDIDATES = 3, MIN_TIMED_LINES = 3;
    private static final Locale TR = new Locale("tr");
    /** Çince künye satırları (söz yazarı, besteci, aranje...) — sözden sayılmaz. */
    private static final Pattern CREDIT = Pattern.compile("^\\s*(作词|作曲|编曲|制作|混音|母带|出品|监制|吉他|和声|录音|发行|词|曲|OP|SP)\\s*[:：].*");

    /** Senkronlu sonuç {synced:true, lines, source:"netease"} ya da null. */
    static JSONObject find(String title, String artists, long durationMs) {
        try {
            String primary = artists == null ? "" : artists.split(",")[0].trim();
            String terms = (cleanTitle(title) + " " + primary).trim();
            JSONObject search = get("/api/cloudsearch/pc?s=" + enc(terms) + "&type=1&offset=0&limit=10");
            JSONObject result = search == null ? null : search.optJSONObject("result");
            JSONArray songs = result == null ? null : result.optJSONArray("songs");
            if (songs == null) return null;

            String wantTitle = norm(cleanTitle(title));
            String[] wantArtists = artists == null ? new String[0] : artists.split(",");
            long dur = Math.round(durationMs / 1000.0);
            int tried = 0;
            for (int i = 0; i < songs.length() && tried < MAX_CANDIDATES; i++) {
                JSONObject s = songs.optJSONObject(i);
                if (s == null) continue;
                String name = norm(cleanTitle(s.optString("name", "")));
                if (name.isEmpty() || !(name.equals(wantTitle) || name.contains(wantTitle) || wantTitle.contains(name))) continue;
                long sd = Math.round(s.optLong("dt", 0) / 1000.0);
                if (dur > 0 && (sd <= 0 || Math.abs(sd - dur) > MAX_GAP_S)) continue;
                if (!artistMatches(s.optJSONArray("ar"), wantArtists)) continue;
                tried++;
                JSONObject ly = get("/api/song/lyric/v1?id=" + s.optLong("id") + "&lv=-1&kv=-1&tv=-1&rv=-1&yv=-1&ytv=-1&yrv=-1");
                JSONObject lrc = ly == null ? null : ly.optJSONObject("lrc");
                String text = lrc == null ? "" : lrc.optString("lyric", "");
                JSONObject out = fromLrc(text);
                if (out != null) return out;
            }
        } catch (Exception ignored) { }
        return null;
    }

    static JSONObject fromLrc(String text) {
        List<LrcParser.Line> lines = LrcParser.parse(text);
        JSONArray arr = new JSONArray();
        int timed = 0;
        for (LrcParser.Line l : lines) {
            if (CREDIT.matcher(l.line).matches()) continue;
            if (!l.line.isEmpty() && l.t > 0) timed++;
            arr.put(Json.obj("t", l.t, "line", l.line));
        }
        if (timed < MIN_TIMED_LINES) return null;
        return Json.obj("synced", true, "lines", arr, "source", "netease");
    }

    private static boolean artistMatches(JSONArray ar, String[] want) {
        if (want.length == 0) return true;
        if (ar == null) return false;
        for (int i = 0; i < ar.length(); i++) {
            JSONObject a = ar.optJSONObject(i);
            if (a == null) continue;
            String n = norm(a.optString("name", ""));
            if (n.isEmpty()) continue;
            for (String w : want) {
                String nw = norm(w);
                if (!nw.isEmpty() && (n.equals(nw) || n.contains(nw) || nw.contains(n))) return true;
            }
        }
        return false;
    }

    /** "(Remastered)", "[Live]", " - Radio Edit", "feat." kuyrukları atılır. */
    static String cleanTitle(String t) {
        if (t == null) return "";
        String s = t.replaceAll("\\s*[(\\[].*?[)\\]]", "");
        s = s.replaceAll("(?i)\\s+(feat\\.?|ft\\.?)\\s.*$", "");
        int dash = s.indexOf(" - ");
        if (dash > 0) s = s.substring(0, dash);
        return s.trim();
    }

    /** Türkçe duyarlı küçük harf + aksan/noktalama temizliği (karşılaştırma için). */
    static String norm(String s) {
        if (s == null) return "";
        String l = s.toLowerCase(TR).replace('ı', 'i');
        l = Normalizer.normalize(l, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return l.replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (java.io.UnsupportedEncodingException e) { return ""; }
    }

    private static JSONObject get(String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + path).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(6000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Referer", "https://music.163.com/");
        c.setRequestProperty("Accept", "application/json");
        try {
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                JSONObject j = new JSONObject(Json.readAll(in));
                return j.optInt("code", 0) == 200 ? j : null;
            } catch (JSONException e) {
                return null;
            }
        } finally { c.disconnect(); }
    }
}
