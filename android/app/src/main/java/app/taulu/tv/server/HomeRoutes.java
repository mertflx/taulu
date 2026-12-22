package app.taulu.tv.server;

import app.taulu.tv.PanelPowerService;
import app.taulu.tv.core.Http;
import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Json;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/** Apple Home otomasyonlarından gelen push uç noktaları (GET sorgu / POST JSON veya form). Hepsi ?k=pushKey ister. */
public final class HomeRoutes implements Http.Route {

    private final Hub hub;

    public HomeRoutes(Hub hub) { this.hub = hub; }

    // ---- Son 50 push isteği (otomasyonları doğrulamak için): GET /api/home/log?k=
    private final java.util.ArrayDeque<JSONObject> events = new java.util.ArrayDeque<>();

    private synchronized void record(String path, Map<String, String> params, String ip) {
        JSONObject q = new JSONObject();
        for (Map.Entry<String, String> e : params.entrySet()) if (!"k".equals(e.getKey())) Json.put(q, e.getKey(), e.getValue());
        events.addLast(Json.obj("at", System.currentTimeMillis(), "path", path.substring("/api/home/".length()), "from", ip, "params", q));
        while (events.size() > 50) events.removeFirst();
    }

    private synchronized Http.Res log() {
        org.json.JSONArray arr = new org.json.JSONArray();
        for (JSONObject e : events) arr.put(e);
        return Http.Res.json(Json.obj("ok", true, "events", arr).toString());
    }

    @Override
    public Http.Res handle(Http.Req req) {
        String p = req.path;
        if (!p.startsWith("/api/home/")) return null;
        if (!req.method.equals("GET") && !req.method.equals("POST")) return Http.Res.error(405, "method not allowed");

        Map<String, String> params = new HashMap<>(req.query);
        String b = req.body.trim();
        if (!b.isEmpty() && b.startsWith("{")) {
            try {
                JSONObject j = new JSONObject(b);
                Iterator<String> it = j.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = j.opt(k);
                    if (v == null || v == JSONObject.NULL) continue;
                    params.put(k, String.valueOf(v));
                }
            } catch (Exception e) {
                return Http.Res.error(400, "invalid json");
            }
        }

        String key = hub.settings().pushKey();
        String k = params.get("k");
        if (k == null || key == null || key.isEmpty() || !key.equals(k.trim())) return Http.Res.error(403, "forbidden");

        if (p.equals("/api/home/log")) return log();
        record(p, params, req.remoteIp);

        switch (p) {
            case "/api/home/ping":
                return ok();
            case "/api/home/presence":
                String state = params.get("state");
                if (!"home".equals(state) && !"away".equals(state))
                    return Http.Res.error(400, "state must be home or away");
                return PanelPowerService.setHome("home".equals(state))
                        ? ok() : Http.Res.error(503, "panel power service unavailable");
            case "/api/home/indoor":
                return indoor(params);
            case "/api/home/indoor/clear":
                hub.clearIndoor();
                return ok();
            case "/api/home/device":
                return device(params);
            case "/api/home/device/remove":
                return remove(params);
            default:
                return Http.Res.error(404, "not found");
        }
    }

    private Http.Res indoor(Map<String, String> q) {
        JSONObject patch = new JSONObject();
        if (has(q, "temp")) {
            Double t = num(q.get("temp"));
            if (t == null || t < -40 || t > 80) return Http.Res.error(400, "invalid temp (-40..80)");
            Json.put(patch, "temp", round1(t));
        }
        if (has(q, "humidity")) {
            Double h = num(q.get("humidity"));
            if (h == null || h < 0 || h > 100) return Http.Res.error(400, "invalid humidity (0..100)");
            Json.put(patch, "humidity", round1(h));
        }
        if (patch.length() == 0) return Http.Res.error(400, "temp or humidity required");
        hub.patchIndoor(patch);
        return ok();
    }

    private Http.Res device(Map<String, String> q) {
        String name = has(q, "name") ? q.get("name").trim() : null;
        String id = has(q, "id") ? slug(q.get("id")) : (name != null ? slug(name) : "");
        if (id.isEmpty()) return Http.Res.error(400, "id or name required");
        JSONObject d = new JSONObject();
        Json.put(d, "id", id);
        if (name != null) Json.put(d, "name", name);
        if (has(q, "room")) Json.put(d, "room", q.get("room").trim());
        if (has(q, "type")) Json.put(d, "type", q.get("type").trim().toLowerCase(Locale.ROOT));
        if (has(q, "on")) {
            Boolean on = bool(q.get("on"));
            if (on == null) return Http.Res.error(400, "invalid on");
            Json.put(d, "on", on);
        }
        if (has(q, "brightness")) {
            Double br = num(q.get("brightness"));
            if (br == null || br < 0 || br > 100) return Http.Res.error(400, "invalid brightness (0..100)");
            Json.put(d, "brightness", (int) Math.round(br));
        }
        hub.patchDevice(d);
        return ok();
    }

    private Http.Res remove(Map<String, String> q) {
        String id = has(q, "id") ? slug(q.get("id")) : (has(q, "name") ? slug(q.get("name")) : "");
        if (id.isEmpty()) return Http.Res.error(400, "id required");
        hub.removeDevice(id);
        return ok();
    }

    private static Http.Res ok() { return Http.Res.json("{\"ok\":true}"); }

    private static boolean has(Map<String, String> q, String k) {
        String v = q.get(k);
        return v != null && !v.trim().isEmpty();
    }

    /** "22,5" -> 22.5 (Türkçe ondalık virgül). */
    static Double num(String s) {
        if (s == null) return null;
        // Kestirmeler değeri "24,0 °C", "%45", "45 %" gibi birimlerle gönderebilir: ilk sayıyı çek
        java.util.regex.Matcher mt = java.util.regex.Pattern.compile("-?\\d+(?:[.,]\\d+)?").matcher(s);
        if (!mt.find()) return null;
        String t = mt.group().replace(',', '.');
        try {
            double v = Double.parseDouble(t);
            return (Double.isNaN(v) || Double.isInfinite(v)) ? null : v;
        } catch (NumberFormatException e) { return null; }
    }

    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }

    static Boolean bool(String s) {
        if (s == null) return null;
        switch (s.trim().toLowerCase(new Locale("tr"))) {
            case "1": case "true": case "on": case "yes": case "açık": case "acik": case "evet": case "aç": case "ac":
                return true;
            case "0": case "false": case "off": case "no": case "kapalı": case "kapali": case "hayır": case "hayir": case "kapat":
                return false;
            default: return null;
        }
    }

    /** Ad -> kimlik: ı→i ş→s ğ→g ü→u ö→o ç→c, küçük harf, harf/rakam dışı '-' . */
    static String slug(String name) {
        StringBuilder sb = new StringBuilder();
        boolean dash = false;
        for (char c : name.trim().toCharArray()) {
            switch (c) {
                case 'ı': case 'İ': case 'I': c = 'i'; break;
                case 'ş': case 'Ş': c = 's'; break;
                case 'ğ': case 'Ğ': c = 'g'; break;
                case 'ü': case 'Ü': c = 'u'; break;
                case 'ö': case 'Ö': c = 'o'; break;
                case 'ç': case 'Ç': c = 'c'; break;
                default: c = Character.toLowerCase(c);
            }
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) { sb.append(c); dash = false; }
            else if (sb.length() > 0 && !dash) { sb.append('-'); dash = true; }
        }
        int n = sb.length();
        if (n > 0 && sb.charAt(n - 1) == '-') sb.setLength(n - 1);
        return sb.toString();
    }
}
