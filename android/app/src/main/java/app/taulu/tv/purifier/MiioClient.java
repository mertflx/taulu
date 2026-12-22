package app.taulu.tv.purifier;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * miIO (UDP 54321) istemcisi. Saf Java (Android bağımlılığı yok) — test edilebilir.
 * Paket: magic 0x2131 | uzunluk(2) | 0(4) | cihaz id(4) | stamp(4) | MD5 sağlama(16) | AES-128-CBC yük.
 * key = MD5(token), iv = MD5(key + token); sağlama = MD5(başlık[checksum yerine token] + şifreli yük).
 * Iş parçacığı: çağrılar senkronize; yalnızca tek io iş parçacığından kullanın.
 */
public final class MiioClient {
    public static final int PORT = 54321;
    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");

    private final String ip;
    private final byte[] token;
    private int deviceId;
    private int stampBase;
    private long stampAtMs;
    private boolean haveHello;
    private int nextId = 1;

    public MiioClient(String ip, byte[] token) {
        if (token.length != 16) throw new IllegalArgumentException("token must be 16 bytes");
        this.ip = ip;
        this.token = token.clone();
    }

    public static byte[] hexToBytes(String hex) {
        int n = hex.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    // ---- Paket yardımcıları (statik, test edilir)

    public static byte[] md5(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            for (byte[] p : parts) md.update(p);
            return md.digest();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static byte[] crypt(byte[] token, byte[] data, boolean encrypt) {
        try {
            byte[] key = md5(token);
            byte[] iv = md5(key, token);
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            return c.doFinal(data);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    public static byte[] encrypt(byte[] token, byte[] plain) { return crypt(token, plain, true); }
    public static byte[] decrypt(byte[] token, byte[] enc) { return crypt(token, enc, false); }

    public static byte[] helloPacket() {
        byte[] p = new byte[32];
        Arrays.fill(p, (byte) 0xFF);
        p[0] = 0x21; p[1] = 0x31; p[2] = 0; p[3] = 0x20;
        return p;
    }

    public static byte[] buildPacket(byte[] token, int deviceId, int stamp, byte[] plainPayload) {
        byte[] enc = encrypt(token, plainPayload);
        int len = 32 + enc.length;
        byte[] pkt = new byte[len];
        pkt[0] = 0x21; pkt[1] = 0x31;
        pkt[2] = (byte) (len >> 8); pkt[3] = (byte) len;
        putInt(pkt, 8, deviceId);
        putInt(pkt, 12, stamp);
        System.arraycopy(token, 0, pkt, 16, 16);
        System.arraycopy(enc, 0, pkt, 32, enc.length);
        byte[] sum = md5(pkt);
        System.arraycopy(sum, 0, pkt, 16, 16);
        return pkt;
    }

    /** Sağlamayı doğrular ve şifresi çözülmüş yükü döndürür; geçersizse null. */
    public static byte[] parsePacket(byte[] token, byte[] pkt, int len) {
        if (len < 32 || pkt[0] != 0x21 || pkt[1] != 0x31) return null;
        int declared = ((pkt[2] & 0xff) << 8) | (pkt[3] & 0xff);
        if (declared != len) return null;
        if (len == 32) return new byte[0];
        byte[] copy = Arrays.copyOf(pkt, len);
        byte[] sum = Arrays.copyOfRange(copy, 16, 32);
        System.arraycopy(token, 0, copy, 16, 16);
        if (!Arrays.equals(sum, md5(copy))) return null;
        try {
            return decrypt(token, Arrays.copyOfRange(copy, 32, len));
        } catch (RuntimeException e) { return null; }
    }

    public static int getInt(byte[] b, int o) {
        return ((b[o] & 0xff) << 24) | ((b[o + 1] & 0xff) << 16) | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff);
    }
    static void putInt(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 24); b[o + 1] = (byte) (v >>> 16); b[o + 2] = (byte) (v >>> 8); b[o + 3] = (byte) v;
    }

    // ---- Ağ

    /** Token gerektirmez. {deviceId, stamp} döndürür; cevap yoksa IOException. */
    public static int[] hello(String ip, int timeoutMs) throws IOException {
        try (DatagramSocket s = new DatagramSocket()) {
            s.setSoTimeout(timeoutMs);
            byte[] h = helloPacket();
            s.send(new DatagramPacket(h, h.length, InetAddress.getByName(ip), PORT));
            byte[] buf = new byte[2048];
            DatagramPacket in = new DatagramPacket(buf, buf.length);
            s.receive(in);
            if (in.getLength() < 32 || buf[0] != 0x21 || buf[1] != 0x31) throw new IOException("bad hello reply");
            return new int[] { getInt(buf, 8), getInt(buf, 12) };
        }
    }

    private void doHello() throws IOException {
        int[] h = hello(ip, 2000);
        deviceId = h[0];
        stampBase = h[1];
        stampAtMs = System.currentTimeMillis();
        haveHello = true;
    }

    public synchronized int deviceId() { return deviceId; }

    private int currentStamp() {
        return stampBase + (int) ((System.currentTimeMillis() - stampAtMs) / 1000L) + 1;
    }

    /**
     * Komut gönderir; yanıt JSON metnini döndürür. Zaman aşımı 2 sn; başarısızsa bir kez yeniden el sıkışır.
     * @param paramsJson JSON dizi metni, ör. [{"did":"x","siid":2,"piid":1}]
     */
    public synchronized String call(String method, String paramsJson) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (!haveHello || attempt > 0) doHello();
                return send(method, paramsJson);
            } catch (IOException e) {
                last = e;
                haveHello = false;
            }
        }
        throw last;
    }

    private String send(String method, String paramsJson) throws IOException {
        int id = nextId++;
        if (nextId > 9999) nextId = 1;
        String json = "{\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":" + paramsJson + "}";
        byte[] pkt = buildPacket(token, deviceId, currentStamp(), json.getBytes(StandardCharsets.UTF_8));
        try (DatagramSocket s = new DatagramSocket()) {
            s.setSoTimeout(2000);
            s.send(new DatagramPacket(pkt, pkt.length, InetAddress.getByName(ip), PORT));
            long deadline = System.currentTimeMillis() + 2000;
            byte[] buf = new byte[4096];
            while (true) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new SocketTimeoutException("no reply");
                s.setSoTimeout((int) left);
                DatagramPacket in = new DatagramPacket(buf, buf.length);
                s.receive(in);
                byte[] plain = parsePacket(token, buf, in.getLength());
                if (plain == null) {
                    if (in.getLength() >= 32 && buf[0] == 0x21 && buf[1] == 0x31) throw new IOException("bad checksum (wrong token?)");
                    continue;
                }
                int n = plain.length;
                while (n > 0 && plain[n - 1] == 0) n--; // bazı cihazlar sıfır ekler
                String txt = new String(plain, 0, n, StandardCharsets.UTF_8);
                Matcher m = ID.matcher(txt);
                if (m.find() && Integer.parseInt(m.group(1)) == id) return txt;
            }
        }
    }
}
