package app.taulu.tv.homepod;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Minimal protobuf wire-format reader/writer (no dependencies). */
final class Proto {
    static final int WT_VARINT = 0;
    static final int WT_FIXED64 = 1;
    static final int WT_LEN = 2;
    static final int WT_FIXED32 = 5;

    private Proto() {}

    /** Serializer. */
    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private void rawVarint(long v) {
            while ((v & ~0x7FL) != 0) {
                out.write((int) ((v & 0x7F) | 0x80));
                v >>>= 7;
            }
            out.write((int) v);
        }

        private void tag(int field, int wireType) {
            rawVarint(((long) field << 3) | wireType);
        }

        Writer varint(int field, long v) {
            tag(field, WT_VARINT);
            rawVarint(v);
            return this;
        }

        /** int32/enum: negative values are sign-extended to 64 bits as protobuf does. */
        Writer int32(int field, int v) {
            return varint(field, (long) v);
        }

        Writer int64(int field, long v) {
            return varint(field, v);
        }

        Writer enumField(int field, int v) {
            return int32(field, v);
        }

        Writer bool(int field, boolean v) {
            return varint(field, v ? 1 : 0);
        }

        Writer string(int field, String s) {
            return bytes(field, s.getBytes(StandardCharsets.UTF_8));
        }

        Writer bytes(int field, byte[] b) {
            tag(field, WT_LEN);
            rawVarint(b.length);
            out.write(b, 0, b.length);
            return this;
        }

        Writer message(int field, byte[] encodedMessage) {
            return bytes(field, encodedMessage);
        }

        Writer message(int field, Writer w) {
            return bytes(field, w.toByteArray());
        }

        Writer doubleField(int field, double v) {
            tag(field, WT_FIXED64);
            long bits = Double.doubleToRawLongBits(v);
            for (int i = 0; i < 8; i++) out.write((int) ((bits >>> (8 * i)) & 0xFF));
            return this;
        }

        Writer floatField(int field, float v) {
            tag(field, WT_FIXED32);
            int bits = Float.floatToRawIntBits(v);
            for (int i = 0; i < 4; i++) out.write((bits >>> (8 * i)) & 0xFF);
            return this;
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    /**
     * Field iterator over a byte range. Usage: while (r.next()) { switch (r.field()) ... }
     * Every value accessor consumes the field; unread fields are skipped automatically on next().
     */
    static final class Reader {
        private final byte[] buf;
        private int pos;
        private final int end;
        private int field;
        private int wireType;
        private boolean consumed = true;

        Reader(byte[] buf) {
            this(buf, 0, buf.length);
        }

        Reader(byte[] buf, int off, int len) {
            if (buf == null || off < 0 || len < 0 || off > buf.length - len) {
                throw new IllegalArgumentException("bad range");
            }
            this.buf = buf;
            this.pos = off;
            this.end = off + len;
        }

        /** Advances to the next field; returns false at end of data. */
        boolean next() throws IOException {
            if (!consumed) skip();
            if (pos >= end) return false;
            long tag = readRawVarint();
            long f = tag >>> 3;
            if (f <= 0 || f > 0x1FFFFFFFL) throw new IOException("bad field number");
            field = (int) f;
            wireType = (int) (tag & 7);
            if (wireType != WT_VARINT && wireType != WT_FIXED64 && wireType != WT_LEN
                    && wireType != WT_FIXED32) {
                throw new IOException("unsupported wire type " + wireType);
            }
            consumed = false;
            return true;
        }

        int field() { return field; }

        int wireType() { return wireType; }

        private long readRawVarint() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 70; shift += 7) {
                if (pos >= end) throw new IOException("truncated varint");
                int b = buf[pos++];
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
            }
            throw new IOException("varint too long");
        }

        private void expect(int wt) throws IOException {
            if (wireType != wt) throw new IOException("wire type mismatch for field " + field);
            consumed = true;
        }

        long varint() throws IOException {
            expect(WT_VARINT);
            return readRawVarint();
        }

        int int32() throws IOException { return (int) varint(); }

        boolean bool() throws IOException { return varint() != 0; }

        long fixed64() throws IOException {
            expect(WT_FIXED64);
            if (end - pos < 8) throw new IOException("truncated fixed64");
            long v = 0;
            for (int i = 0; i < 8; i++) v |= (long) (buf[pos++] & 0xFF) << (8 * i);
            return v;
        }

        int fixed32() throws IOException {
            expect(WT_FIXED32);
            if (end - pos < 4) throw new IOException("truncated fixed32");
            int v = 0;
            for (int i = 0; i < 4; i++) v |= (buf[pos++] & 0xFF) << (8 * i);
            return v;
        }

        double doubleValue() throws IOException { return Double.longBitsToDouble(fixed64()); }

        float floatValue() throws IOException { return Float.intBitsToFloat(fixed32()); }

        private int readLen() throws IOException {
            expect(WT_LEN);
            long len = readRawVarint();
            if (len < 0 || len > end - pos) throw new IOException("bad length");
            return (int) len;
        }

        byte[] bytes() throws IOException {
            int len = readLen();
            byte[] r = new byte[len];
            System.arraycopy(buf, pos, r, 0, len);
            pos += len;
            return r;
        }

        String string() throws IOException {
            int len = readLen();
            String s = new String(buf, pos, len, StandardCharsets.UTF_8);
            pos += len;
            return s;
        }

        /** Returns a sub-reader over an embedded message (no copy). */
        Reader message() throws IOException {
            int len = readLen();
            Reader r = new Reader(buf, pos, len);
            pos += len;
            return r;
        }

        /** Skips the current field's value. */
        void skip() throws IOException {
            if (consumed) return;
            consumed = true;
            switch (wireType) {
                case WT_VARINT: readRawVarint(); break;
                case WT_FIXED64:
                    if (end - pos < 8) throw new IOException("truncated fixed64");
                    pos += 8; break;
                case WT_FIXED32:
                    if (end - pos < 4) throw new IOException("truncated fixed32");
                    pos += 4; break;
                case WT_LEN: {
                    long len = readRawVarint();
                    if (len < 0 || len > end - pos) throw new IOException("bad length");
                    pos += (int) len; break;
                }
                default: throw new IOException("unsupported wire type");
            }
        }
    }
}
