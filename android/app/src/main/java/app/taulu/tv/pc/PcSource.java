package app.taulu.tv.pc;

import android.util.Log;

import app.taulu.tv.core.Http;
import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Json;
import app.taulu.tv.core.Source;

import org.json.JSONObject;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Masaüstü PC telemetrisi (CPU, bellek, sıcaklık, GPU).
 * PC'deki hafif ajan her ~3 sn POST /api/pc/metrics?k=<pushKey> ile veri gönderir.
 * 20 sn boyunca veri gelmezse (veya /api/pc/offline çağrılırsa) pc.online=false yapılır.
 */
public final class PcSource implements Source, Http.Route {

    private static final String TAG = "Taulu";
    private static final long STALE_MS = 20_000L;
    private static final long WATCH_MS = 5_000L;

    private Hub hub;
    private volatile boolean stopped = true;
    private ScheduledFuture<?> watchdog;

    private final Object lock = new Object();
    private boolean online = false;
    private long lastSeen = 0L;
    private String host = "";

    @Override
    public synchronized void start(Hub hub) {
        this.hub = hub;
        stopped = false;
        hub.patchSection("pc", Json.obj("online", false));
        watchdog = hub.io().scheduleWithFixedDelay(this::checkStale, WATCH_MS, WATCH_MS, TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        stopped = true;
        if (watchdog != null) watchdog.cancel(false);
    }

    private void checkStale() {
        if (stopped || hub == null) return;
        boolean wentOffline = false;
        synchronized (lock) {
            if (online && System.currentTimeMillis() - lastSeen > STALE_MS) {
                online = false;
                wentOffline = true;
            }
        }
        if (wentOffline) {
            Log.i(TAG, "pc offline (timeout)");
            hub.patchSection("pc", Json.obj("online", false));
        }
    }

    @Override
    public Http.Res handle(Http.Req req) {
        String p = req.path;
        if (!p.startsWith("/api/pc/")) return null;

        if (p.equals("/api/pc/status") && (req.method.equals("GET") || req.method.equals("HEAD"))) {
            JSONObject st;
            synchronized (lock) {
                st = Json.obj("ok", true, "online", online, "host", host, "lastSeen", lastSeen > 0 ? lastSeen : null);
            }
            return Http.Res.json(st.toString()).header("Cache-Control", "no-store");
        }

        if (!req.method.equals("POST")) return Http.Res.error(405, "method not allowed");

        JSONObject body = parseBody(req.body);
        if (body == null) return Http.Res.error(400, "invalid json");

        if (!authorized(req, body)) return Http.Res.error(403, "forbidden");

        if (p.equals("/api/pc/offline")) {
            boolean was;
            synchronized (lock) {
                was = online;
                online = false;
            }
            if (was) {
                Log.i(TAG, "pc offline (graceful)");
                hub.patchSection("pc", Json.obj("online", false));
            }
            return Http.Res.json("{\"ok\":true}");
        }

        if (p.equals("/api/pc/metrics")) {
            JSONObject patch = sanitizeMetrics(body);
            if (patch == null) return Http.Res.error(400, "metrics required");
            long now = System.currentTimeMillis();
            boolean cameOnline;
            String h = patch.optString("host", "");
            synchronized (lock) {
                cameOnline = !online;
                online = true;
                lastSeen = now;
                if (!h.isEmpty()) host = h;
            }
            Json.put(patch, "online", true);
            Json.put(patch, "lastSeen", now);
            if (cameOnline) Log.i(TAG, "pc online" + (h.isEmpty() ? "" : ": " + h));
            hub.patchSection("pc", patch);
            return Http.Res.json("{\"ok\":true}");
        }

        return Http.Res.error(404, "not found");
    }

    private boolean authorized(Http.Req req, JSONObject body) {
        String key = hub.settings().pushKey();
        if (key == null || key.isEmpty()) return false;
        String k = req.q("k");
        if (k == null || k.trim().isEmpty()) k = body.optString("k", "");
        return key.equals(k.trim());
    }

    private static JSONObject parseBody(String raw) {
        String b = raw == null ? "" : raw.trim();
        if (b.isEmpty()) return new JSONObject();
        try { return new JSONObject(b); } catch (Exception e) { return null; }
    }

    private static JSONObject sanitizeMetrics(JSONObject b) {
        JSONObject out = new JSONObject();
        boolean hasData = false;

        String h = b.optString("host", "").trim();
        if (!h.isEmpty()) Json.put(out, "host", trim(h, 48));

        JSONObject cpuIn = b.optJSONObject("cpu");
        if (cpuIn != null) {
            JSONObject cpu = new JSONObject();
            Double pct = clampOpt(cpuIn, "percent", 0, 100);
            Double temp = clampOpt(cpuIn, "temp", -20, 130);
            String name = cpuIn.optString("name", "").trim();
            if (pct != null) { Json.put(cpu, "percent", Math.round(pct)); hasData = true; }
            if (temp != null) { Json.put(cpu, "temp", round1(temp)); hasData = true; }
            if (!name.isEmpty()) Json.put(cpu, "name", trim(name, 48));
            if (cpu.length() > 0) Json.put(out, "cpu", cpu);
        }

        JSONObject memIn = b.optJSONObject("memory");
        if (memIn != null) {
            JSONObject mem = new JSONObject();
            Double pct = clampOpt(memIn, "percent", 0, 100);
            Double used = clampOpt(memIn, "usedGb", 0, 2048);
            Double total = clampOpt(memIn, "totalGb", 0, 2048);
            if (pct == null && used != null && total != null && total > 0) pct = (used / total) * 100.0;
            if (pct != null) { Json.put(mem, "percent", Math.round(pct)); hasData = true; }
            if (used != null) { Json.put(mem, "usedGb", round1(used)); hasData = true; }
            if (total != null) { Json.put(mem, "totalGb", round1(total)); hasData = true; }
            if (mem.length() > 0) Json.put(out, "memory", mem);
        }

        JSONObject gpuIn = b.optJSONObject("gpu");
        if (gpuIn != null) {
            JSONObject gpu = new JSONObject();
            Double pct = clampOpt(gpuIn, "percent", 0, 100);
            Double temp = clampOpt(gpuIn, "temp", -20, 130);
            Double vUsed = clampOpt(gpuIn, "vramUsedGb", 0, 512);
            Double vTotal = clampOpt(gpuIn, "vramTotalGb", 0, 512);
            String name = gpuIn.optString("name", "").trim();
            if (pct != null) { Json.put(gpu, "percent", Math.round(pct)); hasData = true; }
            if (temp != null) { Json.put(gpu, "temp", round1(temp)); hasData = true; }
            if (vUsed != null) Json.put(gpu, "vramUsedGb", round1(vUsed));
            if (vTotal != null) Json.put(gpu, "vramTotalGb", round1(vTotal));
            if (!name.isEmpty()) Json.put(gpu, "name", trim(name, 48));
            if (gpu.length() > 0) Json.put(out, "gpu", gpu);
        }

        if (b.has("uptimeSec") && !b.isNull("uptimeSec")) {
            long up = b.optLong("uptimeSec", -1);
            if (up >= 0) Json.put(out, "uptimeSec", up);
        }

        return hasData ? out : null;
    }

    private static Double clampOpt(JSONObject o, String key, double min, double max) {
        if (!o.has(key) || o.isNull(key)) return null;
        double v = o.optDouble(key, Double.NaN);
        if (Double.isNaN(v) || Double.isInfinite(v)) return null;
        return Math.max(min, Math.min(max, v));
    }

    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }
    private static String trim(String s, int max) { return s.length() > max ? s.substring(0, max) : s; }
}
