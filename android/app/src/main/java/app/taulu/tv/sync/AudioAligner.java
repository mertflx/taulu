package app.taulu.tv.sync;

import java.util.Arrays;

/**
 * 3th Spotify/AudioSync.cs'in saf Java portu:
 * 24 log-frekans bandı (120–6000 Hz) üzerinde log-spektral akı (spectral flux) çıkarır,
 * FFT tabanlı normalize çapraz korelasyon (NCC), Z-skoru ve 3 noktalı parabolik alt-kare iyileştirmesi yapar.
 * Sıfır android.* bağımlılığı içerir; JVM üzerinde tek başına test edilebilir.
 */
public final class AudioAligner {

    public static final int SAMPLE_RATE = 16000;
    public static final int FFT_SIZE = 1024;
    public static final int HOP_SIZE = 160; // kare başına 10 ms
    public static final int BAND_COUNT = 24;
    public static final double MIN_Z_SCORE = 5.5;
    public static final double MIN_PEAK_NCC = 0.08;

    private static final double[] HANN_WINDOW = buildHann(FFT_SIZE);
    private static final int[] BAND_EDGES = buildLogBandEdges(BAND_COUNT, FFT_SIZE, SAMPLE_RATE, 120.0, 6000.0);

    private AudioAligner() { }

    public static final class Match {
        public final double lagMs;
        public final double peakNcc;
        public final double zScore;

        public Match(double lagMs, double peakNcc, double zScore) {
            this.lagMs = lagMs;
            this.peakNcc = peakNcc;
            this.zScore = zScore;
        }
    }

    public static Match align(float[] reference, float[] mic) {
        return align(reference, mic, 0.0, Double.MAX_VALUE);
    }

    public static Match align(float[] reference, float[] mic, double minLagMs, double maxLagMs) {
        if (reference == null || mic == null) return null;
        double[][] refFeat = extractFluxFeatures(reference);
        double[][] micFeat = extractFluxFeatures(mic);
        int refFrames = refFeat[0].length;
        int micFrames = micFeat[0].length;
        int maxValidLag = refFrames - micFrames;
        if (refFrames < 50 || micFrames < 50 || maxValidLag < 10) return null;

        int fftLen = 1;
        while (fftLen < refFrames + micFrames) fftLen <<= 1;

        double[] corr = new double[maxValidLag + 1];
        double[] reA = new double[fftLen];
        double[] imA = new double[fftLen];
        double[] reB = new double[fftLen];
        double[] imB = new double[fftLen];

        double[] refEnergyPrefix = new double[refFrames + 1];
        double micEnergy = 0.0;

        for (int b = 0; b < BAND_COUNT; b++) {
            double[] rBand = refFeat[b];
            double[] mBand = micFeat[b];
            for (int i = 0; i < refFrames; i++) refEnergyPrefix[i + 1] += rBand[i] * rBand[i];
            for (int i = 0; i < micFrames; i++) micEnergy += mBand[i] * mBand[i];

            Arrays.fill(reA, 0.0);
            Arrays.fill(imA, 0.0);
            Arrays.fill(reB, 0.0);
            Arrays.fill(imB, 0.0);
            System.arraycopy(rBand, 0, reA, 0, refFrames);
            System.arraycopy(mBand, 0, reB, 0, micFrames);

            fft(reA, imA, false);
            fft(reB, imB, false);
            // Çapraz korelasyon: IFFT(FFT(ref) * conj(FFT(mic)))
            for (int i = 0; i < fftLen; i++) {
                double r = reA[i] * reB[i] + imA[i] * imB[i];
                double im = imA[i] * reB[i] - reA[i] * imB[i];
                reA[i] = r;
                imA[i] = im;
            }
            fft(reA, imA, true);
            for (int lag = 0; lag <= maxValidLag; lag++) corr[lag] += reA[lag];
        }

        for (int i = 1; i <= refFrames; i++) refEnergyPrefix[i] += refEnergyPrefix[i - 1];
        if (micEnergy <= 1e-12) return null;

        double frameMs = 1000.0 * HOP_SIZE / SAMPLE_RATE;
        int lagMin = clampInt((int) Math.floor(Math.max(0.0, minLagMs / frameMs)), 0, maxValidLag);
        int lagMax = clampInt((int) Math.ceil(Math.min(maxLagMs / frameMs, (double) maxValidLag)), lagMin, maxValidLag);

        double[] ncc = new double[maxValidLag + 1];
        int bestLag = lagMin;
        double bestVal = Double.NEGATIVE_INFINITY;

        for (int lag = lagMin; lag <= lagMax; lag++) {
            double rEnergy = refEnergyPrefix[lag + micFrames] - refEnergyPrefix[lag];
            double val = rEnergy > 1e-12 ? corr[lag] / Math.sqrt(rEnergy * micEnergy) : 0.0;
            ncc[lag] = val;
            if (val > bestVal) {
                bestVal = val;
                bestLag = lag;
            }
        }

        // Tepe çevresindeki +-350 ms dışındaki arka plan Z-skoru
        final int excludeRadius = 35;
        double sum = 0.0;
        double sumSq = 0.0;
        int count = 0;
        for (int lag = lagMin; lag <= lagMax; lag++) {
            if (Math.abs(lag - bestLag) <= excludeRadius) continue;
            double v = ncc[lag];
            sum += v;
            sumSq += v * v;
            count++;
        }
        double mean = count > 0 ? sum / count : 0.0;
        double std = count > 1 ? Math.sqrt(Math.max(0.0, sumSq / count - mean * mean)) : 1.0;
        double zScore = (bestVal - mean) / Math.max(std, 1e-6);

        // 3 noktalı parabolik alt-kare iyileştirmesi
        double refinedLag = bestLag;
        if (bestLag > lagMin && bestLag < lagMax) {
            double y0 = ncc[bestLag - 1];
            double y1 = ncc[bestLag];
            double y2 = ncc[bestLag + 1];
            double denom = y0 - 2.0 * y1 + y2;
            if (Math.abs(denom) > 1e-12) {
                double delta = 0.5 * (y0 - y2) / denom;
                refinedLag += Math.max(-0.5, Math.min(0.5, delta));
            }
        }

        return new Match(refinedLag * frameMs, bestVal, zScore);
    }

