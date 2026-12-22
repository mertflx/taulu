package app.taulu.tv.airplay;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Saf Java mDNS yardımcıları (tools/airplay-probe.py portu). Android bağımlılığı yok (test edilebilir). */
public final class Mdns {
    private Mdns() { }

    /** Bir _airplay._tcp örneğinin TXT kaydı. */
    public static final class Service {
        public final String instance;               // "Oturma Odası"
        public final Map<String, String> txt;
        Service(String instance, Map<String, String> txt) { this.instance = instance; this.txt = txt; }
    }

    /** Tek soruluk PTR sorgusu, QU biti (0x8001) açık: yanıtlar doğrudan bize gelir. */
    public static byte[] buildPtrQuery(String name) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        int[] hdr = { 0, 0, 1, 0, 0, 0 };
        for (int h : hdr) { o.write(h >> 8); o.write(h & 0xff); }
        for (String part : name.split("\\.")) {
            byte[] b = part.getBytes(StandardCharsets.UTF_8);
            o.write(b.length);
            o.write(b, 0, b.length);
        }
        o.write(0);
        o.write(0); o.write(12);        // QTYPE PTR
        o.write(0x80); o.write(0x01);   // QCLASS IN + QU
        return o.toByteArray();
    }

    /** Ad okur (sıkıştırma işaretçileriyle). end[0] = ad sonrası konum. Bozuk pakette IllegalArgumentException. */
    static String readName(byte[] buf, int len, int off, int[] end) {
        StringBuilder sb = new StringBuilder();
        boolean jumped = false;
        int ret = off, hops = 0;
        while (true) {
            if (off >= len) throw new IllegalArgumentException("truncated");
            int l = buf[off] & 0xff;
            if (l == 0) { off++; break; }
            if ((l & 0xC0) == 0xC0) {
                if (off + 1 >= len) throw new IllegalArgumentException("truncated");
                int p = ((l & 0x3F) << 8) | (buf[off + 1] & 0xff);
                if (!jumped) ret = off + 2;
                jumped = true;
                if (++hops > 32 || p >= len) throw new IllegalArgumentException("bad pointer");
                off = p;
                continue;
            }
            if ((l & 0xC0) != 0 || off + 1 + l > len) throw new IllegalArgumentException("bad label");
            if (sb.length() > 0) sb.append('.');
            sb.append(new String(buf, off + 1, l, StandardCharsets.UTF_8));
            off += 1 + l;
        }
        end[0] = jumped ? ret : off;
        return sb.toString();
    }

    /** Paketteki tüm bölümlerden _airplay._tcp TXT kayıtlarını çıkarır. Bozuk pakette o ana kadar bulunanları döner. */
    public static List<Service> parseAirplayTxt(byte[] buf, int len) {
        List<Service> out = new ArrayList<>();
        try {
            if (len < 12) return out;
            int qd = u16(buf, 4), an = u16(buf, 6), ns = u16(buf, 8), ar = u16(buf, 10);
            int off = 12;
            int[] end = new int[1];
            for (int i = 0; i < qd; i++) { readName(buf, len, off, end); off = end[0] + 4; }
            for (int i = 0; i < an + ns + ar; i++) {
                String name = readName(buf, len, off, end);
                off = end[0];
                if (off + 10 > len) break;
                int type = u16(buf, off), rl = u16(buf, off + 8);
                off += 10;
                if (off + rl > len) break;
                if (type == 16 && name.contains("_airplay._tcp")) {
                    Map<String, String> kv = new LinkedHashMap<>();
                    int i2 = off, stop = off + rl;
                    while (i2 < stop) {
                        int n = buf[i2] & 0xff;
                        if (i2 + 1 + n > stop) break;
                        String item = new String(buf, i2 + 1, n, StandardCharsets.UTF_8);
                        int eq = item.indexOf('=');
                        if (eq > 0) kv.put(item.substring(0, eq), item.substring(eq + 1));
                        i2 += 1 + n;
                    }
                    int cut = name.indexOf("._airplay._tcp");
                    out.add(new Service(cut >= 0 ? name.substring(0, cut) : name, kv));
                }
                off += rl;
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    /** "0x80404" ya da "80404" → sayı; çözülemezse 0. */
    public static long parseFlags(String s) {
        if (s == null) return 0;
        s = s.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        try { return Long.parseLong(s, 16); } catch (NumberFormatException e) { return 0; }
    }

    private static int u16(byte[] b, int o) { return ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff); }
}
