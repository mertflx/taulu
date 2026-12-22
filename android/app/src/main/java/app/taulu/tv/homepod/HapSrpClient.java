package app.taulu.tv.homepod;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * SRP-6a client matching srptools (v&lt;1.0) SRPClientSession with SHA-512 and the 3072-bit group.
 * Integers inside hashes are encoded as minimal big-endian bytes (no leading zeros), except for
 * k and u where the operands are left-padded to the prime length.
 */
final class HapSrpClient {
    private static final BigInteger N = new BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA6"
        + "3B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245"
        + "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F2411"
        + "7C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"
        + "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08"
        + "CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9"
        + "DE2BCBF6955817183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D"
        + "04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7"
        + "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D8760273"
        + "3EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208E24FA074E5AB31"
        + "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF", 16);
    private static final BigInteger G = BigInteger.valueOf(5);
    private static final int PAD_LEN = bytes(N).length;

    private final String username;
    private final String password;
    private final BigInteger a;
    private final BigInteger bigA;
    private byte[] salt;
    private BigInteger bigB;
    private byte[] key;
    private byte[] m1;
    private byte[] m2;

    HapSrpClient(String username, String password, byte[] privateA) {
        this.username = username;
        this.password = password;
        this.a = new BigInteger(1, privateA);
        this.bigA = G.modPow(a, N);
    }

    HapSrpClient(String username, String password) {
        this(username, password, randomKey());
    }

    private static byte[] randomKey() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return b;
    }

    byte[] publicA() {
        return bytes(bigA);
    }

    void processChallenge(byte[] saltBytes, byte[] serverPublicB) {
        this.salt = saltBytes.clone();
        this.bigB = new BigInteger(1, serverPublicB);
        if (bigB.mod(N).signum() == 0) {
            throw new IllegalArgumentException("Wrong public provided for server");
        }
        BigInteger k = hashInt(bytes(N), pad(G));
        BigInteger inner = hashInt(
            username.getBytes(StandardCharsets.UTF_8), ":".getBytes(StandardCharsets.UTF_8),
            password.getBytes(StandardCharsets.UTF_8));
        BigInteger x = hashInt(salt, bytes(inner));
        BigInteger u = hashInt(pad(bigA), pad(bigB));
        BigInteger v = G.modPow(x, N);
        BigInteger base = bigB.subtract(k.multiply(v)).mod(N);
        BigInteger s = base.modPow(a.add(u.multiply(x)), N);
        key = hash(bytes(s));
        BigInteger hn = hashInt(bytes(N));
        BigInteger hg = hashInt(bytes(G));
        m1 = hash(bytes(hn.xor(hg)), bytes(hashInt(username.getBytes(StandardCharsets.UTF_8))),
            salt, bytes(bigA), bytes(bigB), key);
        m2 = hash(bytes(bigA), m1, key);
    }

    byte[] proofM1() {
        return m1.clone();
    }

    boolean verifyServerProof(byte[] serverM2) {
        return m2 != null && MessageDigest.isEqual(m2, serverM2);
    }

    byte[] sessionKey() {
        return key.clone();
    }

    // ---- helpers ----

    /** Minimal big-endian bytes, like srptools int_to_bytes (zero -> single 0x00). */
    private static byte[] bytes(BigInteger v) {
        if (v.signum() == 0) return new byte[] {0};
        byte[] b = v.toByteArray();
        if (b[0] == 0) b = Arrays.copyOfRange(b, 1, b.length);
        return b;
    }

    private static byte[] pad(BigInteger v) {
        byte[] b = bytes(v);
        if (b.length >= PAD_LEN) return b;
        byte[] out = new byte[PAD_LEN];
        System.arraycopy(b, 0, out, PAD_LEN - b.length, b.length);
        return out;
    }

    private static byte[] hash(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-512");
            for (byte[] p : parts) md.update(p);
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static BigInteger hashInt(byte[]... parts) {
        return new BigInteger(1, hash(parts));
    }
}
