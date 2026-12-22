package app.taulu.tv.usage;

import android.util.Base64;
import android.util.Log;

import app.taulu.tv.core.Http;
import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Json;
import app.taulu.tv.core.Source;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Claude & Codex kullanım kotaları (PC kapalıyken de Mi Box'tan doğrudan yoklar).
 *
 * - Token deposu: filesDir/usage-tokens.json (Mi Box'a özel bağımsız OAuth oturumları — PC token'larını bozmaz)
 * - Önbellek: filesDir/usage-cache.json (yeniden başlatmada son bilinen değerler hemen görünür)
 * - Uç noktalar:
 *     GET  /api/usage/status              (duyarlı olmayan durum özeti)
 *     POST /api/usage/token?k=<pushKey>   {claude?:{...}, codex?:{...}} (token içe aktar + yokla)
 *     POST /api/usage/push?k=<pushKey>    {claude?:{...}, codex?:{...}} (PC ajanından yedek/senkron itme)
 *     POST /api/usage/refresh?k=<pushKey> (hemen yenile; yerel istekte anahtar gerekmez)
 *     POST /api/usage/clear?k=<pushKey>   {provider:"claude"|"codex"|"all"}
 */
public final class UsageSource implements Source, Http.Route {

    private static final String TAG = "Taulu";
    private static final long POLL_MS = 3 * 60_000L;           // 3 dk (rate-limit dostu)
    private static final long CLAUDE_MIN_POLL_MS = 10 * 60_000L;
    private static final long BACKOFF_429_MS = 10 * 60_000L;   // 429'da en az 10 dk bekle
    private static final long REFRESH_SKEW_MS = 10 * 60_000L;  // bitmeden 10 dk önce yenile
    private static final int TIMEOUT_MS = 15_000;

    private static final String CLAUDE_CLIENT_ID = "9d1c250a-e61b-44d9-88ed-5944d1962f5e";
    private static final String CLAUDE_TOKEN_URL = "https://platform.claude.com/v1/oauth/token";
    private static final String CLAUDE_USAGE_URL = "https://api.anthropic.com/api/oauth/usage";
    private static final String CLAUDE_UA = "claude-cli/2.1.329 (external, cli)";

    private static final String CODEX_CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann";
    private static final String CODEX_TOKEN_URL = "https://auth.openai.com/oauth/token";
    private static final String CODEX_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage";
    private static final String CODEX_RESET_CREDITS_URL = "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits";
    private static final String CODEX_UA = "codex-cli/0.1.0";

    private static final Pattern ISO_TS = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2})T(\\d{2}:\\d{2}:\\d{2})(?:\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})$");

    private static final class Resp {
        int status;
        String body = "";
        String retryAfter;
    }

    private volatile Hub hub;
    private volatile boolean stopped = true;
    private ScheduledFuture<?> timer;
    private java.io.File tokenFile;
    private java.io.File cacheFile;

    private final Object tokenLock = new Object();
    private final Object pollLock = new Object();
    private final Object cacheLock = new Object();

    private JSONObject tokens = new JSONObject();  // { claude: {...}, codex: {...} }
    private JSONObject cache = new JSONObject();   // { claude: {...}, codex: {...} }

    private long claudeBackoffUntil = 0L;
    private long claudeLastFetchAt = 0L;
    private long codexBackoffUntil = 0L;

    @Override
    public void start(Hub h) {
        hub = h;
        stopped = false;
        tokenFile = new java.io.File(h.dataDir(), "usage-tokens.json");
        cacheFile = new java.io.File(h.dataDir(), "usage-cache.json");
        loadTokens();
        loadCache();
        publish();
        schedule(4_000L);
    }

    @Override
    public synchronized void stop() {
        stopped = true;
        if (timer != null) timer.cancel(false);
    }

    private synchronized void schedule(long delayMs) {
        Hub h = hub;
        if (stopped || h == null) return;
        if (timer != null) timer.cancel(false);
        try {
            timer = h.io().schedule(this::pollAll, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) { }
    }

    // ---- Kalıcılık

    private void loadTokens() {
        String txt = Json.readFile(tokenFile);
        synchronized (tokenLock) {
            tokens = new JSONObject();
            if (txt != null) {
                try { tokens = new JSONObject(txt); } catch (Exception ignored) { }
            }
        }
    }

    private void saveTokensLocked() {
        String txt = tokens.toString();
        Json.writeFileAtomic(tokenFile, txt);
    }

    private void loadCache() {
        String txt = Json.readFile(cacheFile);
        synchronized (cacheLock) {
            cache = new JSONObject();
            if (txt != null) {
                try { cache = new JSONObject(txt); } catch (Exception ignored) { }
            }
        }
    }

    private void saveCacheLocked() {
        String txt = cache.toString();
        Json.writeFileAtomic(cacheFile, txt);
    }

    private boolean hasProviderToken(String name) {
        synchronized (tokenLock) {
            JSONObject t = tokens.optJSONObject(name);
            return t != null && (!t.optString("refresh_token", "").isEmpty() || !t.optString("access_token", "").isEmpty());
        }
    }

    // ---- Yayın

    private void publish() {
        Hub h = hub;
        if (h == null) return;
        JSONObject out = new JSONObject();
        synchronized (cacheLock) {
            Json.put(out, "claude", buildPublicEntry("claude"));
            Json.put(out, "codex", buildPublicEntry("codex"));
        }
        h.patchSection("usage", out);
    }

    private JSONObject buildPublicEntry(String provider) {
        JSONObject c = cache.optJSONObject(provider);
        JSONObject res = c != null ? Json.copy(c) : new JSONObject();
        boolean cfg = hasProviderToken(provider);
        Json.put(res, "configured", cfg);
        if (!res.has("ok")) Json.put(res, "ok", false);
        return res;
    }

    // ---- Yoklama

    private void pollAll() {
        synchronized (pollLock) {
            if (stopped) return;
            boolean changed = false;
            if (hasProviderToken("claude")) changed |= pollClaude();
            if (hasProviderToken("codex")) changed |= pollCodex();
            if (changed) publish();
        }
        schedule(POLL_MS);
    }

    // ---- Claude

    private boolean pollClaude() {
        long now = System.currentTimeMillis();
        if (now < claudeBackoffUntil) return false;
        if (claudeLastFetchAt > 0L && now - claudeLastFetchAt < CLAUDE_MIN_POLL_MS) return false;
        try {
            String access = ensureClaudeToken(false);
            if (access == null || access.isEmpty()) {
                if (System.currentTimeMillis() < claudeBackoffUntil) return recordSoftError("claude", "Hız sınırı (429)");
                return recordError("claude", "Oturum gerekli");
            }

            Resp r = fetchClaudeUsage(access);
            if (r.status == 401) {
                access = ensureClaudeToken(true);
                if (access == null || access.isEmpty()) {
                    if (System.currentTimeMillis() < claudeBackoffUntil) return recordSoftError("claude", "Hız sınırı (429)");
                    return recordError("claude", "Oturum yenilenemedi");
                }
                r = fetchClaudeUsage(access);
            }
            if (r.status == 429) {
                long wait = parseRetryAfterMs(r.retryAfter, BACKOFF_429_MS);
                claudeBackoffUntil = System.currentTimeMillis() + wait;
                Log.w(TAG, "claude usage 429; backoff " + (wait / 1000) + "s");
                return recordSoftError("claude", "Hız sınırı (429)");
            }
            if (r.status < 200 || r.status >= 300) {
                String msg = "HTTP " + r.status;
                if (r.status == 401 || r.status == 403) msg = "Yeniden giriş gerekli (" + r.status + ")";
                Log.w(TAG, "claude usage fail: " + r.status + " " + trim(r.body, 160));
                return recordError("claude", msg);
            }
            JSONObject parsed = parseClaudeUsage(new JSONObject(r.body));
            synchronized (tokenLock) {
                JSONObject t = tokens.optJSONObject("claude");
                String plan = t == null ? "" : t.optString("plan", "");
                if (!plan.isEmpty() && parsed.optString("plan", "").isEmpty()) Json.put(parsed, "plan", plan);
            }
            long fetchedAt = System.currentTimeMillis();
            Json.put(parsed, "source", "direct");
            Json.put(parsed, "ok", true);
            Json.put(parsed, "error", "");
            Json.put(parsed, "updatedAt", fetchedAt);
            synchronized (cacheLock) {
                Json.put(cache, "claude", parsed);
                saveCacheLocked();
            }
            claudeLastFetchAt = fetchedAt;
            return true;
        } catch (Exception e) {
            Log.w(TAG, "claude usage error: " + e.getMessage());
            return recordSoftError("claude", "Bağlantı hatası");
        }
    }

    private Resp fetchClaudeUsage(String access) throws IOException {
        Map<String, String> h = new HashMap<>();
        h.put("Authorization", "Bearer " + access);
        h.put("anthropic-beta", "oauth-2025-04-20");
        h.put("User-Agent", CLAUDE_UA);
        h.put("Accept", "application/json");
        return httpRequest("GET", CLAUDE_USAGE_URL, h, null);
    }

    private String ensureClaudeToken(boolean forceRefresh) throws IOException {
        String access, refresh, clientId;
        long expiresAt;
        synchronized (tokenLock) {
            JSONObject t = tokens.optJSONObject("claude");
            if (t == null) return null;
            access = t.optString("access_token", "");
            refresh = t.optString("refresh_token", "");
            expiresAt = t.optLong("expires_at", 0L);
            clientId = t.optString("client_id", CLAUDE_CLIENT_ID);
            if (clientId.isEmpty()) clientId = CLAUDE_CLIENT_ID;
        }
        long now = System.currentTimeMillis();
        boolean expired = expiresAt > 0 && now >= expiresAt - REFRESH_SKEW_MS;
        if (!forceRefresh && !access.isEmpty() && !expired) return access;
        if (refresh.isEmpty()) return forceRefresh ? null : (access.isEmpty() ? null : access);

        JSONObject body = Json.obj(
                "grant_type", "refresh_token",
                "refresh_token", refresh,
                "client_id", clientId);
        Map<String, String> h = new HashMap<>();
        h.put("Content-Type", "application/json");
        h.put("Accept", "application/json");
        h.put("User-Agent", CLAUDE_UA);
        Resp r = httpRequest("POST", CLAUDE_TOKEN_URL, h, body.toString());
        if (r.status == 429) {
            long wait = parseRetryAfterMs(r.retryAfter, BACKOFF_429_MS);
            claudeBackoffUntil = System.currentTimeMillis() + wait;
            Log.w(TAG, "claude token refresh 429; backoff " + (wait / 1000) + "s");
            return null;
        }
        if (r.status < 200 || r.status >= 300) {
            Log.w(TAG, "claude token refresh failed: " + r.status + " " + trim(r.body, 160));
            return null;
        }
        try {
            JSONObject j = new JSONObject(r.body);
            String newAccess = j.optString("access_token", "");
            if (newAccess.isEmpty()) return null;
            String newRefresh = j.optString("refresh_token", "");
            long expiresIn = j.optLong("expires_in", 28800L);
            long newExp = System.currentTimeMillis() + expiresIn * 1000L;
            synchronized (tokenLock) {
                JSONObject t = tokens.optJSONObject("claude");
                if (t == null) { t = new JSONObject(); Json.put(tokens, "claude", t); }
                Json.put(t, "access_token", newAccess);
                if (!newRefresh.isEmpty()) Json.put(t, "refresh_token", newRefresh);
                Json.put(t, "expires_at", newExp);
                Json.put(t, "client_id", clientId);
                saveTokensLocked();
            }
            Log.i(TAG, "claude token refreshed");
            return newAccess;
        } catch (Exception e) {
            Log.w(TAG, "claude refresh parse error: " + e.getMessage());
            return null;
        }
    }

    private static JSONObject parseClaudeUsage(JSONObject j) {
        JSONObject out = new JSONObject();
        JSONObject fh = j.optJSONObject("five_hour");
        if (fh != null) Json.put(out, "fiveHour", claudeWindow(fh));
        JSONObject sd = j.optJSONObject("seven_day");
        if (sd != null) Json.put(out, "sevenDay", claudeWindow(sd));
        JSONObject sds = j.optJSONObject("seven_day_sonnet");
        if (sds != null) Json.put(out, "sevenDaySonnet", claudeWindow(sds));
        JSONObject sdo = j.optJSONObject("seven_day_opus");
        if (sdo != null) Json.put(out, "sevenDayOpus", claudeWindow(sdo));
        JSONObject extra = j.optJSONObject("extra_usage");
        if (extra != null && extra.optBoolean("is_enabled", false)) {
            JSONObject ex = new JSONObject();
            Json.put(ex, "enabled", true);
            if (!extra.isNull("utilization")) Json.put(ex, "percent", Math.round(extra.optDouble("utilization", 0)));
            if (!extra.isNull("used_credits")) Json.put(ex, "used", extra.optDouble("used_credits", 0));
            if (!extra.isNull("monthly_limit")) Json.put(ex, "limit", extra.optDouble("monthly_limit", 0));
            Json.put(out, "extra", ex);
        }
        return out;
    }

    private static JSONObject claudeWindow(JSONObject w) {
        JSONObject o = new JSONObject();
        double u = w.optDouble("utilization", 0);
        if (Double.isNaN(u) || Double.isInfinite(u)) u = 0;
        Json.put(o, "percent", Math.round(Math.max(0, Math.min(100, u))));
        Long resets = parseIsoToEpochMs(w.optString("resets_at", ""));
        if (resets != null) Json.put(o, "resetsAt", resets);
        return o;
    }

    // ---- Codex

    private boolean pollCodex() {
        long now = System.currentTimeMillis();
        if (now < codexBackoffUntil) return false;
        try {
            String[] pair = ensureCodexToken(false);
            if (pair == null || pair[0] == null || pair[0].isEmpty()) return recordError("codex", "Oturum gerekli");

            Resp r = fetchCodexUsage(pair[0], pair[1]);
            if (r.status == 401) {
                pair = ensureCodexToken(true);
                if (pair == null || pair[0] == null || pair[0].isEmpty()) return recordError("codex", "Oturum yenilenemedi");
                r = fetchCodexUsage(pair[0], pair[1]);
            }
            if (r.status == 429) {
                long wait = parseRetryAfterMs(r.retryAfter, BACKOFF_429_MS);
                codexBackoffUntil = System.currentTimeMillis() + wait;
                Log.w(TAG, "codex usage 429; backoff " + (wait / 1000) + "s");
                return recordSoftError("codex", "Hız sınırı (429)");
            }
            if (r.status < 200 || r.status >= 300) {
                String msg = r.status == 403 ? "Erişim engeli (403)" : (r.status == 401 ? "Yeniden giriş gerekli" : "HTTP " + r.status);
                Log.w(TAG, "codex usage fail: " + r.status + " " + trim(r.body, 160));
                return recordError("codex", msg);
            }
            JSONObject rawUsage = new JSONObject(r.body);
            try {
                Resp rcResp = fetchCodexResetCredits(pair[0], pair[1]);
                if (rcResp.status >= 200 && rcResp.status < 300 && !rcResp.body.isEmpty()) {
                    Json.put(rawUsage, "reset_credits_detail", new JSONObject(rcResp.body));
                }
            } catch (Exception ignored) { }
            JSONObject parsed = parseCodexUsage(rawUsage);
            Json.put(parsed, "source", "direct");
            Json.put(parsed, "ok", true);
            Json.put(parsed, "error", "");
            Json.put(parsed, "updatedAt", System.currentTimeMillis());
            synchronized (cacheLock) {
                Json.put(cache, "codex", parsed);
                saveCacheLocked();
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "codex usage error: " + e.getMessage());
            return recordSoftError("codex", "Bağlantı hatası");
        }
    }

    private Resp fetchCodexUsage(String access, String accountId) throws IOException {
        return fetchCodexGet(CODEX_USAGE_URL, access, accountId);
    }

    private Resp fetchCodexResetCredits(String access, String accountId) throws IOException {
        return fetchCodexGet(CODEX_RESET_CREDITS_URL, access, accountId);
    }

    private Resp fetchCodexGet(String url, String access, String accountId) throws IOException {
        Map<String, String> h = new HashMap<>();
        h.put("Authorization", "Bearer " + access);
        if (accountId != null && !accountId.isEmpty()) h.put("ChatGPT-Account-Id", accountId);
        h.put("User-Agent", CODEX_UA);
        h.put("Accept", "application/json");
        return httpRequest("GET", url, h, null);
    }

    private String[] ensureCodexToken(boolean forceRefresh) throws IOException {
        String access, refresh, accountId, clientId;
        long expiresAt;
        synchronized (tokenLock) {
            JSONObject t = tokens.optJSONObject("codex");
            if (t == null) return null;
            access = t.optString("access_token", "");
            refresh = t.optString("refresh_token", "");
            accountId = t.optString("account_id", "");
            expiresAt = t.optLong("expires_at", 0L);
            clientId = t.optString("client_id", CODEX_CLIENT_ID);
            if (clientId.isEmpty()) clientId = CODEX_CLIENT_ID;
        }
        if (expiresAt == 0L && !access.isEmpty()) expiresAt = jwtExpMs(access);
        long now = System.currentTimeMillis();
        boolean expired = expiresAt > 0 && now >= expiresAt - REFRESH_SKEW_MS;
        if (!forceRefresh && !access.isEmpty() && !expired) return new String[] { access, accountId };
        if (refresh.isEmpty()) return forceRefresh ? null : (access.isEmpty() ? null : new String[] { access, accountId });

        JSONObject body = Json.obj(
                "client_id", clientId,
                "grant_type", "refresh_token",
                "refresh_token", refresh);
        Map<String, String> h = new HashMap<>();
        h.put("Content-Type", "application/json");
        h.put("Accept", "application/json");
        h.put("User-Agent", CODEX_UA);
        Resp r = httpRequest("POST", CODEX_TOKEN_URL, h, body.toString());
        if (r.status < 200 || r.status >= 300) {
            Log.w(TAG, "codex token refresh failed: " + r.status + " " + trim(r.body, 160));
            return null;
        }
        try {
            JSONObject j = new JSONObject(r.body);
            String newAccess = j.optString("access_token", "");
            if (newAccess.isEmpty()) return null;
            String newRefresh = j.optString("refresh_token", "");
            long newExp = jwtExpMs(newAccess);
            if (newExp == 0L) {
                long expiresIn = j.optLong("expires_in", 3600L);
                newExp = System.currentTimeMillis() + expiresIn * 1000L;
            }
            if (accountId.isEmpty()) {
                String idTok = j.optString("id_token", "");
                accountId = extractChatGptAccountId(idTok.isEmpty() ? newAccess : idTok);
            }
            synchronized (tokenLock) {
                JSONObject t = tokens.optJSONObject("codex");
                if (t == null) { t = new JSONObject(); Json.put(tokens, "codex", t); }
                Json.put(t, "access_token", newAccess);
                if (!newRefresh.isEmpty()) Json.put(t, "refresh_token", newRefresh);
                if (!accountId.isEmpty()) Json.put(t, "account_id", accountId);
                Json.put(t, "expires_at", newExp);
                Json.put(t, "client_id", clientId);
                saveTokensLocked();
            }
            Log.i(TAG, "codex token refreshed");
            return new String[] { newAccess, accountId };
        } catch (Exception e) {
            Log.w(TAG, "codex refresh parse error: " + e.getMessage());
            return null;
        }
    }

    private static JSONObject parseCodexUsage(JSONObject j) {
        JSONObject out = new JSONObject();
        String plan = j.optString("plan_type", "").trim();
        if (!plan.isEmpty()) Json.put(out, "plan", plan);

        JSONObject rl = j.optJSONObject("rate_limit");
        if (rl == null) rl = j;
        if (rl.has("limit_reached")) Json.put(out, "limitReached", rl.optBoolean("limit_reached", false));

        JSONObject w1 = rl.optJSONObject("primary_window");
        JSONObject w2 = rl.optJSONObject("secondary_window");
        assignCodexWindow(out, w1, true);
        assignCodexWindow(out, w2, false);

        JSONObject rc = null;
        JSONObject rcDetail = j.optJSONObject("reset_credits_detail");
        if (rcDetail != null) {
            rc = parseCodexResetCredits(rcDetail);
        } else if (j.optJSONObject("resetCredits") != null) {
            rc = sanitizeResetCredits(j.optJSONObject("resetCredits"));
        } else if (j.optJSONObject("rate_limit_reset_credits") != null) {
            rc = parseCodexResetCredits(j.optJSONObject("rate_limit_reset_credits"));
        }
        if (rc != null) Json.put(out, "resetCredits", rc);
        return out;
    }

    private static JSONObject parseCodexResetCredits(JSONObject rc) {
        if (rc == null) return null;
        long now = System.currentTimeMillis();
        int avail = rc.optInt("available_count", -1);
        JSONArray list = rc.optJSONArray("credits");
        if (list == null) list = rc.optJSONArray("data");
        int activeCount = 0;
        Long soonestExp = null;
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                String st = item.optString("status", "available").trim().toLowerCase(Locale.ROOT);
                if (!st.isEmpty() && !"available".equals(st)) continue;
                Long exp = parseIsoToEpochMs(item.optString("expires_at", ""));
                if (exp != null && exp <= now) continue;
                activeCount++;
                if (exp != null && (soonestExp == null || exp < soonestExp)) {
                    soonestExp = exp;
                }
            }
        }
        if (avail < 0) avail = activeCount;
        JSONObject out = new JSONObject();
        Json.put(out, "available", Math.max(0, avail));
        if (soonestExp != null) Json.put(out, "expiresAt", soonestExp);
        return out;
    }

    private static JSONObject sanitizeResetCredits(JSONObject rc) {
        if (rc == null) return null;
        JSONObject out = new JSONObject();
        Json.put(out, "available", Math.max(0, rc.optInt("available", 0)));
        long exp = rc.optLong("expiresAt", 0L);
        if (exp > 0L) Json.put(out, "expiresAt", exp < 100_000_000_000L ? exp * 1000L : exp);
        return out;
    }

    private static void assignCodexWindow(JSONObject out, JSONObject w, boolean isPrimary) {
        if (w == null) return;
        int winSec = w.optInt("limit_window_seconds", 0);
        String key;
        if (winSec > 0 && winSec <= 25_200) key = "fiveHour";
        else if (winSec >= 86_400) key = "sevenDay";
        else key = isPrimary ? "fiveHour" : "sevenDay";

        JSONObject o = new JSONObject();
        double u = w.optDouble("used_percent", 0);
        if (Double.isNaN(u) || Double.isInfinite(u)) u = 0;
        Json.put(o, "percent", Math.round(Math.max(0, Math.min(100, u))));
        long resetAtSec = w.optLong("reset_at", 0L);
        if (resetAtSec > 0L) {
            Json.put(o, "resetsAt", resetAtSec < 100_000_000_000L ? resetAtSec * 1000L : resetAtSec);
        } else {
            long afterSec = w.optLong("reset_after_seconds", 0L);
            if (afterSec > 0L) Json.put(o, "resetsAt", System.currentTimeMillis() + afterSec * 1000L);
        }
        if (winSec > 0) Json.put(o, "windowSec", winSec);
        Json.put(out, key, o);
    }

    /** Hata durumunda önceki geçerli veriyi (varsa) korur ama hatayı not eder. */
    private boolean recordSoftError(String provider, String err) {
        synchronized (cacheLock) {
            JSONObject cur = cache.optJSONObject(provider);
            if (cur == null) cur = new JSONObject();
            if (!cur.has("fiveHour") && !cur.has("sevenDay")) Json.put(cur, "ok", false);
            Json.put(cur, "error", err);
            Json.put(cache, provider, cur);
        }
        return true;
    }

    private boolean recordError(String provider, String err) {
        synchronized (cacheLock) {
            JSONObject cur = cache.optJSONObject(provider);
            if (cur == null) cur = new JSONObject();
            Json.put(cur, "ok", false);
            Json.put(cur, "error", err);
            Json.put(cache, provider, cur);
        }
        return true;
    }

    // ---- HTTP Rotaları

    @Override
    public Http.Res handle(Http.Req req) {
        String p = req.path;
        if (!p.startsWith("/api/usage/")) return null;

        if (p.equals("/api/usage/status") && (req.method.equals("GET") || req.method.equals("HEAD"))) {
            JSONObject out;
            synchronized (cacheLock) {
                out = Json.obj("ok", true,
                        "claude", statusOf("claude"),
                        "codex", statusOf("codex"));
            }
            return Http.Res.json(out.toString()).header("Cache-Control", "no-store");
        }

        if (!req.method.equals("POST")) return Http.Res.error(405, "method not allowed");

        JSONObject body = parseBody(req.body);
        if (body == null) return Http.Res.error(400, "invalid json");

        boolean authed = authorized(req, body);
        if (p.equals("/api/usage/refresh")) {
            if (!authed && !req.isLocal()) return Http.Res.error(403, "forbidden");
            claudeBackoffUntil = 0L;
            claudeLastFetchAt = 0L;
            codexBackoffUntil = 0L;
            schedule(0L);
            return Http.Res.json("{\"ok\":true}");
        }

        if (!authed) return Http.Res.error(403, "forbidden");

        if (p.equals("/api/usage/token")) {
            return handleTokenImport(body);
        }

        if (p.equals("/api/usage/push")) {
            return handlePush(body);
        }

        if (p.equals("/api/usage/clear")) {
            String prov = body.optString("provider", req.q("provider") == null ? "all" : req.q("provider")).trim().toLowerCase(Locale.ROOT);
            synchronized (tokenLock) {
                if ("claude".equals(prov) || "all".equals(prov)) tokens.remove("claude");
                if ("codex".equals(prov) || "all".equals(prov)) tokens.remove("codex");
                saveTokensLocked();
            }
            synchronized (cacheLock) {
                if ("claude".equals(prov) || "all".equals(prov)) cache.remove("claude");
                if ("codex".equals(prov) || "all".equals(prov)) cache.remove("codex");
                saveCacheLocked();
            }
            publish();
            return Http.Res.json("{\"ok\":true}");
        }

        return Http.Res.error(404, "not found");
    }

    private JSONObject statusOf(String provider) {
        JSONObject c = cache.optJSONObject(provider);
        JSONObject o = Json.obj("configured", hasProviderToken(provider));
        if (c != null) {
            Json.put(o, "ok", c.optBoolean("ok", false));
            Json.put(o, "source", c.optString("source", ""));
            Json.put(o, "plan", c.optString("plan", ""));
            Json.put(o, "error", c.optString("error", ""));
            if (c.has("updatedAt")) Json.put(o, "updatedAt", c.optLong("updatedAt", 0L));
        } else {
            Json.put(o, "ok", false);
        }
        return o;
    }

    private Http.Res handleTokenImport(JSONObject body) {
        boolean any = false;
        boolean needPoll = false;
        JSONObject claudeInitialUsage = null;
        String claudePlan = "";
        synchronized (tokenLock) {
            JSONObject cl = body.optJSONObject("claude");
            if (cl != null && (!cl.optString("refresh_token", "").isEmpty() || !cl.optString("access_token", "").isEmpty())) {
                JSONObject dst = new JSONObject();
                Json.put(dst, "access_token", cl.optString("access_token", ""));
                Json.put(dst, "refresh_token", cl.optString("refresh_token", ""));
                Json.put(dst, "expires_at", cl.optLong("expires_at", 0L));
                claudePlan = cl.optString("plan", cl.optString("subscriptionType", ""));
                Json.put(dst, "plan", claudePlan);
                String cid = cl.optString("client_id", CLAUDE_CLIENT_ID);
                Json.put(dst, "client_id", cid.isEmpty() ? CLAUDE_CLIENT_ID : cid);
                Json.put(tokens, "claude", dst);
                claudeBackoffUntil = 0L;
                claudeLastFetchAt = 0L;
                claudeInitialUsage = cl.optJSONObject("usage");
                if (claudeInitialUsage == null) needPoll = true;
                any = true;
            }
            JSONObject cx = body.optJSONObject("codex");
            if (cx != null && (!cx.optString("refresh_token", "").isEmpty() || !cx.optString("access_token", "").isEmpty())) {
                JSONObject dst = new JSONObject();
                String accTok = cx.optString("access_token", "");
                String accId = cx.optString("account_id", "");
                if (accId.isEmpty() && !accTok.isEmpty()) accId = extractChatGptAccountId(accTok);
                long exp = cx.optLong("expires_at", 0L);
                if (exp == 0L && !accTok.isEmpty()) exp = jwtExpMs(accTok);
                Json.put(dst, "access_token", accTok);
                Json.put(dst, "refresh_token", cx.optString("refresh_token", ""));
                Json.put(dst, "account_id", accId);
                Json.put(dst, "expires_at", exp);
                String cid = cx.optString("client_id", CODEX_CLIENT_ID);
                Json.put(dst, "client_id", cid.isEmpty() ? CODEX_CLIENT_ID : cid);
                Json.put(tokens, "codex", dst);
                codexBackoffUntil = 0L;
                needPoll = true;
                any = true;
            }
            if (!any) return Http.Res.error(400, "claude or codex token required");
            saveTokensLocked();
        }
        if (claudeInitialUsage != null) {
            JSONObject parsed = parseClaudeUsage(claudeInitialUsage);
            if (parsed.has("fiveHour") || parsed.has("sevenDay")) {
                long now = System.currentTimeMillis();
                if (!claudePlan.isEmpty() && parsed.optString("plan", "").isEmpty()) Json.put(parsed, "plan", claudePlan);
                Json.put(parsed, "source", "direct");
                Json.put(parsed, "ok", true);
                Json.put(parsed, "error", "");
                Json.put(parsed, "updatedAt", now);
                synchronized (cacheLock) {
                    Json.put(cache, "claude", parsed);
                    saveCacheLocked();
                }
                claudeLastFetchAt = now;
            } else {
                needPoll = true;
            }
        }
        publish();
        schedule(needPoll ? 200L : POLL_MS);
        return Http.Res.json("{\"ok\":true}");
    }

    /** PC ajanından yedek/senkron kullanım verisi alır (doğrudan yoklama yoksa veya hata veriyorsa güncel kalır). */
    private Http.Res handlePush(JSONObject body) {
        boolean changed = false;
        long now = System.currentTimeMillis();
        synchronized (cacheLock) {
            for (String prov : new String[] { "claude", "codex" }) {
                JSONObject in = body.optJSONObject(prov);
                if (in == null) continue;
                JSONObject norm = normalizePushed(prov, in, now);
                if (norm == null) continue;
                Json.put(cache, prov, norm);
                changed = true;
            }
            if (changed) saveCacheLocked();
        }
        if (!changed) return Http.Res.error(400, "claude or codex usage required");
        publish();
        return Http.Res.json("{\"ok\":true}");
    }

    private static JSONObject normalizePushed(String prov, JSONObject in, long now) {
        JSONObject out;
        if ("claude".equals(prov) && (in.has("five_hour") || in.has("seven_day"))) {
            out = parseClaudeUsage(in);
        } else if ("codex".equals(prov) && (in.has("rate_limit") || in.has("primary_window"))) {
            out = parseCodexUsage(in);
        } else {
            out = new JSONObject();
            if (in.optJSONObject("fiveHour") != null) Json.put(out, "fiveHour", sanitizeWin(in.optJSONObject("fiveHour")));
            if (in.optJSONObject("sevenDay") != null) Json.put(out, "sevenDay", sanitizeWin(in.optJSONObject("sevenDay")));
            if (in.optJSONObject("resetCredits") != null) Json.put(out, "resetCredits", sanitizeResetCredits(in.optJSONObject("resetCredits")));
            if (!in.optString("plan", "").isEmpty()) Json.put(out, "plan", in.optString("plan", ""));
        }
        if (!out.has("fiveHour") && !out.has("sevenDay")) return null;
        Json.put(out, "source", "pc");
        Json.put(out, "ok", true);
        Json.put(out, "error", "");
        Json.put(out, "updatedAt", now);
        return out;
    }

    private static JSONObject sanitizeWin(JSONObject w) {
        JSONObject o = new JSONObject();
        double p = w.optDouble("percent", 0);
        if (Double.isNaN(p) || Double.isInfinite(p)) p = 0;
        Json.put(o, "percent", Math.round(Math.max(0, Math.min(100, p))));
        long r = w.optLong("resetsAt", 0L);
        if (r > 0L) Json.put(o, "resetsAt", r < 100_000_000_000L ? r * 1000L : r);
        return o;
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

    // ---- HTTP + Zaman + JWT yardımcıları

    private static Resp httpRequest(String method, String urlStr, Map<String, String> headers, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setInstanceFollowRedirects(true);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        }
        if (body != null) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = c.getOutputStream()) { out.write(bytes); }
        }
        Resp r = new Resp();
        r.status = c.getResponseCode();
        r.retryAfter = c.getHeaderField("Retry-After");
        InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in != null) {
            try (InputStream s = in) { r.body = Json.readAll(s); }
        }
        c.disconnect();
        return r;
    }

    private static long parseRetryAfterMs(String h, long fallbackMs) {
        if (h == null || h.trim().isEmpty()) return fallbackMs;
        try {
            long sec = Long.parseLong(h.trim());
            return Math.max(fallbackMs, Math.min(3600_000L, sec * 1000L));
        } catch (NumberFormatException e) {
            return fallbackMs;
        }
    }

    /** API 24 uyumlu ISO-8601 (UTC / ofsetli) -> epoch ms. */
    static Long parseIsoToEpochMs(String s) {
        if (s == null || s.trim().isEmpty()) return null;
        Matcher m = ISO_TS.matcher(s.trim());
        if (!m.matches()) return null;
        String base = m.group(1) + "T" + m.group(2);
        String tz = m.group(3);
        try {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = fmt.parse(base);
            if (d == null) return null;
            long ms = d.getTime();
            if (!"Z".equals(tz)) {
                String clean = tz.replace(":", "");
                int sign = clean.charAt(0) == '-' ? -1 : 1;
                int hh = Integer.parseInt(clean.substring(1, 3));
                int mm = Integer.parseInt(clean.substring(3, 5));
                ms -= sign * ((hh * 60L + mm) * 60_000L);
            }
            return ms;
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONObject decodeJwtPayload(String jwt) {
        if (jwt == null) return null;
        String[] parts = jwt.split("\\.");
        if (parts.length < 2) return null;
        try {
            byte[] decoded = Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            return new JSONObject(new String(decoded, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static long jwtExpMs(String jwt) {
        JSONObject p = decodeJwtPayload(jwt);
        if (p == null) return 0L;
        long exp = p.optLong("exp", 0L);
        return exp > 0L ? exp * 1000L : 0L;
    }

    private static String extractChatGptAccountId(String jwt) {
        JSONObject p = decodeJwtPayload(jwt);
        if (p == null) return "";
        JSONObject auth = p.optJSONObject("https://api.openai.com/auth");
        if (auth != null) {
            String id = auth.optString("chatgpt_account_id", "");
            if (!id.isEmpty()) return id;
        }
        return "";
    }

    private static String trim(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) : s;
    }
}
