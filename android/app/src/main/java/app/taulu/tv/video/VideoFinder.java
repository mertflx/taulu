package app.taulu.tv.video;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Finds the official YouTube music video of a song without an API key by reading the
 * ytInitialData blob of the public search page. Pure Java (no android.* imports); uses a
 * tiny built-in JSON parser so it behaves identically on desktop and Android.
 */
public final class VideoFinder {

    public static final class Candidate {
        public final String id, title, channel;
        public final int lengthSec;
        public final int score;

        public Candidate(String id, String title, String channel, int lengthSec, int score) {
            this.id = id;
            this.title = title;
            this.channel = channel;
            this.lengthSec = lengthSec;
            this.score = score;
        }

        @Override
        public String toString() {
            return id + " [" + score + "] " + title + " | " + channel + " | " + lengthSec + "s";
        }
    }

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0 Safari/537.36";
    private static final int MAX_BODY = 4 * 1024 * 1024;
    private static final int MAX_RESULTS = 5;
    private static final int MIN_SCORE = 60;
    private static final Locale TR = new Locale("tr");

    private static final String[] REJECT = {
            "lyrics", "lyric", "sozleri", "slowed", "reverb", "sped up", "speed up", "nightcore",
            "8d", "remix", "cover", "karaoke", "instrumental", "live", "canli", "konser",
            "reaction", "tepki", "1 hour", "1 saat", "shorts", "visualizer", "audio", "teaser",
            "trailer", "fragman"
    };
    private static final String[] OFFICIAL = {"official video", "official music video", "music video", "klip"};

