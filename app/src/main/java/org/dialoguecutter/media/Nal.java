package org.dialoguecutter.media;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** The little of H.264 and HEVC bitstreams that cutting and storing them needs. */
final class Nal {
    static final int AVC_IDR = 5;
    static final int HEVC_BLA_N_LP = 18;
    static final int HEVC_IDR_N_LP = 20;
    static final int HEVC_CRA = 21;

    private Nal() {}

    /** Position of the first byte after the next start code at or after {@code from}, or -1. */
    static int next(byte[] d, int from, int limit) {
        // Looks at every third byte: a start code cannot hide between two values above 1.
        for (int i = from + 2; i < limit; ) {
            int b = d[i];
            if (b > 1 || b < 0) {
                i += 3;
            } else if (b == 1) {
                if (d[i - 1] == 0 && d[i - 2] == 0) return i + 1;
                i += 3;
            } else {
                i++;
            }
        }
        return -1;
    }

    /** End of the NAL unit that starts at {@code start}: the next start code, without its zeros. */
    static int end(byte[] d, int start, int limit) {
        int next = next(d, start, limit);
        if (next < 0) return limit;
        int end = next - 3;
        while (end > start && d[end - 1] == 0) end--;
        return end;
    }

    static List<byte[]> split(byte[] d, int limit) {
        List<byte[]> out = new ArrayList<>();
        for (int s = next(d, 0, limit); s >= 0; s = next(d, s, limit)) {
            int e = end(d, s, limit);
            if (e > s) out.add(java.util.Arrays.copyOfRange(d, s, e));
        }
        return out;
    }

    static int type(byte firstByte, boolean hevc) {
        return hevc ? (firstByte & 0x7E) >> 1 : firstByte & 0x1F;
    }

    /** Type of the first coded picture slice in a sample, or -1. */
    static int pictureType(byte[] d, int limit, boolean hevc) {
        for (int s = next(d, 0, limit); s >= 0 && s < limit; s = next(d, s, limit)) {
            int type = type(d[s], hevc);
            if (hevc ? type < 32 : type >= 1 && type <= 5) return type;
        }
        return -1;
    }

    /**
     * Whether decoding can begin at this sample after a cut, with nothing that came before.
     *
     * <p>In H.264 only an IDR picture is certain. HEVC also has CRA pictures, which are safe once
     * the pictures that lead up to them are dropped, and BLA pictures.
     */
    static boolean isCleanStart(byte[] d, int limit, boolean hevc) {
        int type = pictureType(d, limit, hevc);
        return hevc ? type >= 16 && type <= HEVC_CRA : type == AVC_IDR;
    }

    /**
     * Marks an HEVC CRA picture as following a cut (BLA). A decoder then restarts its picture
     * numbering, as it must when the frames before it belonged to another scene.
     */
    static void markSplice(byte[] d, int limit) {
        for (int s = next(d, 0, limit); s >= 0 && s < limit; s = next(d, s, limit)) {
            if (type(d[s], true) == HEVC_CRA) {
                d[s] = (byte) (d[s] & 0x81 | HEVC_BLA_N_LP << 1);
            }
        }
    }

    /** Removes the 0x03 bytes that keep start codes out of the payload. */
    static byte[] unescape(byte[] d) {
        byte[] out = new byte[d.length];
        int n = 0;
        int zeros = 0;
        for (byte b : d) {
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            zeros = b == 0 ? zeros + 1 : 0;
            out[n++] = b;
        }
        return java.util.Arrays.copyOf(out, n);
    }

    /** Reads bits and Exp-Golomb codes. */
    static final class Bits {
        private final byte[] d;
        private int at;

        Bits(byte[] d, int byteOffset) {
            this.d = d;
            at = byteOffset * 8;
        }

        int bits(int n) throws IOException {
            int v = 0;
            for (int i = 0; i < n; i++) {
                if (at >= d.length * 8) throw new IOException("Damaged video header");
                v = v << 1 | d[at >> 3] >> 7 - (at & 7) & 1;
                at++;
            }
            return v;
        }

