package app.taulu.tv;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.HashSet;

/**
 * Tam ekran, zoom'suz WebView kiosk. Arayüz uygulamanın kendi sunucusundan (TauluService, 127.0.0.1:8787) yüklenir.
 *
 * Adres değiştirme:
 *   adb shell am start -n app.taulu.tv/.MainActivity --es url http://192.168.1.20:8787/
 *   adb shell am start -n app.taulu.tv/.MainActivity --es url default   (varsayılana dön)
 */
public class MainActivity extends Activity {

    private static final String PREFS = "taulu";
    private static final String KEY_URL = "url";
    private static final long FIRST_RETRY_MS = 1000, RETRY_MS = 5000, LONG_PRESS_MS = 450L;
    private static final int REQ_RECORD_AUDIO = 4101;
    private static volatile WeakReference<MainActivity> activeInstance = new WeakReference<>(null);

    private WebView web;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean loadFailed = false;
    private int failures = 0;
    private volatile boolean foreground = false;
    private int heldKeyCode = KeyEvent.KEYCODE_UNKNOWN;
    private boolean longPressFired = false;
    private Runnable pendingLongPress = null;

    private final Runnable retry = new Runnable() {
        @Override public void run() {
            loadFailed = false;
            web.loadUrl(currentUrl());
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeInstance = new WeakReference<>(this);
        // Sunucu (yerel arka uç) WebView'dan önce başlasın
        TauluService.start(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0b0b0c"));
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        // Sayfa <meta viewport width=1920> kullanır; WebView bunu ekran genişliğine sığdırır.
        // Kullanıcı zoom'u kapalı.
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setTextZoom(100);
        s.setUserAgentString(s.getUserAgentString() + " TauluTV/" + BuildConfig.VERSION_NAME);

        installH264Only(web);
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage cm) {
                // Sayfa konsolu → logcat (adb logcat -s TauluWeb ile hata ayıklama)
                android.util.Log.i("TauluWeb", cm.message() + " (" + cm.sourceId() + ":" + cm.lineNumber() + ")");
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                if (!loadFailed) failures = 0;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                if (req.isForMainFrame()) showOffline(String.valueOf(err.getDescription()));
            }
        });

