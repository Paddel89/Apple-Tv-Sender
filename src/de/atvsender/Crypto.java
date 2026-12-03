package de.atvsender;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Self-contained crypto for HomeKit/AirPlay pairing: Ed25519, X25519 (TweetNaCl port),
 *  ChaCha20-Poly1305 (RFC 8439), HKDF-SHA512, SRP-6a (3072, SHA-512). */
public final class Crypto {
    private Crypto() {}
    public static final SecureRandom RND = new SecureRandom();

    public static byte[] random(int n) { byte[] b = new byte[n]; RND.nextBytes(b); return b; }

    public static byte[] sha512(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-512");
            for (byte[] p : parts) md.update(p);
            return md.digest();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    public static byte[] concat(byte[]... parts) {
        int n = 0; for (byte[] p : parts) n += p.length;
        byte[] o = new byte[n]; int k = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, o, k, p.length); k += p.length; }
        return o;
    }

    // ---------------- HKDF-SHA512 ----------------
    public static byte[] hkdf(String salt, String info, byte[] ikm) {
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            byte[] sk = salt.getBytes(StandardCharsets.UTF_8);
            if (sk.length == 0) sk = new byte[1]; // HMAC: empty key == zero-padded key
            mac.init(new SecretKeySpec(sk, "HmacSHA512"));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA512"));
            mac.update(info.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 1);
            return Arrays.copyOf(mac.doFinal(), 32);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    // ---------------- ChaCha20-Poly1305 ----------------
    private static int rotl(int v, int c) { return (v << c) | (v >>> (32 - c)); }

    private static void chachaBlock(int[] key, int counter, int[] nonce, byte[] out) {
        int[] s = new int[16];
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574;
        System.arraycopy(key, 0, s, 4, 8);
        s[12] = counter; s[13] = nonce[0]; s[14] = nonce[1]; s[15] = nonce[2];
        int[] x = s.clone();
        for (int i = 0; i < 10; i++) {
            qr(x, 0, 4, 8, 12); qr(x, 1, 5, 9, 13); qr(x, 2, 6, 10, 14); qr(x, 3, 7, 11, 15);
            qr(x, 0, 5, 10, 15); qr(x, 1, 6, 11, 12); qr(x, 2, 7, 8, 13); qr(x, 3, 4, 9, 14);
        }
        for (int i = 0; i < 16; i++) {
            int v = x[i] + s[i];
            out[4 * i] = (byte) v; out[4 * i + 1] = (byte) (v >> 8);
            out[4 * i + 2] = (byte) (v >> 16); out[4 * i + 3] = (byte) (v >> 24);
        }
    }

    private static void qr(int[] x, int a, int b, int c, int d) {
        x[a] += x[b]; x[d] = rotl(x[d] ^ x[a], 16);
        x[c] += x[d]; x[b] = rotl(x[b] ^ x[c], 12);
        x[a] += x[b]; x[d] = rotl(x[d] ^ x[a], 8);
        x[c] += x[d]; x[b] = rotl(x[b] ^ x[c], 7);
    }

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8 | (b[o + 2] & 0xff) << 16 | (b[o + 3] & 0xff) << 24;
    }

    private static void chacha20(byte[] key, byte[] nonce12, int counter, byte[] in, int off, int len, byte[] out, int ooff) {
        int[] k = new int[8]; for (int i = 0; i < 8; i++) k[i] = le32(key, 4 * i);
        int[] n = {le32(nonce12, 0), le32(nonce12, 4), le32(nonce12, 8)};
        byte[] ks = new byte[64];
        for (int p = 0; p < len; p += 64) {
            chachaBlock(k, counter++, n, ks);
            int m = Math.min(64, len - p);
            for (int i = 0; i < m; i++) out[ooff + p + i] = (byte) (in[off + p + i] ^ ks[i]);
        }
    }

    private static final BigInteger P1305 = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5));

    private static BigInteger leNum(byte[] b, int off, int len, boolean addHigh) {
        byte[] be = new byte[len + 1];
        for (int i = 0; i < len; i++) be[len - i] = b[off + i];
        BigInteger v = new BigInteger(1, be);
        if (addHigh) v = v.setBit(8 * len);
        return v;
    }

    private static byte[] poly1305(byte[] key32, byte[] msg) {
        byte[] rb = Arrays.copyOf(key32, 16);
        rb[3] &= 15; rb[7] &= 15; rb[11] &= 15; rb[15] &= 15; rb[4] &= (byte) 252; rb[8] &= (byte) 252; rb[12] &= (byte) 252;
        BigInteger r = leNum(rb, 0, 16, false), s = leNum(key32, 16, 16, false), acc = BigInteger.ZERO;
        for (int i = 0; i < msg.length; i += 16) {
            int n = Math.min(16, msg.length - i);
            acc = acc.add(leNum(msg, i, n, true)).multiply(r).mod(P1305);
        }
        acc = acc.add(s);
        byte[] be = acc.toByteArray(); byte[] tag = new byte[16];
        for (int i = 0; i < 16 && i < be.length; i++) tag[i] = be[be.length - 1 - i];
        return tag;
    }

    private static byte[] macData(byte[] aad, byte[] ct, int ctLen) {
        int pa = (16 - aad.length % 16) % 16, pc = (16 - ctLen % 16) % 16;
        byte[] m = new byte[aad.length + pa + ctLen + pc + 16];
        System.arraycopy(aad, 0, m, 0, aad.length);
        System.arraycopy(ct, 0, m, aad.length + pa, ctLen);
        long al = aad.length, cl = ctLen; int o = m.length - 16;
        for (int i = 0; i < 8; i++) { m[o + i] = (byte) (al >>> (8 * i)); m[o + 8 + i] = (byte) (cl >>> (8 * i)); }
        return m;
    }

    /** Returns ciphertext || 16-byte tag. nonce may be shorter than 12 bytes (left padded with zeros). */
    public static byte[] aeadEncrypt(byte[] key, byte[] nonce, byte[] aad, byte[] plain) {
        byte[] n = pad12(nonce); if (aad == null) aad = new byte[0];
        byte[] polyKey = new byte[64]; chacha20(key, n, 0, new byte[64], 0, 64, polyKey, 0);
        byte[] out = new byte[plain.length + 16];
        chacha20(key, n, 1, plain, 0, plain.length, out, 0);
        byte[] tag = poly1305(Arrays.copyOf(polyKey, 32), macData(aad, out, plain.length));
        System.arraycopy(tag, 0, out, plain.length, 16);
        return out;
    }

    /** Returns plaintext or null if authentication fails. */
    public static byte[] aeadDecrypt(byte[] key, byte[] nonce, byte[] aad, byte[] ct) {
        if (ct.length < 16) return null;
        byte[] n = pad12(nonce); if (aad == null) aad = new byte[0];
        int len = ct.length - 16;
        byte[] polyKey = new byte[64]; chacha20(key, n, 0, new byte[64], 0, 64, polyKey, 0);
        byte[] tag = poly1305(Arrays.copyOf(polyKey, 32), macData(aad, ct, len));
        int diff = 0; for (int i = 0; i < 16; i++) diff |= tag[i] ^ ct[len + i];
        if (diff != 0) return null;
        byte[] out = new byte[len];
        chacha20(key, n, 1, ct, 0, len, out, 0);
        return out;
    }

    private static byte[] pad12(byte[] nonce) {
        if (nonce.length == 12) return nonce;
        byte[] n = new byte[12]; System.arraycopy(nonce, 0, n, 12 - nonce.length, nonce.length); return n;
    }

    /** 12-byte nonce: 4 zero bytes then 64-bit little-endian counter (HAP framing). */
    public static byte[] counterNonce(long c) {
        byte[] n = new byte[12]; for (int i = 0; i < 8; i++) n[4 + i] = (byte) (c >>> (8 * i)); return n;
    }

    // ---------------- Curve25519 / Ed25519 (TweetNaCl) ----------------
    private static long[] gf() { return new long[16]; }
    private static long[] gf(long... v) { long[] r = new long[16]; System.arraycopy(v, 0, r, 0, v.length); return r; }
    private static final long[] GF0 = gf(), GF1 = gf(1), C121665 = gf(0xDB41, 1);
    private static final long[] D = gf(0x78a3, 0x1359, 0x4dca, 0x75eb, 0xd8ab, 0x4141, 0x0a4d, 0x0070, 0xe898, 0x7779, 0x4079, 0x8cc7, 0xfe73, 0x2b6f, 0x6cee, 0x5203);
    private static final long[] D2 = gf(0xf159, 0x26b2, 0x9b94, 0xebd6, 0xb156, 0x8283, 0x149a, 0x00e0, 0xd130, 0xeef3, 0x80f2, 0x198e, 0xfce7, 0x56df, 0xd9dc, 0x2406);
    private static final long[] X = gf(0xd51a, 0x8f25, 0x2d60, 0xc956, 0xa7b2, 0x9525, 0xc760, 0x692c, 0xdc5c, 0xfdd6, 0xe231, 0xc0a4, 0x53fe, 0xcd6e, 0x36d3, 0x2169);
    private static final long[] Y = gf(0x6658, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666);
    private static final long[] I = gf(0xa0b0, 0x4a0e, 0x1b27, 0xc4ee, 0xe478, 0xad2f, 0x1806, 0x2f43, 0xd7a7, 0x3dfb, 0x0099, 0x2b4d, 0xdf0b, 0x4fc1, 0x2480, 0x2b83);
    private static final long[] L = {0xed, 0xd3, 0xf5, 0x5c, 0x1a, 0x63, 0x12, 0x58, 0xd6, 0x9c, 0xf7, 0xa2, 0xde, 0xf9, 0xde, 0x14, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x10};

    private static void set(long[] r, long[] a) { System.arraycopy(a, 0, r, 0, 16); }

    private static void car(long[] o) {
        for (int i = 0; i < 16; i++) {
            o[i] += (1L << 16);
            long c = o[i] >> 16;
            if (i < 15) o[i + 1] += c - 1; else o[0] += 38 * (c - 1);
            o[i] -= c << 16;
        }
    }

    private static void sel(long[] p, long[] q, int b) {
        long c = ~(b - 1L);
        for (int i = 0; i < 16; i++) { long t = c & (p[i] ^ q[i]); p[i] ^= t; q[i] ^= t; }
    }

    private static void pack25519(byte[] o, long[] n) {
        long[] m = gf(), t = n.clone();
        car(t); car(t); car(t);
        for (int j = 0; j < 2; j++) {
            m[0] = t[0] - 0xffed;
            for (int i = 1; i < 15; i++) { m[i] = t[i] - 0xffff - ((m[i - 1] >> 16) & 1); m[i - 1] &= 0xffff; }
            m[15] = t[15] - 0x7fff - ((m[14] >> 16) & 1);
            int b = (int) ((m[15] >> 16) & 1);
            m[14] &= 0xffff;
            sel(t, m, 1 - b);
        }
        for (int i = 0; i < 16; i++) { o[2 * i] = (byte) t[i]; o[2 * i + 1] = (byte) (t[i] >> 8); }
    }

    private static boolean neq(long[] a, long[] b) {
        byte[] c = new byte[32], d = new byte[32]; pack25519(c, a); pack25519(d, b); return !Arrays.equals(c, d);
    }

    private static int par(long[] a) { byte[] d = new byte[32]; pack25519(d, a); return d[0] & 1; }

    private static void unpack25519(long[] o, byte[] n) {
        for (int i = 0; i < 16; i++) o[i] = (n[2 * i] & 0xff) + ((long) (n[2 * i + 1] & 0xff) << 8);
        o[15] &= 0x7fff;
    }

    private static void A(long[] o, long[] a, long[] b) { for (int i = 0; i < 16; i++) o[i] = a[i] + b[i]; }
    private static void Z(long[] o, long[] a, long[] b) { for (int i = 0; i < 16; i++) o[i] = a[i] - b[i]; }

    private static void M(long[] o, long[] a, long[] b) {
        long[] t = new long[31];
        for (int i = 0; i < 16; i++) for (int j = 0; j < 16; j++) t[i + j] += a[i] * b[j];
        for (int i = 0; i < 15; i++) t[i] += 38 * t[i + 16];
        System.arraycopy(t, 0, o, 0, 16);
        car(o); car(o);
    }

    private static void S(long[] o, long[] a) { M(o, a, a); }

    private static void inv25519(long[] o, long[] i) {
        long[] c = i.clone();
        for (int a = 253; a >= 0; a--) { S(c, c); if (a != 2 && a != 4) M(c, c, i); }
        set(o, c);
    }

    private static void pow2523(long[] o, long[] i) {
        long[] c = i.clone();
        for (int a = 250; a >= 0; a--) { S(c, c); if (a != 1) M(c, c, i); }
        set(o, c);
    }

    /** X25519(scalar, point). */
    public static byte[] x25519(byte[] n, byte[] p) {
        byte[] z = n.clone();
        z[31] = (byte) ((n[31] & 127) | 64); z[0] &= (byte) 248;
        long[] x = gf(); unpack25519(x, p);
        long[] a = gf(), b = x.clone(), c = gf(), d = gf(), e = gf(), f = gf();
        a[0] = d[0] = 1;
        for (int i = 254; i >= 0; --i) {
            int r = ((z[i >>> 3] & 0xff) >>> (i & 7)) & 1;
            sel(a, b, r); sel(c, d, r);
            A(e, a, c); Z(a, a, c); A(c, b, d); Z(b, b, d);
            S(d, e); S(f, a); M(a, c, a); M(c, b, e);
            A(e, a, c); Z(a, a, c); S(b, a); Z(c, d, f);
            M(a, c, C121665); A(a, a, d); M(c, c, a); M(a, d, f); M(d, b, x); S(b, e);
            sel(a, b, r); sel(c, d, r);
        }
        inv25519(c, c); M(a, a, c);
        byte[] q = new byte[32]; pack25519(q, a); return q;
    }

    public static byte[] x25519Base(byte[] n) { byte[] nine = new byte[32]; nine[0] = 9; return x25519(n, nine); }

    private static void add(long[][] p, long[][] q) {
        long[] a = gf(), b = gf(), c = gf(), d = gf(), t = gf(), e = gf(), f = gf(), g = gf(), h = gf();
        Z(a, p[1], p[0]); Z(t, q[1], q[0]); M(a, a, t);
        A(b, p[0], p[1]); A(t, q[0], q[1]); M(b, b, t);
        M(c, p[3], q[3]); M(c, c, D2);
        M(d, p[2], q[2]); A(d, d, d);
        Z(e, b, a); Z(f, d, c); A(g, d, c); A(h, b, a);
        M(p[0], e, f); M(p[1], h, g); M(p[2], g, f); M(p[3], e, h);
    }

    private static void cswap(long[][] p, long[][] q, int b) { for (int i = 0; i < 4; i++) sel(p[i], q[i], b); }

    private static void pack(byte[] r, long[][] p) {
        long[] tx = gf(), ty = gf(), zi = gf();
        inv25519(zi, p[2]); M(tx, p[0], zi); M(ty, p[1], zi);
        pack25519(r, ty);
        r[31] ^= (byte) (par(tx) << 7);
    }

    private static void scalarmult(long[][] p, long[][] q, byte[] s) {
        set(p[0], GF0); set(p[1], GF1); set(p[2], GF1); set(p[3], GF0);
        for (int i = 255; i >= 0; --i) {
            int b = ((s[i / 8] & 0xff) >> (i & 7)) & 1;
            cswap(p, q, b); add(q, p); add(p, p); cswap(p, q, b);
        }
    }

    private static long[][] pt() { return new long[][]{gf(), gf(), gf(), gf()}; }

    private static void scalarbase(long[][] p, byte[] s) {
        long[][] q = pt();
        set(q[0], X); set(q[1], Y); set(q[2], GF1); M(q[3], X, Y);
        scalarmult(p, q, s);
    }

    private static void modL(byte[] r, long[] x) {
        long carry;
        for (int i = 63; i >= 32; --i) {
            carry = 0;
            int j;
            for (j = i - 32; j < i - 12; ++j) {
                x[j] += carry - 16 * x[i] * L[j - (i - 32)];
                carry = (x[j] + 128) >> 8;
                x[j] -= carry << 8;
            }
            x[j] += carry;
            x[i] = 0;
        }
        carry = 0;
        for (int j = 0; j < 32; j++) { x[j] += carry - (x[31] >> 4) * L[j]; carry = x[j] >> 8; x[j] &= 255; }
        for (int j = 0; j < 32; j++) x[j] -= carry * L[j];
        for (int i = 0; i < 32; i++) { x[i + 1] += x[i] >> 8; r[i] = (byte) (x[i] & 255); }
    }

    private static byte[] reduce(byte[] r64) {
        long[] x = new long[64]; for (int i = 0; i < 64; i++) x[i] = r64[i] & 0xff;
        byte[] r = new byte[32]; modL(r, x); return r;
    }

    private static byte[] clampedHash(byte[] seed) {
        byte[] d = sha512(Arrays.copyOf(seed, 32));
        d[0] &= (byte) 248; d[31] &= 127; d[31] |= 64; return d;
    }

    public static byte[] ed25519PublicKey(byte[] seed) {
        byte[] d = clampedHash(seed); long[][] p = pt(); scalarbase(p, d);
        byte[] pk = new byte[32]; pack(pk, p); return pk;
    }

    public static byte[] ed25519Sign(byte[] seed, byte[] msg) {
        byte[] pk = ed25519PublicKey(seed);
        byte[] d = clampedHash(seed);
        byte[] r = reduce(sha512(Arrays.copyOfRange(d, 32, 64), msg));
        long[][] p = pt(); scalarbase(p, r);
        byte[] R = new byte[32]; pack(R, p);
        byte[] h = reduce(sha512(R, pk, msg));
        long[] x = new long[64];
        for (int i = 0; i < 32; i++) x[i] = r[i] & 0xff;
        for (int i = 0; i < 32; i++) for (int j = 0; j < 32; j++) x[i + j] += (long) (h[i] & 0xff) * (d[j] & 0xff);
        byte[] s = new byte[32]; modL(s, x);
        return concat(R, s);
    }

    private static boolean unpackneg(long[][] r, byte[] p) {
        long[] t = gf(), chk = gf(), num = gf(), den = gf(), den2 = gf(), den4 = gf(), den6 = gf();
        set(r[2], GF1); unpack25519(r[1], p);
        S(num, r[1]); M(den, num, D); Z(num, num, r[2]); A(den, r[2], den);
        S(den2, den); S(den4, den2); M(den6, den4, den2); M(t, den6, num); M(t, t, den);
        pow2523(t, t); M(t, t, num); M(t, t, den); M(t, t, den); M(r[0], t, den);
        S(chk, r[0]); M(chk, chk, den);
        if (neq(chk, num)) M(r[0], r[0], I);
        S(chk, r[0]); M(chk, chk, den);
        if (neq(chk, num)) return false;
        if (par(r[0]) == ((p[31] & 0xff) >> 7)) Z(r[0], GF0, r[0]);
        M(r[3], r[0], r[1]);
        return true;
    }

    public static boolean ed25519Verify(byte[] pk, byte[] msg, byte[] sig) {
        if (sig.length != 64 || pk.length != 32) return false;
        long[][] q = pt(), p = pt();
        if (!unpackneg(q, pk)) return false;
        byte[] R = Arrays.copyOf(sig, 32), s = Arrays.copyOfRange(sig, 32, 64);
        byte[] h = reduce(sha512(R, pk, msg));
        scalarmult(p, q, h);
        scalarbase(q, s);
        add(p, q);
        byte[] t = new byte[32]; pack(t, p);
        return Arrays.equals(t, R);
    }

    // ---------------- SRP-6a, 3072-bit, SHA-512 (HAP) ----------------
    static final BigInteger N = new BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD"
      + "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
      + "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"
      + "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
      + "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA0510"
      + "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7"
      + "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C"
      + "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF", 16);
    static final BigInteger G = BigInteger.valueOf(5);

    static byte[] toBytes(BigInteger v) {
        byte[] b = v.toByteArray();
        if (b.length > 1 && b[0] == 0) return Arrays.copyOfRange(b, 1, b.length);
        return b;
    }

    static byte[] padN(BigInteger v) {
        byte[] b = toBytes(v); int n = toBytes(N).length;
        if (b.length >= n) return b;
        byte[] o = new byte[n]; System.arraycopy(b, 0, o, n - b.length, b.length); return o;
    }

    static BigInteger H(byte[]... parts) { return new BigInteger(1, sha512(parts)); }

    /** SRP client state for HAP pair-setup (user "Pair-Setup"). */
    public static final class SrpClient {
        public byte[] A, M1, K;
        private byte[] expectedM2;

        public SrpClient(byte[] salt, byte[] serverB, String pin, byte[] aBytes) {
            BigInteger a = new BigInteger(1, aBytes);
            BigInteger B = new BigInteger(1, serverB);
            BigInteger k = H(toBytes(N), padN(G));
            BigInteger bigA = G.modPow(a, N);
            BigInteger u = H(padN(bigA), padN(B));
            byte[] inner = sha512(("Pair-Setup:" + pin).getBytes(StandardCharsets.UTF_8));
            BigInteger x = H(salt, inner);
            BigInteger v = G.modPow(x, N);
            BigInteger base = B.subtract(k.multiply(v)).mod(N);
            BigInteger S = base.modPow(a.add(u.multiply(x)), N);
            K = sha512(toBytes(S));
            BigInteger hx = H(toBytes(N)).xor(H(toBytes(G)));
            byte[] hu = sha512("Pair-Setup".getBytes(StandardCharsets.UTF_8));
            A = toBytes(bigA);
            M1 = sha512(toBytes(hx), hu, salt, A, toBytes(B), K);
            expectedM2 = sha512(A, M1, K);
        }

        public boolean verifyServer(byte[] m2) { return Arrays.equals(m2, expectedM2); }
    }
}
