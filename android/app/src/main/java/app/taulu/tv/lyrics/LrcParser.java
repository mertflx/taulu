package app.taulu.tv.lyrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Saf Java LRC ayrıştırıcı (server/lyrics.js parseLrc ile aynı davranış). Android bağımlılığı yok (test edilebilir). */
public final class LrcParser {
    private LrcParser() { }

    public static final class Line {
        public final long t;
        public final String line;
        public Line(long t, String line) { this.t = t; this.line = line; }
    }

    private static final Pattern STAMP = Pattern.compile("\\[(\\d+):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]");

    /** "[mm:ss.xx] metin"; satır başında birden çok zaman damgası olabilir, meta etiketler ve damgasız satırlar atlanır. */
    public static List<Line> parse(String text) {
        List<Line> out = new ArrayList<>();
        if (text == null) return out;
        for (String raw : text.split("\r?\n", -1)) {
            Matcher m = STAMP.matcher(raw);
            List<Long> stamps = new ArrayList<>();
            int last = 0;
            while (m.find() && m.start() == last) {
                long frac = 0;
                if (m.group(3) != null) frac = Long.parseLong((m.group(3) + "00").substring(0, 3));
                stamps.add(Long.parseLong(m.group(1)) * 60000L + Long.parseLong(m.group(2)) * 1000L + frac);
                last = m.end();
            }
            if (stamps.isEmpty()) continue;
            String line = raw.substring(last).trim();
            for (long t : stamps) out.add(new Line(t, line));
        }
        Collections.sort(out, new Comparator<Line>() {
            @Override public int compare(Line a, Line b) { return Long.compare(a.t, b.t); }
        });
        return out;
    }
}
