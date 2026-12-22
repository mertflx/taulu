package app.taulu.tv.airplay;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Json;
import app.taulu.tv.core.Source;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AirPlay alıcılarını mDNS (_airplay._tcp) ile 3 sn'de bir sorgular; HomePod TXT 'flags' içindeki oturum bitine
 * (Settings.airplayActiveMask) bakarak sesin HomePod'a gidip gitmediğini Hub.setAirplay ile bildirir.
 */
public final class AirplayWatcher implements Source {
    private static final String TAG = "Taulu";
    private static final long CYCLE_MS = 3000, STALE_MS = 15000, FORCE_PUBLISH_MS = 60000;

    private static final class Rcv {
        String name, ip, model = "", gid = "";
        long flags;
        long lastSeen;
    }

    private volatile boolean running;
    private Thread thread;
    private volatile MulticastSocket socket;
    private WifiManager.MulticastLock lock;

    private final Map<String, Rcv> known = new LinkedHashMap<>();
    // Debounce / yayın durumu (yalnızca watcher iş parçacığı)
    private boolean committed = false;
    private boolean pendingVal = false;
    private int pendingCount = 0;
    private String lastSig = null;
    private long lastPublish = 0;

    @Override public synchronized void start(final Hub hub) {
        if (running) return;
        running = true;
        try {
            WifiManager wm = (WifiManager) hub.ctx().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                lock = wm.createMulticastLock("taulu-airplay");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
        } catch (RuntimeException e) { Log.w(TAG, "MulticastLock alınamadı: " + e.getMessage()); }
        thread = new Thread(new Runnable() { @Override public void run() { loop(hub); } }, "taulu-airplay");
        thread.setDaemon(true);
        thread.start();
    }

    @Override public synchronized void stop() {
        running = false;
        MulticastSocket s = socket;
        if (s != null) s.close();
        if (thread != null) thread.interrupt();
        thread = null;
        try { if (lock != null && lock.isHeld()) lock.release(); } catch (RuntimeException ignored) { }
        lock = null;
    }

    private void loop(Hub hub) {
        final byte[] query = Mdns.buildPtrQuery("_airplay._tcp.local");
        final byte[] rbuf = new byte[9000];
        final DatagramPacket in = new DatagramPacket(rbuf, rbuf.length);
        InetAddress group;
        try { group = InetAddress.getByName("224.0.0.251"); } catch (IOException e) { return; }
        MulticastSocket s = null;
        while (running) {
            long cycleEnd = System.currentTimeMillis() + CYCLE_MS;
            try {
                if (s == null) {
                    s = new MulticastSocket(0);
                    s.setTimeToLive(255);
                    s.setSoTimeout(500);
                    socket = s;
                }
                s.send(new DatagramPacket(query, query.length, group, 5353));
                while (running) {
                    long left = cycleEnd - System.currentTimeMillis();
                    if (left <= 0) break;
                    s.setSoTimeout((int) Math.min(500, left));
                    try {
                        in.setLength(rbuf.length);
                        s.receive(in);
                    } catch (SocketTimeoutException e) { continue; }
                    handlePacket(rbuf, in.getLength(), in.getAddress().getHostAddress());
                }
            } catch (IOException e) {
                if (!running) break;
                Log.i(TAG, "AirPlay mDNS hatası: " + e.getMessage());
                if (s != null) { s.close(); s = null; socket = null; }
            } catch (RuntimeException e) {
                Log.w(TAG, "AirPlay watcher: " + e);
            }
            // Döngüyü 3 sn'e tamamla (hata/erken çıkış durumunda)
            long wait = cycleEnd - System.currentTimeMillis();
            if (wait > 0 && running) {
                try { Thread.sleep(wait); } catch (InterruptedException e) { break; }
            }
            if (running) evaluate(hub);
        }
        if (s != null) s.close();
        socket = null;
    }

    private void handlePacket(byte[] buf, int len, String ip) {
        long now = System.currentTimeMillis();
        for (Mdns.Service sv : Mdns.parseAirplayTxt(buf, len)) {
            Rcv r = known.get(sv.instance);
            if (r == null) { r = new Rcv(); r.name = sv.instance; known.put(sv.instance, r); }
            r.ip = ip;
            String model = sv.txt.get("model");
            if (model != null) r.model = model;
            String gid = sv.txt.get("gid");
            if (gid != null) r.gid = gid;
            r.flags = Mdns.parseFlags(sv.txt.get("flags"));
            r.lastSeen = now;
        }
    }

    private static boolean isHomePod(Rcv r) { return r.model.startsWith("AudioAccessory"); }

    private void evaluate(Hub hub) {
        long now = System.currentTimeMillis();
        int mask = hub.settings().airplayActiveMask();
        List<Rcv> live = new ArrayList<>();
        for (Rcv r : known.values()) if (now - r.lastSeen <= STALE_MS) live.add(r);
        Collections.sort(live, new Comparator<Rcv>() {
            @Override public int compare(Rcv a, Rcv b) { return a.name.compareTo(b.name); }
        });

        boolean raw = false;
        String rawName = null;
        for (Rcv r : live) {
            if (isHomePod(r) && (r.flags & mask) != 0) { raw = true; if (rawName == null) rawName = r.name; }
        }

        // Debounce: aynı sonuç art arda 2 yoklamada görülmeden çevirme
        if (raw == pendingVal) pendingCount++; else { pendingVal = raw; pendingCount = 1; }
        boolean flipped = false;
        if (pendingCount >= 2 && raw != committed) { committed = raw; flipped = true; }
        String receiver = null;
        if (committed) receiver = raw ? rawName : (lastSig != null ? lastReceiver : null);
        if (committed && receiver == null) receiver = firstHomePod(live);

        JSONArray arr = new JSONArray();
        StringBuilder sig = new StringBuilder().append(committed).append('|').append(receiver);
        for (Rcv r : live) {
            String hex = "0x" + Long.toHexString(r.flags);
            boolean act = (r.flags & mask) != 0;
            arr.put(Json.obj("name", r.name, "ip", r.ip, "model", r.model, "flags", hex, "active", act, "gid", r.gid));
            sig.append('|').append(r.name).append(r.ip).append(hex).append(act);
        }
        String s = sig.toString();
        if (flipped) Log.i(TAG, "AirPlay " + (committed ? "AKTİF (" + receiver + ")" : "pasif"));
        if (!s.equals(lastSig) || now - lastPublish >= FORCE_PUBLISH_MS) {
            if (!s.equals(lastSig)) Log.i(TAG, "AirPlay alıcılar: " + arr);
            lastSig = s;
            lastReceiver = receiver;
            lastPublish = now;
            hub.setAirplay(committed, committed ? receiver : null, arr);
        }
    }

    private String lastReceiver = null;

    private static String firstHomePod(List<Rcv> live) {
        for (Rcv r : live) if (isHomePod(r)) return r.name;
        return null;
    }
}