        void skip(int n) {
            at += n;
        }

        int golomb() throws IOException {
            int zeros = 0;
            while (bits(1) == 0) {
                if (++zeros > 31) throw new IOException("Damaged video header");
            }
            return zeros == 0 ? 0 : (1 << zeros) - 1 + bits(zeros);
        }
    }

    /** Builds the contents of an "avcC" box from the parameter sets. */
    static byte[] avcConfiguration(List<byte[]> nals) throws IOException {
        List<byte[]> sps = new ArrayList<>();
        List<byte[]> pps = new ArrayList<>();
        for (byte[] n : nals) {
            int type = type(n[0], false);
            if (type == 7) sps.add(n);
            if (type == 8) pps.add(n);
        }
        if (sps.isEmpty() || pps.isEmpty()) throw new IOException("The H.264 headers are missing");
        Boxes b = new Boxes();
        byte[] first = sps.get(0);
        b.u8(1).u8(first[1]).u8(first[2]).u8(first[3]).u8(0xFF).u8(0xE0 | sps.size());
        for (byte[] n : sps) b.u16(n.length).bytes(n);
        b.u8(pps.size());
        for (byte[] n : pps) b.u16(n.length).bytes(n);
        int profile = first[1] & 0xFF;
        if (profile == 100 || profile == 110 || profile == 122 || profile == 144) {
            Bits bits = new Bits(unescape(first), 4);
            bits.golomb();
            int chroma = bits.golomb();
            if (chroma == 3) bits.skip(1);
            b.u8(0xFC | chroma).u8(0xF8 | bits.golomb()).u8(0xF8 | bits.golomb()).u8(0);
        }
        return b.toByteArray();
    }

    /** Builds the contents of an "hvcC" box from the parameter sets. */
    static byte[] hevcConfiguration(List<byte[]> nals) throws IOException {
        byte[] sps = null;
        for (byte[] n : nals) if (sps == null && type(n[0], true) == 33) sps = unescape(n);
        if (sps == null) throw new IOException("The HEVC headers are missing");
        Bits bits = new Bits(sps, 2);
        bits.skip(4);
        int subLayers = bits.bits(3);
        int nested = bits.bits(1);
        byte[] profile = java.util.Arrays.copyOfRange(sps, 3, 15);
        bits.skip(96);
        int[] present = new int[subLayers];
        for (int i = 0; i < subLayers; i++) present[i] = bits.bits(2);
        if (subLayers > 0) bits.skip(2 * (8 - subLayers));
        for (int p : present) bits.skip(((p & 2) != 0 ? 88 : 0) + ((p & 1) != 0 ? 8 : 0));
        bits.golomb();
        int chroma = bits.golomb();
        if (chroma == 3) bits.skip(1);
        bits.golomb();
        bits.golomb();
        if (bits.bits(1) == 1) for (int i = 0; i < 4; i++) bits.golomb();
        int luma = bits.golomb();
        int chromaDepth = bits.golomb();

        Boxes b = new Boxes();
        b.u8(1).bytes(profile);
        b.u16(0xF000).u8(0xFC).u8(0xFC | chroma).u8(0xF8 | luma).u8(0xF8 | chromaDepth);
        b.u16(0).u8((subLayers + 1) << 3 | nested << 2 | 3);
        int[] types = {32, 33, 34, 39};
        int arrays = 0;
        for (int t : types) if (count(nals, t) > 0) arrays++;
        b.u8(arrays);
        for (int t : types) {
            int count = count(nals, t);
            if (count == 0) continue;
            b.u8((t == 39 ? 0 : 0x80) | t).u16(count);
            for (byte[] n : nals) if (type(n[0], true) == t) b.u16(n.length).bytes(n);
        }
        return b.toByteArray();
    }

    private static int count(List<byte[]> nals, int type) {
        int n = 0;
        for (byte[] nal : nals) if (type(nal[0], true) == type) n++;
        return n;
    }
}
