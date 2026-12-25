package app.taulu.tv.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * API erişim kuralları (Android'den bağımsız; bkz. AccessSelfCheck).
 * TV'nin kendisi anahtarsız erişir; ağdaki diğer herkes pushKey göstermek zorundadır.
 */
public final class Access {
    private Access() { }

    public static final String COOKIE = "taulu_key";
    public static final String HEADER = "x-taulu-key"; // NanoHTTPD başlık adlarını küçük harfe çevirir

    /** Korunan yol mu? Statik arayüz dosyaları veri içermez, açıktır. */
    public static boolean isProtected(String path) {
        return path.startsWith("/api/") || path.startsWith("/auth/");
    }

    /**
     * İstek TV'nin kendisinden mi? Host da yerel olmalı: yoksa TV'de açılan bir site, alan adını
     * 127.0.0.1'e çözdürerek (DNS rebinding) kendini yerel gösterebilir.
     */
    public static boolean isLocal(String remoteIp, String host) {
        if (!"127.0.0.1".equals(remoteIp) && !"::1".equals(remoteIp) && !"0:0:0:0:0:0:0:1".equals(remoteIp)) return false;
        String h = hostname(host);
        return "127.0.0.1".equals(h) || "localhost".equals(h) || "[::1]".equals(h);
    }

    /** Origin yoksa (tarayıcı dışı istemci, aynı kökenden GET) ya da Host ile aynıysa true. */
    public static boolean sameOrigin(String origin, String host) {
        if (origin == null || origin.isEmpty()) return true;
        if (host == null) return false;
        return origin.trim().toLowerCase(Locale.ROOT).equals("http://" + host.trim().toLowerCase(Locale.ROOT));
    }

    /** Sabit süreli karşılaştırma; boş anahtar hiçbir zaman eşleşmez. */
    public static boolean keyMatches(String given, String key) {
        if (given == null || key == null || key.isEmpty()) return false;
        return MessageDigest.isEqual(given.trim().getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8));
    }

    private static String hostname(String host) {
        if (host == null) return "";
        String h = host.trim().toLowerCase(Locale.ROOT);
        int end = h.startsWith("[") ? h.indexOf(']') + 1 : h.indexOf(':');
        return end > 0 ? h.substring(0, end) : h;
    }
}
