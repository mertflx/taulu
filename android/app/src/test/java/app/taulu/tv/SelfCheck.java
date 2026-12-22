package app.taulu.tv;

import app.taulu.tv.airplay.Mdns;
import app.taulu.tv.lyrics.LrcParser;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Bağımlılıksız öz-denetim: javac + java ile çalışır (bkz. rapor). */
public final class SelfCheck {
    static int fails = 0;
    static void eq(Object a, Object b, String what) {
        if (!String.valueOf(a).equals(String.valueOf(b))) { fails++; System.out.println("FAIL " + what + ": " + a + " != " + b); }
    }

    public static void main(String[] args) throws Exception {
        List<LrcParser.Line> l = LrcParser.parse("[ar:Foo]\n[ti:Bar]\n[00:01.50] merhaba\r\n[00:10.5][00:05]  tekrar \n[01:02:03]x\n[00:20.00]\nzamansız\n[00:03.123]ab[00:04]c");
        eq(l.size(), 6, "count");
        eq(l.get(0).t + "/" + l.get(0).line, "1500/merhaba", "l0");
        eq(l.get(1).t + "/" + l.get(1).line, "3123/ab[00:04]c", "l1");
        eq(l.get(2).t + "/" + l.get(2).line, "5000/tekrar", "l2");
        eq(l.get(3).t + "/" + l.get(3).line, "10500/tekrar", "l3");
        eq(l.get(4).t + "/" + l.get(4).line, "20000/", "gap");
        eq(l.get(5).t, 62030, "colon frac");
        eq(LrcParser.parse("sadece düz\nmetin").size(), 0, "plain");

        // mDNS: elle paket kur
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int[] hdr = { 0, 0x8400, 0, 2, 0, 0 };
        for (int h : hdr) { o.write(h >> 8); o.write(h & 0xff); }
        int ptrOff = o.size();
        name(o, "Oturma Odası", "_airplay", "_tcp", "local"); o.write(0);
        o.write(0); o.write(16); o.write(0x80); o.write(1); o.write(0); o.write(0); o.write(0x11); o.write(0x94);
        String[] txt = { "model=AudioAccessory5,1", "flags=0x80404", "gid=ABCDEF12-0000" };
        int rl = 0; for (String t : txt) rl += 1 + t.length();
        o.write(rl >> 8); o.write(rl & 0xff);
        for (String t : txt) { o.write(t.length()); o.write(t.getBytes(StandardCharsets.UTF_8)); }
        // ikinci kayıt: sıkıştırma işaretçisi ile aynı ad, A kaydı atlanır
        o.write(0xC0); o.write(ptrOff);
        o.write(0); o.write(1); o.write(0); o.write(1); o.write(0); o.write(0); o.write(0); o.write(120); o.write(0); o.write(4);
        o.write(192); o.write(168); o.write(1); o.write(140);
        byte[] pkt = o.toByteArray();
        List<Mdns.Service> sv = Mdns.parseAirplayTxt(pkt, pkt.length);
        eq(sv.size(), 1, "svc count");
        eq(sv.get(0).instance, "Oturma Odası", "instance");
        eq(sv.get(0).txt.get("model"), "AudioAccessory5,1", "model");
        eq(Mdns.parseFlags(sv.get(0).txt.get("flags")), 0x80404, "flags");
        eq((Mdns.parseFlags("0x80c04") & 0x800) != 0, true, "mask");
        eq(Mdns.parseAirplayTxt(new byte[] { 0, 1, 2 }, 3).size(), 0, "garbage");
        byte[] trunc = java.util.Arrays.copyOf(pkt, 40);
        Mdns.parseAirplayTxt(trunc, trunc.length); // fırlatmamalı
        byte[] q = Mdns.buildPtrQuery("_airplay._tcp.local");
        eq(q.length, 12 + 1 + 8 + 1 + 4 + 1 + 5 + 1 + 4, "query len");
        System.out.println(fails == 0 ? "ALL OK" : fails + " FAILED");
        if (fails != 0) System.exit(1);
    }

    static void name(ByteArrayOutputStream o, String... parts) throws Exception {
        for (String p : parts) { byte[] b = p.getBytes(StandardCharsets.UTF_8); o.write(b.length); o.write(b); }
    }
}