        setContentView(web);
        hideSystemUi();
        applyIntent(getIntent());
        web.loadUrl(currentUrl());
        web.requestFocus();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        TauluService.start(this);
        if (applyIntent(intent)) web.loadUrl(currentUrl());
    }

    /** --es url ... verildiyse kaydeder. Adres değiştiyse true döner. */
    private boolean applyIntent(Intent intent) {
        if (intent == null) return false;
        if (!intent.hasExtra(KEY_URL)) return false;
        String url = intent.getStringExtra(KEY_URL);
        url = url == null ? "" : url.trim();
        // "default" (ya da boş) kayıtlı adresi siler -> BuildConfig.DEFAULT_URL
        if (url.isEmpty() || url.equalsIgnoreCase("default")) prefs().edit().remove(KEY_URL).apply();
        else prefs().edit().putString(KEY_URL, url).apply();
        failures = 0;
        return true;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private String currentUrl() {
        return prefs().getString(KEY_URL, BuildConfig.DEFAULT_URL);
    }

    private void showOffline(String reason) {
        if (loadFailed) return;
        loadFailed = true;
        long delay = failures++ == 0 ? FIRST_RETRY_MS : RETRY_MS;
        String html = "<html><body style=\"margin:0;background:#0b0b0c;color:#f6f6f8;"
                + "font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh\">"
                + "<div style=\"text-align:center\"><div style=\"font-size:40px;font-weight:600\">Taulu</div>"
                + "<div style=\"margin-top:12px;color:#a6a6ad;font-size:20px\">Sunucuya bağlanılamıyor: "
                + escape(currentUrl()) + "</div><div style=\"margin-top:6px;color:#ec2913;font-size:16px\">"
                + escape(reason) + " · " + (delay / 1000) + " sn sonra yeniden denenecek</div></div></body></html>";
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
        handler.removeCallbacks(retry);
        handler.postDelayed(retry, delay);
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private void triggerLongPress(int keyCode, String target) {
        if (longPressFired) return;
        if (pendingLongPress != null) {
            handler.removeCallbacks(pendingLongPress);
            pendingLongPress = null;
        }
        longPressFired = true;
        Log.i("Taulu", "Activity long-press key=" + keyCode + " -> " + target);
        navigateWeb(target);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        String target = null;
        if (keyCode == KeyEvent.KEYCODE_BACK) target = "art";
        else if (keyCode == KeyEvent.KEYCODE_MENU) target = "home";
        if (target != null) {
            int action = event.getAction();
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    cancelPendingKey();
                    heldKeyCode = keyCode;
                    longPressFired = false;
                    final String navTarget = target;
                    pendingLongPress = () -> triggerLongPress(keyCode, navTarget);
                    handler.postDelayed(pendingLongPress, LONG_PRESS_MS);
                } else if (keyCode == heldKeyCode && !longPressFired
                        && ((event.getFlags() & KeyEvent.FLAG_LONG_PRESS) != 0
                        || (event.getEventTime() - event.getDownTime()) >= LONG_PRESS_MS)) {
                    triggerLongPress(keyCode, target);
                }
                return true;
            }
            if (action == KeyEvent.ACTION_UP) {
                if (keyCode == heldKeyCode) {
                    if (!longPressFired && !event.isCanceled()
                            && (event.getEventTime() - event.getDownTime()) >= LONG_PRESS_MS) {
                        triggerLongPress(keyCode, target);
                    }
                    boolean fired = longPressFired;
                    cancelPendingKey();
                    if (!fired && !event.isCanceled()) {
                        if (keyCode == KeyEvent.KEYCODE_BACK) dispatchBackToWeb();
                        else dispatchMenuToWeb();
                    }
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    public static boolean isForeground() {
        MainActivity a = activeInstance.get();
        return a != null && !a.isFinishing() && !a.isDestroyed() && a.foreground;
    }

    public static boolean navigateTo(final String view) {
        if (!"home".equals(view) && !"art".equals(view) && !"music".equals(view)) return false;
        final MainActivity a = activeInstance.get();
        if (a == null || a.isFinishing() || a.isDestroyed() || !a.foreground || a.web == null) return false;
        a.runOnUiThread(() -> {
            if (a.foreground && a.web != null) a.navigateWeb(view);
        });
        return true;
    }

    public static boolean sendBack() {
        final MainActivity a = activeInstance.get();
        if (a == null || a.isFinishing() || a.isDestroyed() || !a.foreground || a.web == null) return false;
        a.runOnUiThread(() -> {
            if (a.foreground && a.web != null) a.dispatchBackToWeb();
        });
        return true;
    }

    public static boolean sendMenu() {
        final MainActivity a = activeInstance.get();
        if (a == null || a.isFinishing() || a.isDestroyed() || !a.foreground || a.web == null) return false;
        a.runOnUiThread(() -> {
            if (a.foreground && a.web != null) a.dispatchMenuToWeb();
        });
        return true;
    }

    private void navigateWeb(String view) {
        if (web == null) return;
        web.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('taulu-navigate',{detail:{view:'" + view + "'}}));",
                null);
    }

    private void dispatchBackToWeb() {
        if (web == null) return;
        web.evaluateJavascript(
                "document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',code:'Escape',keyCode:27,bubbles:true}));",
                null);
    }

    private void dispatchMenuToWeb() {
        if (web == null) return;
        web.evaluateJavascript(
                "document.dispatchEvent(new KeyboardEvent('keydown',{key:'ContextMenu',code:'ContextMenu',keyCode:93,bubbles:true}));",
                null);
    }

    private void cancelPendingKey() {
        if (pendingLongPress != null) {
            handler.removeCallbacks(pendingLongPress);
            pendingLongPress = null;
        }
        heldKeyCode = KeyEvent.KEYCODE_UNKNOWN;
        longPressFired = false;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    public static boolean requestMicPermission() {
        final MainActivity a = activeInstance.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) return false;
        a.runOnUiThread(() -> {
            if (Build.VERSION.SDK_INT >= 23) {
                a.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
            }
        });
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO && web != null) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            web.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('taulu-mic-permission',{detail:{granted:" + granted + "}}));",
                    null);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        activeInstance = new WeakReference<>(this);
        web.onResume();
    }

    @Override
    protected void onPause() {
        foreground = false;
        cancelPendingKey();
        PanelPowerService.cancelPendingKey();
        web.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        foreground = false;
        cancelPendingKey();
        if (activeInstance.get() == this) activeInstance = new WeakReference<>(null);
        handler.removeCallbacks(retry);
        web.destroy();
        super.onDestroy();
    }

    /**
     * YouTube'u (müzik ekranındaki klip) H.264'e zorlar — h264ify eklentisinin yaptığı gibi. Mi Box S AV1/VP9'u
     * yazılımla çözmeye çalışınca dört çekirdek de doluyor, video birkaç saniyede bir takılıyordu; H.264 ise
     * donanım çözücüde neredeyse bedava. Betik yalnızca YouTube kökenli çerçevelerde, sayfa betiklerinden önce çalışır.
     */
    private static void installH264Only(WebView w) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            Log.w("Taulu", "WebView DOCUMENT_START_SCRIPT desteklemiyor; YouTube codec zorlaması yok");
            return;
        }
        String js = "(function(){try{"
                + "var bad=/av01|vp0?9|vp8/i,said=false;"
                + "function no(t){if(bad.test(t||'')){if(!said){said=true;console.log('[h264] '+t+' reddedildi');}return true;}return false;}"
                + "if(window.MediaSource&&MediaSource.isTypeSupported){var o=MediaSource.isTypeSupported.bind(MediaSource);"
                + "MediaSource.isTypeSupported=function(t){return no(t)?false:o(t);};}"
                + "var c=HTMLMediaElement.prototype.canPlayType;HTMLMediaElement.prototype.canPlayType=function(t){return no(t)?'':c.call(this,t);};"
                + "if(navigator.mediaCapabilities&&navigator.mediaCapabilities.decodingInfo){var mc=navigator.mediaCapabilities,d=mc.decodingInfo.bind(mc);"
                + "mc.decodingInfo=function(q){var ct=q&&q.video&&q.video.contentType;if(no(ct))return Promise.resolve({supported:false,smooth:false,powerEfficient:false});return d(q);};}"
                + "}catch(e){}})();";
        try {
            WebViewCompat.addDocumentStartJavaScript(w, js,
                    new HashSet<>(Arrays.asList("https://www.youtube-nocookie.com", "https://www.youtube.com")));
        } catch (RuntimeException e) {
            Log.w("Taulu", "H.264 betiği eklenemedi: " + e);
        }
    }
}
