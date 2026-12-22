package app.taulu.tv.sync;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * YouTube Innertube üzerinden stüdyo referans sesini (itag 140 m4a) bulur,
 * aralık (range) bazlı indirir ve Android yerleşik MediaExtractor + MediaCodec ile
 * 16 kHz mono float PCM örneklerine çözer (yt-dlp / ffmpeg gerektirmez).
 */
public final class ReferenceAudio {

    private static final int TARGET_SAMPLE_RATE = AudioAligner.SAMPLE_RATE;
    private static final int CHUNK_BYTES = 262144; // 256 KB
    private static final int MAX_CACHE_FILES = 3;

    private static final String WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36";
    private static final String ANDROID_UA = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip";
    private static final String IOS_UA = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";

    private static final String[] BAD_WORDS = {
            "slowed", "reverb", "nightcore", "8d", "karaoke", "instrumental",
            "live", "konser", "cover", "remix", "sped up"
    };

    private ReferenceAudio() { }

    public static final class Candidate {
        public final String id;
        public final String title;
        public final String channel;
        public final double durationSec;
        public final double score;

        public Candidate(String id, String title, String channel, double durationSec, double score) {
            this.id = id;
            this.title = title;
            this.channel = channel;
            this.durationSec = durationSec;
            this.score = score;
        }
    }

    public static final class StreamInfo {
        public final String id;
        public final String url;
        public final String userAgent;
        public final String sourceTitle;
        public final long contentLength;
        public final double durationSec;

        public StreamInfo(String id, String url, String userAgent, String sourceTitle,
                          long contentLength, double durationSec) {
            this.id = id;
            this.url = url;
            this.userAgent = userAgent;
            this.sourceTitle = sourceTitle;
            this.contentLength = contentLength;
            this.durationSec = durationSec;
        }
    }

    public static final class DecodedRef {
        public final float[] samples;
        public final double actualRefStartMs;
        public final String sourceTitle;

        public DecodedRef(float[] samples, double actualRefStartMs, String sourceTitle) {
            this.samples = samples;
            this.actualRefStartMs = actualRefStartMs;
            this.sourceTitle = sourceTitle;
        }
    }

    public static Candidate findCandidate(String artist, String title, double spotifyDurSec) throws IOException {
        String cleanTitle = cleanQuery(title);
        String primaryArtist = artist == null ? "" : artist.split(",")[0];
        String cleanArtist = cleanQuery(primaryArtist);

        Candidate cand = searchYoutube(cleanArtist + " " + cleanTitle + " topic", cleanTitle, spotifyDurSec);
        if (cand == null || Math.abs(cand.durationSec - spotifyDurSec) > 3.0) {
            Candidate alt = searchYoutube(cleanArtist + " " + cleanTitle + " audio", cleanTitle, spotifyDurSec);
            if (alt != null && (cand == null || alt.score > cand.score)) {
                cand = alt;
            }
        }
        return cand;
    }

    private static Candidate searchYoutube(String query, String spotifyTitle, double spotifyDurSec) throws IOException {
        JSONObject client = new JSONObject();
        JSONObject ctx = new JSONObject();
        JSONObject body = new JSONObject();
        try {
            client.put("clientName", "WEB");
            client.put("clientVersion", "2.20250301.00.00");
            client.put("hl", "en");
            client.put("gl", "US");
            ctx.put("client", client);
            body.put("context", ctx);
            body.put("query", query.trim());
        } catch (JSONException e) {
            throw new IOException(e);
        }

        byte[] resp = postJson("https://www.youtube.com/youtubei/v1/search?prettyPrint=false", WEB_UA, body.toString(), 10000);
        JSONObject root;
        try {
            root = new JSONObject(new String(resp, StandardCharsets.UTF_8));
        } catch (JSONException e) {
            return null;
        }

        String titleLower = spotifyTitle.toLowerCase(Locale.ROOT);
        Candidate[] best = new Candidate[1];
        walkVideoRenderers(root, titleLower, spotifyDurSec, best);
        return best[0];
    }

