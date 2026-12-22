package app.taulu.tv.purifier;

import android.util.Log;

import app.taulu.tv.core.Http;
import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Json;
import app.taulu.tv.core.Source;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Xiaomi Smart Air Purifier 4 Lite (zhimi.airp.rmb1; ayrıca zhimi.airp.rma3 / zhimi.airpurifier.rma1) canlı verisi.
 * miIO/MIoT spec (https://miot-spec.org/miot-spec-v2/instance?type=urn:miot-spec-v2:device:air-purifier:0000A007:zhimi-rmb1:2,
 * rma3:1 ve rma1:1 ile doğrulandı; python-miio airpurifier_miot.py ile aynı):
 *   2/1 Switch Status (bool)      2/4 Mode (0 Auto, 1 Sleep, 2 Favorite)
 *   3/1 Relative Humidity (%)     3/4 PM2.5 Density (ug/m3)   3/7 Temperature (C)
 *   3/8 Air Quality (0..5, yalnızca rma3'te var; yoksa code!=0 ve atlanır)
 *   4/1 Filter Life Level (%)
 * Her 10 sn yoklanır; 3 ardışık hatadan sonra air.online=false ve 30 sn aralık.
 * Uç noktalar: POST /api/purifier?k=  {ip,token,model} ve GET /api/purifier/status?k=
 */
public final class PurifierSource implements Source, Http.Route {

    private static final String TAG = "Taulu";
    private static final long OK_MS = 10_000L, FAIL_MS = 30_000L, REPUBLISH_MS = 60_000L;
    private static final Pattern HEX32 = Pattern.compile("^[0-9a-fA-F]{32}$");
    private static final Pattern IPV4 = Pattern.compile("^((25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1?\\d?\\d)$");
    private static final String PROPS =
            "[{\"did\":\"p\",\"siid\":2,\"piid\":1},{\"did\":\"p\",\"siid\":2,\"piid\":4},"
            + "{\"did\":\"p\",\"siid\":3,\"piid\":1},{\"did\":\"p\",\"siid\":3,\"piid\":4},"
            + "{\"did\":\"p\",\"siid\":3,\"piid\":7},{\"did\":\"p\",\"siid\":3,\"piid\":8},"
            + "{\"did\":\"p\",\"siid\":4,\"piid\":1}]";
    private static final String[] MODES = { "auto", "sleep", "favorite" };

    private Hub hub;
    private volatile boolean stopped;
    private ScheduledFuture<?> next;
    private final Object pollLock = new Object();

    // yalnızca poll (pollLock) içinde
    private MiioClient client;
    private String clientKey = "";
    private int failures;
    private boolean offlinePublished;
    private String lastSig = "";
    private long lastPublishAt;
    private double lastIndoorTemp = Double.NaN, lastIndoorHum = Double.NaN;
    private long lastIndoorAt;
    private Boolean lastLoggedOnline;

    private volatile boolean online;
    private volatile String lastError = "";
    private volatile JSONObject lastValues = new JSONObject();

    @Override
    public synchronized void start(Hub hub) {
        this.hub = hub;
        stopped = false;
        schedule(3_000L);
    }

    @Override
    public synchronized void stop() {
        stopped = true;
        if (next != null) next.cancel(false);
    }

    private synchronized void schedule(long delayMs) {
        if (stopped) return;
        if (next != null) next.cancel(false);
        next = hub.io().schedule(this::run, delayMs, TimeUnit.MILLISECONDS);
    }

    /** Ayar değişince hemen yokla (state iş parçacığından çağrılır). */
    private void kick() { schedule(0); }

    private void run() {
        long delay;
        synchronized (pollLock) { delay = poll(); }
        schedule(delay);
    }

    private long poll() {
        JSONObject cfg = hub.settings().purifier();
        String ip = cfg.optString("ip", "").trim(), token = cfg.optString("token", "").trim();
        if (!IPV4.matcher(ip).matches() || !HEX32.matcher(token).matches()) {
            online = false;
            return OK_MS; // yapılandırılmadı: ayar gelince kick() zaten tetikler
        }
        try {
            String key = ip + "|" + token;
            if (client == null || !key.equals(clientKey)) {
                client = new MiioClient(ip, MiioClient.hexToBytes(token));
                clientKey = key;
                failures = 0;
            }
            String reply = client.call("get_properties", PROPS);
            JSONArray res = new JSONObject(reply).optJSONArray("result");
            if (res == null) throw new Exception("no result: " + trim(reply));
            JSONObject v = parse(res);
            if (!v.has("pm25") && !v.has("on")) throw new Exception("empty result: " + trim(reply));
            onSuccess(ip, cfg.optString("model", ""), v);
            return OK_MS;
        } catch (Exception e) {
            lastError = String.valueOf(e.getMessage() == null ? e : e.getMessage());
            failures++;
            if (failures >= 3) {
                online = false;
                if (!offlinePublished) {
                    offlinePublished = true;
                    hub.patchSection("air", Json.obj("online", false));
                }
                logState(false, lastError);
                return FAIL_MS;
            }
            return OK_MS;
        }
    }

    private static String trim(String s) { return s.length() > 120 ? s.substring(0, 120) : s; }

    private static JSONObject parse(JSONArray res) throws Exception {
        JSONObject v = new JSONObject();
        for (int i = 0; i < res.length(); i++) {
            JSONObject r = res.getJSONObject(i);
            if (r.optInt("code", -1) != 0 || !r.has("value")) continue;
            int siid = r.optInt("siid"), piid = r.optInt("piid");
            Object val = r.get("value");
            if (siid == 2 && piid == 1) v.put("on", val instanceof Boolean ? val : (r.optInt("value") != 0));
            else if (siid == 2 && piid == 4) { int m = r.optInt("value", -1); v.put("mode", m >= 0 && m < MODES.length ? MODES[m] : "mode" + m); }
            else if (siid == 3 && piid == 1) v.put("humidity", r.optInt("value"));
            else if (siid == 3 && piid == 4) v.put("pm25", r.optInt("value"));
            else if (siid == 3 && piid == 7) v.put("temp", Math.round(r.optDouble("value") * 10.0) / 10.0);
            else if (siid == 3 && piid == 8) v.put("aqi", r.optInt("value"));
            else if (siid == 4 && piid == 1) v.put("filterLife", r.optInt("value"));
        }
        return v;
    }

    private void onSuccess(String ip, String model, JSONObject v) throws Exception {
        long now = System.currentTimeMillis();
        failures = 0;
        boolean wasOnline = online;
        online = true;
        lastError = "";
        lastValues = v;
        logState(true, null);

        String sig = v.optString("on") + "|" + v.optString("mode") + "|" + v.optString("pm25") + "|" + v.optString("aqi")
                + "|" + v.optString("filterLife");
        if (!sig.equals(lastSig) || offlinePublished || !wasOnline || now - lastPublishAt >= REPUBLISH_MS) {
            JSONObject p = new JSONObject();
            for (String k : new String[] { "on", "mode", "pm25", "aqi", "filterLife" }) if (v.has(k)) p.put(k, v.get(k));
            p.put("model", model == null || model.isEmpty() ? "zhimi.airp.rmb1" : model);
            p.put("ip", ip);
            p.put("online", true);
            p.put("lastOk", now);
            hub.patchSection("air", p);
            lastSig = sig;
            lastPublishAt = now;
            offlinePublished = false;
        }

        if (v.has("temp") && v.has("humidity")) {
            double t = v.getDouble("temp"), h = v.getDouble("humidity");
            boolean changed = Double.isNaN(lastIndoorTemp) || Math.abs(t - lastIndoorTemp) >= 0.1 - 1e-9
                    || Math.abs(h - lastIndoorHum) >= 1;
            // patchIndoor dosyaya yazar (flash aşınması): değişimde en fazla dakikada bir, değişim yoksa 10 dk'da bir.
            long since = now - lastIndoorAt;
            if (Double.isNaN(lastIndoorTemp) || (changed && since >= REPUBLISH_MS) || since >= 10 * 60_000L) {
                hub.patchIndoor(Json.obj("temp", t, "humidity", h, "source", "purifier"));
                lastIndoorTemp = t; lastIndoorHum = h; lastIndoorAt = now;
            }
        }
    }

    private void logState(boolean ok, String err) {
        if (lastLoggedOnline != null && lastLoggedOnline == ok) return;
        lastLoggedOnline = ok;
        if (ok) Log.i(TAG, "purifier online");
        else Log.w(TAG, "purifier offline: " + err);
    }

    // ---- HTTP

    @Override
    public Http.Res handle(Http.Req req) {
        String p = req.path;
        if (!p.equals("/api/purifier") && !p.equals("/api/purifier/status")) return null;
        String k = req.q("k");
        if (k == null || !k.equals(hub.settings().pushKey())) return Http.Res.error(403, "forbidden");

        if (p.equals("/api/purifier/status") && req.method.equals("GET")) {
            JSONObject cfg = hub.settings().purifier();
            String ip = cfg.optString("ip", "").trim(), token = cfg.optString("token", "").trim();
            boolean configured = IPV4.matcher(ip).matches() && HEX32.matcher(token).matches();
            JSONObject o = Json.obj("ok", true, "configured", configured, "online", online,
                    "model", cfg.optString("model", ""), "ip", ip, "lastError", lastError, "values", lastValues);
            try {
                int[] h = MiioClient.hello(ip, 1500);
                o.put("helloOk", true).put("deviceId", h[0] & 0xffffffffL);
            } catch (Exception e) {
                Json.put(o, "helloOk", false);
                Json.put(o, "helloError", String.valueOf(e.getMessage() == null ? e : e.getMessage()));
            }
            return Http.Res.json(o.toString()).header("Cache-Control", "no-store");
        }

        if (p.equals("/api/purifier") && req.method.equals("POST")) {
            JSONObject b;
            try { b = new JSONObject(req.body == null || req.body.trim().isEmpty() ? "{}" : req.body.trim()); }
            catch (Exception e) { return Http.Res.error(400, "invalid json"); }
            JSONObject patch = new JSONObject();
            try {
                if (b.has("ip")) {
                    String ip = b.optString("ip", "").trim();
                    if (!IPV4.matcher(ip).matches()) return Http.Res.error(400, "invalid ip");
                    patch.put("ip", ip);
                }
                if (b.has("token")) {
                    String t = b.optString("token", "").trim().toLowerCase(Locale.ROOT);
                    if (!HEX32.matcher(t).matches()) return Http.Res.error(400, "token must be 32 hex chars");
                    patch.put("token", t);
                }
                if (b.has("model")) patch.put("model", b.optString("model", "").trim());
                if (patch.length() == 0) return Http.Res.error(400, "ip, token or model required");
                hub.mergeSettings(new JSONObject().put("purifier", patch));
            } catch (Exception e) { return Http.Res.error(500, "internal"); }
            hub.exec(this::kick); // mergeSettings'ten sonra (aynı tek iş parçacığı kuyruğu)
            return Http.Res.json(Json.obj("ok", true).toString());
        }
        return null;
    }
}
