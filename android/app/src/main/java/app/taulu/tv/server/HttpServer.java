package app.taulu.tv.server;

import app.taulu.tv.core.Access;
import app.taulu.tv.core.Http;
import app.taulu.tv.core.Hub;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import fi.iki.elonen.NanoHTTPD;

/** NanoHTTPD köprüsü: oturum -> Http.Req, ilk null olmayan Http.Res kazanır. /api/events SSE burada. */
public final class HttpServer extends NanoHTTPD {

    private static final int MAX_QUEUE = 200;

    private final Hub hub;
    private final List<Http.Route> routes;
    private final Set<SseClient> clients = ConcurrentHashMap.newKeySet();
    private final Hub.Listener listener;
    private ScheduledFuture<?> heartbeat;

    public HttpServer(Hub hub, int port, List<Http.Route> routes) {
        super("0.0.0.0", port);
        this.hub = hub;
        this.routes = routes;
        this.listener = json -> broadcast(frame("state", hub.serialize()));
    }

    @Override
    public void start(int timeout, boolean daemon) throws IOException {
        super.start(timeout, daemon);
        hub.addListener(listener);
        heartbeat = hub.io().scheduleWithFixedDelay(() -> broadcast(": ping\n\n".getBytes(StandardCharsets.UTF_8)),
                25, 25, TimeUnit.SECONDS);
    }

    public void shutdown() {
        hub.removeListener(listener);
        if (heartbeat != null) heartbeat.cancel(false);
        for (SseClient c : clients) c.close();
        clients.clear();
        stop();
    }

    /** gzip yok: SSE'yi arabelleğe alır, LAN/loopback'te gereksiz. */
    @Override
    protected boolean useGzipWhenAccepted(Response r) { return false; }

    // ---- SSE

    private static byte[] frame(String event, String data) {
        return ("event: " + event + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8);
    }

    /** Bloklamaz: yavaş/ölü istemci kuyruğu 200'ü aşarsa atılır. */
    private void broadcast(byte[] msg) {
        for (SseClient c : clients) {
            if (c.closed || c.queue.size() > MAX_QUEUE || !c.queue.offer(msg)) {
                c.close();
                clients.remove(c);
            }
        }
    }

    private Response sse() {
        SseClient c = new SseClient(clients);
        c.queue.offer("retry: 3000\n\n".getBytes(StandardCharsets.UTF_8));
        c.queue.offer(frame("state", hub.serialize()));
        clients.add(c);
        Response r = newChunkedResponse(Response.Status.OK, "text/event-stream", c);
        r.setGzipEncoding(false);
        r.addHeader("Cache-Control", "no-cache");
        r.addHeader("X-Accel-Buffering", "no");
        return r;
    }

    private static final class SseClient extends InputStream {
        final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        final Set<SseClient> owner;
        volatile boolean closed;
        private byte[] cur;
        private int pos;

