package org.dialoguecutter.media;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Writes an MP4 file straight into an open file.
 *
 * <p>Android's MediaMuxer cannot do what this app needs: it measures time in its own way (a track
 * that starts late is moved to zero), refuses Dolby and DTS sound, and does not report how long a
 * piece really is. This writer places every sample exactly where it is told to.
 *
 * <p>Samples may be written in any interleaving, in decoding order within a track. The file has no
 * index until {@link #finish} is called, so an interrupted export can never pass for a movie.
 */
@UnstableApi
public final class Mp4Writer {
    /** Clock for video. Divides evenly by all common frame rates and lasts 13 hours in 32 bits. */
    static final int VIDEO_CLOCK = 90_000;
    private static final int MOVIE_CLOCK = 90_000;
    private static final int BUFFER = 1024 * 1024;

    private final FileChannel channel;
    private final ByteBuffer buffer = ByteBuffer.allocateDirect(BUFFER);
    private final List<Track> tracks = new ArrayList<>();
    private final long dataStart;
    private long position;
    private Track lastTrack;
    private boolean finished;

    public Mp4Writer(FileChannel channel) throws IOException {
        this.channel = channel;
        channel.truncate(0);
        channel.position(0);
        Boxes b = new Boxes();
        int ftyp = b.open("ftyp");
        b.ascii("isom").u32(512).ascii("isom").ascii("iso2").ascii("mp41");
        b.close(ftyp);
        dataStart = b.length();
        // The size is filled in at the end; until then this is not a readable movie.
        b.u32(1).ascii("mdat").u64(0);
        put(b.array(), 0, b.length());
    }

    /** One track, and the table of its samples. */
    public final class Track {
        final Format format;
        final boolean video;
        final boolean hevc;
        final boolean avc;
        final int clock;
        private byte[] configuration;

        private int count;
        private int[] sizes = new int[4096];
        private long[] times = new long[4096];
        private int[] keys = new int[256];
        private int keyCount;
        private long[] chunkOffsets = new long[1024];
        private int[] chunkSamples = new int[1024];
        private int chunkCount;
        private long endTime;

        private Track(Format format, int clock) throws IOException {
            this.format = format;
            this.clock = clock;
            video = MimeTypes.isVideo(format.sampleMimeType);
            hevc = MimeTypes.VIDEO_H265.equals(format.sampleMimeType);
            avc = MimeTypes.VIDEO_H264.equals(format.sampleMimeType);
            if (avc) configuration = Nal.avcConfiguration(parameterSets(format));
            if (hevc) configuration = Nal.hevcConfiguration(parameterSets(format));
        }

        /**
         * Adds a sample.
         *
         * @param time when it is presented, on this track's clock
         * @param duration how long it lasts on that clock; only the last one of the track matters
         */
        public void write(byte[] data, int size, long time, long duration, boolean key)
                throws IOException {
            if (finished) throw new IllegalStateException("Already finished");
            if (lastTrack != this || position - chunkOffsets[chunkCount - 1] > BUFFER) {
                if (chunkCount == chunkOffsets.length) {
                    chunkOffsets = Arrays.copyOf(chunkOffsets, chunkCount * 2);
                    chunkSamples = Arrays.copyOf(chunkSamples, chunkCount * 2);
                }
                chunkOffsets[chunkCount] = position;
                chunkSamples[chunkCount++] = 0;
                lastTrack = this;
            }
            int written = avc || hevc ? putNals(data, size) : putPlain(data, size);
            if (count == sizes.length) {
                sizes = Arrays.copyOf(sizes, count * 2);
                times = Arrays.copyOf(times, count * 2);
            }
            if (key && video) {
                if (keyCount == keys.length) keys = Arrays.copyOf(keys, keyCount * 2);
                keys[keyCount++] = count + 1;
            }
            sizes[count] = written;
            times[count++] = time;
            chunkSamples[chunkCount - 1]++;
            endTime = Math.max(endTime, time + duration);
        }

        /** Makes the last sample last until {@code time}. */
        void endAt(long time) {
            if (count > 0) endTime = Math.max(time, times[count - 1] + 1);
        }

        public int sampleCount() {
            return count;
        }

        private long averageBitrate() {
            long bytes = 0;
            for (int i = 0; i < count; i++) bytes += sizes[i];
            return endTime <= 0 ? 0 : bytes * 8 * clock / endTime;
        }

        private int putPlain(byte[] data, int size) throws IOException {
            put(data, 0, size);
            return size;
        }

        /** MP4 stores a length before each NAL unit where the extractor gives start codes. */
        private int putNals(byte[] data, int size) throws IOException {
            int total = 0;
            for (int s = Nal.next(data, 0, size); s >= 0 && s < size; ) {
                int following = Nal.next(data, s, size);
                int end = following < 0 ? size : following - 3;
                while (end > s && following >= 0 && data[end - 1] == 0) end--;
                if (end > s) {
                    putInt(end - s);
                    put(data, s, end - s);
                    total += 4 + end - s;
                }
                s = following;
            }
            return total;
        }
    }

    public Track addVideo(Format format) throws IOException {
        Track t = new Track(format, VIDEO_CLOCK);
        tracks.add(t);
        return t;
    }

    /** @param clock usually the sample rate, so that audio positions are exact */
    public Track addAudio(Format format, int clock) throws IOException {
        Track t = new Track(format, clock);
        tracks.add(t);
        return t;
    }

    static List<byte[]> parameterSets(Format format) {
        List<byte[]> nals = new ArrayList<>();
        for (byte[] csd : format.initializationData) nals.addAll(Nal.split(csd, csd.length));
        return nals;
    }

    private void put(byte[] data, int offset, int length) throws IOException {
        position += length;
        while (length > 0) {
            if (!buffer.hasRemaining()) flush();
            int n = Math.min(length, buffer.remaining());
            buffer.put(data, offset, n);
            offset += n;
            length -= n;
        }
    }

    private void putInt(int v) throws IOException {
        if (buffer.remaining() < 4) flush();
        buffer.putInt(v);
        position += 4;
    }

    private void flush() throws IOException {
        buffer.flip();
        while (buffer.hasRemaining()) channel.write(buffer);
        buffer.clear();
    }

    public long bytesWritten() {
        return position;
    }

    /** Writes the index and completes the file. */
    public void finish() throws IOException {
        long dataEnd = position;
        List<Track> used = new ArrayList<>();
        for (Track t : tracks) if (t.count > 0) used.add(t);
        Boxes moov = moov(used, dataEnd > 0xFFFF0000L);
        put(moov.array(), 0, moov.length());
        flush();
        ByteBuffer size = ByteBuffer.allocate(8);
        size.putLong(dataEnd - dataStart).flip();
        while (size.hasRemaining()) channel.write(size, dataStart + 8 + size.position());
        channel.force(true);
        finished = true;
    }

    private static Boxes moov(List<Track> tracks, boolean bigOffsets) throws IOException {
        Boxes b = new Boxes();
        int moov = b.open("moov");
        long longest = 0;
        for (Track t : tracks) longest = Math.max(longest, rescale(t.endTime, t.clock));
        int mvhd = b.open("mvhd", longest > 0xFFFFFFFFL ? 1 : 0, 0);
        dates(b, longest).u32(MOVIE_CLOCK);
        duration(b, longest);
        b.u32(0x10000).u16(0x100).zeros(10);
        matrix(b, 0, 0, 0);
        b.zeros(24).u32(tracks.size() + 1);
        b.close(mvhd);
        boolean firstAudio = true;
        for (int i = 0; i < tracks.size(); i++) {
            Track t = tracks.get(i);
            trak(b, t, i + 1, t.video || firstAudio, bigOffsets);
            if (!t.video) firstAudio = false;
        }
        b.close(moov);
        return b;
    }

    private static long rescale(long time, int clock) {
        return Math.round(time * (double) MOVIE_CLOCK / clock);
    }

    /** Creation and modification dates, which are left unknown. */
    private static Boxes dates(Boxes b, long longest) {
        return b.zeros(longest > 0xFFFFFFFFL ? 16 : 8);
    }

    private static void duration(Boxes b, long d) {
        if (d > 0xFFFFFFFFL) b.u64(d); else b.u32(d);
    }

    private static void matrix(Boxes b, int rotation, int width, int height) {
        int one = 0x10000;
        int last = 0x40000000;
        switch (rotation) {
            case 90 -> b.u32(0).u32(one).u32(0).u32(-one).u32(0).u32(0).u32((long) height << 16).u32(0);
            case 180 -> b.u32(-one).u32(0).u32(0).u32(0).u32(-one).u32(0)
                    .u32((long) width << 16).u32((long) height << 16);
            case 270 -> b.u32(0).u32(-one).u32(0).u32(one).u32(0).u32(0).u32(0).u32((long) width << 16);
            default -> b.u32(one).u32(0).u32(0).u32(0).u32(one).u32(0).u32(0).u32(0);
        }
        b.u32(last);
    }

    private static void trak(Boxes b, Track t, int id, boolean enabled, boolean bigOffsets)
            throws IOException {
        // Decoding times are the presentation times in rising order. Where pictures are decoded
        // out of order that puts some before their own decoding time, so all are moved later by
        // `shift`, and an edit list moves them back.
        long[] decode = Arrays.copyOf(t.times, t.count);
        Arrays.sort(decode);
        long first = decode[0];
        long shift = 0;
        for (int i = 0; i < t.count; i++) shift = Math.max(shift, decode[i] - t.times[i]);
        long mediaLength = t.endTime - first;
        long emptyStart = Math.max(0, first);
        long mediaStart = shift + Math.max(0, -first);
        long shown = rescale(t.endTime - emptyStart, t.clock);
        long trackLength = rescale(emptyStart, t.clock) + shown;

        int trak = b.open("trak");
        boolean big = trackLength > 0xFFFFFFFFL;
        int tkhd = b.open("tkhd", big ? 1 : 0, enabled ? 3 : 2);
        dates(b, trackLength).u32(id).u32(0);
        duration(b, trackLength);
        b.zeros(8).u16(0).u16(t.video ? 0 : 1).u16(t.video ? 0 : 0x100).u16(0);
        Format f = t.format;
        matrix(b, t.video ? f.rotationDegrees : 0, f.width, f.height);
        if (t.video) {
            float ratio = f.pixelWidthHeightRatio > 0 ? f.pixelWidthHeightRatio : 1;
            b.u32(Math.round((double) f.width * ratio * 65536)).u32((long) f.height << 16);
        } else {
            b.zeros(8);
        }
        b.close(tkhd);

        if (emptyStart > 0 || mediaStart > 0) {
            int edts = b.open("edts");
            int elst = b.open("elst", 1, 0);
            b.u32(emptyStart > 0 ? 2 : 1);
            if (emptyStart > 0) b.u64(rescale(emptyStart, t.clock)).u64(-1).u32(0x10000);
            b.u64(shown).u64(mediaStart).u32(0x10000);
            b.close(elst);
            b.close(edts);
        }

        int mdia = b.open("mdia");
        int mdhd = b.open("mdhd", mediaLength > 0xFFFFFFFFL ? 1 : 0, 0);
        dates(b, mediaLength).u32(t.clock);
        duration(b, mediaLength);
        b.u16(language(f.language)).u16(0);
        b.close(mdhd);
        int hdlr = b.open("hdlr", 0, 0);
        String name = f.label != null ? f.label : t.video ? "Video" : "Audio";
        b.u32(0).ascii(t.video ? "vide" : "soun").zeros(12).ascii(name).u8(0);
        b.close(hdlr);
        if (f.language != null && f.language.length() > 3) {
            int elng = b.open("elng", 0, 0);
            b.ascii(f.language).u8(0);
            b.close(elng);
        }
        int minf = b.open("minf");
        if (t.video) {
            int vmhd = b.open("vmhd", 0, 1);
            b.zeros(8);
            b.close(vmhd);
        } else {
            int smhd = b.open("smhd", 0, 0);
            b.zeros(4);
            b.close(smhd);
        }
        int dinf = b.open("dinf");
        int dref = b.open("dref", 0, 0);
        b.u32(1);
        b.close(b.open("url ", 0, 1));
        b.close(dref);
        b.close(dinf);

        int stbl = b.open("stbl");
        int stsd = b.open("stsd", 0, 0);
        b.u32(1);
        if (t.video) videoEntry(b, t); else audioEntry(b, t);
        b.close(stsd);
        timeTables(b, t, decode, shift);
        sampleTables(b, t, bigOffsets);
        b.close(stbl);
        b.close(minf);
        b.close(mdia);
        b.close(trak);
    }

    private static void timeTables(Boxes b, Track t, long[] decode, long shift) {
        int stts = b.open("stts", 0, 0);
        int countAt = b.length();
        b.u32(0);
        int runs = 0;
        for (int i = 0; i < t.count; ) {
            long delta = delta(t, decode, i);
            int from = i;
            while (i < t.count && delta(t, decode, i) == delta) i++;
            b.u32(i - from).u32(delta);
            runs++;
        }
        b.patch32(countAt, runs);
        b.close(stts);

        if (shift > 0) {
            int ctts = b.open("ctts", 0, 0);
            countAt = b.length();
            b.u32(0);
            runs = 0;
            for (int i = 0; i < t.count; ) {
                long offset = t.times[i] + shift - decode[i];
                int from = i;
                while (i < t.count && t.times[i] + shift - decode[i] == offset) i++;
                b.u32(i - from).u32(offset);
                runs++;
            }
            b.patch32(countAt, runs);
            b.close(ctts);
        }
    }

    private static long delta(Track t, long[] decode, int i) {
        return (i + 1 < t.count ? decode[i + 1] : t.endTime) - decode[i];
    }

    private static void sampleTables(Boxes b, Track t, boolean bigOffsets) {
        if (t.video) {
            int stss = b.open("stss", 0, 0);
            b.u32(t.keyCount);
            for (int i = 0; i < t.keyCount; i++) b.u32(t.keys[i]);
            b.close(stss);
        }
        int stsc = b.open("stsc", 0, 0);
        int countAt = b.length();
        b.u32(0);
        int runs = 0;
        for (int i = 0; i < t.chunkCount; i++) {
            if (i > 0 && t.chunkSamples[i] == t.chunkSamples[i - 1]) continue;
            b.u32(i + 1).u32(t.chunkSamples[i]).u32(1);
            runs++;
        }
        b.patch32(countAt, runs);
        b.close(stsc);
        int stsz = b.open("stsz", 0, 0);
        b.u32(0).u32(t.count);
        for (int i = 0; i < t.count; i++) b.u32(t.sizes[i]);
        b.close(stsz);
        int stco = b.open(bigOffsets ? "co64" : "stco", 0, 0);
        b.u32(t.chunkCount);
        for (int i = 0; i < t.chunkCount; i++) {
            if (bigOffsets) b.u64(t.chunkOffsets[i]); else b.u32(t.chunkOffsets[i]);
        }
        b.close(stco);
    }

    private static void videoEntry(Boxes b, Track t) {
        Format f = t.format;
        int entry = b.open(t.hevc ? "hvc1" : "avc1");
        b.zeros(6).u16(1).zeros(16).u16(f.width).u16(f.height);
        b.u32(0x480000).u32(0x480000).u32(0).u16(1).zeros(32).u16(0x18).u16(0xFFFF);
        int config = b.open(t.hevc ? "hvcC" : "avcC");
        b.bytes(t.configuration);
        b.close(config);
        color(b, f.colorInfo);
        float ratio = f.pixelWidthHeightRatio;
        if (ratio > 0 && Math.abs(ratio - 1) > 0.001f) {
            int pasp = b.open("pasp");
            // Media3 gives 1.3333334; the usual shapes are ratios of small numbers such as 4 to 3.
            int below = 1;
            while (below < 2000 && Math.abs(Math.round(ratio * below) / (double) below - ratio) > 1e-5) below++;
            b.u32(Math.round(ratio * below)).u32(below);
            b.close(pasp);
        }
        b.close(entry);
    }

    private static void color(Boxes b, @Nullable ColorInfo c) {
        if (c == null || !c.isDataSpaceValid()) return;
        int colr = b.open("colr");
        b.ascii("nclx");
        switch (c.colorSpace) {
            case C.COLOR_SPACE_BT2020 -> b.u16(9);
            case C.COLOR_SPACE_BT601 -> b.u16(6);
            default -> b.u16(1);
        }
        switch (c.colorTransfer) {
            case C.COLOR_TRANSFER_ST2084 -> b.u16(16);
            case C.COLOR_TRANSFER_HLG -> b.u16(18);
            case C.COLOR_TRANSFER_SRGB -> b.u16(13);
            case C.COLOR_TRANSFER_GAMMA_2_2 -> b.u16(4);
            case C.COLOR_TRANSFER_LINEAR -> b.u16(8);
            default -> b.u16(c.colorSpace == C.COLOR_SPACE_BT601 ? 6 : 1);
        }
        switch (c.colorSpace) {
            case C.COLOR_SPACE_BT2020 -> b.u16(9);
            case C.COLOR_SPACE_BT601 -> b.u16(6);
            default -> b.u16(1);
        }
        b.u8(c.colorRange == C.COLOR_RANGE_FULL ? 0x80 : 0);
        b.close(colr);
        byte[] hdr = c.hdrStaticInfo;
        if (hdr == null || hdr.length != 25) return;
        // Android keeps this little-endian as R, G, B; the box wants big-endian G, B, R.
        int mdcv = b.open("mdcv");
        for (int primary : new int[] {1, 2, 0}) b.u16(le(hdr, primary * 2)).u16(le(hdr, primary * 2 + 1));
        b.u16(le(hdr, 6)).u16(le(hdr, 7)).u32(le(hdr, 8) * 10_000L).u32(le(hdr, 9));
        b.close(mdcv);
        int clli = b.open("clli");
        b.u16(le(hdr, 10)).u16(le(hdr, 11));
        b.close(clli);
    }

    private static int le(byte[] d, int index) {
        return d[1 + index * 2] & 0xFF | (d[2 + index * 2] & 0xFF) << 8;
    }

    private static void audioEntry(Boxes b, Track t) throws IOException {
        Format f = t.format;
        String mime = f.sampleMimeType == null ? "" : f.sampleMimeType;
        boolean ac3 = mime.equals(MimeTypes.AUDIO_AC3);
        boolean eac3 = mime.equals(MimeTypes.AUDIO_E_AC3) || mime.equals(MimeTypes.AUDIO_E_AC3_JOC);
        int entry = b.open(ac3 ? "ac-3" : eac3 ? "ec-3" : "mp4a");
        b.zeros(6).u16(1).zeros(8).u16(f.channelCount).u16(16).zeros(4);
        b.u32(f.sampleRate < 65536 ? (long) f.sampleRate << 16 : 0);
        if (ac3 || eac3) {
            int box = b.open(ac3 ? "dac3" : "dec3");
            b.bytes(f.initializationData.get(0));
            b.close(box);
        } else {
            byte[] config = f.initializationData.isEmpty() ? new byte[0] : f.initializationData.get(0);
            boolean aac = mime.equals(MimeTypes.AUDIO_AAC);
            if (aac && config.length == 0) throw new IOException("The AAC header is missing");
            if (!aac && !mime.startsWith("audio/vnd.dts")) throw new IOException("Cannot store " + mime);
            int esds = b.open("esds", 0, 0);
            int specific = aac ? 2 + config.length : 0;
            b.u8(3).u8(3 + 2 + 13 + specific + 3).u16(0).u8(0);
            b.u8(4).u8(13 + specific).u8(aac ? 0x40 : 0xA9).u8(0x15).zeros(3);
            long rate = t.averageBitrate();
            b.u32(rate).u32(rate);
            if (aac) b.u8(5).u8(config.length).bytes(config);
            b.u8(6).u8(1).u8(2);
            b.close(esds);
        }
        b.close(entry);
    }

    private static int language(@Nullable String tag) {
        String iso = "und";
        if (tag != null) {
            try {
                String three = Locale.forLanguageTag(tag.replace('_', '-')).getISO3Language();
                if (three.matches("[a-z]{3}")) iso = three;
            } catch (java.util.MissingResourceException unknown) {
                if (tag.matches("[a-z]{3}")) iso = tag;
            }
        }
        return iso.charAt(0) - 0x60 << 10 | iso.charAt(1) - 0x60 << 5 | iso.charAt(2) - 0x60;
    }
}
