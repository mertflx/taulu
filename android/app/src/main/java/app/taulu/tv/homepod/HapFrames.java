package app.taulu.tv.homepod;

import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/** HAP session framing (pyatv HAPSession): 2-byte LE length || ChaCha20-Poly1305 frame. */
final class HapFrames {
    private static final int FRAME_LENGTH = 1024;
    private static final int TAG_LENGTH = 16;

    private final ChaChaCipher cipher;
    private byte[] pending = new byte[0];

    HapFrames(byte[] outKey, byte[] inKey) {
        this.cipher = new ChaChaCipher(outKey, inKey);
    }

    byte[] encrypt(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int pos = 0;
        while (pos < data.length) {
            int n = Math.min(FRAME_LENGTH, data.length - pos);
            byte[] len = new byte[] {(byte) n, (byte) (n >> 8)};
            byte[] frame = cipher.encrypt(Arrays.copyOfRange(data, pos, pos + n), len);
            out.write(len, 0, 2);
            out.write(frame, 0, frame.length);
            pos += n;
        }
        return out.toByteArray();
    }

    byte[] decrypt(byte[] data, int off, int len) throws GeneralSecurityException {
        byte[] merged = new byte[pending.length + len];
        System.arraycopy(pending, 0, merged, 0, pending.length);
        System.arraycopy(data, off, merged, pending.length, len);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int pos = 0;
        while (merged.length - pos >= 2) {
            int plainLen = (merged[pos] & 0xFF) | ((merged[pos + 1] & 0xFF) << 8);
            int blockLen = plainLen + TAG_LENGTH;
            if (merged.length - pos < 2 + blockLen) break;
            byte[] aad = new byte[] {merged[pos], merged[pos + 1]};
            byte[] block = Arrays.copyOfRange(merged, pos + 2, pos + 2 + blockLen);
            byte[] plain = cipher.decrypt(block, aad);
            out.write(plain, 0, plain.length);
            pos += 2 + blockLen;
        }
        pending = Arrays.copyOfRange(merged, pos, merged.length);
        return out.toByteArray();
    }
}
