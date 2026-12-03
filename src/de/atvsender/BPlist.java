package de.atvsender;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal Apple binary property list writer/reader. */
public final class BPlist {
    private BPlist() {}

    // ---------- writer ----------
    public static byte[] write(Object root) {
        List<Object> objs = new ArrayList<>();
        flatten(root, objs);
        int n = objs.size();
        int refSize = n < 256 ? 1 : 2;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('b'); out.write('p'); out.write('l'); out.write('i'); out.write('s'); out.write('t'); out.write('0'); out.write('0');
        long[] offsets = new long[n];
        // indices: we assign by flatten order, children refs computed with a second pass
        Map<Object, Integer> idx = new java.util.IdentityHashMap<>();
        for (int i = 0; i < n; i++) idx.put(objs.get(i), i);
        for (int i = 0; i < n; i++) {
            offsets[i] = out.size();
            Object o = objs.get(i);
            if (o instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) o;
                marker(out, 0xD0, m.size());
                for (Object k : m.keySet()) ref(out, idx.get(k), refSize);
                for (Object v : m.values()) ref(out, idx.get(v), refSize);
            } else if (o instanceof List) {
                List<?> l = (List<?>) o;
                marker(out, 0xA0, l.size());
                for (Object v : l) ref(out, idx.get(v), refSize);
            } else if (o instanceof Key) {
                writeString(out, ((Key) o).s);
            } else if (o instanceof String) {
                writeString(out, (String) o);
            } else if (o instanceof Boolean) {
                out.write(((Boolean) o) ? 0x09 : 0x08);
            } else if (o instanceof Double || o instanceof Float) {
                long bits = Double.doubleToLongBits(((Number) o).doubleValue());
                out.write(0x23); for (int s = 56; s >= 0; s -= 8) out.write((int) (bits >>> s));
            } else if (o instanceof Number) {
                long v = ((Number) o).longValue();
                if (v >= 0 && v < 256) { out.write(0x10); out.write((int) v); }
                else if (v >= 0 && v < 65536) { out.write(0x11); out.write((int) (v >> 8)); out.write((int) v); }
                else if (v >= 0 && v <= 0xffffffffL) { out.write(0x12); for (int s = 24; s >= 0; s -= 8) out.write((int) (v >>> s)); }
                else { out.write(0x13); for (int s = 56; s >= 0; s -= 8) out.write((int) (v >>> s)); }
            } else if (o instanceof byte[]) {
                byte[] b = (byte[]) o; marker(out, 0x40, b.length); out.write(b, 0, b.length);
            } else throw new IllegalArgumentException("bplist type " + o.getClass());
        }
        long tableOff = out.size();
        int offSize = tableOff < 256 ? 1 : tableOff < 65536 ? 2 : 4;
        for (long off : offsets) for (int s = (offSize - 1) * 8; s >= 0; s -= 8) out.write((int) (off >>> s));
        byte[] trailer = new byte[32];
        trailer[6] = (byte) offSize; trailer[7] = (byte) refSize;
        putLong(trailer, 8, n); putLong(trailer, 16, 0); putLong(trailer, 24, tableOff);
        out.write(trailer, 0, 32);
        return out.toByteArray();
    }

    /** Wrapper so dictionary keys are always distinct objects. */
    private static final class Key { final String s; Key(String s) { this.s = s; } }

    private static void flatten(Object o, List<Object> objs) {
        if (o instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) o;
            Map<Object, Object> wrapped = new LinkedHashMap<>();
            objs.add(wrapped);
            List<Object> keys = new ArrayList<>(), vals = new ArrayList<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                Key k = new Key(String.valueOf(e.getKey())); keys.add(k);
                Object v = wrapBox(e.getValue()); vals.add(v);
                wrapped.put(k, v);
            }
            for (Object k : keys) objs.add(k);
            for (int i = 0; i < vals.size(); i++) flattenChild(vals.get(i), objs, wrapped, (Key) keys.get(i));
        } else if (o instanceof List) {
            List<Object> copy = new ArrayList<>();
            objs.add(copy);
            List<Object> vals = new ArrayList<>();
            for (Object v : (List<?>) o) { Object w = wrapBox(v); vals.add(w); copy.add(w); }
            for (int i = 0; i < vals.size(); i++) {
                Object v = vals.get(i);
                if (v instanceof Map || v instanceof List) {
                    int at = objs.size(); flatten(v, objs); copy.set(i, objs.get(at));
                } else objs.add(v);
            }
        } else objs.add(wrapBox(o));
    }

    private static void flattenChild(Object v, List<Object> objs, Map<Object, Object> parent, Key k) {
        if (v instanceof Map || v instanceof List) {
            int at = objs.size(); flatten(v, objs); parent.put(k, objs.get(at));
        } else objs.add(v);
    }

    /** Box primitives into fresh objects so identity lookup is unique. */
    @SuppressWarnings("UnnecessaryBoxing")
    private static Object wrapBox(Object v) {
        if (v instanceof String) return new String((String) v);
        if (v instanceof Long) return new Long((Long) v);
        if (v instanceof Integer) return new Long((Integer) v);
        if (v instanceof Double) return new Double((Double) v);
        if (v instanceof Boolean) return new Boolean((Boolean) v);
        return v;
    }

    private static void marker(ByteArrayOutputStream out, int type, int len) {
        if (len < 15) out.write(type | len);
        else {
            out.write(type | 0xF);
            if (len < 256) { out.write(0x10); out.write(len); }
            else if (len < 65536) { out.write(0x11); out.write(len >> 8); out.write(len); }
            else { out.write(0x12); for (int s = 24; s >= 0; s -= 8) out.write(len >>> s); }
        }
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        boolean ascii = true; for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) ascii = false;
        if (ascii) { byte[] b = s.getBytes(StandardCharsets.US_ASCII); marker(out, 0x50, b.length); out.write(b, 0, b.length); }
        else { byte[] b = s.getBytes(StandardCharsets.UTF_16BE); marker(out, 0x60, s.length()); out.write(b, 0, b.length); }
    }

    private static void ref(ByteArrayOutputStream out, int r, int size) {
        if (size == 2) out.write(r >> 8);
        out.write(r);
    }

    private static void putLong(byte[] b, int o, long v) { for (int i = 0; i < 8; i++) b[o + i] = (byte) (v >>> (56 - 8 * i)); }

    // ---------- reader ----------
    public static Object read(byte[] d) {
        if (d == null || d.length < 40 || d[0] != 'b' || d[1] != 'p') return null;
        int t = d.length - 32;
        int offSize = d[t + 6] & 0xff, refSize = d[t + 7] & 0xff;
        int num = (int) num(d, t + 8, 8), top = (int) num(d, t + 16, 8);
        int tableOff = (int) num(d, t + 24, 8);
        int[] offs = new int[num];
        for (int i = 0; i < num; i++) offs[i] = (int) num(d, tableOff + i * offSize, offSize);
        return obj(d, offs, top, refSize, 0);
    }

    private static long num(byte[] d, int o, int n) { long v = 0; for (int i = 0; i < n; i++) v = (v << 8) | (d[o + i] & 0xff); return v; }

    private static Object obj(byte[] d, int[] offs, int i, int rs, int depth) {
        if (depth > 32) return null;
        int o = offs[i];
        int m = d[o] & 0xff, hi = m >> 4, lo = m & 0xf;
        switch (hi) {
            case 0: return lo == 9 ? Boolean.TRUE : lo == 8 ? Boolean.FALSE : null;
            case 1: { int n = 1 << lo; long v = num(d, o + 1, n); return v; }
            case 2: {
                int n = 1 << lo; long bits = num(d, o + 1, n);
                return n == 4 ? (double) Float.intBitsToFloat((int) bits) : Double.longBitsToDouble(bits);
            }
            case 3: return Double.longBitsToDouble(num(d, o + 1, 8));
            default: break;
        }
        int len = lo, p = o + 1;
        if (lo == 0xf) { int n = 1 << (d[p] & 0xf); len = (int) num(d, p + 1, n); p += 1 + n; }
        switch (hi) {
            case 4: { byte[] b = new byte[len]; System.arraycopy(d, p, b, 0, len); return b; }
            case 5: return new String(d, p, len, StandardCharsets.US_ASCII);
            case 6: return new String(d, p, len * 2, StandardCharsets.UTF_16BE);
            case 8: return num(d, p, len + 1);
            case 0xA: {
                List<Object> l = new ArrayList<>();
                for (int k = 0; k < len; k++) l.add(obj(d, offs, (int) num(d, p + k * rs, rs), rs, depth + 1));
                return l;
            }
            case 0xD: {
                Map<String, Object> mp = new LinkedHashMap<>();
                for (int k = 0; k < len; k++) {
                    Object key = obj(d, offs, (int) num(d, p + k * rs, rs), rs, depth + 1);
                    Object val = obj(d, offs, (int) num(d, p + (len + k) * rs, rs), rs, depth + 1);
                    mp.put(String.valueOf(key), val);
                }
                return mp;
            }
            default: return null;
        }
    }
}
