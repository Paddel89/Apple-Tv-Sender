package de.atvsender;

import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/** HomeKit TLV8 encoding (values > 255 bytes are split into fragments of the same type). */
public final class Tlv8 {
    private Tlv8() {}
    public static final int METHOD = 0, IDENTIFIER = 1, SALT = 2, PUBLIC_KEY = 3, PROOF = 4,
        ENCRYPTED = 5, SEQ = 6, ERROR = 7, BACKOFF = 8, SIGNATURE = 10, NAME = 0x11, FLAGS = 0x13;

    public static byte[] write(Object... typeValuePairs) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int i = 0; i < typeValuePairs.length; i += 2) {
            int t = (Integer) typeValuePairs[i];
            byte[] v = (byte[]) typeValuePairs[i + 1];
            int p = 0;
            do {
                int n = Math.min(255, v.length - p);
                o.write(t); o.write(n); o.write(v, p, n); p += n;
            } while (p < v.length);
        }
        return o.toByteArray();
    }

    public static Map<Integer, byte[]> read(byte[] d) {
        Map<Integer, byte[]> m = new LinkedHashMap<>();
        int p = 0, last = -1;
        while (p + 2 <= d.length) {
            int t = d[p] & 0xff, n = d[p + 1] & 0xff;
            byte[] v = new byte[n]; System.arraycopy(d, p + 2, v, 0, Math.min(n, d.length - p - 2));
            if (t == last && m.containsKey(t)) m.put(t, Crypto.concat(m.get(t), v)); else m.put(t, v);
            last = t; p += 2 + n;
        }
        return m;
    }

    public static byte[] b(int v) { return new byte[]{(byte) v}; }
}
