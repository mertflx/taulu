package app.taulu.tv.core;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Merkezi durum (server/state.js'in Java karşılığı). docs/music-contract.md ve docs/android-backend.md'ye uyar.
 *
 * İş parçacığı modeli: TÜM durum değişiklikleri tek bir "state" iş parçacığında çalışır (aktör).
 * Kaynaklar ağ işini io() havuzunda yapar, sonucu patchX(...) ile bildirir; bu metotlar her iş parçacığından
 * güvenle çağrılabilir. Dinleyiciler state iş parçacığında, serileştirilmiş (JSON metni) durumla çağrılır.
 */
public final class Hub {

    public interface Listener { void onState(String json); }

    private static final String[] MODES = { "home", "music", "art" };

    private final Context ctx;
    private final File dir;
    private final ScheduledExecutorService state = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "taulu-state"));
    private final ScheduledExecutorService io = Executors.newScheduledThreadPool(4, r -> {
        Thread t = new Thread(r, "taulu-io"); t.setDaemon(true); return t;
    });
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Settings settings;

    // ---- Durum (yalnızca state iş parçacığında okunur/yazılır)
    private final JSONObject st = new JSONObject();
    private String lastAutoMode = "home";
    private volatile String lastJson = "{}";

    public Hub(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.dir = this.ctx.getFilesDir();
        this.settings = new Settings(dir);
        Json.put(st, "mode", "home");
        Json.put(st, "forcedMode", null);
        Json.put(st, "indoor", Json.obj("temp", null, "humidity", null, "updatedAt", null));
        Json.put(st, "weather", Json.obj("temp", null, "condition", "", "place", "", "updatedAt", null));
        Json.put(st, "devices", new JSONArray());
        Json.put(st, "airplay", Json.obj("active", false, "receiver", null, "receivers", new JSONArray()));
        Json.put(st, "music", Json.obj(
                "source", "none", "isPlaying", false, "trackId", null,
                "title", "", "artist", "", "album", "", "coverUrl", null,
                "durationMs", 0, "progressMs", 0, "sampledAt", System.currentTimeMillis(),
                "device", null, "output", "direct", "offsetMs", 0,
                "lyrics", null, "lyricsStatus", "none", "videoId", null));
        Json.put(st, "updatedAt", System.currentTimeMillis());
        restoreHome();
        state.execute(() -> { recomputeMusic(); recomputeMode(); publish(); });
    }

    // ---- Müzik kaynağı sahipliği: HomePod (MRP) geçerli bir şarkı bildirirken Spotify API yoklanmaz
    private volatile long homepodOwnsMusicUntil;
    public void setMusicOwnedByHomePod(long untilEpochMs) { homepodOwnsMusicUntil = untilEpochMs; }
    public boolean musicOwnedByHomePod() { return System.currentTimeMillis() < homepodOwnsMusicUntil; }

    // ---- Erişim
    public Context ctx() { return ctx; }
    public File dataDir() { return dir; }
    public Settings settings() { return settings; }
    /** Ağ/disk işleri için havuz. Asla state iş parçacığını bloklamayın. */
    public ScheduledExecutorService io() { return io; }
    /** Durum iş parçacığında çalıştır. */
    public void exec(Runnable r) { state.execute(r); }

    /** Son yayınlanan durum + taze serverNow (her iş parçacığından çağrılabilir). */
    public String serialize() {
        String j = lastJson;
        // serverNow her istekte güncel olmalı: metne ekle (durum nesnesinde saklanmaz)
        return j.substring(0, j.length() - 1) + (j.length() > 2 ? "," : "") + "\"serverNow\":" + System.currentTimeMillis() + "}";
    }

    public void addListener(Listener l) { listeners.add(l); }
    public void removeListener(Listener l) { listeners.remove(l); }

    // ---- Yamalar (her iş parçacığından)

    /** state.music içine sığ birleştirme (sözleşmedeki alanlar). */
    public void patchMusic(JSONObject partial) {
        final JSONObject p = Json.copy(partial);
        state.execute(() -> {
            JSONObject m = st.optJSONObject("music");
            Json.assign(m, p);
            recomputeMusic();
            recomputeMode();
            publish();
        });
    }

    /** {temp, humidity} — Apple Home otomasyonundan. */
    public void patchIndoor(JSONObject partial) {
        final JSONObject p = Json.copy(partial);
        state.execute(() -> {
            JSONObject in = st.optJSONObject("indoor");
            Json.assign(in, p);
            Json.put(in, "updatedAt", System.currentTimeMillis());
            saveHome();
            publish();
        });
    }

    /**
     * Üst düzey bir bölüme sığ birleştirme (ör. "air": hava temizleyici). Bölüm yoksa oluşturulur.
     * Ayrılmış bölümler (music, indoor, weather, devices, airplay, mode...) için özel metotları kullanın.
     */
    public void patchSection(String key, JSONObject partial) {
        final JSONObject p = Json.copy(partial);
        state.execute(() -> {
            JSONObject sec = st.optJSONObject(key);
            if (sec == null) { sec = new JSONObject(); Json.put(st, key, sec); }
            Json.assign(sec, p);
            Json.put(sec, "updatedAt", System.currentTimeMillis());
            publish();
        });
    }

    /** İç mekan değerlerini sıfırlar (eski/sahte veriyi temizlemek için). */
    public void clearIndoor() {
        state.execute(() -> {
            Json.put(st, "indoor", Json.obj("temp", null, "humidity", null, "updatedAt", null));
            saveHome();
            publish();
        });
    }

    /** {temp, condition, place} — hava durumu kaynağından. */
    public void patchWeather(JSONObject partial) {
        final JSONObject p = Json.copy(partial);
        state.execute(() -> {
            JSONObject w = st.optJSONObject("weather");
            Json.assign(w, p);
            Json.put(w, "updatedAt", System.currentTimeMillis());
            publish();
        });
    }

    /** Tek cihazı id'ye göre ekler/günceller: {id, name, room, type, on, brightness?, updatedAt}. */
    public void patchDevice(JSONObject dev) {
        final JSONObject d = Json.copy(dev);
        state.execute(() -> {
            String id = d.optString("id", "");
            if (id.isEmpty()) return;
            JSONArray arr = st.optJSONArray("devices");
            JSONObject target = null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject x = arr.optJSONObject(i);
                if (x != null && id.equals(x.optString("id"))) { target = x; break; }
            }
            if (target == null) { target = new JSONObject(); arr.put(target); }
            Json.assign(target, d);
            Json.put(target, "updatedAt", System.currentTimeMillis());
            saveHome();
            publish();
        });
    }

    public void removeDevice(String id) {
        state.execute(() -> {
            JSONArray arr = st.optJSONArray("devices"), out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject x = arr.optJSONObject(i);
                if (x != null && !id.equals(x.optString("id"))) out.put(x);
            }
            Json.put(st, "devices", out);
            saveHome();
            publish();
        });
    }

    /** AirPlay izleyicisinden: herhangi bir alıcıda oturum açık mı? receivers: [{name, ip, model, flags, active}] */
    public void setAirplay(boolean active, String receiver, JSONArray receivers) {
        final JSONArray r = receivers == null ? new JSONArray() : receivers;
        state.execute(() -> {
            JSONObject a = st.optJSONObject("airplay");
            boolean changed = a.optBoolean("active") != active || !String.valueOf(a.opt("receiver")).equals(String.valueOf(receiver));
            Json.put(a, "active", active);
            Json.put(a, "receiver", receiver);
            Json.put(a, "receivers", r);
            if (changed) { recomputeMusic(); publish(); }
        });
    }

    public boolean setForcedMode(String mode) {
        boolean ok = false;
        for (String m : MODES) if (m.equals(mode)) ok = true;
        if (!ok) return false;
        state.execute(() -> { Json.put(st, "forcedMode", mode); recomputeMode(); publish(); });
        return true;
    }

    // ---- Ayar değiştiriciler (sonrasında music.output/offsetMs yeniden hesaplanır)

    /** Şu anki etkin çıkışın (airplay/direct) gecikmesini değiştirir. */
    public void adjustLatency(int deltaMs) {
        state.execute(() -> {
            settings.adjustLatency(st.optJSONObject("music").optString("output", "direct"), deltaMs);
            recomputeMusic(); publish();
        });
    }

    public void setLatency(int ms) {
        state.execute(() -> {
            settings.setLatency(st.optJSONObject("music").optString("output", "direct"), ms);
            recomputeMusic(); publish();
        });
    }

    /** null | "direct" | "airplay" */
    public void setOutputOverride(String v) {
        state.execute(() -> { settings.setOutputOverride(v); recomputeMusic(); publish(); });
    }

    public void mergeSettings(JSONObject patch) {
        final JSONObject p = Json.copy(patch);
        state.execute(() -> { settings.merge(p); recomputeMusic(); publish(); });
    }

    // ---- İç hesaplar (state iş parçacığı)

    private String effectiveOutput() {
        String o = settings.outputOverride();
        if (o != null) return o;
        return st.optJSONObject("airplay").optBoolean("active") ? "airplay" : "direct";
    }

    private void recomputeMusic() {
        JSONObject m = st.optJSONObject("music");
        String out = effectiveOutput();
        JSONObject dev = m.optJSONObject("device");
        Json.put(m, "output", out);
        Json.put(m, "offsetMs", settings.offsetFor(out, dev == null ? null : dev.optString("name", null)));
    }

    private void recomputeMode() {
        JSONObject m = st.optJSONObject("music");
        String auto = m.optBoolean("isPlaying") ? "music" : "home";
        if (!auto.equals(lastAutoMode)) {
            // Otomatik mod değişince kullanıcı zorlamasını bırak
            lastAutoMode = auto;
            Json.put(st, "forcedMode", null);
        }
        Object forced = st.opt("forcedMode");
        Json.put(st, "mode", forced instanceof String ? forced : auto);
    }

    private void publish() {
        Json.put(st, "updatedAt", System.currentTimeMillis());
        String json = st.toString();
        lastJson = json;
        for (Listener l : listeners) {
            try { l.onState(json); } catch (RuntimeException ignored) { }
        }
    }

    // ---- Ev verisi kalıcılığı: yeniden başlatınca son bilinen değerler görünsün

    private File homeFile() { return new File(dir, "home.json"); }

    private void saveHome() {
        JSONObject h = Json.obj("indoor", st.optJSONObject("indoor"), "devices", st.optJSONArray("devices"));
        final String txt = h.toString();
        io.execute(() -> Json.writeFileAtomic(homeFile(), txt));
    }

    private void restoreHome() {
        String txt = Json.readFile(homeFile());
        if (txt == null) return;
        try {
            JSONObject h = new JSONObject(txt);
            if (h.optJSONObject("indoor") != null) Json.put(st, "indoor", h.optJSONObject("indoor"));
            if (h.optJSONArray("devices") != null) Json.put(st, "devices", h.optJSONArray("devices"));
        } catch (Exception ignored) { }
    }

    public void shutdown() {
        state.shutdownNow();
        io.shutdownNow();
    }
}
