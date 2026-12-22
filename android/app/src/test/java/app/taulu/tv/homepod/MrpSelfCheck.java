package app.taulu.tv.homepod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Usage: java app.taulu.tv.homepod.MrpSelfCheck vectors.txt builders.txt
 * vectors.txt: "name<TAB>hex" lines produced by pyatv (gen_vectors.py).
 * builders.txt: written here, compared against pyatv's builders by check_builders.py.
 */
public final class MrpSelfCheck {
    private static int failures = 0;

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static boolean near(double a, double b) {
        return Math.abs(a - b) < 1e-6;
    }

    private static byte[] hex(String s) {
        byte[] r = new byte[s.length() / 2];
        for (int i = 0; i < r.length; i++) {
            r[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return r;
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        String vecPath = args.length > 0 ? args[0] : "vectors.txt";
        String outPath = args.length > 1 ? args[1] : "builders.txt";

        // ---- builders: dump for the python comparison, plus typeOf checks
        byte[] di = Mrp.deviceInfo("Taulu TV", "AAAA-BBBB-CCCC");
        byte[] cs = Mrp.setConnectionState();
        byte[] cu = Mrp.clientUpdatesConfig();
        byte[] gk = Mrp.getKeyboardSession();
        String dump = "deviceInfo\t" + toHex(di) + "\nsetConnectionState\t" + toHex(cs)
                + "\nclientUpdatesConfig\t" + toHex(cu) + "\ngetKeyboardSession\t" + toHex(gk) + "\n";
        Files.write(Paths.get(outPath), dump.getBytes(StandardCharsets.UTF_8));
        check("typeOf deviceInfo", Mrp.typeOf(di) == Mrp.DEVICE_INFO_MESSAGE);
        check("typeOf setConnectionState", Mrp.typeOf(cs) == Mrp.SET_CONNECTION_STATE_MESSAGE);
        check("typeOf clientUpdatesConfig", Mrp.typeOf(cu) == Mrp.CLIENT_UPDATES_CONFIG_MESSAGE);
        check("typeOf getKeyboardSession", Mrp.typeOf(gk) == Mrp.GET_KEYBOARD_SESSION_MESSAGE);

        // ---- state machine against pyatv-generated messages
        Map<String, byte[]> v = new HashMap<>();
        List<String> lines = Files.readAllLines(Paths.get(vecPath), StandardCharsets.UTF_8);
        for (String l : lines) {
            if (l.isEmpty()) continue;
            String[] p = l.split("\t");
            v.put(p[0], hex(p[1]));
        }
        final double TS = 800000000.0;
        long now = (long) ((TS + 2.5 + 978307200.0) * 1000.0);
        final String cid = "spotify:track:09nTES713tbfeOh5BQWF61#86AD";
        final String title = "\u015ea\u0072k\u0131lar Sokaklara Ait";

        MrpState st = new MrpState();
        check("initial snapshot invalid", !st.snapshot(now).valid);

        st.handle(v.get("S1"));
        MrpState.Snapshot s = st.snapshot(now);
        check("S1 client set, no player data -> invalid", !s.valid && "com.spotify.client".equals(s.bundleIdentifier));

        st.handle(v.get("S2"));
        s = st.snapshot(now);
        check("S2 valid", s.valid);
        check("S2 title", eq(s.title, title));
        check("S2 artist", eq(s.artist, "UZI, Motive"));
        check("S2 album", eq(s.album, "Mortal Kombat"));
        check("S2 contentIdentifier", eq(s.contentIdentifier, cid));
        check("S2 bundle", eq(s.bundleIdentifier, "com.spotify.client"));
        check("S2 duration", near(s.durationSec, 175.0));
        check("S2 position 102.5", near(s.positionSec, 102.5));
        check("S2 playing/state/rate", s.playing && s.playbackState == 1 && near(s.playbackRate, 1.0));
        check("S2 position advances", near(st.snapshot(now + 10000).positionSec, 112.5));

        st.handle(v.get("S3"));
        s = st.snapshot(now);
        check("S3 elapsed updated -> 152.5", near(s.positionSec, 152.5));
        check("S3 title preserved", eq(s.title, title) && eq(s.artist, "UZI, Motive") && near(s.durationSec, 175.0));

        st.handle(v.get("S4"));
        s = st.snapshot(now);
        check("S4 paused", !s.playing && s.playbackState == 2);
        check("S4 position frozen at 150", near(s.positionSec, 150.0) && near(st.snapshot(now + 60000).positionSec, 150.0));
        check("S4 metadata kept", eq(s.title, title));

        st.handle(v.get("S5"));
        check("S5 irrelevant ignored", st.snapshot(now).valid && eq(st.snapshot(now).title, title));

        st.handle(v.get("S6"));
        check("S6 remove client -> invalid", !st.snapshot(now).valid);

        st.handle(v.get("U1"));
        check("U1 unknown field skipped", eq(st.snapshot(now).bundleIdentifier, "com.apple.Music"));

        for (String g : new String[] {"G1", "G2", "G3", "G4"}) {
            boolean threw = false;
            try {
                new MrpState().handle(v.get(g));
            } catch (IOException e) {
                threw = true;
            }
            check(g + " malformed -> IOException", threw);
        }
        boolean threw = false;
        try { Mrp.typeOf(new byte[] {(byte) 0x08}); } catch (IOException e) { threw = true; }
        check("typeOf truncated -> IOException", threw);
        threw = false;
        try { new MrpState().handle(new byte[] {(byte) 0x80, (byte) 0x80}); } catch (IOException e) { threw = true; }
        check("handle truncated varint -> IOException", threw);

        System.out.println(failures == 0 ? "ALL JAVA CHECKS PASS" : failures + " JAVA CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
