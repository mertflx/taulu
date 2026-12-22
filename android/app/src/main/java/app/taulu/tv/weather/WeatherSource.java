package app.taulu.tv.weather;

import android.util.Log;

import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Json;
import app.taulu.tv.core.Source;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Open-Meteo'dan dış hava durumu: 15 dk'da bir, hata olursa 2 dk sonra yeniden. */
public final class WeatherSource implements Source {

    private static final String TAG = "Taulu";
    private static final long OK_MS = 15 * 60_000L, RETRY_MS = 2 * 60_000L, FIRST_MS = 5_000L;

    private Hub hub;
    private volatile boolean stopped;
    private ScheduledFuture<?> next;

    @Override
    public synchronized void start(Hub hub) {
        this.hub = hub;
        stopped = false;
        schedule(FIRST_MS);
    }

    @Override
    public synchronized void stop() {
        stopped = true;
        if (next != null) next.cancel(false);
    }

    private synchronized void schedule(long delayMs) {
        if (stopped) return;
        next = hub.io().schedule(this::run, delayMs, TimeUnit.MILLISECONDS);
    }

    private void run() {
        long delay;
        try {
            fetch();
            delay = OK_MS;
        } catch (Exception e) {
            Log.w(TAG, "weather failed: " + e);
            delay = RETRY_MS;
        }
        schedule(delay);
    }

    private void fetch() throws Exception {
        JSONObject loc = hub.settings().weather();
        double lat = loc.optDouble("lat", 41.0082), lon = loc.optDouble("lon", 28.9784);
        String name = loc.optString("name", "");
        URL url = new URL(String.format(Locale.US,
                "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f"
                + "&current=temperature_2m,weather_code,is_day,apparent_temperature,relative_humidity_2m,wind_speed_10m"
                + "&hourly=temperature_2m,weather_code,is_day"
                + "&daily=sunrise,sunset,temperature_2m_max,temperature_2m_min"
                + "&timezone=auto&forecast_days=2",
                lat, lon));
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(10_000);
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            String txt;
            try (InputStream in = c.getInputStream()) { txt = Json.readAll(in); }
            JSONObject root = new JSONObject(txt);
            JSONObject cur = root.getJSONObject("current");
            long offMs = root.optLong("utc_offset_seconds", 0) * 1000L;
            int code = cur.getInt("weather_code");
            JSONObject out = Json.obj(
                    "temp", (int) Math.round(cur.getDouble("temperature_2m")),
                    "condition", condition(code),
                    "place", name,
                    "code", code,
                    "isDay", cur.optInt("is_day", 1) == 1);
            if (cur.has("apparent_temperature") && !cur.isNull("apparent_temperature"))
                out.put("feelsLike", (int) Math.round(cur.getDouble("apparent_temperature")));
            if (cur.has("relative_humidity_2m") && !cur.isNull("relative_humidity_2m"))
                out.put("humidity", (int) Math.round(cur.getDouble("relative_humidity_2m")));
            if (cur.has("wind_speed_10m") && !cur.isNull("wind_speed_10m"))
                out.put("wind", (int) Math.round(cur.getDouble("wind_speed_10m")));

            JSONObject daily = root.optJSONObject("daily");
            if (daily != null) {
                try {
                    if (daily.optJSONArray("temperature_2m_max") != null)
                        out.put("high", (int) Math.round(daily.getJSONArray("temperature_2m_max").getDouble(0)));
                    if (daily.optJSONArray("temperature_2m_min") != null)
                        out.put("low", (int) Math.round(daily.getJSONArray("temperature_2m_min").getDouble(0)));
                    if (daily.optJSONArray("sunrise") != null)
                        out.put("sunrise", parseLocal(daily.getJSONArray("sunrise").getString(0), offMs));
                    if (daily.optJSONArray("sunset") != null)
                        out.put("sunset", parseLocal(daily.getJSONArray("sunset").getString(0), offMs));
                } catch (Exception e) { Log.w(TAG, "weather daily: " + e); }
            }

            JSONObject hr = root.optJSONObject("hourly");
            if (hr != null) {
                try {
                    JSONArray times = hr.optJSONArray("time"), temps = hr.optJSONArray("temperature_2m"),
                            codes = hr.optJSONArray("weather_code"), days = hr.optJSONArray("is_day");
                    if (times != null && temps != null && codes != null) {
                        long now = System.currentTimeMillis();
                        JSONArray list = new JSONArray();
                        for (int i = 0; i < times.length() && list.length() < 6; i++) {
                            long t = parseLocal(times.getString(i), offMs);
                            if (t <= now || temps.isNull(i) || codes.isNull(i)) continue;
                            list.put(Json.obj(
                                    "t", t,
                                    "temp", (int) Math.round(temps.getDouble(i)),
                                    "code", codes.getInt(i),
                                    "isDay", days == null || days.optInt(i, 1) == 1));
                        }
                        if (list.length() > 0) out.put("hourly", list);
                    }
                } catch (Exception e) { Log.w(TAG, "weather hourly: " + e); }
            }
            hub.patchWeather(out);
        } finally {
            c.disconnect();
        }
    }

    /** "2026-12-18T14:00" (yerel saat) -> epoch ms, utc_offset ile. */
    private static long parseLocal(String iso, long offsetMs) throws Exception {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.parse(iso).getTime() - offsetMs;
    }

    static String condition(int code) {
        if (code == 0) return "Açık";
        if (code == 1) return "Çoğunlukla açık";
        if (code == 2) return "Parçalı bulutlu";
        if (code == 3) return "Kapalı";
        if (code == 45 || code == 48) return "Sisli";
        if (code >= 51 && code <= 57) return "Çisenti";
        if (code >= 61 && code <= 67) return "Yağmurlu";
        if (code >= 71 && code <= 77) return "Karlı";
        if (code >= 80 && code <= 82) return "Sağanak";
        if (code == 85 || code == 86) return "Kar sağanağı";
        if (code >= 95 && code <= 99) return "Gök gürültülü";
        return "";
    }
}
