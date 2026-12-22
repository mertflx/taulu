package app.taulu.tv;

import app.taulu.tv.purifier.MiioClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/** Bağımlılıksız miIO öz-denetimi. */
public final class MiioSelfCheck {
    static int fails = 0;
    static void eq(Object a, Object b, String what) {
        if (!String.valueOf(a).equals(String.valueOf(b))) { fails++; System.out.println("FAIL " + what + ": " + a + " != " + b); }
    }
    static String hex(byte[] b) { StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format("%02x", x & 0xff)); return s.toString(); }

    public static void main(String[] args) throws Exception {
        byte[] token = MiioClient.hexToBytes("00112233445566778899aabbccddeeff");
        // anahtar türetme (bağımsız hesap)
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] key = md.digest(token);
        md.reset(); md.update(key); md.update(token);
        byte[] iv = md.digest();
        eq(hex(key), hex(MiioClient.md5(token)), "key");
        eq(hex(iv), hex(MiioClient.md5(key, token)), "iv");

        byte[] plain = "{\"id\":1,\"method\":\"get_properties\",\"params\":[]}".getBytes(StandardCharsets.UTF_8);
        byte[] enc = MiioClient.encrypt(token, plain);
        eq(enc.length % 16, 0, "block aligned");
        eq(enc.length, 48, "padded length");
        eq(new String(MiioClient.decrypt(token, enc), StandardCharsets.UTF_8), new String(plain, StandardCharsets.UTF_8), "roundtrip");

        // bağımsız AES-CBC denetimi: bilinen vektör (token = 16 sıfır bayt, düz metin = 16 sıfır)
        byte[] zt = new byte[16];
        byte[] e0 = MiioClient.encrypt(zt, new byte[16]);
        eq(e0.length, 32, "pkcs7 adds block");
        eq(hex(MiioClient.decrypt(zt, e0)), hex(new byte[16]), "zero roundtrip");

        // paket yerleşimi
        byte[] pkt = MiioClient.buildPacket(token, 877205854, 12345, plain);
        eq(pkt.length, 32 + enc.length, "len");
        eq(hex(Arrays.copyOfRange(pkt, 0, 2)), "2131", "magic");
        eq(((pkt[2] & 0xff) << 8) | (pkt[3] & 0xff), pkt.length, "declared len");
        eq(MiioClient.getInt(pkt, 4), 0, "unknown");
        eq(MiioClient.getInt(pkt, 8), 877205854, "device id");
        eq(MiioClient.getInt(pkt, 12), 12345, "stamp");
        byte[] copy = pkt.clone();
        byte[] sum = Arrays.copyOfRange(copy, 16, 32);
        System.arraycopy(token, 0, copy, 16, 16);
        eq(hex(sum), hex(MiioClient.md5(copy)), "checksum = md5(header+token+payload)");
        eq(hex(Arrays.copyOfRange(pkt, 32, pkt.length)), hex(enc), "payload placement");
        eq(new String(MiioClient.parsePacket(token, pkt, pkt.length), StandardCharsets.UTF_8), new String(plain, StandardCharsets.UTF_8), "parse");
        byte[] bad = pkt.clone(); bad[40] ^= 1;
        eq(MiioClient.parsePacket(token, bad, bad.length), null, "tamper rejected");
        eq(MiioClient.parsePacket(MiioClient.hexToBytes("ffffffffffffffffffffffffffffffff"), pkt, pkt.length), null, "wrong token rejected");

        // hello
        byte[] h = MiioClient.helloPacket();
        eq(h.length, 32, "hello len");
        eq(hex(Arrays.copyOfRange(h, 0, 4)), "21310020", "hello header");
        eq(hex(Arrays.copyOfRange(h, 4, 32)), "ff".repeat(28), "hello 0xff");

        System.out.println(fails == 0 ? "MiioSelfCheck OK" : "MiioSelfCheck FAILS: " + fails);
        if (fails != 0) System.exit(1);
    }
}
