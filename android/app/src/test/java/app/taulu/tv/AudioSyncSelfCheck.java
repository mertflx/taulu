package app.taulu.tv;

import app.taulu.tv.sync.AudioAligner;

import java.util.Random;

/** Bağımlılıksız DSP öz-denetimi: javac + java ile çalışır. */
public final class AudioSyncSelfCheck {
    static int fails = 0;

    static void check(boolean cond, String what) {
        if (!cond) {
            fails++;
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] args) {
        final int sr = AudioAligner.SAMPLE_RATE;
        final int refSec = 24;
        final int micSec = 7;
        final int trueLagMs = 2150;
        final int trueLagSamples = sr * trueLagMs / 1000;

        Random rng = new Random(42L);
        float[] ref = new float[sr * refSec];

        // Gerçekçi spektral akı oluşturmak için çoklu vurmalı zarflar + geniş bant harmonikler
        for (int beat = 0; beat < refSec * 2; beat++) {
            int start = beat * (sr / 2) + rng.nextInt(sr / 12);
            double f1 = 180.0 + (beat % 7) * 140.0 + rng.nextDouble() * 60.0;
            double f2 = f1 * 2.5 + 300.0;
            double f3 = 2200.0 + (beat % 5) * 550.0;
            for (int k = 0; k < sr / 3 && start + k < ref.length; k++) {
                double t = k / (double) sr;
                double env = Math.exp(-t * 14.0);
                ref[start + k] += (float) (env * (
                        0.45 * Math.sin(2.0 * Math.PI * f1 * t)
                      + 0.30 * Math.sin(2.0 * Math.PI * f2 * t)
                      + 0.20 * Math.sin(2.0 * Math.PI * f3 * t)
                      + 0.15 * (rng.nextDouble() * 2.0 - 1.0)));
            }
        }

        // +2150 ms gecikmeli, 0.15x kazançlı ve arka plan gürültülü 7 sn mikrofon dilimi
        float[] mic = new float[sr * micSec];
        for (int i = 0; i < mic.length; i++) {
            double noise = (rng.nextDouble() * 2.0 - 1.0) * 0.015;
            mic[i] = (float) (ref[trueLagSamples + i] * 0.15 + noise);
        }

        AudioAligner.Match m = AudioAligner.align(ref, mic, 0.0, 15000.0);
        check(m != null, "match non-null");
        if (m != null) {
            System.out.printf("Matched lag=%.2f ms (true=%d ms), peakNcc=%.4f, z=%.2f%n",
                    m.lagMs, trueLagMs, m.peakNcc, m.zScore);
            check(Math.abs(m.lagMs - trueLagMs) < 15.0, "lag error < 15 ms (got " + m.lagMs + ")");
            check(m.zScore > 8.0, "zScore > 8.0 (got " + m.zScore + ")");
        }

        // İlişkisiz gürültü testi
        float[] uncorr = new float[sr * micSec];
        for (int i = 0; i < uncorr.length; i++) {
            uncorr[i] = (float) ((rng.nextDouble() * 2.0 - 1.0) * 0.1);
        }
        AudioAligner.Match bad = AudioAligner.align(ref, uncorr, 0.0, 15000.0);
        check(bad != null, "noise match non-null");
        if (bad != null) {
            System.out.printf("Noise lag=%.2f ms, peakNcc=%.4f, z=%.2f%n",
                    bad.lagMs, bad.peakNcc, bad.zScore);
            check(bad.zScore < AudioAligner.MIN_Z_SCORE, "noise zScore < 5.5 (got " + bad.zScore + ")");
        }

        System.out.println(fails == 0 ? "ALL OK" : fails + " FAILED");
        if (fails != 0) System.exit(1);
    }
}
