package app.taulu.tv.homepod;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * HomePod'a AirPlay 2 üzerinden "uzaktan kontrol" (MRP tüneli) oturumu — pyatv'nin ap2_session.py +
 * channels.py + hap_transient.py portu. Eşleştirme gerektirmez (transient pairing, PIN 3939).
 *
 * Akış: TCP :7000 → /pair-pin-start + /pair-setup (SRP) → kontrol bağlantısı ChaCha20 ile şifrelenir →
 * RTSP SETUP (olay kanalı) → RECORD → SETUP (veri akışı, tip 130) → veri kanalında MRP protobuf'ları.
 * Her 2 sn POST /feedback ile oturum canlı tutulur.
 *
 * Engelleyici soketlerle çalışır; open() çağıran iş parçacığında el sıkışmayı yapar, sonra kendi okuyucu
 * iş parçacıklarını başlatır. Gelen her ProtocolMessage Listener.onMessage ile verilir.
 */
public final class HomePodSession implements Closeable {

    public interface Listener {
        /** Ham, serileştirilmiş MRP ProtocolMessage (okuyucu iş parçacığında çağrılır). */
        void onMessage(byte[] protocolMessage);
        /** Oturum kapandı/koptu (bir kez çağrılır). close() ile kapatıldıysa e == null. */
        void onClosed(Exception e);
    }

    private static final int CONNECT_TIMEOUT_MS = 5000, READ_TIMEOUT_MS = 10000;
    private static final long FEEDBACK_MS = 2000;
    private static final String RTSP_UA = "AirPlay/550.10";
    private static final String BPLIST = "application/x-apple-binary-plist";
    static volatile boolean DEBUG = false;
    private static final int HEADER_LEN = 32; // size(4) type(12) command(4) seqno(8) padding(4)

    private final String host;
    private final int port;
    private final String name;
    private final Listener listener;
    private final SecureRandom rnd = new SecureRandom();

    private Socket ctrl, events, data;
    private InputStream ctrlIn;
    private OutputStream ctrlOut;
    private HapFrames ctrlCrypto;          // null = düz metin (eşleşme öncesi)
    private final ByteArrayOutputStream ctrlBuf = new ByteArrayOutputStream();
    private final Object ctrlLock = new Object();

    private HapFrames eventCrypto, dataCrypto;
    private final Object dataWriteLock = new Object();
    private long sendSeqno;

    private int cseq = 0;
    private final long sessionId;
    private final String dacpId;
    private final long activeRemote;
    private String localIp = "0.0.0.0";

    private volatile boolean closed;
    private volatile boolean notified;
    private final List<Thread> threads = new ArrayList<>();

    public HomePodSession(String host, int port, String name, Listener listener) {
        this.host = host;
        this.port = port;
        this.name = name;
        this.listener = listener;
        this.sessionId = rnd.nextInt() & 0xffffffffL;
        this.dacpId = Long.toHexString(rnd.nextLong()).toUpperCase(Locale.ROOT);
        this.activeRemote = rnd.nextInt() & 0xffffffffL;
        this.sendSeqno = 0x100000000L + (rnd.nextLong() & 0xffffffffL);
    }

    // ------------------------------------------------------------------ Açılış

    /** Tüm el sıkışmayı yapar; başarısızsa her şeyi kapatıp IOException atar. */
    public void open() throws IOException {
        try {
            ctrl = connect(host, port);
            ctrlIn = ctrl.getInputStream();
            ctrlOut = ctrl.getOutputStream();
            localIp = ctrl.getLocalAddress().getHostAddress();

            byte[] shared = pairTransient();
            ctrlCrypto = new HapFrames(
                    Hkdf.sha512(shared, "Control-Salt", "Control-Write-Encryption-Key", 32),
                    Hkdf.sha512(shared, "Control-Salt", "Control-Read-Encryption-Key", 32));

            setupEventChannel(shared);
            Resp rec = rtsp("RECORD", null, null, null);
            if (rec.code != 200) throw new IOException("RECORD " + rec.code);
            setupDataChannel(shared);

            startThread("taulu-hp-feedback", this::feedbackLoop);

            // MRP: ilk mesaj DEVICE_INFO olmalı; sonra bağlantı durumu + güncelleme aboneliği
            // pyatv gibi: her istekten sonra HomePod'un cevabını bekle (art arda gönderilince ilk durum dökümü gelmiyor)
            sendAndWait(Mrp.deviceInfo(name, uuid()), Mrp.DEVICE_INFO_MESSAGE);
            sendProtobuf(Mrp.setConnectionState());
            sendAndWait(Mrp.clientUpdatesConfig(), -1);
            sendAndWait(Mrp.getKeyboardSession(), -1);
        } catch (IOException e) {
            closeQuietly();
            throw e;
        } catch (GeneralSecurityException | RuntimeException e) {
            closeQuietly();
            throw new IOException("HomePod el sıkışması başarısız: " + e, e);
        }
    }

