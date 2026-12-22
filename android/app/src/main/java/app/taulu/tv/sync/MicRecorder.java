package app.taulu.tv.sync;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;
import android.os.Build;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Mi Box kumandasındaki (Xiaomi RC) veya bağlı harici/dahili mikrofondan 16 kHz mono PCM kayıt alır.
 * AudioRecord.startRecording() Android HAL üzerinden BLE kumanda mikrofon akışını otomatik uyandırır.
 */
public final class MicRecorder {

    public static final int SAMPLE_RATE = AudioAligner.SAMPLE_RATE;

    private MicRecorder() { }

    public static final class MicInfo {
        public final boolean available;
        public final boolean isRemote;
        public final String name;
        public final int deviceId;

        public MicInfo(boolean available, boolean isRemote, String name, int deviceId) {
            this.available = available;
            this.isRemote = isRemote;
            this.name = name;
            this.deviceId = deviceId;
        }
    }

    public static final class Recording {
        public final float[] samples;
        public final double startMonoMs;
        public final double endMonoMs;
        public final float peakRms;
        public final float meanRms;
        public final String deviceName;

        public Recording(float[] samples, double startMonoMs, double endMonoMs,
                         float peakRms, float meanRms, String deviceName) {
            this.samples = samples;
            this.startMonoMs = startMonoMs;
            this.endMonoMs = endMonoMs;
            this.peakRms = peakRms;
            this.meanRms = meanRms;
            this.deviceName = deviceName;
        }
    }

    public interface LevelListener {
        void onLevel(float rms, float normalizedLevel, float progress);
    }

