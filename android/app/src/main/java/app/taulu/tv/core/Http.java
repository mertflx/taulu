package app.taulu.tv.core;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * HTTP kütüphanesinden (NanoHTTPD) bağımsız küçük istek/yanıt tipleri.
 * Kaynaklar (ör. SpotifySource) Route uygulayarak kendi uç noktalarını ekler; HttpServer bunları sırayla dener.
 */
public final class Http {
    private Http() { }

    public static final class Req {
        public final String method;            // "GET", "POST", ...
        public final String path;              // "/api/state" (sorgu dizesi hariç)
        public final Map<String, String> query; // çözülmüş sorgu parametreleri (tek değer)
        public final String body;              // POST gövdesi (UTF-8) ya da ""
        public final String remoteIp;          // "127.0.0.1" = TV'nin kendisi

        public Req(String method, String path, Map<String, String> query, String body, String remoteIp) {
            this.method = method; this.path = path; this.query = query; this.body = body == null ? "" : body; this.remoteIp = remoteIp;
        }

        public boolean isLocal() { return "127.0.0.1".equals(remoteIp) || "::1".equals(remoteIp) || "0:0:0:0:0:0:0:1".equals(remoteIp); }
        public String q(String k) { return query.get(k); }
    }

    public static final class Res {
        public int status = 200;
        public String mime = "application/json; charset=utf-8";
        public byte[] body = new byte[0];
        public final Map<String, String> headers = new HashMap<>();

        public static Res json(int status, String json) {
            Res r = new Res(); r.status = status; r.body = json.getBytes(StandardCharsets.UTF_8); return r;
        }
        public static Res json(String json) { return json(200, json); }
        public static Res error(int status, String message) {
            return json(status, Json.obj("ok", false, "error", message).toString());
        }
        public static Res html(int status, String html) {
            Res r = new Res(); r.status = status; r.mime = "text/html; charset=utf-8"; r.body = html.getBytes(StandardCharsets.UTF_8); return r;
        }
        public static Res bytes(String mime, byte[] body) { Res r = new Res(); r.mime = mime; r.body = body; return r; }
        public static Res redirect(String location) {
            Res r = new Res(); r.status = 302; r.mime = "text/plain"; r.headers.put("Location", location); return r;
        }
        public Res header(String k, String v) { headers.put(k, v); return this; }
    }

    /** Bir uç nokta grubu. İsteği işlemiyorsa null döner. Ağ işi yapabilir (sunucu iş parçacığında çağrılır). */
    public interface Route {
        Res handle(Req req);
    }
}
