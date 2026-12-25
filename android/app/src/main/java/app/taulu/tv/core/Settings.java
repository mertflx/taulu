package app.taulu.tv.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.security.SecureRandom;
import java.util.Iterator;

/**
 * Kalıcı ayarlar: filesDir/settings.json. Yalnızca Hub'ın durum iş parçacığından değiştirilir.
 *
 * {
 *   "latency": { "directMs": 0, "airplayMs": 2000, "devices": { "<Spotify cihaz adı>": 150 } },
 *   "outputOverride": null | "direct" | "airplay",
 *   "pushKey": "a1b2c3d4",              // Apple Home otomasyonlarının URL'ye eklediği anahtar (?k=)
 *   "weather": { "lat": 41.01, "lon": 28.97, "name": "İstanbul" },
 *   "airplayActiveMask": 2048           // AirPlay TXT 'flags' içinde "oturum açık" biti (0x800)
 * }
 */
public final class Settings {
    public static final int MIN_MS = -1000, MAX_MS = 5000;

    private final File file;
    private JSONObject s;

    Settings(File dir) {
        this.file = new File(dir, "settings.json");
        this.s = load();
    }

    private static JSONObject defaults() {
        try {
            JSONObject latency = new JSONObject().put("directMs", 0).put("airplayMs", 2000).put("devices", new JSONObject());
            JSONObject weather = new JSONObject().put("lat", 41.0082).put("lon", 28.9784).put("name", "İstanbul");
            return new JSONObject()
                    .put("latency", latency)
                    .put("outputOverride", JSONObject.NULL)
                    .put("pushKey", randomKey())
                    .put("weather", weather)
                    .put("purifier", new JSONObject().put("ip", "").put("token", "").put("model", ""))
                    .put("airplayActiveMask", 0x800);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String randomKey() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private JSONObject load() {
        JSONObject d = defaults();
        String txt = Json.readFile(file);
        if (txt == null) { save(d); return d; }
        try {
            JSONObject j = new JSONObject(txt);
            // Bilinmeyen/eksik alanlar varsayılandan tamamlanır
            Json.deepMerge(d, j);
            JSONObject lat = d.getJSONObject("latency");
            lat.put("directMs", clamp(lat.optInt("directMs", 0)));
            lat.put("airplayMs", clamp(lat.optInt("airplayMs", 2000)));
            String o = d.optString("outputOverride", "");
            if (!"direct".equals(o) && !"airplay".equals(o)) d.put("outputOverride", JSONObject.NULL);
        } catch (JSONException e) { /* bozuk dosya: varsayılan */ }
        save(d);
        return d;
    }

    private void save(JSONObject obj) {
        Json.writeFileAtomic(file, obj.toString());
    }

    public static int clamp(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0;
        return (int) Math.max(MIN_MS, Math.min(MAX_MS, Math.round(v)));
    }

    /** Derin kopya (çağıran değiştirebilir). */
    public JSONObject snapshot() { return Json.copy(s); }

    public String pushKey() { return s.optString("pushKey"); }
    public int airplayActiveMask() { return s.optInt("airplayActiveMask", 0x800); }
    public JSONObject purifier() { return Json.copy(s.optJSONObject("purifier")); }
    public JSONObject weather() { return Json.copy(s.optJSONObject("weather")); }

    /** null | "direct" | "airplay" */
    public String outputOverride() {
        String o = s.optString("outputOverride", "");
        return ("direct".equals(o) || "airplay".equals(o)) ? o : null;
    }

    public int offsetFor(String output, String deviceName) {
        JSONObject lat = s.optJSONObject("latency");
        int base = "airplay".equals(output) ? lat.optInt("airplayMs", 2000) : lat.optInt("directMs", 0);
        int dev = 0;
        if (deviceName != null) {
            JSONObject devs = lat.optJSONObject("devices");
            if (devs != null) dev = devs.optInt(deviceName, 0);
        }
        return base + dev;
    }

    // ---- Değiştiriciler (Hub üzerinden çağrılır; Hub ardından durumu yeniden hesaplar)

    void adjustLatency(String output, int deltaMs) {
        String key = "airplay".equals(output) ? "airplayMs" : "directMs";
        JSONObject lat = s.optJSONObject("latency");
        Json.put(lat, key, clamp(lat.optInt(key, 0) + deltaMs));
        save(s);
    }

    void setLatency(String output, int ms) {
        String key = "airplay".equals(output) ? "airplayMs" : "directMs";
        Json.put(s.optJSONObject("latency"), key, clamp(ms));
        save(s);
    }

    void setOutputOverride(String v) {
        Json.put(s, "outputOverride", ("direct".equals(v) || "airplay".equals(v)) ? v : JSONObject.NULL);
        save(s);
    }

    void setWeatherLocation(double lat, double lon, String name) {
        try {
            s.put("weather", new JSONObject().put("lat", lat).put("lon", lon).put("name", name == null ? "" : name));
        } catch (JSONException ignored) { }
        save(s);
    }

    /** Ayar nesnesinin üst düzey alanlarını günceller (yalnızca bilinen anahtarlar). */
    void merge(JSONObject patch) {
        Iterator<String> it = patch.keys();
        while (it.hasNext()) {
            String k = it.next();
            if ("pushKey".equals(k)) continue; // anahtar dışarıdan değiştirilemez
            if (!s.has(k)) continue;
            Object v = patch.opt(k);
            if (v instanceof JSONObject && s.opt(k) instanceof JSONObject) Json.deepMerge(s.optJSONObject(k), (JSONObject) v);
            else Json.put(s, k, v);
        }
        save(s);
    }
}