    private static AudioDeviceInfo findPreferredDevice(Context ctx) {
        if (Build.VERSION.SDK_INT < 23) return null;
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return null;
        AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
        if (devs == null || devs.length == 0) return null;

        AudioDeviceInfo remote = null;
        AudioDeviceInfo usb = null;
        AudioDeviceInfo sco = null;
        AudioDeviceInfo builtin = null;

        for (AudioDeviceInfo d : devs) {
            int t = d.getType();
            CharSequence pn = d.getProductName();
            String name = pn == null ? "" : pn.toString().toLowerCase(Locale.ROOT);
            if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || name.contains("xiaomi") || name.contains("rc") || name.contains("remote")) {
                if (remote == null) remote = d;
            } else if (t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_USB_DEVICE) {
                if (usb == null) usb = d;
            } else if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                if (sco == null) sco = d;
            } else if (t == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                if (builtin == null) builtin = d;
            }
        }
        if (remote != null) return remote;
        if (usb != null) return usb;
        if (sco != null) return sco;
        return builtin;
    }

    private static boolean isRemoteDevice(AudioDeviceInfo d) {
        if (d == null) return false;
        int t = d.getType();
        if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET) return true;
        CharSequence pn = d.getProductName();
        String name = pn == null ? "" : pn.toString().toLowerCase(Locale.ROOT);
        return name.contains("xiaomi") || name.contains("rc") || name.contains("remote");
    }

    private static String deviceLabel(AudioDeviceInfo d) {
        if (d == null) return "Varsayılan mikrofon";
        CharSequence pn = d.getProductName();
        String p = pn == null ? "" : pn.toString().trim();
        if (!p.isEmpty()) return p;
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "Kumanda mikrofonu";
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB mikrofon";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "Bluetooth mikrofon";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "Dahili mikrofon";
            default: return "Mikrofon";
        }
    }

    public static MicInfo inspectDevice(Context ctx) {
        AudioDeviceInfo d = findPreferredDevice(ctx);
        if (d == null) return new MicInfo(false, false, "Mikrofon bulunamadı", -1);
        return new MicInfo(true, isRemoteDevice(d), deviceLabel(d), d.getId());
    }

    public static Recording record(Context ctx, ScheduledExecutorService io, int durationMs,
                                   LevelListener listener, AtomicBoolean cancel) throws IOException {
        AudioDeviceInfo preferred = findPreferredDevice(ctx);
        String devName = deviceLabel(preferred);

        int channelConfig = AudioFormat.CHANNEL_IN_MONO;
        int encoding = AudioFormat.ENCODING_PCM_16BIT;
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelConfig, encoding);
        if (minBuf <= 0) throw new IOException("Ses kayıt arabelleği oluşturulamadı.");
        int bufBytes = Math.max(minBuf * 2, SAMPLE_RATE * 2 / 5);

        AudioRecord rec = createAudioRecord(bufBytes);
        if (rec == null) {
            throw new IOException("Mikrofon açılamadı. Kumandanın bağlı olduğundan emin ol.");
        }

        if (Build.VERSION.SDK_INT >= 23 && preferred != null) {
            rec.setPreferredDevice(preferred);
        }

        final int targetSamples = SAMPLE_RATE * durationMs / 1000;
        final float[] samples = new float[targetSamples];
        final int chunkSamples = 800; // 50 ms
        final short[] pcm = new short[chunkSamples];

        // Start estimates collected once recording has settled (>= 1s)
        final double[] startEsts = new double[Math.max(16, (durationMs / 50) + 8)];
        int estCount = 0;

        ScheduledFuture<?> watchdog = null;
        final AtomicBoolean timedOut = new AtomicBoolean(false);
        try {
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IOException("Mikrofon kaydı başlatılamadı (kumanda uyku modunda olabilir).");
            }
            if (Build.VERSION.SDK_INT >= 23) {
                AudioDeviceInfo routed = rec.getRoutedDevice();
                if (routed != null) devName = deviceLabel(routed);
            }

            final long deadlineNano = System.nanoTime() + (durationMs + 6000L) * 1_000_000L;
            final AudioRecord recRef = rec;
            if (io != null) {
                watchdog = io.scheduleAtFixedRate(() -> {
                    if (cancel.get() || System.nanoTime() > deadlineNano) {
                        if (!cancel.get()) timedOut.set(true);
                        try { recRef.stop(); } catch (Exception ignored) { }
                    }
                }, 150, 150, TimeUnit.MILLISECONDS);
            }

            int written = 0;
            float peakRms = 0f;
            double sumSqTotal = 0.0;
            double fallbackStartMs = System.nanoTime() / 1_000_000.0;

            while (written < targetSamples) {
                if (cancel.get()) throw new IOException("İşlem iptal edildi.");
                if (timedOut.get()) throw new IOException("Kumanda mikrofonundan ses alınamadı (zaman aşımı).");

                int toRead = Math.min(chunkSamples, targetSamples - written);
                int n = rec.read(pcm, 0, toRead);
                if (n < 0) {
                    if (cancel.get()) throw new IOException("İşlem iptal edildi.");
                    if (timedOut.get()) throw new IOException("Kumanda mikrofonundan ses alınamadı (zaman aşımı).");
                    throw new IOException("Mikrofon okuma hatası (" + n + ").");
                }
                if (n == 0) {
                    try { Thread.sleep(10); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("İşlem iptal edildi.");
                    }
                    continue;
                }

                double nowMonoMs = System.nanoTime() / 1_000_000.0;
                double blockSumSq = 0.0;
                for (int i = 0; i < n; i++) {
                    float v = pcm[i] / 32768f;
                    samples[written++] = v;
                    blockSumSq += (double) v * v;
                }

                sumSqTotal += blockSumSq;
                float rms = (float) Math.sqrt(blockSumSq / n);
                if (rms > peakRms) peakRms = rms;
                if (written >= SAMPLE_RATE && estCount < startEsts.length) {
                    startEsts[estCount++] = nowMonoMs - (written * 1000.0 / SAMPLE_RATE);
                }
                if (listener != null) {
                    float norm = Math.min(1f, rms * 8f);
                    float prog = Math.min(1f, (float) written / targetSamples);
                    listener.onLevel(rms, norm, prog);
                }
            }

            double endMonoMs = System.nanoTime() / 1_000_000.0;
            double startMonoMs;
            if (estCount > 0) {
                Arrays.sort(startEsts, 0, estCount);
                startMonoMs = startEsts[estCount / 2];
            } else {
                startMonoMs = fallbackStartMs;
            }

            if (Build.VERSION.SDK_INT >= 24) {
                AudioTimestamp ts = new AudioTimestamp();
                if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                        && ts.framePosition > SAMPLE_RATE) {
                    double hwStartMs = (ts.nanoTime / 1_000_000.0) - (ts.framePosition * 1000.0 / SAMPLE_RATE);
                    if (Math.abs(hwStartMs - startMonoMs) <= 500.0) {
                        startMonoMs = hwStartMs;
                    }
                }
            }

            float meanRms = written > 0 ? (float) Math.sqrt(sumSqTotal / written) : 0f;
            return new Recording(samples, startMonoMs, endMonoMs, peakRms, meanRms, devName);
        } finally {
            if (watchdog != null) watchdog.cancel(false);
            try { rec.stop(); } catch (Exception ignored) { }
            try { rec.release(); } catch (Exception ignored) { }
        }
    }

    private static AudioRecord createAudioRecord(int bufBytes) {
        int[] sources = {
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
        };
        for (int src : sources) {
            try {
                AudioRecord rec = new AudioRecord(src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufBytes);
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) return rec;
                rec.release();
            } catch (Exception ignored) { }
        }
        return null;
    }
}
