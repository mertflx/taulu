package app.taulu.tv.homepod;

/** PC'den gerçek HomePod'a bağlanıp 20 sn boyunca "şimdi çalıyor" anlık görüntülerini yazdırır. */
public final class HomePodLiveCheck {
    public static void main(String[] a) throws Exception {
        String host = a.length > 0 ? a[0] : "192.168.1.60";
        HomePodSession.DEBUG = true;
        final MrpState st = new MrpState();
        final int[] count = {0};
        HomePodSession s = new HomePodSession(host, 7000, "Taulu-PC", new HomePodSession.Listener() {
            public void onMessage(byte[] m) {
                count[0]++;
                try { StringBuilder hx = new StringBuilder(); for (byte b : m) hx.append(String.format("%02x", b)); System.out.println("msg type=" + Mrp.typeOf(m) + " hex=" + hx); st.handle(m); }
                catch (Exception e) { System.out.println("parse err " + e); }
            }
            public void onClosed(Exception e) { System.out.println("CLOSED " + e); }
        });
        long t0 = System.currentTimeMillis();
        s.open();
        System.out.println("OPEN ok in " + (System.currentTimeMillis() - t0) + " ms");
        for (int i = 0; i < 10; i++) {
            Thread.sleep(2000);
            MrpState.Snapshot n = st.snapshot();
            System.out.printf("valid=%s playing=%s state=%d '%s' / '%s' / '%s' pos=%.1f/%.1f id=%s app=%s msgs=%d%n",
                    n.valid, n.playing, n.playbackState, n.title, n.artist, n.album, n.positionSec, n.durationSec,
                    n.contentIdentifier, n.bundleIdentifier, count[0]);
        }
        s.close();
    }
}
