package app.taulu.tv.homepod;

import java.security.GeneralSecurityException;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** ChaCha20-Poly1305 with 4-zero-bytes + 8-byte LE counter nonces (pyatv Chacha20Cipher). */
final class ChaChaCipher {
    private final byte[] outKey;
    private final byte[] inKey;
    private long outCounter;
    private long inCounter;

    ChaChaCipher(byte[] outKey, byte[] inKey) {
        this.outKey = outKey.clone();
        this.inKey = inKey.clone();
    }

    private static byte[] counterNonce(long c) {
        byte[] n = new byte[12];
        for (int i = 0; i < 8; i++) n[4 + i] = (byte) (c >>> (8 * i));
        return n;
    }

    byte[] encrypt(byte[] plain, byte[] aad) {
        byte[] nonce = counterNonce(outCounter++);
        try {
            return run(Cipher.ENCRYPT_MODE, outKey, nonce, plain, aad);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    byte[] decrypt(byte[] cipherAndTag, byte[] aad) throws GeneralSecurityException {
        byte[] nonce = counterNonce(inCounter++);
        return run(Cipher.DECRYPT_MODE, inKey, nonce, cipherAndTag, aad);
    }

    static byte[] encryptWithNonce(byte[] key, byte[] nonce, byte[] plain, byte[] aad) {
        try {
            return run(Cipher.ENCRYPT_MODE, key, padNonce(nonce), plain, aad);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] decryptWithNonce(byte[] key, byte[] nonce, byte[] ct, byte[] aad)
            throws GeneralSecurityException {
        return run(Cipher.DECRYPT_MODE, key, padNonce(nonce), ct, aad);
    }

    private static byte[] padNonce(byte[] nonce) {
        if (nonce.length >= 12) return nonce;
        byte[] n = new byte[12];
        System.arraycopy(nonce, 0, n, 12 - nonce.length, nonce.length);
        return n;
    }

    private static Cipher newCipher() throws GeneralSecurityException {
        try {
            return Cipher.getInstance("ChaCha20/Poly1305/NoPadding");
        } catch (GeneralSecurityException e) {
            return Cipher.getInstance("ChaCha20-Poly1305");
        }
    }

    private static byte[] run(int mode, byte[] key, byte[] nonce, byte[] data, byte[] aad)
            throws GeneralSecurityException {
        Cipher c = newCipher();
        c.init(mode, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce));
        if (aad != null && aad.length > 0) c.updateAAD(aad);
        return c.doFinal(data);
    }
}
