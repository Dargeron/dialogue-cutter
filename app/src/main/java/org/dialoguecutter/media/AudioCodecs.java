package org.dialoguecutter.media;

import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.Ac3Util;
import androidx.media3.extractor.DtsUtil;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Collections;

/** What the app knows about each kind of compressed sound. */
@UnstableApi
public final class AudioCodecs {
    private AudioCodecs() {}

    /** How sound frames of one track are laid out: {@code samples} at {@code rate} per frame. */
    static final class Frames {
        final int samples;
        final int rate;

        Frames(int samples, int rate) {
            this.samples = samples;
            this.rate = rate;
        }

        double lengthUs() {
            return samples * 1_000_000.0 / rate;
        }
    }

    /** AAC of the ordinary kinds is what the app produces itself, so it can be copied as it is. */
    public static boolean isPlainAac(Format f) {
        return aacFrames(f) != null;
    }

    /** Sound that can be stored as it is when this device has no decoder for it. */
    public static boolean canStoreUndecoded(Format f) {
        String mime = f.sampleMimeType;
        return MimeTypes.AUDIO_AC3.equals(mime)
                || MimeTypes.AUDIO_E_AC3.equals(mime)
                || MimeTypes.AUDIO_E_AC3_JOC.equals(mime)
                || MimeTypes.AUDIO_DTS.equals(mime)
                || MimeTypes.AUDIO_DTS_HD.equals(mime);
    }

    /** Name for people: "Dolby Digital", "AAC". */
    public static String name(@Nullable String mime) {
        if (mime == null) return "Unknown";
        return switch (mime) {
            case MimeTypes.AUDIO_AAC -> "AAC";
            case MimeTypes.AUDIO_AC3 -> "Dolby Digital";
            case MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus";
            case MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD";
            case MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS";
            case MimeTypes.AUDIO_DTS_HD -> "DTS-HD";
            case MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L2 -> "MP3";
            case MimeTypes.AUDIO_OPUS -> "Opus";
            case MimeTypes.AUDIO_VORBIS -> "Vorbis";
            case MimeTypes.AUDIO_FLAC -> "FLAC";
            case MimeTypes.AUDIO_RAW -> "PCM";
            default -> mime.substring(mime.indexOf('/') + 1).toUpperCase(java.util.Locale.ROOT);
        };
    }

    @Nullable
    static Frames aacFrames(Format f) {
        if (!MimeTypes.AUDIO_AAC.equals(f.sampleMimeType) || f.initializationData.isEmpty()) return null;
        try {
            Nal.Bits bits = new Nal.Bits(f.initializationData.get(0), 0);
            int type = objectType(bits);
            int rate = sampleRate(bits);
            bits.skip(4);
            if (type == 5 || type == 29) {
                // SBR doubles the output rate; frames still advance at the core rate.
                sampleRate(bits);
                type = objectType(bits);
            }
            if (type != 2 || rate <= 0) return null;
            return new Frames(bits.bits(1) == 1 ? 960 : 1024, rate);
        } catch (IOException damaged) {
            return null;
        }
    }

    private static int objectType(Nal.Bits bits) throws IOException {
        int type = bits.bits(5);
        return type == 31 ? 32 + bits.bits(6) : type;
    }

    private static int sampleRate(Nal.Bits bits) throws IOException {
        int[] rates = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
        int index = bits.bits(4);
        if (index == 15) return bits.bits(24);
        if (index >= rates.length) throw new IOException("Damaged audio header");
        return rates[index];
    }

    /** Frame layout of undecoded Dolby or DTS sound, read from its first frame. */
    static Frames framesFrom(Format f, byte[] frame, int size) throws IOException {
        int samples;
        if (f.sampleMimeType != null && f.sampleMimeType.startsWith("audio/vnd.dts")) {
            samples = DtsUtil.parseDtsAudioSampleCount(frame);
        } else {
            samples = Ac3Util.parseAc3SyncframeAudioSampleCount(ByteBuffer.wrap(frame, 0, size));
        }
        if (samples <= 0 || f.sampleRate <= 0) throw new IOException("Damaged audio frame");
        return new Frames(samples, f.sampleRate);
    }

    /** Adds the header that MP4 needs for Dolby sound, which other containers leave out. */
    static Format withMp4Header(Format f, byte[] frame) throws IOException {
        Nal.Bits bits = new Nal.Bits(frame, 2);
        Boxes b = new Boxes();
        if (MimeTypes.AUDIO_AC3.equals(f.sampleMimeType)) {
            bits.skip(16);
            int rateCode = bits.bits(2);
            int size = bits.bits(6);
            int bsid = bits.bits(5);
            int mode = bits.bits(3);
            int layout = bits.bits(3);
            if ((layout & 1) != 0 && layout != 1) bits.skip(2);
            if ((layout & 4) != 0) bits.skip(2);
            if (layout == 2) bits.skip(2);
            int lfe = bits.bits(1);
            int v = rateCode << 22 | bsid << 17 | mode << 14 | layout << 11 | lfe << 10 | size >> 1 << 5;
            b.u8(v >> 16).u16(v);
        } else if (canStoreUndecoded(f) && !f.sampleMimeType.startsWith("audio/vnd.dts")) {
            bits.skip(5);
            int words = bits.bits(11) + 1;
            int rateCode = bits.bits(2);
            int blocksCode = bits.bits(2);
            int blocks = rateCode == 3 ? 6 : new int[] {1, 2, 3, 6}[blocksCode];
            int layout = bits.bits(3);
            int lfe = bits.bits(1);
            int bsid = bits.bits(5);
            int bytes = words * 2;
            boolean dependent = frame.length > bytes + 2 && frame[bytes] == 0x0B
                    && frame[bytes + 1] == 0x77 && (frame[bytes + 2] & 0xC0) == 0x40;
            long kbps = Math.min(8191, bytes * 8L * f.sampleRate / (blocks * 256L) / 1000);
            b.u16((int) (kbps << 3));
            int v = rateCode << 22 | bsid << 17 | layout << 9 | lfe << 8 | (dependent ? 1 << 1 : 0) << 0;
            b.u8(v >> 16).u16(v);
            if (dependent) b.u8(2);
        } else {
            return f;
        }
        return f.buildUpon().setInitializationData(Collections.singletonList(b.toByteArray())).build();
    }
}
