package app.taulu.tv.homepod;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal binary property list (bplist00) encoder/decoder. Pure Java. */
public final class BPlist {

    private BPlist() {}

    private static final int MAX_DEPTH = 256;

    // ------------------------------------------------------------------ encode

    private static final class Node {
        final int kind; // 0 leaf, 1 array, 2 dict
        final Object value; // leaf value
        final int[] refs; // children refs (array: elements; dict: keys then values)

        Node(int kind, Object value, int[] refs) {
            this.kind = kind;
            this.value = value;
            this.refs = refs;
        }
    }

    public static byte[] encode(Object root) {
        List<Node> nodes = new ArrayList<Node>();
        flatten(root, nodes, 0);
        int n = nodes.size();
        int refSize = n <= 0xFF ? 1 : (n <= 0xFFFF ? 2 : 4);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] magic = "bplist00".getBytes(StandardCharsets.US_ASCII);
        out.write(magic, 0, magic.length);
        long[] offsets = new long[n];
        for (int i = 0; i < n; i++) {
            offsets[i] = out.size();
            writeNode(out, nodes.get(i), refSize);
        }
        long tableOffset = out.size();
        int offSize = tableOffset <= 0xFFL ? 1 : (tableOffset <= 0xFFFFL ? 2 : (tableOffset <= 0xFFFFFFFFL ? 4 : 8));
        for (int i = 0; i < n; i++) writeUInt(out, offsets[i], offSize);
        for (int i = 0; i < 6; i++) out.write(0);
        out.write(offSize);
        out.write(refSize);
        writeUInt(out, n, 8);
        writeUInt(out, 0, 8);
        writeUInt(out, tableOffset, 8);
        return out.toByteArray();
    }

    private static int flatten(Object o, List<Node> nodes, int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("nesting too deep");
        if (o == null) throw new IllegalArgumentException("null not supported");
        int idx = nodes.size();
        nodes.add(null);
        if (o instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) o;
            int c = m.size();
            int[] refs = new int[c * 2];
            int i = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!(e.getKey() instanceof String)) {
                    throw new IllegalArgumentException("dict keys must be String");
                }
                refs[i] = flatten(e.getKey(), nodes, depth + 1);
                i++;
            }
            i = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                refs[c + i] = flatten(e.getValue(), nodes, depth + 1);
                i++;
            }
            nodes.set(idx, new Node(2, null, refs));
        } else if (o instanceof List) {
            List<?> l = (List<?>) o;
            int[] refs = new int[l.size()];
            for (int i = 0; i < refs.length; i++) refs[i] = flatten(l.get(i), nodes, depth + 1);
            nodes.set(idx, new Node(1, null, refs));
        } else if (o instanceof String || o instanceof Integer || o instanceof Long
                || o instanceof Boolean || o instanceof byte[] || o instanceof Double
                || o instanceof Float) {
            nodes.set(idx, new Node(0, o, null));
        } else if (o instanceof BigInteger) {
            BigInteger b = (BigInteger) o;
            if (b.bitLength() < 64) {
                nodes.set(idx, new Node(0, Long.valueOf(b.longValue()), null));
            } else if (b.signum() > 0 && b.bitLength() <= 64) {
                nodes.set(idx, new Node(0, b, null));
            } else {
                throw new IllegalArgumentException("BigInteger out of range");
            }
        } else {
            throw new IllegalArgumentException("unsupported type: " + o.getClass().getName());
        }
        return idx;
    }

    private static void writeNode(ByteArrayOutputStream out, Node nd, int refSize) {
        if (nd.kind == 1) {
            writeMarker(out, 0xA0, nd.refs.length);
            for (int r : nd.refs) writeUInt(out, r, refSize);
        } else if (nd.kind == 2) {
            writeMarker(out, 0xD0, nd.refs.length / 2);
            for (int r : nd.refs) writeUInt(out, r, refSize);
        } else {
            writeLeaf(out, nd.value);
        }
    }

    private static void writeLeaf(ByteArrayOutputStream out, Object o) {
        if (o instanceof Boolean) {
            out.write(((Boolean) o) ? 0x09 : 0x08);
        } else if (o instanceof Integer || o instanceof Long) {
            long v = ((Number) o).longValue();
            if (v < 0) {
                out.write(0x13);
                writeUInt(out, v, 8);
            } else if (v <= 0xFFL) {
                out.write(0x10);
                writeUInt(out, v, 1);
            } else if (v <= 0xFFFFL) {
                out.write(0x11);
                writeUInt(out, v, 2);
            } else if (v <= 0xFFFFFFFFL) {
                out.write(0x12);
                writeUInt(out, v, 4);
            } else {
                out.write(0x13);
                writeUInt(out, v, 8);
            }
        } else if (o instanceof BigInteger) {
            out.write(0x14);
            writeUInt(out, 0, 8);
            writeUInt(out, ((BigInteger) o).longValue(), 8);
        } else if (o instanceof Double || o instanceof Float) {
            out.write(0x23);
            writeUInt(out, Double.doubleToLongBits(((Number) o).doubleValue()), 8);
        } else if (o instanceof byte[]) {
            byte[] b = (byte[]) o;
            writeMarker(out, 0x40, b.length);
            out.write(b, 0, b.length);
        } else {
            String s = (String) o;
            boolean ascii = true;
            for (int i = 0; i < s.length(); i++) {
                if (s.charAt(i) >= 0x80) {
                    ascii = false;
                    break;
                }
            }
            if (ascii) {
                writeMarker(out, 0x50, s.length());
                byte[] b = s.getBytes(StandardCharsets.US_ASCII);
                out.write(b, 0, b.length);
            } else {
                writeMarker(out, 0x60, s.length());
                byte[] b = s.getBytes(StandardCharsets.UTF_16BE);
                out.write(b, 0, b.length);
            }
        }
    }

    private static void writeMarker(ByteArrayOutputStream out, int base, int count) {
        if (count < 15) {
            out.write(base | count);
        } else {
            out.write(base | 0x0F);
            if (count <= 0xFF) {
                out.write(0x10);
                writeUInt(out, count, 1);
            } else if (count <= 0xFFFF) {
                out.write(0x11);
                writeUInt(out, count, 2);
            } else {
                out.write(0x12);
                writeUInt(out, count, 4);
            }
        }
    }

    private static void writeUInt(ByteArrayOutputStream out, long v, int size) {
        for (int i = size - 1; i >= 0; i--) out.write((int) (v >>> (8 * i)) & 0xFF);
    }

    // ------------------------------------------------------------------ decode

    public static Object decode(byte[] data) throws IOException {
        if (data == null) throw new IOException("null data");
        return decode(data, 0, data.length);
    }

    public static Object decode(byte[] data, int off, int len) throws IOException {
        if (data == null || off < 0 || len < 0 || off > data.length - len) {
            throw new IOException("bad range");
        }
        return new Reader(data, off, len).run();
    }

    private static final class Reader {
        final byte[] d;
        final int base; // start of plist
        final int len;
        int offSize;
        int refSize;
        long numObjects;
        long tableOffset;

        Reader(byte[] d, int base, int len) {
            this.d = d;
            this.base = base;
            this.len = len;
        }

        Object run() throws IOException {
            if (len < 8 + 32) throw new IOException("bplist too short");
            if (d[base] != 'b' || d[base + 1] != 'p' || d[base + 2] != 'l' || d[base + 3] != 'i'
                    || d[base + 4] != 's' || d[base + 5] != 't' || d[base + 6] != '0') {
                throw new IOException("bad bplist magic");
            }
            int t = len - 32;
            offSize = d[base + t + 6] & 0xFF;
            refSize = d[base + t + 7] & 0xFF;
            numObjects = u(t + 8, 8);
            long top = u(t + 16, 8);
            tableOffset = u(t + 24, 8);
            if (offSize < 1 || offSize > 8 || refSize < 1 || refSize > 8) {
                throw new IOException("bad trailer sizes");
            }
            if (numObjects < 1 || numObjects < 0) throw new IOException("bad object count");
            if (top < 0 || top >= numObjects) throw new IOException("bad top object");
            if (tableOffset < 8 || tableOffset > t) throw new IOException("bad offset table");
            if (numObjects > (t - tableOffset) / offSize) throw new IOException("offset table overflow");
            return readObject(top, 0);
        }

        /** Unsigned big-endian read at plist-relative position; size 1..8, bounds-checked. */
        long u(long pos, int size) throws IOException {
            if (pos < 0 || size < 0 || pos > len - size) throw new IOException("read out of bounds");
            long v = 0;
            int p = base + (int) pos;
            for (int i = 0; i < size; i++) v = (v << 8) | (d[p + i] & 0xFF);
            return v;
        }

        Object readObject(long ref, int depth) throws IOException {
            if (depth > MAX_DEPTH) throw new IOException("nesting too deep");
            if (ref < 0 || ref >= numObjects) throw new IOException("bad object ref");
            long pos = u(tableOffset + ref * offSize, offSize);
            if (pos < 8 || pos >= tableOffset) throw new IOException("bad object offset");
            int marker = (int) u(pos, 1);
            int hi = marker >> 4;
            int lo = marker & 0x0F;
            long p = pos + 1;
            switch (hi) {
                case 0x0:
                    switch (lo) {
                        case 0x0: return null;
                        case 0x8: return Boolean.FALSE;
                        case 0x9: return Boolean.TRUE;
                        case 0xF: return null;
                        default: throw new IOException("bad simple marker " + marker);
                    }
                case 0x1: {
                    int size = 1 << lo;
                    if (lo > 4) throw new IOException("bad int size");
                    if (size <= 8) {
                        long v = u(p, size);
                        if (size == 8) return Long.valueOf(v);
                        return Long.valueOf(v);
                    }
                    long hiPart = u(p, 8);
                    long loPart = u(p + 8, 8);
                    if (hiPart == 0 && loPart >= 0) return Long.valueOf(loPart);
                    if (hiPart == -1L && loPart < 0) return Long.valueOf(loPart);
                    byte[] b = new byte[16];
                    for (int i = 0; i < 16; i++) b[i] = (byte) u(p + i, 1);
                    BigInteger bi = new BigInteger(b);
                    if (bi.bitLength() < 64) return Long.valueOf(bi.longValue());
                    return bi;
                }
                case 0x2: {
                    int size = 1 << lo;
                    if (size == 4) return Double.valueOf(Float.intBitsToFloat((int) u(p, 4)));
                    if (size == 8) return Double.valueOf(Double.longBitsToDouble(u(p, 8)));
                    throw new IOException("bad real size");
                }
                case 0x3:
                    if (lo != 3) throw new IOException("bad date marker");
                    return Double.valueOf(Double.longBitsToDouble(u(p, 8)));
                case 0x4: {
                    long[] c = count(lo, p);
                    long n = c[0];
                    p = c[1];
                    if (n > len - p) throw new IOException("data out of bounds");
                    byte[] b = new byte[(int) n];
                    System.arraycopy(d, base + (int) p, b, 0, (int) n);
                    return b;
                }
                case 0x5: {
                    long[] c = count(lo, p);
                    long n = c[0];
                    p = c[1];
                    if (n > len - p) throw new IOException("string out of bounds");
                    return new String(d, base + (int) p, (int) n, StandardCharsets.US_ASCII);
                }
                case 0x6: {
                    long[] c = count(lo, p);
                    long n = c[0];
                    p = c[1];
                    if (n > (len - p) / 2) throw new IOException("string out of bounds");
                    return new String(d, base + (int) p, (int) n * 2, StandardCharsets.UTF_16BE);
                }
                case 0x8: {
                    int size = lo + 1;
                    if (size > 8) throw new IOException("bad uid size");
                    return Long.valueOf(u(p, size));
                }
                case 0xA:
                case 0xC: {
                    long[] c = count(lo, p);
                    long n = c[0];
                    p = c[1];
                    if (n > (len - p) / refSize) throw new IOException("array out of bounds");
                    List<Object> list = new ArrayList<Object>((int) n);
                    for (long i = 0; i < n; i++) {
                        list.add(readObject(u(p + i * refSize, refSize), depth + 1));
                    }
                    return list;
                }
                case 0xD: {
                    long[] c = count(lo, p);
                    long n = c[0];
                    p = c[1];
                    if (n > (len - p) / refSize / 2) throw new IOException("dict out of bounds");
                    Map<String, Object> map = new LinkedHashMap<String, Object>();
                    for (long i = 0; i < n; i++) {
                        Object k = readObject(u(p + i * refSize, refSize), depth + 1);
                        if (!(k instanceof String)) throw new IOException("non-string dict key");
                        Object v = readObject(u(p + (n + i) * refSize, refSize), depth + 1);
                        map.put((String) k, v);
                    }
                    return map;
                }
                default:
                    throw new IOException("unsupported marker " + marker);
            }
        }

        /** Returns {count, positionAfterCount}. */
        long[] count(int lo, long p) throws IOException {
            if (lo != 0x0F) return new long[] {lo, p};
            int m = (int) u(p, 1);
            if ((m >> 4) != 1) throw new IOException("bad length marker");
            int size = 1 << (m & 0x0F);
            if (size > 8) throw new IOException("bad length size");
            long n = u(p + 1, size);
            if (n < 0 || n > Integer.MAX_VALUE) throw new IOException("length too large");
            return new long[] {n, p + 1 + size};
        }
    }
}
