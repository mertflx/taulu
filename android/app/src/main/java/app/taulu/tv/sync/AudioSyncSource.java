package app.taulu.tv.sync;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import app.taulu.tv.MainActivity;
import app.taulu.tv.core.Http;
import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Json;
import app.taulu.tv.core.Settings;
import app.taulu.tv.core.Source;
import app.taulu.tv.spotify.SpotifySource;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Mi Box kumandası (Xiaomi RC) mikrofonunu kullanarak HomePod/doğrudan ses çıkış gecikmesini
 * akustik parmak izi eşleştirmesiyle otomatik kalibre eder.
 */
public final class AudioSyncSource implements Source, Http.Route {

    private static final String TAG = "Taulu";
    private static final int RECORD_DURATION_MS = 7000;

    private final SpotifySource spotify;
    private volatile Hub hub;
    private volatile boolean stopped = true;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancel = new AtomicBoolean(false);
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "taulu-sync");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService parallel = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "taulu-sync-io");
        t.setDaemon(true);
        return t;
    });

    // Durum anlık görüntüsü (senkronize kilit altında güncellenir)
    private final Object statusLock = new Object();
    private String phase = "idle"; // idle | checking | listening | matching | done | error
    private String target = "airplay";
    private String message = "";
    private double progress = 0.0;
    private double micLevel = 0.0;
    private JSONObject lastResult = null;

    public AudioSyncSource(SpotifySource spotify) {
        this.spotify = spotify;
    }

    @Override
    public void start(Hub h) {
        this.hub = h;
        this.stopped = false;
    }

    @Override
    public void stop() {
        stopped = true;
        cancel.set(true);
        worker.shutdownNow();
        parallel.shutdownNow();
    }

    private boolean hasMicPermission(Hub h) {
        if (Build.VERSION.SDK_INT < 23) return true;
        return h.ctx().checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean constEq(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private boolean authorized(Http.Req req, Hub h) {
        if (req.isLocal()) return true;
        String k = req.q("k");
        String key = h.settings().pushKey();
        return k != null && !key.isEmpty() && constEq(k, key);
    }

    @Override
    public Http.Res handle(Http.Req req) {
        Hub h = hub;
        if (h == null) return null;
        String p = req.path;

        if ("GET".equals(req.method) && "/api/sync/status".equals(p)) {
            return Http.Res.json(buildStatusJson(h).toString()).header("Cache-Control", "no-store");
        }

        if ("POST".equals(req.method) && "/api/sync/start".equals(p)) {
            if (!authorized(req, h)) return Http.Res.error(403, "local or key required");

            if (!hasMicPermission(h)) {
                boolean prompted = MainActivity.requestMicPermission();
                String msg = prompted
                        ? "Mikrofon izni gerekli. TV ekranında izin verip tekrar dene."
                        : "Mikrofon izni gerekli. TV ekranını açıp izin ver.";
                return Http.Res.json(Json.obj(
                        "ok", false,
                        "needPermission", true,
                        "prompted", prompted,
                        "message", msg).toString());
            }

            if (!running.compareAndSet(false, true)) {
                return Http.Res.json(Json.obj("ok", false, "busy", true, "message", "Eşitleme zaten sürüyor.").toString());
            }

            String requestedTarget = null;
            try {
                if (req.body != null && !req.body.trim().isEmpty()) {
                    JSONObject b = new JSONObject(req.body);
                    requestedTarget = b.optString("target", null);
                }
            } catch (JSONException ignored) { }

            final String resolvedTarget = resolveTarget(h, requestedTarget);
            cancel.set(false);
            updateStatus("checking", resolvedTarget, "Spotify'dan çalan parça bilgisi alınıyor…", 0.05, 0.0, null);
            worker.execute(() -> runCalibration(h, resolvedTarget));
            return Http.Res.json(Json.obj("ok", true, "started", true, "target", resolvedTarget).toString());
        }

        if ("POST".equals(req.method) && "/api/sync/cancel".equals(p)) {
            if (!authorized(req, h)) return Http.Res.error(403, "local or key required");
            if (running.get()) {
                cancel.set(true);
                updateStatus("idle", target, "İptal edildi.", 0.0, 0.0, lastResult);
            }
            return Http.Res.json("{\"ok\":true}");
        }

        return null;
    }

    private String resolveTarget(Hub h, String requested) {
        if ("airplay".equals(requested) || "direct".equals(requested)) return requested;
        try {
            JSONObject st = new JSONObject(h.serialize());
            JSONObject m = st.optJSONObject("music");
            if (m != null) {
                String out = m.optString("output", "");
                if ("airplay".equals(out) || "direct".equals(out)) return out;
            }
            JSONObject ap = st.optJSONObject("airplay");
            if (ap != null && ap.optBoolean("active")) return "airplay";
        } catch (JSONException ignored) { }
        return "direct";
    }

    private JSONObject buildStatusJson(Hub h) {
        MicRecorder.MicInfo mic = MicRecorder.inspectDevice(h.ctx());
        JSONObject micObj = Json.obj(
                "available", mic.available,
                "isRemote", mic.isRemote,
                "name", mic.name,
                "deviceId", mic.deviceId);
        synchronized (statusLock) {
            return Json.obj(
                    "ok", true,
                    "running", running.get(),
                    "phase", phase,
                    "target", target,
                    "message", message,
                    "progress", progress,
                    "micLevel", micLevel,
                    "hasPermission", hasMicPermission(h),
                    "mic", micObj,
                    "lastResult", lastResult);
        }
    }

    private void updateStatus(String ph, String tgt, String msg, double prog, double lvl, JSONObject res) {
        synchronized (statusLock) {
            this.phase = ph;
            this.target = tgt;
            this.message = msg;
            this.progress = prog;
            this.micLevel = lvl;
            if (res != null) this.lastResult = res;
        }
    }

    private void setError(String tgt, String msg) {
        JSONObject res = Json.obj("success", false, "target", tgt, "message", msg);
        updateStatus("error", tgt, msg, 0.0, 0.0, res);
    }

    private static final class MicCaptureOutcome {
        final MicRecorder.Recording rec;
        final double spotifyStartMs;
        final double driftMs;

        MicCaptureOutcome(MicRecorder.Recording rec, double spotifyStartMs, double driftMs) {
            this.rec = rec;
            this.spotifyStartMs = spotifyStartMs;
            this.driftMs = driftMs;
        }
    }

    private void runCalibration(Hub h, String tgt) {
        try {
            updateStatus("checking", tgt, "Spotify'dan çalan parça bilgisi alınıyor…", 0.08, 0.0, null);
            SpotifySource.PlayerSample initial = spotify.fetchFreshSample();
            if (initial == null) {
                setError(tgt, "Spotify yanıt vermedi veya aktif oturum yok.");
                return;
            }
            if (!initial.isPlaying || initial.title == null || initial.title.trim().isEmpty()) {
                setError(tgt, "Önce Spotify'dan bir şarkı çalmaya başla.");
                return;
            }
            if (initial.durationMs < 15000) {
                setError(tgt, "Bu parça otomatik kalibrasyon için çok kısa.");
                return;
            }
            if (initial.durationMs - initial.progressMs < RECORD_DURATION_MS + 3000L) {
                setError(tgt, "Şarkının sonuna çok yaklaşıldı. Şarkıyı başa alıp veya sonraki şarkıda tekrar dene.");
                return;
            }

            final double refWindowBeforeMs = 10000.0;
            final double refWindowTotalMs = 24000.0;
            final double refStartMs = Math.max(0.0, initial.progressMs - refWindowBeforeMs);
            final double refDurationMs = Math.min(refWindowTotalMs, Math.max(12000.0, initial.durationMs - refStartMs));

            ReferenceAudio.StreamInfo preResolvedStream = null;
            if (initial.progressMs > 50000) {
                updateStatus("checking", tgt, "Referans ses kontrol ediliyor…", 0.14, 0.0, null);
                ReferenceAudio.Candidate cand = ReferenceAudio.findCandidate(initial.artist, initial.title, initial.durationMs / 1000.0);
                if (cand == null) {
                    setError(tgt, "Bu şarkının referans ses kaydı bulunamadı.");
                    return;
                }
                preResolvedStream = ReferenceAudio.resolveStream(cand);
                if (preResolvedStream == null) {
                    setError(tgt, "Referans ses akışı alınamadı.");
                    return;
                }
                long probeByte = ReferenceAudio.estimateByteForMs(preResolvedStream, refStartMs + 10000.0);
                if (!ReferenceAudio.probeRangeAvailable(preResolvedStream, probeByte)) {
                    setError(tgt, "Şarkının bu bölümünde referans ses alınamıyor (ilk 50 sn gerekli). Şarkıyı başa alıp tekrar dene.");
                    return;
                }
            }

            if (cancel.get() || stopped) {
                updateStatus("idle", tgt, "İptal edildi.", 0.0, 0.0, null);
                return;
            }

            updateStatus("listening", tgt, "Kumanda mikrofonu dinleniyor (7 sn)…", 0.2, 0.0, null);

            final ReferenceAudio.StreamInfo fixedStream = preResolvedStream;
            final SpotifySource.PlayerSample initialSnap = initial;

            Future<ReferenceAudio.DecodedRef> refFuture = parallel.submit((Callable<ReferenceAudio.DecodedRef>) () -> {
                ReferenceAudio.StreamInfo s = fixedStream;
                if (s == null) {
                    ReferenceAudio.Candidate cand = ReferenceAudio.findCandidate(initialSnap.artist, initialSnap.title, initialSnap.durationMs / 1000.0);
                    if (cand == null) throw new IOException("Bu şarkının referans ses kaydı bulunamadı.");
                    s = ReferenceAudio.resolveStream(cand);
                    if (s == null) throw new IOException("Referans ses akışı alınamadı.");
                }
                return ReferenceAudio.fetchAndDecode(h.dataDir(), s, refStartMs, refDurationMs, cancel);
            });

            Future<MicCaptureOutcome> micFuture = parallel.submit(() -> captureMicWithClock(h, tgt, initialSnap));

            MicCaptureOutcome micOut;
            ReferenceAudio.DecodedRef ref;
            try {
                micOut = micFuture.get();
                if (!refFuture.isDone() && !cancel.get()) {
                    updateStatus("matching", tgt, "Mikrofon kaydı tamamlandı, referans ses hazırlanıyor…", 0.78, 0.0, null);
                }
                ref = refFuture.get();
            } catch (ExecutionException ee) {
                refFuture.cancel(true);
                micFuture.cancel(true);
                Throwable cause = ee.getCause();
                String errMsg = cause != null && cause.getMessage() != null ? cause.getMessage() : "Eşitleme hatası.";
                if (cancel.get()) updateStatus("idle", tgt, "İptal edildi.", 0.0, 0.0, null);
                else setError(tgt, errMsg);
                return;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                refFuture.cancel(true);
                micFuture.cancel(true);
                setError(tgt, "İşlem kesildi.");
                return;
            }

            if (cancel.get() || stopped) {
                updateStatus("idle", tgt, "İptal edildi.", 0.0, 0.0, null);
                return;
            }

            if (ref == null || ref.samples == null || ref.samples.length < AudioAligner.SAMPLE_RATE * 8) {
                setError(tgt, "Referans ses çözümlenemedi.");
                return;
            }
            if (micOut.rec.peakRms < 0.002f) {
                setError(tgt, "Mikrofondan müzik sesi duyulamadı. Kumandayı hoparlöre yaklaştırıp sesi kontrol et.");
                return;
            }

            updateStatus("matching", tgt, "Ses parmak izi eşleştiriliyor…", 0.88, 0.0, null);

            double minLagMs = Math.max(0.0, micOut.spotifyStartMs - 7500.0 - ref.actualRefStartMs);
            double maxLagMs = Math.max(minLagMs + 1000.0, micOut.spotifyStartMs + 5500.0 - ref.actualRefStartMs);

            AudioAligner.Match match = AudioAligner.align(ref.samples, micOut.rec.samples, minLagMs, maxLagMs);
            if (match == null) {
                setError(tgt, "Eşleştirme penceresi hesaplanamadı.");
                return;
            }
            if (match.zScore < AudioAligner.MIN_Z_SCORE || match.peakNcc < AudioAligner.MIN_PEAK_NCC) {
                Log.i(TAG, String.format(Locale.US,
                        "Mikrofon eşitleme başarısız: Z=%.2f peak=%.3f mic=%s kaynak=%s",
                        match.zScore, match.peakNcc, micOut.rec.deviceName, ref.sourceTitle));
                setError(tgt, String.format(Locale.US,
                        "Eşleşme güveni düşük (Z=%.1f). Hoparlör sesini biraz açıp tekrar dene.", match.zScore));
                return;
            }

            double roomStartMs = ref.actualRefStartMs + match.lagMs;
            double measuredOffsetMs = micOut.spotifyStartMs - roomStartMs;

            int deviceExtra = 0;
            if (initialSnap.deviceName != null) {
                JSONObject lat = h.settings().snapshot().optJSONObject("latency");
                JSONObject devs = lat == null ? null : lat.optJSONObject("devices");
                if (devs != null) deviceExtra = devs.optInt(initialSnap.deviceName, 0);
            }

            double baseRawMs = measuredOffsetMs - deviceExtra;
            int roundedBaseMs = (int) (Math.round(baseRawMs / 10.0) * 10L);
            int clampedBaseMs = Math.max(Settings.MIN_MS, Math.min(Settings.MAX_MS, roundedBaseMs));
            int effectiveOffsetMs = clampedBaseMs + deviceExtra;

            String key = "airplay".equals(tgt) ? "airplayMs" : "directMs";
            h.mergeSettings(Json.obj("latency", Json.obj(key, clampedBaseMs)));

            String sign = effectiveOffsetMs > 0 ? "+" : "";
            String quality = match.zScore >= 12.0 ? "çok yüksek" : match.zScore >= 8.0 ? "yüksek" : "iyi";
            String okMsg = String.format(Locale.US, "Eşitlendi: %s%d ms (%s%.2f sn) · Güven: %s (Z=%.1f)",
                    sign, effectiveOffsetMs, sign, effectiveOffsetMs / 1000.0, quality, match.zScore);

            Log.i(TAG, String.format(Locale.US,
                    "Mikrofon eşitleme başarılı [%s]: %s%d ms (ölçüm %.0f ms, base %d ms, drift %.0f ms, Z=%.2f, peak=%.3f, mic=%s, kaynak=%s)",
                    tgt, sign, effectiveOffsetMs, measuredOffsetMs, clampedBaseMs, micOut.driftMs,
                    match.zScore, match.peakNcc, micOut.rec.deviceName, ref.sourceTitle));

            JSONObject res = Json.obj(
                    "success", true,
                    "target", tgt,
                    "offsetMs", effectiveOffsetMs,
                    "baseMs", clampedBaseMs,
                    "confidenceZ", Math.round(match.zScore * 10.0) / 10.0,
                    "peakCorrelation", Math.round(match.peakNcc * 1000.0) / 1000.0,
                    "micDevice", micOut.rec.deviceName,
                    "sourceTitle", ref.sourceTitle,
                    "message", okMsg);
            updateStatus("done", tgt, okMsg, 1.0, 0.0, res);
        } catch (Exception e) {
            Log.w(TAG, "AudioSync hatası", e);
            if (cancel.get()) updateStatus("idle", tgt, "İptal edildi.", 0.0, 0.0, null);
            else setError(tgt, e.getMessage() != null ? e.getMessage() : "Eşitleme başarısız.");
        } finally {
            running.set(false);
        }
    }

    private MicCaptureOutcome captureMicWithClock(Hub h, String tgt, SpotifySource.PlayerSample initial) throws IOException {
        SpotifySource.PlayerSample before = spotify.fetchFreshSample();
        if (before == null || !before.isPlaying || !initial.trackId.equals(before.trackId)) {
            throw new IOException("Kayıt başlamadan önce şarkı değişti veya duraklatıldı.");
        }

        MicRecorder.Recording rec = MicRecorder.record(h.ctx(), h.io(), RECORD_DURATION_MS, (rms, norm, prog) -> {
            double totalProg = 0.2 + prog * 0.55;
            updateStatus("listening", tgt, "Kumanda mikrofonu dinleniyor (7 sn)…", totalProg, norm, null);
        }, cancel);

        SpotifySource.PlayerSample after = spotify.fetchFreshSample();
        if (after == null || !after.isPlaying || !initial.trackId.equals(after.trackId)) {
            throw new IOException("Kayıt sırasında şarkı değişti veya duraklatıldı. Tekrar dene.");
        }

        double startEst1 = before.progressMs + (rec.startMonoMs - before.sampledMonoMs);
        double startEst2 = after.progressMs - (after.sampledMonoMs - rec.startMonoMs);
        double drift = Math.abs(startEst2 - startEst1);
        if (drift > 1200.0) {
            throw new IOException("Kayıt sırasında şarkı ileri/geri sarıldı veya ağ gecikti. Tekrar dene.");
        }

        double spotifyStartMs = (startEst1 + startEst2) / 2.0;
        return new MicCaptureOutcome(rec, spotifyStartMs, drift);
    }
}
