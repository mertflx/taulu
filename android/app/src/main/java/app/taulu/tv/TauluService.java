package app.taulu.tv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import app.taulu.tv.airplay.AirplayWatcher;
import app.taulu.tv.core.Http;
import app.taulu.tv.core.Hub;
import app.taulu.tv.core.Source;
import app.taulu.tv.pc.PcSource;
import app.taulu.tv.purifier.PurifierSource;
import app.taulu.tv.server.CoreRoutes;
import app.taulu.tv.server.HomeRoutes;
import app.taulu.tv.server.HttpServer;
import app.taulu.tv.homepod.HomePodSource;
import app.taulu.tv.spotify.SpotifySource;
import app.taulu.tv.sync.AudioSyncSource;
import app.taulu.tv.usage.UsageSource;
import app.taulu.tv.weather.WeatherSource;

import java.util.ArrayList;
import java.util.List;

/** Ön plan servisi: Hub + HTTP sunucusu (0.0.0.0:8787) + kaynaklar. Activity kapansa da çalışır. */
public class TauluService extends Service {

    private static final String TAG = "Taulu";
    private static final String CHANNEL = "taulu";
    private static final int PORT = 8787;

    private Hub hub;
    private HttpServer server;
    private final List<Source> sources = new ArrayList<>();

    /** Servisi başlatır (Android 8+ için startForegroundService). */
    public static void start(Context ctx) {
        Intent i = new Intent(ctx, TauluService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
        } catch (RuntimeException e) {
            Log.w(TAG, "service start failed: " + e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        goForeground();
        hub = new Hub(this);
        Log.i(TAG, "pushKey=" + hub.settings().pushKey());

        SpotifySource spotify = new SpotifySource();
        HomePodSource homepod = new HomePodSource(spotify);
        AudioSyncSource audioSync = new AudioSyncSource(spotify);
        PurifierSource purifier = new PurifierSource();
        PcSource pc = new PcSource();
        UsageSource usage = new UsageSource();
        List<Http.Route> routes = new ArrayList<>();
        routes.add(new CoreRoutes(hub));
        routes.add(new HomeRoutes(hub));
        routes.add(spotify);
        routes.add(homepod);
        routes.add(audioSync);
        routes.add(purifier);
        routes.add(pc);
        routes.add(usage);
        routes.add(CoreRoutes.staticRoute(this));
        server = new HttpServer(hub, PORT, routes);
        try {
            server.start(5000, true);
            Log.i(TAG, "http server on :" + PORT);
        } catch (Exception e) {
            Log.e(TAG, "http server failed: " + e);
        }

        sources.add(new WeatherSource());
        sources.add(spotify);
        sources.add(audioSync);
        sources.add(new AirplayWatcher());
        sources.add(homepod);
        sources.add(purifier);
        sources.add(pc);
        sources.add(usage);
        for (Source s : sources) {
            try { s.start(hub); } catch (Throwable t) { Log.e(TAG, "source start failed: " + s.getClass().getSimpleName(), t); }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        for (Source s : sources) {
            try { s.stop(); } catch (Throwable ignored) { }
        }
        sources.clear();
        if (server != null) server.shutdown();
        if (hub != null) hub.shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void goForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Taulu", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        Notification n = b.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Taulu")
                .setContentText("Sunucu çalışıyor (:" + PORT + ")")
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(1, n);
    }
}
