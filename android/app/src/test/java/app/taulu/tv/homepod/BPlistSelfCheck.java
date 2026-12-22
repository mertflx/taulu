package app.taulu.tv.homepod;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/** Usage: java BPlistSelfCheck <refDir> <outDir>. refDir holds *.hex/*.expected from ref.py gen. */
public class BPlistSelfCheck {
    static int fail = 0;

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    static byte[] unhex(String s) {
        s = s.trim();
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    static String canon(Object o) {
        if (o instanceof Boolean) return ((Boolean) o) ? "b1" : "b0";
        if (o instanceof Long || o instanceof Integer || o instanceof BigInteger) return "i" + o;
        if (o instanceof Double || o instanceof Float) return "f" + String.format("%016x", Double.doubleToLongBits(((Number) o).doubleValue()));
        if (o instanceof byte[]) return "d" + hex((byte[]) o);
        if (o instanceof String) return "s" + hex(((String) o).getBytes(StandardCharsets.UTF_8));
        if (o instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object x : (List<?>) o) { if (!first) sb.append(','); first = false; sb.append(canon(x)); }
            return sb.append(']').toString();
        }
        if (o instanceof Map) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                if (!first) sb.append(','); first = false;
                sb.append(canon(e.getKey())).append(':').append(canon(e.getValue()));
            }
            return sb.append('}').toString();
        }
        throw new IllegalStateException("canon " + o);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) fail++;
    }

    static void expectBad(String name, byte[] data) {
        try { BPlist.decode(data); check(name, false); }
        catch (IOException e) { check(name, true); }
        catch (RuntimeException e) { check(name + " (runtime " + e + ")", false); }
    }

    public static void main(String[] a) throws Exception {
        File ref = new File(a[0]);
        File out = new File(a[1]);
        out.mkdirs();

        // (a) decode plistlib references
        for (File f : ref.listFiles()) {
            if (!f.getName().endsWith(".hex")) continue;
            String n = f.getName().substring(0, f.getName().length() - 4);
            byte[] bin = unhex(new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII));
            String exp = new String(Files.readAllBytes(new File(ref, n + ".expected").toPath()), StandardCharsets.US_ASCII);
            check("decode plistlib " + n, canon(BPlist.decode(bin)).equals(exp));
            // with offset/len inside a larger buffer
            byte[] big = new byte[bin.length + 10];
            System.arraycopy(bin, 0, big, 5, bin.length);
            check("decode offset " + n, canon(BPlist.decode(big, 5, bin.length)).equals(exp));
        }

        // (b) encoder cases
        Map<String, Object> stream = new LinkedHashMap<String, Object>();
        stream.put("controlType", 2);
        stream.put("channelID", "0C2F4B8E-1A2B-4C3D-9E8F-0123456789AB");
        stream.put("seed", 1234567890123L);
        stream.put("clientUUID", "A1B2C3D4-0000-1111-2222-333344445555");
        stream.put("type", 130);
        stream.put("wantsDedicatedSocket", true);
        stream.put("clientTypeUUID", "1910A70F-DBC0-4242-AF95-115DB30604E1");
        Map<String, Object> p1 = new LinkedHashMap<String, Object>();
        p1.put("streams", new ArrayList<Object>(Arrays.asList(stream)));

        byte[] rnd = new byte[200];
        new Random(42).nextBytes(rnd);
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("data", rnd);
        Map<String, Object> p2 = new LinkedHashMap<String, Object>();
        p2.put("params", params);

        List<Object> ints = new ArrayList<Object>();
        for (long v : new long[] {0, 255, 256, 65535, 65536, 4294967295L, 4294967296L, 1L << 40, -1, -300, Long.MAX_VALUE, Long.MIN_VALUE})
            ints.add(v);
        ints.add(Integer.valueOf(7));
        ints.add(new BigInteger("9223372036854775813"));
        ints.add(new BigInteger("18446744073709551615"));
        List<Object> strs = new ArrayList<Object>(Arrays.asList("short", "a fairly long ascii string > 15", "Oturma Odası",
                "Ünïcödé çok uzun bir metin ğüşiöç İ", ""));
        Map<String, Object> misc = new LinkedHashMap<String, Object>();
        misc.put("t", true);
        misc.put("f", false);
        misc.put("blob", new byte[300]);
        misc.put("pi", 3.14159);
        misc.put("fl", 1.5f);
        List<Object> many = new ArrayList<Object>();
        for (int i = 0; i < 300; i++) many.add("item" + i);
        misc.put("many", many);
        for (int i = 0; i < 20; i++) misc.put("k" + i, i);

        Map<String, Object> cases = new LinkedHashMap<String, Object>();
        cases.put("payload1", p1);
        cases.put("payload2", p2);
        cases.put("ints", ints);
        cases.put("strs", strs);
        cases.put("misc", misc);

        for (Map.Entry<String, Object> e : cases.entrySet()) {
            byte[] enc = BPlist.encode(e.getValue());
            String c = canon(e.getValue());
            Files.write(new File(out, e.getKey() + ".hex").toPath(), hex(enc).getBytes(StandardCharsets.US_ASCII));
            Files.write(new File(out, e.getKey() + ".canon").toPath(), c.getBytes(StandardCharsets.US_ASCII));
            String back = canon(BPlist.decode(enc));
            // Integer 7 and float 1.5f canon: float becomes Double; same canon
            check("java roundtrip " + e.getKey(), back.equals(c));
        }

        // malformed / bounds
        byte[] good = BPlist.encode(p1);
        expectBad("empty", new byte[0]);
        expectBad("garbage", new byte[100]);
        for (int cut : new int[] {1, 10, 33, 40}) {
            expectBad("truncated -" + cut, Arrays.copyOf(good, good.length - cut));
        }
        Random r = new Random(1);
        int bad = 0;
        for (int i = 0; i < 3000; i++) {
            byte[] m = good.clone();
            m[r.nextInt(m.length)] = (byte) r.nextInt(256);
            try { BPlist.decode(m); } catch (IOException ok) { bad++; }
            catch (RuntimeException ex) { check("fuzz threw " + ex, false); break; }
        }
        check("fuzz no unchecked exceptions (" + bad + " rejected)", true);

        try { BPlist.encode(null); check("encode null", false); } catch (IllegalArgumentException e) { check("encode null rejected", true); }
        try { BPlist.encode(new Object()); check("encode Object", false); } catch (IllegalArgumentException e) { check("encode Object rejected", true); }

        System.out.println(fail == 0 ? "ALL PASS" : ("FAILURES: " + fail));
        if (fail != 0) System.exit(1);
    }
}
