package org.dialoguecutter.media;

import android.net.Uri;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** What there is to know about a movie before cutting it. */
@UnstableApi
public final class MovieInfo {
    /** What happens to a sound track in an export. */
    public enum Handling {
        /** Already AAC: copied without loss. */
        COPIED,
        /** Decoded and stored as AAC, which every player can play. */
        CONVERTED,
        /** This device cannot decode it, so it is stored as it is. */
        KEPT_UNDECODED,
        /** It can be neither decoded nor stored. */
        UNUSABLE
    }

    public static final class Sound {
        public final int track;
        public final Handling handling;
        public final String description;

        Sound(int track, Handling handling, String description) {
            this.track = track;
            this.handling = handling;
            this.description = description;
        }
    }

    public final long durationUs;
    public final long fileSize;
    /** Size as shown, after any rotation. */
    public final int width;
    public final int height;
    public final String videoMime;
    public final float frameRate;
    /** Average bits per second of the picture, estimated if the file does not say. */
    public final long videoBitrate;
    public final List<Sound> sounds;
    /** Times of all keyframes in the file's index; empty if it has none. */
    public final long[] keyframesUs;
    /** Whether the picture can be cut without re-encoding. */
    public final boolean canCopyPicture;

    MovieInfo(long durationUs, long fileSize, int width, int height, String videoMime,
            float frameRate, long videoBitrate, List<Sound> sounds, long[] keyframesUs,
            boolean canCopyPicture) {
        this.durationUs = durationUs;
        this.fileSize = fileSize;
        this.width = width;
        this.height = height;
        this.videoMime = videoMime;
        this.frameRate = frameRate;
        this.videoBitrate = videoBitrate;
        this.sounds = sounds;
        this.keyframesUs = keyframesUs;
        this.canCopyPicture = canCopyPicture;
    }

    public long frameUs() {
        return Math.round(1_000_000 / (double) frameRate);
    }

    /** A file name in the form that Media3 guesses formats from. */
    public static Uri nameUri(String fileName) {
        return new Uri.Builder().appendPath(fileName).build();
    }

    /** Reads a movie's headers and its first pictures. Takes well under a second. */
    public static MovieInfo read(MediaFile file, Uri name) throws IOException {
        SourceReader reader = new SourceReader(file, name);
        SourceReader.Track video = video(reader);
        long duration = reader.durationUs();
        if (duration == C.TIME_UNSET || duration <= 0) {
            throw new IOException("The file does not say how long the movie is, so it cannot be cut.");
        }
        if (!reader.isSeekable()) {
            throw new IOException("This file has no index, so scenes in it cannot be found. Save it again "
                    + "with a program such as MKVToolNix and choose the new file.");
        }
        Format f = video.format;
        boolean turned = f.rotationDegrees == 90 || f.rotationDegrees == 270;
        float ratio = f.pixelWidthHeightRatio > 0 ? f.pixelWidthHeightRatio : 1;
        int shownWidth = Math.round(f.width * ratio);

        List<Sound> sounds = new ArrayList<>();
        long soundBits = 0;
        for (SourceReader.Track t : reader.tracks()) {
            if (t.type != C.TRACK_TYPE_AUDIO) continue;
            sounds.add(new Sound(t.index, handling(t.format), describe(t.format)));
            soundBits += t.format.bitrate > 0 ? t.format.bitrate
                    : AudioCodecs.isPlainAac(t.format) ? 160_000 : 500_000;
        }
        long total = file.size * 8_000_000 / duration;
        long bitrate = f.bitrate > 0 ? f.bitrate : Math.max(total / 2, total - soundBits);

        return new MovieInfo(duration, file.size, turned ? f.height : shownWidth,
                turned ? shownWidth : f.height, f.sampleMimeType, frameRate(reader, video), bitrate,
                sounds, keyframes(reader, duration),
                SourceReader.canCopyVideo(f));
    }

    public static SourceReader.Track video(SourceReader reader) throws IOException {
        for (SourceReader.Track t : reader.tracks()) if (t.type == C.TRACK_TYPE_VIDEO) return t;
        throw new IOException("There is no picture in this file.");
    }

    @Nullable
    public static SourceReader.Track track(SourceReader reader, int index) {
        for (SourceReader.Track t : reader.tracks()) if (t.index == index) return t;
        return null;
    }

    private static float frameRate(SourceReader reader, SourceReader.Track video) throws IOException {
        if (video.format.frameRate > 1 && video.format.frameRate < 241) return video.format.frameRate;
        reader.select(video.index);
        reader.seekTo(0);
        long[] times = new long[60];
        int n = 0;
        SourceReader.Sample s;
        while (n < times.length && (s = reader.next()) != null) times[n++] = s.timeUs;
        if (n < 10) return 25;
        Arrays.sort(times, 0, n);
        double rate = (n - 1) * 1e6 / Math.max(1, times[n - 1] - times[0]);
        return rate > 1 && rate < 241 ? (float) rate : 25;
    }

    private static long[] keyframes(SourceReader reader, long duration) {
        if (!reader.isSeekable()) return new long[0];
        long[] found = new long[1024];
        int n = 0;
        for (long t = 0; t < duration && n < 1_000_000; ) {
            long next = reader.nextIndexedKeyframeUs(t);
            if (n == 0 || next > found[n - 1]) {
                if (n == found.length) found = Arrays.copyOf(found, n * 2);
                found[n++] = next;
            }
            t = Math.max(t, next) + 1;
            if (next < t - 1) break;
        }
        return Arrays.copyOf(found, n);
    }

    private static Handling handling(Format f) {
        if (AudioCodecs.isPlainAac(f)) return Handling.COPIED;
        if (canDecode(f)) return Handling.CONVERTED;
        return AudioCodecs.canStoreUndecoded(f) ? Handling.KEPT_UNDECODED : Handling.UNUSABLE;
    }

    private static boolean canDecode(Format f) {
        try {
            return !MediaCodecUtil.getDecoderInfosSoftMatch(
                    MediaCodecSelector.DEFAULT, f, false, false).isEmpty();
        } catch (MediaCodecUtil.DecoderQueryException e) {
            return false;
        }
    }

    /** "English, Dolby Digital 5.1, Commentary". */
    private static String describe(Format f) {
        StringBuilder b = new StringBuilder();
        String language = f.language == null || f.language.equals("und") ? ""
                : Locale.forLanguageTag(f.language).getDisplayName(Locale.ENGLISH);
        b.append(language.isEmpty() ? "Unknown language" : language);
        b.append(", ").append(AudioCodecs.name(f.sampleMimeType));
        String layout = switch (f.channelCount) {
            case 1 -> " mono";
            case 2 -> " stereo";
            case 6 -> " 5.1";
            case 8 -> " 7.1";
            default -> f.channelCount > 0 ? " " + f.channelCount + " channels" : "";
        };
        b.append(layout);
        if (f.label != null && !f.label.trim().isEmpty()) b.append(", ").append(f.label.trim());
        return b.toString();
    }
}
