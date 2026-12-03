package de.atvsender;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Apple's OPACK serialization (used by the Companion protocol). */
public final class Opack {
    private Opack() {}

    public static byte[] pack(Object o) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        pack(o, b);
        return b.toByteArray();
    }

    private static void le(ByteArrayOutputStream b, long v, int n) { for (int i = 0; i < n; i++) b.write((int) (v >>> (8 * i)) & 0xff); }

    private static void pack(Object o, ByteArrayOutputStream b) {
        if (o == null) b.write(0x04);
        else if (o instanceof Boolean) b.write(((Boolean) o) ? 1 : 2);
        else if (o instanceof Double || o instanceof Float) { b.write(0x36); le(b, Double.doubleToLongBits(((Number) o).doubleValue()), 8); }
        else if (o instanceof Number) {
            long v = ((Number) o).longValue();
            if (v >= 0 && v < 0x28) b.write((int) v + 8);
            else if (v >= 0 && v <= 0xff) { b.write(0x30); le(b, v, 1); }
            else if (v >= 0 && v <= 0xffff) { b.write(0x31); le(b, v, 2); }
            else if (v >= 0 && v <= 0xffffffffL) { b.write(0x32); le(b, v, 4); }
            else { b.write(0x33); le(b, v, 8); }
        } else if (o instanceof String) {
            byte[] s = ((String) o).getBytes(StandardCharsets.UTF_8);
            if (s.length <= 0x20) b.write(0x40 + s.length);
            else if (s.length <= 0xff) { b.write(0x61); le(b, s.length, 1); }
            else if (s.length <= 0xffff) { b.write(0x62); le(b, s.length, 2); }
            else { b.write(0x64); le(b, s.length, 4); }
            b.write(s, 0, s.length);
        } else if (o instanceof byte[]) {
            byte[] s = (byte[]) o;
            if (s.length <= 0x20) b.write(0x70 + s.length);
            else if (s.length <= 0xff) { b.write(0x91); le(b, s.length, 1); }
            else if (s.length <= 0xffff) { b.write(0x92); le(b, s.length, 2); }
            else { b.write(0x93); le(b, s.length, 4); }
            b.write(s, 0, s.length);
        } else if (o instanceof List) {
            List<?> l = (List<?>) o;
            b.write(0xD0 + Math.min(l.size(), 0xF));
            for (Object x : l) pack(x, b);
            if (l.size() >= 0xF) b.write(0x03);
        } else if (o instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) o;
            b.write(0xE0 + Math.min(m.size(), 0xF));
            for (Map.Entry<?, ?> e : m.entrySet()) { pack(e.getKey(), b); pack(e.getValue(), b); }
            if (m.size() >= 0xF) b.write(0x03);
        } else throw new IllegalArgumentException("OPACK: " + o.getClass());
    }

    public static Object unpack(byte[] d) { return new Reader(d).read(); }

    private static final class Reader {
        final byte[] d; int p; final List<Object> objs = new ArrayList<>();
        Reader(byte[] d) { this.d = d; }
        long le(int n) { long v = 0; for (int i = 0; i < n; i++) v |= (long) (d[p + i] & 0xff) << (8 * i); p += n; return v; }
        byte[] take(int n) { byte[] r = Arrays.copyOfRange(d, p, p + n); p += n; return r; }

        Object read() {
            int t = d[p++] & 0xff;
            Object v; boolean add = true;
            if (t == 0x01) { v = Boolean.TRUE; add = false; }
            else if (t == 0x02) { v = Boolean.FALSE; add = false; }
            else if (t == 0x04) { v = null; add = false; }
            else if (t == 0x05) v = take(16);
            else if (t == 0x06) v = le(8);
            else if (t >= 0x08 && t <= 0x2F) { v = (long) (t - 8); add = false; }
            else if (t == 0x35) v = (double) Float.intBitsToFloat((int) le(4));
            else if (t == 0x36) v = Double.longBitsToDouble(le(8));
            else if ((t & 0xF0) == 0x30) v = le(1 << (t & 0xF));
            else if (t >= 0x40 && t <= 0x60) v = new String(take(t - 0x40), StandardCharsets.UTF_8);
            else if (t > 0x60 && t <= 0x64) v = new String(take((int) le(t & 0xF)), StandardCharsets.UTF_8);
            else if (t >= 0x70 && t <= 0x90) v = take(t - 0x70);
            else if (t >= 0x91 && t <= 0x94) v = take((int) le(1 << ((t & 0xF) - 1)));
            else if ((t & 0xF0) == 0xD0) {
                int n = t & 0xF; List<Object> l = new ArrayList<>();
                if (n == 0xF) { while ((d[p] & 0xff) != 0x03) l.add(read()); p++; }
                else for (int i = 0; i < n; i++) l.add(read());
                v = l; add = false;
            } else if ((t & 0xF0) == 0xE0) {
                int n = t & 0xF; Map<Object, Object> m = new LinkedHashMap<>();
                if (n == 0xF) { while ((d[p] & 0xff) != 0x03) { Object k = read(); m.put(k, read()); } p++; }
                else for (int i = 0; i < n; i++) { Object k = read(); m.put(k, read()); }
                v = m; add = false;
            } else if (t >= 0xA0 && t <= 0xC0) { v = objs.get(t - 0xA0); add = false; }
            else if (t >= 0xC1 && t <= 0xC4) { v = objs.get((int) le(t - 0xC0)); add = false; }
            else throw new IllegalArgumentException("OPACK type 0x" + Integer.toHexString(t));
            if (add && !containsValue(v)) objs.add(v);
            return v;
        }

        boolean containsValue(Object v) {
            for (Object o : objs) {
                if (o instanceof byte[] && v instanceof byte[]) { if (Arrays.equals((byte[]) o, (byte[]) v)) return true; }
                else if (o != null && o.equals(v)) return true;
            }
            return false;
        }
    }
}