    private static double[][] extractFluxFeatures(float[] samples) {
        int frameCount = Math.max(0, (samples.length - FFT_SIZE) / HOP_SIZE + 1);
        int fluxCount = Math.max(0, frameCount - 1);
        double[][] flux = new double[BAND_COUNT][fluxCount];
        if (fluxCount == 0) return flux;

        double rmsSq = 0.0;
        for (float s : samples) rmsSq += (double) s * s;
        double invRms = rmsSq > 1e-12 ? 1.0 / Math.sqrt(rmsSq / samples.length) : 1.0;

        double[] re = new double[FFT_SIZE];
        double[] im = new double[FFT_SIZE];
        double[] prevEnergy = new double[BAND_COUNT];
        double[] currEnergy = new double[BAND_COUNT];

        for (int f = 0; f < frameCount; f++) {
            int offset = f * HOP_SIZE;
            for (int i = 0; i < FFT_SIZE; i++) {
                re[i] = samples[offset + i] * invRms * HANN_WINDOW[i];
                im[i] = 0.0;
            }
            fft(re, im, false);

            for (int b = 0; b < BAND_COUNT; b++) {
                int startBin = BAND_EDGES[b];
                int endBin = BAND_EDGES[b + 1];
                double magSum = 0.0;
                for (int k = startBin; k < endBin; k++) {
                    magSum += Math.hypot(re[k], im[k]);
                }
                double avgMag = magSum / Math.max(1, endBin - startBin);
                currEnergy[b] = Math.log(1.0 + 10.0 * avgMag);
            }

            if (f > 0) {
                int idx = f - 1;
                for (int b = 0; b < BAND_COUNT; b++) {
                    flux[b][idx] = currEnergy[b] - prevEnergy[b];
                }
            }
            System.arraycopy(currEnergy, 0, prevEnergy, 0, BAND_COUNT);
        }

        // Sabit arka plan gürültüsü sapmasını sıfırlamak için her bandı sıfır ortalamalı yap
        for (int b = 0; b < BAND_COUNT; b++) {
            double[] band = flux[b];
            double mean = 0.0;
            for (int i = 0; i < fluxCount; i++) mean += band[i];
            mean /= fluxCount;
            for (int i = 0; i < fluxCount; i++) band[i] -= mean;
        }
        return flux;
    }

    private static void fft(double[] re, double[] im, boolean inverse) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double tr = re[i]; re[i] = re[j]; re[j] = tr;
                double ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = 2.0 * Math.PI / len * (inverse ? 1.0 : -1.0);
            double wRe = Math.cos(ang);
            double wIm = Math.sin(ang);
            int half = len >> 1;
            for (int i = 0; i < n; i += len) {
                double curRe = 1.0;
                double curIm = 0.0;
                for (int j = 0; j < half; j++) {
                    double uRe = re[i + j];
                    double uIm = im[i + j];
                    double r2 = re[i + j + half];
                    double i2 = im[i + j + half];
                    double vRe = r2 * curRe - i2 * curIm;
                    double vIm = r2 * curIm + i2 * curRe;
                    re[i + j] = uRe + vRe;
                    im[i + j] = uIm + vIm;
                    re[i + j + half] = uRe - vRe;
                    im[i + j + half] = uIm - vIm;
                    double nextRe = curRe * wRe - curIm * wIm;
                    curIm = curRe * wIm + curIm * wRe;
                    curRe = nextRe;
                }
            }
        }
        if (inverse) {
            double invN = 1.0 / n;
            for (int i = 0; i < n; i++) {
                re[i] *= invN;
                im[i] *= invN;
            }
        }
    }

    private static double[] buildHann(int n) {
        double[] w = new double[n];
        for (int i = 0; i < n; i++) {
            w[i] = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (n - 1)));
        }
        return w;
    }

    private static int[] buildLogBandEdges(int bands, int fftSize, int sampleRate, double minHz, double maxHz) {
        int[] edges = new int[bands + 1];
        double ratio = maxHz / minHz;
        int maxBin = fftSize / 2;
        for (int b = 0; b <= bands; b++) {
            double hz = minHz * Math.pow(ratio, (double) b / bands);
            edges[b] = clampInt((int) Math.round(hz * fftSize / sampleRate), 1, maxBin);
            if (b > 0 && edges[b] <= edges[b - 1]) edges[b] = Math.min(maxBin, edges[b - 1] + 1);
        }
        return edges;
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
