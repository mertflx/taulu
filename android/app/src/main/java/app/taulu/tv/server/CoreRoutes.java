package app.taulu.tv.server;

import android.content.Context;

import app.taulu.tv.BuildConfig;
import app.taulu.tv.core.Http;
import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Json;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Çekirdek API uç noktaları (SSE /api/events HttpServer'da). Statik dosyalar için bkz. staticRoute(). */
public final class CoreRoutes implements Http.Route {

    private final Hub hub;

    public CoreRoutes(Hub hub) { this.hub = hub; }

    @Override
    public Http.Res handle(Http.Req req) {
        String p = req.path;
        boolean get = req.method.equals("GET") || req.method.equals("HEAD");
        boolean post = req.method.equals("POST");

        if (get && p.equals("/api/health")) {
            return Http.Res.json(Json.obj("ok", true, "version", BuildConfig.VERSION_NAME,
                    "versionName", BuildConfig.VERSION_NAME, "lanIp", lanIp()).toString());
        }
        if (get && p.equals("/api/state")) return Http.Res.json(hub.serialize()).header("Cache-Control", "no-store");

        if (post && p.equals("/api/mode")) {
            JSONObject b = body(req);
            if (b == null) return Http.Res.error(400, "invalid json");
            String mode = b.optString("mode", "");
            if (!hub.setForcedMode(mode)) return Http.Res.error(400, "invalid mode");
            return Http.Res.json(Json.obj("ok", true, "mode", mode).toString());
        }

        if (p.equals("/api/settings")) {
            if (get) {
                JSONObject s = hub.settings().snapshot();
                if (!req.isLocal()) {
                    s.remove("pushKey");
                    JSONObject pu = s.optJSONObject("purifier");
                    if (pu != null) pu.remove("token");
                }
                return Http.Res.json(s.toString()).header("Cache-Control", "no-store");
            }
            if (post) {
                if (!req.isLocal()) return Http.Res.error(403, "local only");
                JSONObject b = body(req);
                if (b == null) return Http.Res.error(400, "invalid json");
                hub.mergeSettings(b);
                return Http.Res.json(Json.obj("ok", true).toString());
            }
        }

        if (post && p.equals("/api/latency")) {
            JSONObject b = body(req);
            if (b == null) return Http.Res.error(400, "invalid json");
            if (b.has("setMs")) {
                double v = b.optDouble("setMs", Double.NaN);
                if (Double.isNaN(v) || Double.isInfinite(v)) return Http.Res.error(400, "invalid setMs");
                hub.setLatency(clampMs(v));
            } else if (b.has("adjustMs")) {
                double v = b.optDouble("adjustMs", Double.NaN);
                if (Double.isNaN(v) || Double.isInfinite(v)) return Http.Res.error(400, "invalid adjustMs");
                hub.adjustLatency((int) Math.round(Math.max(-6000, Math.min(6000, v))));
            } else return Http.Res.error(400, "adjustMs or setMs required");
            return Http.Res.json(Json.obj("ok", true).toString());
        }

        if (post && p.equals("/api/output")) {
            JSONObject b = body(req);
            if (b == null) return Http.Res.error(400, "invalid json");
            if (!b.has("output")) return Http.Res.error(400, "invalid output");
            Object v = b.opt("output");
            String out = null;
            if (v == null || v == JSONObject.NULL) out = null;
            else if ("direct".equals(v) || "airplay".equals(v)) out = (String) v;
            else return Http.Res.error(400, "invalid output");
            hub.setOutputOverride(out);
            return Http.Res.json(Json.obj("ok", true, "output", out).toString());
        }

        return null;
    }

    private static int clampMs(double v) {
        return (int) Math.round(Math.max(-1000, Math.min(5000, v)));
    }

    /** Gövde JSON nesnesi; boş gövde = {}; geçersizse null. */
    private static JSONObject body(Http.Req req) {
        String b = req.body == null ? "" : req.body.trim();
        if (b.isEmpty()) return new JSONObject();
        try { return new JSONObject(b); } catch (Exception e) { return null; }
    }

    static String lanIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    // ---- Statik dosyalar: assets/ui/

    private static final Map<String, String> MIME = new HashMap<>();
    static {
        MIME.put("html", "text/html; charset=utf-8");
        MIME.put("js", "text/javascript; charset=utf-8");
        MIME.put("mjs", "text/javascript; charset=utf-8");
        MIME.put("css", "text/css; charset=utf-8");
        MIME.put("json", "application/json; charset=utf-8");
        MIME.put("svg", "image/svg+xml");
        MIME.put("png", "image/png");
        MIME.put("jpg", "image/jpeg");
        MIME.put("jpeg", "image/jpeg");
        MIME.put("webp", "image/webp");
        MIME.put("gif", "image/gif");
        MIME.put("woff2", "font/woff2");
        MIME.put("ico", "image/x-icon");
    }

    /** Son çare: GET/HEAD için assets/ui/ dosyası, yoksa 404. */
    public static Http.Route staticRoute(final Context ctx) {
        return req -> {
            if (!req.method.equals("GET") && !req.method.equals("HEAD")) return Http.Res.error(405, "method not allowed");
            String rel = req.path;
            if (rel.startsWith("/api/")) return Http.Res.error(404, "not found");
            if (rel.equals("/") || rel.isEmpty()) rel = "/index.html";
            if (rel.contains("..") || rel.contains("\\")) return Http.Res.error(403, "forbidden");
            while (rel.startsWith("/")) rel = rel.substring(1);
            byte[] data;
            try (InputStream in = ctx.getAssets().open("ui/" + rel)) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                data = bo.toByteArray();
            } catch (IOException e) {
                Http.Res r = Http.Res.json(404, "{\"ok\":false,\"error\":\"not found\"}");
                r.mime = "text/plain; charset=utf-8";
                r.body = "Bulunamadı".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                return r;
            }
            int dot = rel.lastIndexOf('.');
            String ext = dot < 0 ? "" : rel.substring(dot + 1).toLowerCase(Locale.ROOT);
            String mime = MIME.get(ext);
            return Http.Res.bytes(mime == null ? "application/octet-stream" : mime, data)
                    .header("Cache-Control", "no-cache");
        };
    }
}
