package app.taulu.tv;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/** Yalnızca ev boşken HomePod'un dönüş komutu için ağı erişilebilir tutar ve Taulu ön plandayken kumanda uzun basışlarını yakalar. */
public final class PanelPowerService extends AccessibilityService {
    private static final long LONG_PRESS_MS = 450L;
    private static volatile PanelPowerService active;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int heldKeyCode = KeyEvent.KEYCODE_UNKNOWN;
    private boolean longPressFired = false;
    private Runnable pendingLongPress = null;
    private PowerManager power;
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    private final BroadcastReceiver screenOn = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (power.isInteractive()) releaseNetwork();
        }
    };

    @Override @SuppressWarnings("deprecation")
    public void onCreate() {
        super.onCreate();
        power = getSystemService(PowerManager.class);
        cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Taulu:presence");
        WifiManager manager = getApplicationContext().getSystemService(WifiManager.class);
        if (manager != null) wifi = manager.createWifiLock(WifiManager.WIFI_MODE_FULL, "Taulu:presence");
        registerReceiver(screenOn, new IntentFilter(Intent.ACTION_SCREEN_ON));
    }

    @Override protected void onServiceConnected() {
        active = this;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null && (info.flags & AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) == 0) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { }

    public static void cancelPendingKey() {
        PanelPowerService service = active;
        if (service != null) service.mainHandler.post(service::clearPendingKey);
    }

    private void clearPendingKey() {
        if (pendingLongPress != null) {
            mainHandler.removeCallbacks(pendingLongPress);
            pendingLongPress = null;
        }
        heldKeyCode = KeyEvent.KEYCODE_UNKNOWN;
        longPressFired = false;
    }

    private static String longPressViewFor(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_ALL_APPS:
                return "home";
            case KeyEvent.KEYCODE_BACK:
                return "art";
            case KeyEvent.KEYCODE_HOME:
                return "music";
            default:
                return null;
        }
    }

    private void triggerLongPress(int code, String target) {
        if (longPressFired) return;
        if (pendingLongPress != null) {
            mainHandler.removeCallbacks(pendingLongPress);
            pendingLongPress = null;
        }
        longPressFired = true;
        Log.i("Taulu", "Long-press key=" + code + " -> " + target);
        MainActivity.navigateTo(target);
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        String target = longPressViewFor(code);
        if (target == null) return false;
        if (!MainActivity.isForeground()) {
            if (event.getAction() == KeyEvent.ACTION_UP && code == heldKeyCode) {
                boolean consumed = longPressFired;
                clearPendingKey();
                return consumed;
            }
            return false;
        }
        int action = event.getAction();
        if (action == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                clearPendingKey();
                heldKeyCode = code;
                longPressFired = false;
                pendingLongPress = () -> triggerLongPress(code, target);
                mainHandler.postDelayed(pendingLongPress, LONG_PRESS_MS);
            } else if (code == heldKeyCode && !longPressFired
                    && ((event.getFlags() & KeyEvent.FLAG_LONG_PRESS) != 0
                    || (event.getEventTime() - event.getDownTime()) >= LONG_PRESS_MS)) {
                triggerLongPress(code, target);
            }
            return true;
        }
        if (action == KeyEvent.ACTION_UP) {
            if (code != heldKeyCode) return false;
            if (!longPressFired && !event.isCanceled()
                    && (event.getEventTime() - event.getDownTime()) >= LONG_PRESS_MS) {
                triggerLongPress(code, target);
            }
            boolean fired = longPressFired;
            clearPendingKey();
            if (!fired && !event.isCanceled()) {
                if (code == KeyEvent.KEYCODE_BACK) {
                    MainActivity.sendBack();
                } else if (code == KeyEvent.KEYCODE_MENU) {
                    MainActivity.sendMenu();
                } else if (code == KeyEvent.KEYCODE_ALL_APPS) {
                    try {
                        startActivity(new Intent(Intent.ACTION_ALL_APPS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    } catch (RuntimeException e) {
                        Log.w("Taulu", "Failed to launch ALL_APPS", e);
                    }
                } else if (code == KeyEvent.KEYCODE_HOME) {
                    performGlobalAction(GLOBAL_ACTION_HOME);
                }
            }
            return true;
        }
        return false;
    }

    public static boolean setHome(boolean home) {
        PanelPowerService service = active;
        return service != null && service.applyPresence(home);
    }

    @SuppressWarnings("deprecation")
    private synchronized boolean applyPresence(boolean home) {
        if (active != this || Build.VERSION.SDK_INT < 28) return false;
        try {
            if (home) {
                if (!power.isInteractive()) {
                    // Android 9'da zaten açık olan singleTask panelini de uyandır.
                    power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK |
                            PowerManager.ACQUIRE_CAUSES_WAKEUP, "Taulu:arrival").acquire(5000);
                }
                startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                if (power.isInteractive()) releaseNetwork();
                return true;
            }
            // Mi Box askıya alınmadan önce HTTP sunucusu için iki kilidi de al.
            if (!cpu.isHeld()) cpu.acquire();
            if (wifi != null && !wifi.isHeld()) wifi.acquire();
            if (!power.isInteractive() || performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)) return true;
        } catch (RuntimeException e) {
            Log.e("Taulu", "Panel power command failed", e);
        }
        if (power.isInteractive()) releaseNetwork();
        return false;
    }

    private synchronized void releaseNetwork() {
        if (wifi != null && wifi.isHeld()) wifi.release();
        if (cpu.isHeld()) cpu.release();
    }

    @Override public void onDestroy() {
        clearPendingKey();
        active = null;
        unregisterReceiver(screenOn);
        releaseNetwork();
        super.onDestroy();
    }
}