    private static Socket connect(String h, int p) throws IOException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.setKeepAlive(true);
        s.connect(new InetSocketAddress(h, p), CONNECT_TIMEOUT_MS);
        s.setSoTimeout(READ_TIMEOUT_MS);
        return s;
    }

    /** HAP transient pairing (M1–M4). Paylaşılan SRP oturum anahtarını (K) döner. */
    private byte[] pairTransient() throws IOException, GeneralSecurityException {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", "AirPlay/320.20");
        h.put("Connection", "keep-alive");
        h.put("X-Apple-HKP", "4");
        h.put("Content-Type", "application/octet-stream");

        Resp r = http("POST", "/pair-pin-start", "HTTP/1.1", h, null);
        if (r.code != 200) throw new IOException("pair-pin-start " + r.code);

        LinkedHashMap<Integer, byte[]> m1 = new LinkedHashMap<>();
        m1.put(Tlv8.METHOD, new byte[]{0});
        m1.put(Tlv8.SEQ_NO, new byte[]{1});
        m1.put(Tlv8.FLAGS, new byte[]{(byte) Tlv8.TRANSIENT_FLAG});
        r = http("POST", "/pair-setup", "HTTP/1.1", h, Tlv8.write(m1));
        if (r.code != 200) throw new IOException("pair-setup M1 " + r.code);
        Map<Integer, byte[]> m2 = Tlv8.read(r.body);
        if (m2.containsKey(Tlv8.ERROR)) throw new IOException("pair-setup M2 hata " + (m2.get(Tlv8.ERROR)[0] & 0xff));
        byte[] salt = m2.get(Tlv8.SALT), pk = m2.get(Tlv8.PUBLIC_KEY);
        if (salt == null || pk == null) throw new IOException("pair-setup M2 eksik alan");

        HapSrpClient srp = new HapSrpClient("Pair-Setup", "3939");
        srp.processChallenge(salt, pk);
        LinkedHashMap<Integer, byte[]> m3 = new LinkedHashMap<>();
        m3.put(Tlv8.SEQ_NO, new byte[]{3});
        m3.put(Tlv8.PUBLIC_KEY, srp.publicA());
        m3.put(Tlv8.PROOF, srp.proofM1());
        r = http("POST", "/pair-setup", "HTTP/1.1", h, Tlv8.write(m3));
        if (r.code != 200) throw new IOException("pair-setup M3 " + r.code);
        Map<Integer, byte[]> m4 = Tlv8.read(r.body);
        if (m4.containsKey(Tlv8.ERROR)) throw new IOException("pair-setup M4 hata " + (m4.get(Tlv8.ERROR)[0] & 0xff));
        byte[] proof = m4.get(Tlv8.PROOF);
        if (proof != null && !srp.verifyServerProof(proof)) throw new IOException("HomePod SRP kanıtı tutmadı");
        return srp.sessionKey();
    }

    private void setupEventChannel(byte[] shared) throws IOException, GeneralSecurityException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("isRemoteControlOnly", Boolean.TRUE);
        body.put("osName", "iPhone OS");
        body.put("sourceVersion", "550.10");
        body.put("timingProtocol", "None");
        body.put("model", "iPhone10,6");
        body.put("deviceID", "FF:70:79:61:74:76");
        body.put("osVersion", "14.7.1");
        body.put("osBuildVersion", "18G82");
        body.put("macAddress", "02:70:79:61:74:76");
        body.put("sessionUUID", uuid());
        body.put("name", name);
        Map<?, ?> resp = setup(body);
        int eventPort = intOf(resp.get("eventPort"));
        if (eventPort <= 0) throw new IOException("SETUP: eventPort yok");

        // Bağlantı alıcıdan "başlamış" sayıldığı için okuma/yazma bilgileri ters (pyatv notu)
        eventCrypto = new HapFrames(
                Hkdf.sha512(shared, "Events-Salt", "Events-Read-Encryption-Key", 32),
                Hkdf.sha512(shared, "Events-Salt", "Events-Write-Encryption-Key", 32));
        events = connect(host, eventPort);
        events.setSoTimeout(0);
        startThread("taulu-hp-events", this::eventLoop);
    }

    private void setupDataChannel(byte[] shared) throws IOException, GeneralSecurityException {
        long seed = rnd.nextLong() & Long.MAX_VALUE;
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("controlType", 2);
        stream.put("channelID", uuid());
        stream.put("seed", seed);
        stream.put("clientUUID", uuid());
        stream.put("type", 130);
        stream.put("wantsDedicatedSocket", Boolean.TRUE);
        stream.put("clientTypeUUID", "1910A70F-DBC0-4242-AF95-115DB30604E1");
        List<Object> streams = new ArrayList<>();
        streams.add(stream);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("streams", streams);
        Map<?, ?> resp = setup(body);
        Object ss = resp.get("streams");
        int dataPort = 0;
        if (ss instanceof List && !((List<?>) ss).isEmpty() && ((List<?>) ss).get(0) instanceof Map) {
            dataPort = intOf(((Map<?, ?>) ((List<?>) ss).get(0)).get("dataPort"));
        }
        if (dataPort <= 0) throw new IOException("SETUP: dataPort yok");

        String salt = "DataStream-Salt" + Long.toString(seed);
        dataCrypto = new HapFrames(
                Hkdf.sha512(shared, salt, "DataStream-Output-Encryption-Key", 32),
                Hkdf.sha512(shared, salt, "DataStream-Input-Encryption-Key", 32));
        data = connect(host, dataPort);
        data.setSoTimeout(0); // HomePod sessiz kalabilir; canlılık feedback ile denetlenir
        startThread("taulu-hp-data", this::dataLoop);
    }

    private Map<?, ?> setup(Map<String, Object> body) throws IOException {
        Resp r = rtsp("SETUP", null, BPLIST, BPlist.encode(body));
        if (r.code != 200) throw new IOException("SETUP " + r.code);
        Object o = BPlist.decode(r.body);
        if (!(o instanceof Map)) throw new IOException("SETUP yanıtı sözlük değil");
        return (Map<?, ?>) o;
    }

    // ------------------------------------------------------------------ Kontrol kanalı (HTTP/RTSP)

    private static final class Resp {
        int code;
        final Map<String, String> headers = new LinkedHashMap<>(); // anahtarlar küçük harf
        byte[] body = new byte[0];
    }

    private Resp rtsp(String method, String uri, String contentType, byte[] body) throws IOException {
        Map<String, String> h = new LinkedHashMap<>();
        synchronized (ctrlLock) {
            h.put("CSeq", Integer.toString(cseq++));
            h.put("DACP-ID", dacpId);
            h.put("Active-Remote", Long.toString(activeRemote));
            h.put("Client-Instance", dacpId);
            h.put("User-Agent", RTSP_UA);
            if (contentType != null) h.put("Content-Type", contentType);
            return http(method, uri != null ? uri : "rtsp://" + localIp + "/" + sessionId, "RTSP/1.0", h, body);
        }
    }

    private Resp http(String method, String uri, String protocol, Map<String, String> headers, byte[] body) throws IOException {
        synchronized (ctrlLock) {
            StringBuilder sb = new StringBuilder();
            sb.append(method).append(' ').append(uri).append(' ').append(protocol).append("\r\n");
            boolean hasCt = false;
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase("Content-Type")) hasCt = true;
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            if (body != null && body.length > 0) {
                if (!hasCt) sb.append("Content-Type: application/octet-stream\r\n");
                sb.append("Content-Length: ").append(body.length).append("\r\n");
            }
            sb.append("\r\n");
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] head = sb.toString().getBytes(StandardCharsets.UTF_8);
            o.write(head, 0, head.length);
            if (body != null) o.write(body, 0, body.length);
            byte[] raw = o.toByteArray();
            ctrlOut.write(ctrlCrypto == null ? raw : ctrlCrypto.encrypt(raw));
            ctrlOut.flush();
            return readResponse();
        }
    }

    /** ctrlBuf içinde tam bir yanıt oluşana kadar okur (gerekirse şifre çözerek). */
    private Resp readResponse() throws IOException {
        byte[] tmp = new byte[8192];
        while (true) {
            byte[] buf = ctrlBuf.toByteArray();
            int headEnd = indexOf(buf, new byte[]{'\r', '\n', '\r', '\n'});
            if (headEnd >= 0) {
                String head = new String(buf, 0, headEnd, StandardCharsets.UTF_8);
                String[] lines = head.split("\r\n");
                Resp r = new Resp();
                String[] status = lines[0].split(" ", 3);
                if (status.length < 2) throw new IOException("bozuk yanıt: " + lines[0]);
                try { r.code = Integer.parseInt(status[1].trim()); } catch (NumberFormatException e) { throw new IOException("bozuk durum: " + lines[0]); }
                for (int i = 1; i < lines.length; i++) {
                    int c = lines[i].indexOf(':');
                    if (c > 0) r.headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT), lines[i].substring(c + 1).trim());
                }
                int len = 0;
                String cl = r.headers.get("content-length");
                if (cl != null) {
                    try { len = Integer.parseInt(cl); } catch (NumberFormatException e) { throw new IOException("bozuk Content-Length"); }
                    if (len < 0 || len > 4 * 1024 * 1024) throw new IOException("Content-Length sınır dışı: " + len);
                }
                int start = headEnd + 4;
                if (buf.length - start >= len) {
                    r.body = new byte[len];
                    System.arraycopy(buf, start, r.body, 0, len);
                    ctrlBuf.reset();
                    ctrlBuf.write(buf, start + len, buf.length - start - len);
                    return r;
                }
            }
            int n = ctrlIn.read(tmp);
            if (n < 0) throw new IOException("HomePod kontrol bağlantısı kapandı");
            if (ctrlCrypto == null) ctrlBuf.write(tmp, 0, n);
            else {
                try {
                    byte[] plain = ctrlCrypto.decrypt(tmp, 0, n);
                    ctrlBuf.write(plain, 0, plain.length);
                } catch (GeneralSecurityException e) { throw new IOException("kontrol şifre çözme hatası", e); }
            }
            if (ctrlBuf.size() > 8 * 1024 * 1024) throw new IOException("kontrol yanıtı çok büyük");
        }
    }

    private void feedbackLoop() {
        try {
            while (!closed) {
                Thread.sleep(FEEDBACK_MS);
                if (closed) break;
                Resp r = rtsp("POST", "/feedback", null, null);
                if (r.code != 200) throw new IOException("feedback " + r.code);
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            fail(e);
        }
    }

    // ------------------------------------------------------------------ Olay kanalı

    /** Alıcıdan gelen RTSP isteklerine 200 OK ile cevap verir (içerik kullanılmaz). */
    private void eventLoop() {
        try {
            InputStream in = events.getInputStream();
            OutputStream out = events.getOutputStream();
            ByteArrayOutputStream acc = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            while (!closed) {
                int n = in.read(tmp);
                if (n < 0) throw new IOException("olay kanalı kapandı");
                byte[] plain = eventCrypto.decrypt(tmp, 0, n);
                acc.write(plain, 0, plain.length);
                while (true) {
                    byte[] buf = acc.toByteArray();
                    int headEnd = indexOf(buf, new byte[]{'\r', '\n', '\r', '\n'});
                    if (headEnd < 0) break;
                    String head = new String(buf, 0, headEnd, StandardCharsets.UTF_8);
                    String[] lines = head.split("\r\n");
                    String proto = "RTSP/1.0", seq = null, server = null;
                    int len = 0;
                    String[] rl = lines[0].split(" ");
                    if (rl.length >= 3) proto = rl[2];
                    for (int i = 1; i < lines.length; i++) {
                        int c = lines[i].indexOf(':');
                        if (c <= 0) continue;
                        String k = lines[i].substring(0, c).trim(), v = lines[i].substring(c + 1).trim();
                        if (k.equalsIgnoreCase("CSeq")) seq = v;
                        else if (k.equalsIgnoreCase("Server")) server = v;
                        else if (k.equalsIgnoreCase("Content-Length")) { try { len = Integer.parseInt(v); } catch (NumberFormatException ignored) { } }
                    }
                    if (len < 0 || len > 4 * 1024 * 1024) throw new IOException("olay kanalı: bozuk uzunluk");
                    int total = headEnd + 4 + len;
                    if (buf.length < total) break;
                    acc.reset();
                    acc.write(buf, total, buf.length - total);
                    StringBuilder sb = new StringBuilder(proto).append(" 200 OK\r\nContent-Length: 0\r\nAudio-Latency: 0\r\n");
                    if (server != null) sb.append("Server: ").append(server).append("\r\n");
                    if (seq != null) sb.append("CSeq: ").append(seq).append("\r\n");
                    sb.append("\r\n");
                    synchronized (events) { out.write(eventCrypto.encrypt(sb.toString().getBytes(StandardCharsets.UTF_8))); out.flush(); }
                }
            }
        } catch (Exception e) {
            fail(e);
        }
    }

    // ------------------------------------------------------------------ Veri kanalı (MRP)

    private void dataLoop() {
        try {
            InputStream in = data.getInputStream();
            ByteArrayOutputStream acc = new ByteArrayOutputStream();
            byte[] tmp = new byte[16384];
            while (!closed) {
                int n = in.read(tmp);
                if (n < 0) throw new IOException("veri kanalı kapandı");
                byte[] plain = dataCrypto.decrypt(tmp, 0, n);
                if (DEBUG) System.err.println("data rx enc=" + n + " plain=" + plain.length);
                acc.write(plain, 0, plain.length);
                byte[] buf = acc.toByteArray();
                int pos = 0;
                while (buf.length - pos >= HEADER_LEN) {
                    long size = readU32(buf, pos);
                    if (size < HEADER_LEN || size > 16 * 1024 * 1024) throw new IOException("veri çerçevesi boyutu bozuk: " + size);
                    if (buf.length - pos < size) break;
                    boolean isSync = buf[pos + 4] == 's' && buf[pos + 5] == 'y' && buf[pos + 6] == 'n' && buf[pos + 7] == 'c';
                    long seqno = readU64(buf, pos + 20);
                    if (DEBUG) System.err.println("frame size=" + size + " type=" + new String(buf, pos + 4, 4, StandardCharsets.US_ASCII) + " seq=" + seqno);
                    int payloadLen = (int) size - HEADER_LEN;
                    if (payloadLen > 0) handlePayload(buf, pos + HEADER_LEN, payloadLen);
                    if (isSync) writeFrame(new byte[]{'r', 'p', 'l', 'y'}, new byte[4], seqno, new byte[0]);
                    pos += (int) size;
                }
                acc.reset();
                acc.write(buf, pos, buf.length - pos);
            }
        } catch (Exception e) {
            fail(e);
        }
    }

    private void handlePayload(byte[] buf, int off, int len) {
        Object o;
        try { o = BPlist.decode(buf, off, len); } catch (IOException e) { if (DEBUG) System.err.println("bplist err " + e); return; }
        if (DEBUG) System.err.println("payload " + String.valueOf(o));
        if (!(o instanceof Map)) return;
        Object params = ((Map<?, ?>) o).get("params");
        if (!(params instanceof Map)) return;
        Object d = ((Map<?, ?>) params).get("data");
        if (!(d instanceof byte[])) return;
        byte[] pb = (byte[]) d;
        int p = 0;
        while (p < pb.length) {
            byte[] msg;
            if (pb[p] == 0x08) { // uzunluk öneki olmayan tek mesaj (ConfigureConnection vb.)
                msg = new byte[pb.length - p];
                System.arraycopy(pb, p, msg, 0, msg.length);
                p = pb.length;
            } else {
                long len2 = 0;
                int shift = 0;
                while (true) {
                    if (p >= pb.length || shift > 35) return;
                    int b = pb[p++] & 0xff;
                    len2 |= (long) (b & 0x7f) << shift;
                    if ((b & 0x80) == 0) break;
                    shift += 7;
                }
                if (len2 > pb.length - p) return;
                msg = new byte[(int) len2];
                System.arraycopy(pb, p, msg, 0, msg.length);
                p += msg.length;
            }
            int t = -1;
            try { t = Mrp.typeOf(msg); } catch (IOException ignored) { }
            synchronized (rxSignal) { rxCount++; lastRxType = t; rxSignal.notifyAll(); }
            try { listener.onMessage(msg); } catch (RuntimeException ignored) { }
        }
    }

    private final Object rxSignal = new Object();
    private int rxCount;
    private int lastRxType = -1;

    /** Mesajı gönderir; belirtilen tipte (ya da -1: herhangi) bir mesaj gelene kadar en fazla 3 sn bekler. */
    private void sendAndWait(byte[] msg, int expectType) throws IOException {
        int before;
        synchronized (rxSignal) { before = rxCount; }
        // ProtocolMessage.identifier (alan 2): HomePod yalnızca bu alanı olan isteklere cevap verir (pyatv send_and_receive)
        byte[] id = uuid().getBytes(StandardCharsets.US_ASCII);
        byte[] withId = new byte[msg.length + 2 + id.length];
        System.arraycopy(msg, 0, withId, 0, msg.length);
        withId[msg.length] = 0x12;
        withId[msg.length + 1] = (byte) id.length;
        System.arraycopy(id, 0, withId, msg.length + 2, id.length);
        sendProtobuf(withId);
        long end = System.currentTimeMillis() + 3000;
        synchronized (rxSignal) {
            while (!closed) {
                if (rxCount > before && (expectType < 0 || lastRxType == expectType)) return;
                long w = end - System.currentTimeMillis();
                if (w <= 0) return; // zaman aşımı: yine de devam et
                try { rxSignal.wait(w); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("kesildi"); }
            }
        }
    }

    /** Serileştirilmiş bir ProtocolMessage'ı veri kanalından gönderir. */
    public void sendProtobuf(byte[] protocolMessage) throws IOException {
        ByteArrayOutputStream pb = new ByteArrayOutputStream();
        long v = protocolMessage.length;
        while (true) {
            if ((v & ~0x7fL) == 0) { pb.write((int) v); break; }
            pb.write((int) ((v & 0x7f) | 0x80));
            v >>>= 7;
        }
        pb.write(protocolMessage, 0, protocolMessage.length);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("data", pb.toByteArray());
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("params", params);
        writeFrame(new byte[]{'s', 'y', 'n', 'c'}, new byte[]{'c', 'o', 'm', 'm'}, sendSeqno, BPlist.encode(root));
    }

    private void writeFrame(byte[] type4, byte[] command4, long seqno, byte[] payload) throws IOException {
        int size = HEADER_LEN + payload.length;
        byte[] f = new byte[size];
        f[0] = (byte) (size >>> 24); f[1] = (byte) (size >>> 16); f[2] = (byte) (size >>> 8); f[3] = (byte) size;
        System.arraycopy(type4, 0, f, 4, 4);          // + 8 sıfır bayt (12 baytlık tip alanı)
        System.arraycopy(command4, 0, f, 16, 4);
        for (int i = 0; i < 8; i++) f[20 + i] = (byte) (seqno >>> (56 - 8 * i));
        // 28..31 dolgu = 0
        System.arraycopy(payload, 0, f, HEADER_LEN, payload.length);
        synchronized (dataWriteLock) {
            if (data == null) throw new IOException("veri kanalı yok");
            OutputStream o = data.getOutputStream();
            o.write(dataCrypto.encrypt(f));
            o.flush();
        }
    }

    // ------------------------------------------------------------------ Kapanış / yardımcılar

    private void startThread(String n, Runnable r) {
        Thread t = new Thread(r, n);
        t.setDaemon(true);
        synchronized (threads) { threads.add(t); }
        t.start();
    }

    private void fail(Exception e) {
        if (closed) return;
        closeQuietly();
        notifyClosed(e);
    }

    private void notifyClosed(Exception e) {
        if (notified) return;
        notified = true;
        try { listener.onClosed(e); } catch (RuntimeException ignored) { }
    }

    @Override public void close() {
        boolean was = closed;
        closeQuietly();
        if (!was) notifyClosed(null);
    }

    private void closeQuietly() {
        closed = true;
        for (Socket s : new Socket[]{data, events, ctrl}) {
            if (s != null) try { s.close(); } catch (IOException ignored) { }
        }
        synchronized (threads) {
            for (Thread t : threads) if (t != Thread.currentThread()) t.interrupt();
        }
    }

    public boolean isClosed() { return closed; }

    private static String uuid() { return UUID.randomUUID().toString().toUpperCase(Locale.ROOT); }

    private static int intOf(Object o) { return o instanceof Number ? ((Number) o).intValue() : -1; }

    private static long readU32(byte[] b, int o) {
        return ((b[o] & 0xffL) << 24) | ((b[o + 1] & 0xffL) << 16) | ((b[o + 2] & 0xffL) << 8) | (b[o + 3] & 0xffL);
    }

    private static long readU64(byte[] b, int o) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[o + i] & 0xffL);
        return v;
    }

    private static int indexOf(byte[] h, byte[] n) {
        outer:
        for (int i = 0; i + n.length <= h.length; i++) {
            for (int j = 0; j < n.length; j++) if (h[i + j] != n[j]) continue outer;
            return i;
        }
        return -1;
    }
}