    private static void walkVideoRenderers(Object node, String titleLower, double spotifyDurSec, Candidate[] best) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject vr = obj.optJSONObject("videoRenderer");
            if (vr != null) {
                Candidate c = scoreVideoRenderer(vr, titleLower, spotifyDurSec);
                if (c != null && (best[0] == null || c.score > best[0].score)) {
                    best[0] = c;
                }
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if ("videoRenderer".equals(k)) continue;
                walkVideoRenderers(obj.opt(k), titleLower, spotifyDurSec, best);
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                walkVideoRenderers(arr.opt(i), titleLower, spotifyDurSec, best);
            }
        }
    }

    private static Candidate scoreVideoRenderer(JSONObject vr, String titleLower, double spotifyDurSec) {
        String id = vr.optString("videoId", "");
        if (id.isEmpty()) return null;

        String title = runsText(vr.optJSONObject("title"));
        String channel = runsText(vr.optJSONObject("ownerText"));
        if (channel.isEmpty()) channel = runsText(vr.optJSONObject("longBylineText"));

        JSONObject lenObj = vr.optJSONObject("lengthText");
        String lenText = lenObj == null ? "" : lenObj.optString("simpleText", "");
        if (lenText.isEmpty() && lenObj != null) lenText = runsText(lenObj);
        double dur = parseDurationSec(lenText);
        if (dur <= 10.0) return null;

        double durDiff = Math.abs(dur - spotifyDurSec);
        if (durDiff > 8.0) return null;

        String candLower = title.toLowerCase(Locale.ROOT);
        for (String w : BAD_WORDS) {
            if (candLower.contains(w) && !titleLower.contains(w)) return null;
        }

        double score = -durDiff * 10.0;
        if (durDiff <= 1.2) score += 30.0;
        else if (durDiff <= 2.5) score += 15.0;
        if (channel.toLowerCase(Locale.ROOT).contains("topic")) score += 18.0;
        if (!titleLower.isEmpty() && candLower.contains(titleLower)) score += 10.0;
        return new Candidate(id, title, channel, dur, score);
    }

    private static String runsText(JSONObject obj) {
        if (obj == null) return "";
        String simple = obj.optString("simpleText", "");
        if (!simple.isEmpty()) return simple;
        JSONArray runs = obj.optJSONArray("runs");
        if (runs == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject r = runs.optJSONObject(i);
            if (r != null) sb.append(r.optString("text", ""));
        }
        return sb.toString();
    }

    private static double parseDurationSec(String text) {
        if (text == null || text.isEmpty()) return 0;
        String[] parts = text.trim().split(":");
        if (parts.length < 2 || parts.length > 3) return 0;
        try {
            double total = 0;
            for (String p : parts) total = total * 60.0 + Integer.parseInt(p.trim());
            return total;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public static StreamInfo resolveStream(Candidate cand) throws IOException {
        StreamInfo info = queryPlayer(cand, "ANDROID", "20.10.38", 34, ANDROID_UA);
        if (info == null) {
            info = queryPlayer(cand, "IOS", "20.10.4", 0, IOS_UA);
        }
        return info;
    }

    private static StreamInfo queryPlayer(Candidate cand, String clientName, String clientVer,
                                          int sdkVer, String ua) throws IOException {
        JSONObject client = new JSONObject();
        JSONObject ctx = new JSONObject();
        JSONObject body = new JSONObject();
        try {
            client.put("clientName", clientName);
            client.put("clientVersion", clientVer);
            client.put("hl", "en");
            client.put("gl", "US");
            if ("ANDROID".equals(clientName)) {
                client.put("androidSdkVersion", sdkVer);
            } else if ("IOS".equals(clientName)) {
                client.put("deviceMake", "Apple");
                client.put("deviceModel", "iPhone16,2");
                client.put("osName", "iPhone");
                client.put("osVersion", "18.3.2.22D82");
            }
            ctx.put("client", client);
            body.put("context", ctx);
            body.put("videoId", cand.id);
            body.put("contentCheckOk", true);
            body.put("racyCheckOk", true);
        } catch (JSONException e) {
            throw new IOException(e);
        }

        byte[] resp = postJson("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", ua, body.toString(), 10000);
        JSONObject root;
        try {
            root = new JSONObject(new String(resp, StandardCharsets.UTF_8));
        } catch (JSONException e) {
            return null;
        }
        JSONObject sd = root.optJSONObject("streamingData");
        if (sd == null) return null;
        JSONArray fmts = sd.optJSONArray("adaptiveFormats");
        if (fmts == null) return null;

        JSONObject chosen = null;
        for (int i = 0; i < fmts.length(); i++) {
            JSONObject f = fmts.optJSONObject(i);
            if (f == null) continue;
            String url = f.optString("url", "");
            if (url.isEmpty()) continue;
            int itag = f.optInt("itag", 0);
            String mime = f.optString("mimeType", "");
            if (itag == 140) { chosen = f; break; }
            if (chosen == null && mime.startsWith("audio/mp4")) chosen = f;
        }
        if (chosen == null) return null;

        String url = chosen.optString("url", "");
        long cl = chosen.optLong("contentLength", 0L);
        if (cl <= 0) {
            try { cl = Long.parseLong(chosen.optString("contentLength", "0")); } catch (NumberFormatException ignored) { }
        }
        double durSec = cand.durationSec;
        long approxMs = chosen.optLong("approxDurationMs", 0L);
        if (approxMs <= 0) {
            try { approxMs = Long.parseLong(chosen.optString("approxDurationMs", "0")); } catch (NumberFormatException ignored) { }
        }
        if (approxMs > 0) durSec = approxMs / 1000.0;

        String srcTitle = (cand.channel == null || cand.channel.isEmpty())
                ? cand.title
                : cand.channel + " — " + cand.title;
        return new StreamInfo(cand.id, url, ua, srcTitle, cl, durSec);
    }

    public static long estimateByteForMs(StreamInfo s, double ms) {
        if (s.contentLength <= 0 || s.durationSec <= 1.0) return 0;
        double ratio = Math.max(0.0, Math.min(1.0, (ms / 1000.0) / s.durationSec));
        return (long) (s.contentLength * ratio);
    }

    public static boolean probeRangeAvailable(StreamInfo s, long startByte) {
        if (s.contentLength <= 0) return true;
        long start = Math.max(0L, Math.min(s.contentLength - 1, startByte));
        long end = Math.min(s.contentLength - 1, start + 16383L);
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(s.url + "&range=" + start + "-" + end).openConnection();
            try {
                c.setRequestMethod("GET");
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setRequestProperty("User-Agent", s.userAgent);
                int code = c.getResponseCode();
                return code == 200 || code == 206;
            } finally {
                c.disconnect();
            }
        } catch (IOException e) {
            return false;
        }
    }

    public static DecodedRef fetchAndDecode(File cacheDir, StreamInfo stream, double refStartMs,
                                            double refDurationMs, AtomicBoolean cancel) throws IOException {
        File dir = new File(cacheDir, "sync-ref");
        if (!dir.exists()) dir.mkdirs();

        String safeId = stream.id.replaceAll("[^a-zA-Z0-9_-]", "");
        File cachedFile = new File(dir, "ref_" + safeId + ".m4a");

        double bytesPerSec = (stream.contentLength > 0 && stream.durationSec > 1.0)
                ? (stream.contentLength / stream.durationSec)
                : 16500.0;
        long targetEnd = (long) (((refStartMs + refDurationMs) / 1000.0) * bytesPerSec) + 131072L;
        if (stream.contentLength > 0) targetEnd = Math.min(stream.contentLength - 1, targetEnd);
        long neededBytes = Math.max(262144L, targetEnd + 1L);

        if (!cachedFile.exists() || cachedFile.length() < neededBytes) {
            cleanupCache(dir, cachedFile);
            downloadWindow(cachedFile, stream, neededBytes, refStartMs, bytesPerSec, cancel);
        }

        return decodeWindow(cachedFile, stream.sourceTitle, refStartMs, refDurationMs, cancel);
    }

    private static void downloadWindow(File targetFile, StreamInfo stream, long neededBytes,
                                       double refStartMs, double bytesPerSec, AtomicBoolean cancel) throws IOException {
        File tmpFile = new File(targetFile.getPath() + ".part");
        long pos = 0;
        long minUsefulBytes = (long) (((refStartMs + 10000.0) / 1000.0) * bytesPerSec);

        try (OutputStream out = new FileOutputStream(tmpFile)) {
            while (pos < neededBytes) {
                if (cancel.get()) throw new IOException("İşlem iptal edildi.");
                long end = Math.min(neededBytes - 1, pos + CHUNK_BYTES - 1);
                if (stream.contentLength > 0) end = Math.min(stream.contentLength - 1, end);
                if (end < pos) break;

                byte[] chunk = getRange(stream.url + "&range=" + pos + "-" + end, stream.userAgent);
                if (chunk == null) {
                    if (pos > 0 && pos >= minUsefulBytes) {
                        break; // Eldeki veri 10+ saniyelik pencereyi kapsıyor
                    }
                    throw new IOException("Şarkının bu bölümünde referans ses alınamadı. Şarkıyı başa (ilk 50 sn içine) alıp tekrar dene.");
                }
                if (chunk.length == 0) break;
                out.write(chunk);
                pos += chunk.length;
                if (stream.contentLength > 0 && pos >= stream.contentLength) break;
            }
            out.flush();
        } catch (IOException e) {
            tmpFile.delete();
            throw e;
        }

        if (tmpFile.length() < 32 * 1024) {
            tmpFile.delete();
            throw new IOException("Referans ses indirilemedi.");
        }
        if (targetFile.exists()) targetFile.delete();
        if (!tmpFile.renameTo(targetFile)) {
            tmpFile.delete();
            throw new IOException("Referans ses önbelleğe yazılamadı.");
        }
    }

    private static byte[] getRange(String url, String ua) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("GET");
            c.setConnectTimeout(10000);
            c.setReadTimeout(12000);
            c.setRequestProperty("User-Agent", ua);
            int code = c.getResponseCode();
            if (code == 403) return null;
            if (code < 200 || code >= 300) throw new IOException("Referans ses HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                return bo.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    private static DecodedRef decodeWindow(File file, String sourceTitle, double refStartMs,
                                           double refDurationMs, AtomicBoolean cancel) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(file.getAbsolutePath());
            int audioTrack = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    format = f;
                    break;
                }
            }
            if (audioTrack < 0 || format == null) {
                throw new IOException("Referans seste ses izi bulunamadı.");
            }
            extractor.selectTrack(audioTrack);
            if (refStartMs > 0) {
                extractor.seekTo((long) (refStartMs * 1000.0), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            }

            String mime = format.getString(MediaFormat.KEY_MIME);
            int srcRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            int maxOutSamples = (int) Math.ceil((refDurationMs / 1000.0) * TARGET_SAMPLE_RATE) + 1024;
            float[] outSamples = new float[maxOutSamples];
            int outLen = 0;

            double actualStartMs = -1.0;
            double resamplePos = 0.0;
            float prev2 = 0f, prev1 = 0f;
            float prevFiltered = 0f;
            boolean haveFiltered = false;

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone && outLen < maxOutSamples) {
                if (cancel.get()) throw new IOException("İşlem iptal edildi.");

                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        int size = inBuf == null ? -1 : extractor.readSampleData(inBuf, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long ptsUs = extractor.getSampleTime();
                            codec.queueInputBuffer(inIdx, 0, size, ptsUs, 0);
                            extractor.advance();
                        }
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat nf = codec.getOutputFormat();
                    if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                } else if (outIdx >= 0) {
                    if (info.size > 0) {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            outBuf.order(ByteOrder.LITTLE_ENDIAN);

                            int totalShorts = info.size / 2;
                            int frameCount = totalShorts / Math.max(1, channels);
                            double bufStartMs = info.presentationTimeUs / 1000.0;
                            double step = (double) srcRate / TARGET_SAMPLE_RATE;

                            for (int f = 0; f < frameCount && outLen < maxOutSamples; f++) {
                                double sum = 0.0;
                                for (int ch = 0; ch < channels; ch++) {
                                    sum += outBuf.getShort() / 32768.0;
                                }
                                float mono = (float) (sum / channels);
                                double frameMs = bufStartMs + (f * 1000.0 / srcRate);
                                if (frameMs < refStartMs) {
                                    prev2 = prev1;
                                    prev1 = mono;
                                    continue;
                                }

                                if (actualStartMs < 0.0) {
                                    actualStartMs = frameMs;
                                }

                                float filtered = srcRate > TARGET_SAMPLE_RATE
                                        ? (0.25f * prev2 + 0.5f * prev1 + 0.25f * mono)
                                        : mono;
                                prev2 = prev1;
                                prev1 = mono;

                                if (!haveFiltered) {
                                    prevFiltered = filtered;
                                    haveFiltered = true;
                                }

                                // Doğrusal ara değerleme (linear resampling)
                                while (resamplePos < 1.0 && outLen < maxOutSamples) {
                                    float interp = (float) (prevFiltered + (filtered - prevFiltered) * resamplePos);
                                    outSamples[outLen++] = interp;
                                    resamplePos += step;
                                }
                                resamplePos -= 1.0;
                                prevFiltered = filtered;
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                }
            }

            if (actualStartMs < 0.0) actualStartMs = refStartMs;
            float[] trimmed = outLen == outSamples.length ? outSamples : Arrays.copyOf(outSamples, outLen);
            return new DecodedRef(trimmed, actualStartMs, sourceTitle);
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) { }
                try { codec.release(); } catch (Exception ignored) { }
            }
            try { extractor.release(); } catch (Exception ignored) { }
        }
    }

    private static byte[] postJson(String url, String ua, String jsonBody, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setDoOutput(true);
            c.setRequestProperty("User-Agent", ua);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] data = jsonBody.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(data.length);
            try (OutputStream out = c.getOutputStream()) {
                out.write(data);
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new IOException("YouTube HTTP " + code);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream i = in) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = i.read(buf)) > 0) bo.write(buf, 0, n);
            }
            if (code < 200 || code >= 300) throw new IOException("YouTube HTTP " + code);
            return bo.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private static void cleanupCache(File dir, File keep) {
        File[] files = dir.listFiles((d, name) -> name.startsWith("ref_") && name.endsWith(".m4a"));
        if (files == null || files.length <= MAX_CACHE_FILES) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for (int i = MAX_CACHE_FILES; i < files.length; i++) {
            if (!files[i].equals(keep)) {
                files[i].delete();
            }
        }
    }

    private static String cleanQuery(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == ' ' || ch == '-' || ch == '\'') sb.append(ch);
            else sb.append(' ');
        }
        return sb.toString().trim();
    }
}