    private static final Map<String, List<Candidate>> CACHE =
            new LinkedHashMap<String, List<Candidate>>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<Candidate>> e) {
                    return size() > 50;
                }
            };

    private VideoFinder() {}

    /** Blocking network call. Best-first, max 5, empty if nothing acceptable. */
    public static List<Candidate> find(String title, String artist, long durationMs) throws IOException {
        if (title == null) title = "";
        String firstArtist = firstArtist(artist);
        String key = norm(title) + "|" + norm(firstArtist);
        synchronized (CACHE) {
            List<Candidate> hit = CACHE.get(key);
            if (hit != null) return hit;
        }
        String q = (firstArtist + " " + title + " official video").trim();
        String url = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8");
        String html = fetch(url);
        List<Candidate> raw = parseResults(html);
        List<Candidate> ranked = rank(title, artist, durationMs, raw);
        List<Candidate> result = Collections.unmodifiableList(ranked);
        synchronized (CACHE) {
            CACHE.put(key, result);
        }
        return result;
    }

    // ---------------------------------------------------------------- network

    private static String fetch(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept-Language", "tr-TR,tr;q=0.9,en;q=0.8");
            c.setRequestProperty("Cookie", "SOCS=CAI; CONSENT=YES+1");
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < MAX_BODY) {
                out.write(buf, 0, Math.min(n, MAX_BODY - out.size()));
            }
            in.close();
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    // ---------------------------------------------------------------- parsing

    /** Extracts videoRenderer entries (raw, score 0) from a search page. */
    static List<Candidate> parseResults(String html) throws IOException {
        int i = html.indexOf("var ytInitialData = ");
        if (i < 0) throw new IOException("ytInitialData not found");
        i = html.indexOf('{', i);
        Object root;
        try {
            root = new Json(html, i).value();
        } catch (RuntimeException e) {
            throw new IOException("bad ytInitialData: " + e.getMessage());
        }
        List<Candidate> out = new ArrayList<Candidate>();
        walk(root, out, new HashSet<String>());
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void walk(Object o, List<Candidate> out, Set<String> seen) {
        if (o instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) o;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                Object v = e.getValue();
                if ("videoRenderer".equals(e.getKey()) && v instanceof Map) {
                    Candidate c = toCandidate((Map<String, Object>) v);
                    if (c != null && seen.add(c.id)) out.add(c);
                } else {
                    walk(v, out, seen);
                }
            }
        } else if (o instanceof List) {
            for (Object v : (List<Object>) o) walk(v, out, seen);
        }
    }

    @SuppressWarnings("unchecked")
    private static Candidate toCandidate(Map<String, Object> r) {
        Object id = r.get("videoId");
        if (!(id instanceof String)) return null;
        Object lt = r.get("lengthText");
        if (!(lt instanceof Map)) return null;
        Object simple = ((Map<String, Object>) lt).get("simpleText");
        if (!(simple instanceof String)) return null;
        int len = parseLength((String) simple);
        if (len <= 0) return null;
        return new Candidate((String) id, runs(r.get("title")), runs(r.get("ownerText")), len, 0);
    }

    @SuppressWarnings("unchecked")
    private static String runs(Object o) {
        if (!(o instanceof Map)) return "";
        Object runs = ((Map<String, Object>) o).get("runs");
        if (!(runs instanceof List)) {
            Object s = ((Map<String, Object>) o).get("simpleText");
            return s instanceof String ? (String) s : "";
        }
        StringBuilder sb = new StringBuilder();
        for (Object r : (List<Object>) runs) {
            if (r instanceof Map) {
                Object t = ((Map<String, Object>) r).get("text");
                if (t instanceof String) sb.append((String) t);
            }
        }
        return sb.toString();
    }

    static int parseLength(String s) {
        String[] p = s.trim().split(":");
        int total = 0;
        try {
            for (String x : p) total = total * 60 + Integer.parseInt(x.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
        return total;
    }

    // ---------------------------------------------------------------- ranking

    static String firstArtist(String artist) {
        if (artist == null) return "";
        String a = artist;
        int b = a.indexOf('\u2022'); // bullet: " • Video Mevcut"
        if (b >= 0) a = a.substring(0, b);
        String low = a.toLowerCase(Locale.ROOT);
        int cut = a.length();
        String[] seps = {",", "&", " feat", " ft.", " ft "};
        for (String s : seps) {
            int k = low.indexOf(s);
            if (k > 0 && k < cut) cut = k;
        }
        return a.substring(0, cut).trim();
    }

    /** Turkish-aware lowercase, ascii-folded, punctuation removed, single spaced. */
    static String norm(String s) {
        if (s == null) return "";
        String t = s.toLowerCase(TR);
        t = t.replace('\u0131', 'i').replace('\u015f', 's').replace('\u011f', 'g')
                .replace('\u00fc', 'u').replace('\u00f6', 'o').replace('\u00e7', 'c');
        t = Normalizer.normalize(t, Normalizer.Form.NFD);
        StringBuilder sb = new StringBuilder(t.length());
        boolean space = true;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            int type = Character.getType(ch);
            if (type == Character.NON_SPACING_MARK) continue;
            if (Character.isLetterOrDigit(ch)) {
                sb.append(ch);
                space = false;
            } else if (!space) {
                sb.append(' ');
                space = true;
            }
        }
        return sb.toString().trim();
    }

    private static boolean hasPhrase(String normText, String normPhrase) {
        if (normPhrase.isEmpty()) return false;
        return (" " + normText + " ").contains(" " + normPhrase + " ");
    }

    /** Track title reduced for matching: drops (..), [..] and feat tails. */
    private static String trackKey(String title) {
        String t = title.replaceAll("\\([^)]*\\)|\\[[^\\]]*\\]", " ");
        String low = t.toLowerCase(Locale.ROOT);
        for (String s : new String[]{" feat", " ft.", " ft "}) {
            int k = low.indexOf(s);
            if (k > 0) {
                t = t.substring(0, k);
                low = t.toLowerCase(Locale.ROOT);
            }
        }
        String n = norm(t);
        return n.isEmpty() ? norm(title) : n;
    }

    /** Scores and filters raw candidates. Package-private for the self-check. */
    static List<Candidate> rank(String title, String artist, long durationMs, List<Candidate> raw) {
        String nTrack = trackKey(title == null ? "" : title);
        String nTrackFull = norm(title);
        String nArtist = norm(firstArtist(artist));
        int durSec = durationMs > 0 ? (int) Math.round(durationMs / 1000.0) : -1;
        List<Candidate> out = new ArrayList<Candidate>();
        for (Candidate c : raw) {
            String nt = norm(c.title);
            String nc = norm(c.channel);

            boolean rejected = false;
            for (String w : REJECT) {
                if (hasPhrase(nt, w) && !hasPhrase(nTrackFull, w)) {
                    rejected = true;
                    break;
                }
            }
            if (rejected) continue;

            boolean channelMatch = nArtist.length() >= 2 && nc.length() >= 2
                    && (nc.contains(nArtist) || nArtist.contains(nc));
            boolean titleHit = !nTrack.isEmpty() && hasPhrase(nt, nTrack);
            boolean artistInTitle = nArtist.length() >= 2 && nt.contains(nArtist);

            int score = 0;
            if (channelMatch) score += 50;
            if (nc.endsWith("vevo") || (nc.contains("official") && channelMatch)) score += 30;
            if (titleHit) score += 40;
            if (artistInTitle) score += 10;
            for (String o : OFFICIAL) {
                if (hasPhrase(nt, o)) {
                    score += 15;
                    break;
                }
            }
            boolean lenClose = false;
            if (durSec > 0) {
                int d = Math.abs(c.lengthSec - durSec);
                if (d <= 8) score += 30;
                else if (d <= 20) score += 15;
                else if (d > 45) score -= 40;
                lenClose = d <= 20;
            }

            // Başlık eşleşmesi zorunlu: "kanal + süre tutuyor" tek başına yetmez (aynı sanatçının başka şarkısını seçiyordu)
            if (!titleHit) continue;
            if (score < MIN_SCORE) continue;
            out.add(new Candidate(c.id, c.title, c.channel, c.lengthSec, score));
        }
        // stable sort keeps YouTube's own order for ties
        Collections.sort(out, new Comparator<Candidate>() {
            @Override
            public int compare(Candidate a, Candidate b) {
                return b.score - a.score;
            }
        });
        if (out.size() > MAX_RESULTS) return new ArrayList<Candidate>(out.subList(0, MAX_RESULTS));
        return out;
    }

    // ---------------------------------------------------------------- tiny JSON

    private static final class Json {
        private final String s;
        private int p;

        Json(String s, int start) {
            this.s = s;
            this.p = start;
        }

        Object value() {
            ws();
            char c = s.charAt(p);
            switch (c) {
                case '{': return object();
                case '[': return array();
                case '"': return string();
                case 't': p += 4; return Boolean.TRUE;
                case 'f': p += 5; return Boolean.FALSE;
                case 'n': p += 4; return null;
                default: return number();
            }
        }

        private void ws() {
            while (p < s.length()) {
                char c = s.charAt(p);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') p++;
                else break;
            }
        }

        private Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            p++; // {
            ws();
            if (s.charAt(p) == '}') { p++; return m; }
            while (true) {
                ws();
                String k = string();
                ws();
                if (s.charAt(p) != ':') throw new IllegalStateException("expected : at " + p);
                p++;
                m.put(k, value());
                ws();
                char c = s.charAt(p++);
                if (c == '}') return m;
                if (c != ',') throw new IllegalStateException("expected , at " + p);
            }
        }

        private List<Object> array() {
            List<Object> l = new ArrayList<Object>();
            p++; // [
            ws();
            if (s.charAt(p) == ']') { p++; return l; }
            while (true) {
                l.add(value());
                ws();
                char c = s.charAt(p++);
                if (c == ']') return l;
                if (c != ',') throw new IllegalStateException("expected , at " + p);
            }
        }

        private String string() {
            if (s.charAt(p) != '"') throw new IllegalStateException("expected string at " + p);
            p++;
            StringBuilder sb = null;
            int start = p;
            while (true) {
                char c = s.charAt(p);
                if (c == '"') {
                    String r = sb == null ? s.substring(start, p) : sb.append(s, start, p).toString();
                    p++;
                    return r;
                }
                if (c == '\\') {
                    if (sb == null) sb = new StringBuilder();
                    sb.append(s, start, p);
                    char e = s.charAt(p + 1);
                    p += 2;
                    switch (e) {
                        case 'n': sb.append('\n'); break;
                        case 't': sb.append('\t'); break;
                        case 'r': sb.append('\r'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'u':
                            sb.append((char) Integer.parseInt(s.substring(p, p + 4), 16));
                            p += 4;
                            break;
                        default: sb.append(e);
                    }
                    start = p;
                } else {
                    p++;
                }
            }
        }

        private Object number() {
            int st = p;
            while (p < s.length()) {
                char c = s.charAt(p);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') p++;
                else break;
            }
            if (st == p) throw new IllegalStateException("unexpected char at " + p);
            return s.substring(st, p);
        }
    }
}
