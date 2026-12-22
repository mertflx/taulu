package app.taulu.tv.homepod;

import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** HKDF (RFC 5869) with HMAC-SHA512. */
final class Hkdf {
    private Hkdf() {}

    static byte[] sha512(byte[] ikm, String salt, String info, int length) {
        try {
            byte[] saltB = salt.getBytes(StandardCharsets.UTF_8);
            byte[] infoB = info.getBytes(StandardCharsets.UTF_8);
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(saltB.length == 0 ? new byte[64] : saltB, "HmacSHA512"));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA512"));
            byte[] okm = new byte[length];
            byte[] t = new byte[0];
            int done = 0;
            for (int i = 1; done < length; i++) {
                mac.update(t);
                mac.update(infoB);
                mac.update((byte) i);
                t = mac.doFinal();
                int n = Math.min(t.length, length - done);
                System.arraycopy(t, 0, okm, done, n);
                done += n;
            }
            return okm;
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
