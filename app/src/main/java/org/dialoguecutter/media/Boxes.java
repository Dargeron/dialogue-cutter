package org.dialoguecutter.media;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** A growing big-endian buffer in which MP4 boxes can be nested. */
final class Boxes {
    private byte[] d = new byte[4096];
    private int n;

    private void ensure(int extra) {
        if (n + extra > d.length) d = Arrays.copyOf(d, Math.max(n + extra, d.length * 2));
    }

    Boxes u8(int v) {
        ensure(1);
        d[n++] = (byte) v;
        return this;
    }

    Boxes u16(int v) {
        return u8(v >> 8).u8(v);
    }

    Boxes u32(long v) {
        ensure(4);
        d[n++] = (byte) (v >> 24);
        d[n++] = (byte) (v >> 16);
        d[n++] = (byte) (v >> 8);
        d[n++] = (byte) v;
        return this;
    }

    Boxes u64(long v) {
        return u32(v >>> 32).u32(v);
    }

    Boxes zeros(int count) {
        ensure(count);
        Arrays.fill(d, n, n + count, (byte) 0);
        n += count;
        return this;
    }

    Boxes bytes(byte[] b) {
        ensure(b.length);
        System.arraycopy(b, 0, d, n, b.length);
        n += b.length;
        return this;
    }

    Boxes ascii(String s) {
        return bytes(s.getBytes(StandardCharsets.UTF_8));
    }

    /** Opens a box; the result goes to {@link #close}. */
    int open(String type) {
        int at = n;
        u32(0).ascii(type);
        return at;
    }

    /** Opens a box that starts with a version and flags. */
    int open(String type, int version, int flags) {
        int at = open(type);
        u8(version).u8(flags >> 16).u16(flags);
        return at;
    }

    void close(int at) {
        int end = n;
        n = at;
        u32(end - at);
        n = end;
    }

    int length() {
        return n;
    }

    /** Overwrites a number written earlier. */
    void patch32(int at, long v) {
        int end = n;
        n = at;
        u32(v);
        n = end;
    }

    byte[] array() {
        return d;
    }

    byte[] toByteArray() {
        return Arrays.copyOf(d, n);
    }
}
