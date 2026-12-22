package app.taulu.tv.homepod;

import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/** HAP TLV8 encoder/decoder (values &gt; 255 bytes are fragmented). */
final class Tlv8 {
    static final int METHOD = 0x00;
    static final int IDENTIFIER = 0x01;
    static final int SALT = 0x02;
    static final int PUBLIC_KEY = 0x03;
    static final int PROOF = 0x04;
    static final int ENCRYPTED_DATA = 0x05;
    static final int SEQ_NO = 0x06;
    static final int ERROR = 0x07;
    static final int BACK_OFF = 0x08;
    static final int CERTIFICATE = 0x09;
    static final int SIGNATURE = 0x0A;
    static final int PERMISSIONS = 0x0B;
    static final int NAME = 0x11;
    static final int FLAGS = 0x13;
    /** Value of Flags.TransientPairing in pyatv (single byte). */
    static final int TRANSIENT_FLAG = 0x10;

    private Tlv8() {}

    static byte[] write(LinkedHashMap<Integer, byte[]> items) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<Integer, byte[]> e : items.entrySet()) {
            byte[] v = e.getValue();
            int tag = e.getKey() & 0xFF;
            int pos = 0;
            while (pos < v.length) {
                int size = Math.min(v.length - pos, 255);
                out.write(tag);
                out.write(size);
                out.write(v, pos, size);
                pos += size;
            }
        }
        return out.toByteArray();
    }

    static Map<Integer, byte[]> read(byte[] data) {
        LinkedHashMap<Integer, byte[]> result = new LinkedHashMap<>();
        int pos = 0;
        while (pos + 1 < data.length) {
            int tag = data[pos] & 0xFF;
            int len = data[pos + 1] & 0xFF;
            int start = pos + 2;
            int end = Math.min(start + len, data.length);
            byte[] val = new byte[end - start];
            System.arraycopy(data, start, val, 0, val.length);
            byte[] prev = result.get(tag);
            if (prev == null) {
                result.put(tag, val);
            } else {
                byte[] merged = new byte[prev.length + val.length];
                System.arraycopy(prev, 0, merged, 0, prev.length);
                System.arraycopy(val, 0, merged, prev.length, val.length);
                result.put(tag, merged);
            }
            pos = start + len;
        }
        return result;
    }
}
