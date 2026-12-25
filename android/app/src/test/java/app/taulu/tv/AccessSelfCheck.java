package app.taulu.tv;

import app.taulu.tv.core.Access;

/** Bağımlılıksız öz-denetim: API erişim kuralları. javac + java ile çalışır. */
public final class AccessSelfCheck {
    static int fails = 0;
    static void eq(boolean got, boolean want, String what) {
        if (got != want) { fails++; System.out.println("FAIL " + what + ": " + got); }
    }

    public static void main(String[] args) {
        eq(Access.isProtected("/api/state"), true, "api");
        eq(Access.isProtected("/auth/spotify"), true, "auth");
        eq(Access.isProtected("/app.js"), false, "static");

        eq(Access.isLocal("127.0.0.1", "127.0.0.1:8787"), true, "loopback");
        eq(Access.isLocal("127.0.0.1", "LOCALHOST"), true, "localhost");
        eq(Access.isLocal("::1", "[::1]:8787"), true, "ipv6");
        eq(Access.isLocal("127.0.0.1", "evil.example:8787"), false, "dns rebinding");
        eq(Access.isLocal("127.0.0.1", "localhost.evil.example"), false, "host prefix");
        eq(Access.isLocal("127.0.0.1", null), false, "no host");
        eq(Access.isLocal("192.168.1.7", "127.0.0.1:8787"), false, "lan with fake host");

        eq(Access.sameOrigin(null, "192.168.1.50:8787"), true, "no origin");
        eq(Access.sameOrigin("http://127.0.0.1:8787", "127.0.0.1:8787"), true, "same origin");
        eq(Access.sameOrigin("https://evil.example", "127.0.0.1:8787"), false, "foreign origin");
        eq(Access.sameOrigin("null", "127.0.0.1:8787"), false, "opaque origin");

        eq(Access.keyMatches("a1b2c3d4", "a1b2c3d4"), true, "key");
        eq(Access.keyMatches(" a1b2c3d4 ", "a1b2c3d4"), true, "key trimmed");
        eq(Access.keyMatches("a1b2c3d5", "a1b2c3d4"), false, "wrong key");
        eq(Access.keyMatches(null, "a1b2c3d4"), false, "no key");
        eq(Access.keyMatches("", ""), false, "empty stored key");

        System.out.println(fails == 0 ? "ALL OK" : fails + " FAILED");
        if (fails != 0) System.exit(1);
    }
}