        SseClient(Set<SseClient> owner) { this.owner = owner; }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            try {
                while (cur == null || pos >= cur.length) {
                    if (closed && queue.isEmpty()) return -1;
                    cur = queue.poll(1, TimeUnit.SECONDS);
                    pos = 0;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
            int n = Math.min(len, cur.length - pos);
            System.arraycopy(cur, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override public void close() {
            closed = true;
            owner.remove(this);
        }
    }

    // ---- Normal istekler

    @Override
    public Response serve(IHTTPSession session) {
        try {
            String path = session.getUri();
            Method m = session.getMethod();
            // CORS başlığı bilerek yok: başka bir site API yanıtlarını okuyamamalı
            if (m == Method.OPTIONS) return newFixedLengthResponse(Response.Status.NO_CONTENT, "text/plain", "");

            Map<String, String> headers = session.getHeaders();
            String host = headers.get("host");
            boolean guarded = Access.isProtected(path);
            if (guarded && !Access.sameOrigin(headers.get("origin"), host)) return toResponse(Http.Res.error(403, "cross-origin"));

            Map<String, String> query = new HashMap<>();
            String body = "";
            if (m == Method.POST || m == Method.PUT) {
                Map<String, String> files = new HashMap<>();
                try { session.parseBody(files); } catch (ResponseException e) {
                    return plain(e.getStatus(), "bad request");
                }
                String pd = files.get("postData");
                if (pd != null) body = pd;
            }
            for (Map.Entry<String, List<String>> e : session.getParameters().entrySet()) {
                List<String> v = e.getValue();
                if (v != null && !v.isEmpty()) query.put(e.getKey(), v.get(0));
            }

            String key = hub.settings().pushKey();
            boolean local = Access.isLocal(session.getRemoteIpAddress(), host);
            boolean keyed = Access.keyMatches(query.get("k"), key)
                    || Access.keyMatches(headers.get(Access.HEADER), key)
                    || Access.keyMatches(session.getCookies().read(Access.COOKIE), key)
                    || Access.keyMatches(bodyKey(body), key);
            if (!local && !keyed) {
                if (path.equals("/api/health")) return toResponse(Http.Res.json("{\"ok\":true}"));
                if (guarded) return toResponse(Http.Res.error(403, "key required"));
                if (path.equals("/") || path.equals("/index.html")) return toResponse(Http.Res.html(403, KEY_PAGE));
            }
            // Uzak tarayıcı: /?k=ANAHTAR bir kez açılır; anahtar çereze geçer, adres çubuğunda kalmaz
            if (!local && m == Method.GET && path.equals("/") && Access.keyMatches(query.get("k"), key)) {
                return toResponse(Http.Res.redirect("/").header("Cache-Control", "no-store").header("Set-Cookie",
                        Access.COOKIE + "=" + key + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=31536000"));
            }
            if (keyed) query.put("k", key); // başlık/çerezle gelen anahtarı uç noktaların kendi denetimi de görsün

            if (m == Method.GET && path.equals("/api/events")) return sse();

            Http.Req req = new Http.Req(m.name(), path, query, body, session.getRemoteIpAddress());
            Http.Res res = null;
            for (Http.Route route : routes) {
                res = route.handle(req);
                if (res != null) break;
            }
            if (res == null) res = Http.Res.error(404, "not found");
            return toResponse(res);
        } catch (Throwable t) {
            android.util.Log.w("Taulu", "serve failed", t);
            return plain(Response.Status.INTERNAL_ERROR, "server error");
        }
    }

    private static final String KEY_PAGE = "<!doctype html><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>Taulu</title>"
            + "<body style=\"font:16px system-ui;max-width:560px;margin:10vh auto;padding:0 16px\"><h2>Anahtar gerekli</h2>"
            + "<p>Bu adresi sonuna <code>?k=ANAHTAR</code> ekleyerek aç. Anahtar, televizyonda Ayarlar ekranındadır.</p></body>";

    /** JSON gövdesindeki "k" alanı; yoksa null. */
    private static String bodyKey(String body) {
        if (!body.trim().startsWith("{")) return null;
        try { return new JSONObject(body).optString("k", null); } catch (JSONException e) { return null; }
    }

    private static Response plain(Response.IStatus st, String msg) {
        return newFixedLengthResponse(st, "text/plain; charset=utf-8", msg);
    }

    private static Response toResponse(Http.Res res) {
        Response.IStatus st = status(res.status);
        Response r = newFixedLengthResponse(st, res.mime, new ByteArrayInputStream(res.body), res.body.length);
        r.setGzipEncoding(false);
        for (Map.Entry<String, String> h : res.headers.entrySet()) r.addHeader(h.getKey(), h.getValue());
        return r;
    }

    private static Response.IStatus status(final int code) {
        for (Response.Status s : Response.Status.values()) if (s.getRequestStatus() == code) return s;
        return new Response.IStatus() {
            @Override public String getDescription() { return code + " Status"; }
            @Override public int getRequestStatus() { return code; }
        };
    }
}
