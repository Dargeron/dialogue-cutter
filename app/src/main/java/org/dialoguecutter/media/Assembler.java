package org.dialoguecutter.media;

import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.dialoguecutter.cut.AudioSlots;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.Span;

/**
 * Puts the shorter movie together in a single pass: picture from the encoded pieces or straight
 * from the source, sound copied from the source or from converted tracks, all placed by the plan.
 */
@UnstableApi
public final class Assembler implements Closeable {
    /** Where one sound track of the result comes from. */
    public static final class Sound {
        /** Track of the source to copy, or null when {@link #spool} is used. */
        @Nullable final SourceReader.Track source;
        /** Converted sound, or null when the source is copied. */
        @Nullable final File spool;

        private Sound(@Nullable SourceReader.Track source, @Nullable File spool) {
            this.source = source;
            this.spool = spool;
        }

        public static Sound copied(SourceReader.Track track) {
            return new Sound(track, null);
        }

        public static Sound converted(File spool) {
            return new Sound(null, spool);
        }
    }

    /** Interleaved sound may lag this far behind the picture in a badly made file. */
    private static final long INTERLEAVE_US = 10_000_000;

    private final CutPlan plan;
    private final Mp4Writer writer;
    private final List<Feed> feeds = new ArrayList<>();
    private final List<Closeable> open = new ArrayList<>();
    private Mp4Writer.Track videoTrack;

    /** Something that delivers samples in output order. */
    private interface Feed {
        /** Output time of the sample that is ready, or {@link Long#MAX_VALUE} at the end. */
        long timeUs();

        /** Writes the ready sample and prepares the next one. */
        void write() throws IOException;
    }

    private Assembler(CutPlan plan, FileChannel target) throws IOException {
        this.plan = plan;
        writer = new Mp4Writer(target);
    }

    /** Copies the picture from the source. {@code plan} must come from {@link QuickPlan#find}. */
    public static Assembler copyingVideo(CutPlan plan, SourceReader source, SourceReader.Track video,
            long frameUs, List<Sound> sounds, FileChannel target) throws IOException {
        Assembler a = new Assembler(plan, target);
        a.videoTrack = a.writer.addVideo(video.format);
        a.addSounds(source, video, frameUs, sounds);
        return a;
    }

    /** Takes the picture from encoded pieces that follow each other without gaps. */
    public static Assembler withEncodedVideo(CutPlan plan, List<File> pieces, long[] pieceStartsUs,
            long frameUs, SourceReader source, List<Sound> sounds, FileChannel target)
            throws IOException {
        Assembler a = new Assembler(plan, target);
        try {
            PieceFeed video = a.new PieceFeed(pieces, pieceStartsUs, frameUs);
            a.open.add(video);
            a.feeds.add(video);
            a.addSounds(source, null, frameUs, sounds);
        } catch (IOException | RuntimeException e) {
            a.close();
            throw e;
        }
        return a;
    }

    private void addSounds(SourceReader source, @Nullable SourceReader.Track video, long frameUs,
            List<Sound> sounds) throws IOException {
        SourceFeed copied = new SourceFeed(source, video, frameUs);
        for (Sound s : sounds) {
            if (s.source != null) {
                copied.add(s.source);
            } else {
                SoundFeed feed = new SoundFeed(s.spool);
                open.add(feed);
                feeds.add(feed);
            }
        }
        if (video != null || copied.hasSound()) {
            copied.start();
            feeds.add(copied);
        }
    }

    /** Writes everything and completes the file. */
    public void run(Task task) throws IOException {
        double length = Math.max(1, plan.outputUs());
        int n = 0;
        while (true) {
            Feed first = null;
            for (Feed f : feeds) {
                if (f.timeUs() != Long.MAX_VALUE && (first == null || f.timeUs() < first.timeUs())) first = f;
            }
            if (first == null) break;
            // Runs of one track are cheaper to write and to read back.
            long until = first.timeUs() + 250_000;
            while (first.timeUs() < until) first.write();
            if ((++n & 15) == 0) {
                task.check();
                task.progress(Math.min(1, first.timeUs() == Long.MAX_VALUE ? 1 : first.timeUs() / length));
            }
        }
        task.check();
        if (videoTrack == null || videoTrack.sampleCount() == 0) {
            throw new IOException("No picture was found in the kept parts of the movie.");
        }
        videoTrack.endAt(videoTicks(plan.outputUs()));
        writer.finish();
    }

    public long bytesWritten() {
        return writer.bytesWritten();
    }

    @Override
    public void close() throws IOException {
        for (Closeable c : open) c.close();
    }

    private static long videoTicks(long us) {
        return Math.round(us * (Mp4Writer.VIDEO_CLOCK / 1e6));
    }

    private void writeVideo(byte[] data, int size, long outputUs, long frameUs, boolean key)
            throws IOException {
        // The first picture may begin a few milliseconds into the first stretch. Show it from the
        // start, so that no player opens on a blank frame.
        long time = videoTrack.sampleCount() == 0 ? 0 : videoTicks(outputUs);
        videoTrack.write(data, size, time, videoTicks(frameUs), key);
    }

    /** Copies samples of the source that belong to the kept stretches. */
    private final class SourceFeed implements Feed {
        private final SourceReader source;
        @Nullable private final SourceReader.Track video;
        private final long frameUs;
        private final boolean hevc;
        private final List<Copy> copies = new ArrayList<>();
        private int span = -1;
        private boolean videoStarted;
        private boolean videoDone;
        private long newestUs = Long.MIN_VALUE;

        private SourceReader.Sample sample;
        private Copy sampleCopy;
        private long slot;
        private long outputUs = Long.MAX_VALUE;

        /** One copied sound track. */
        private final class Copy {
            final SourceReader.Track track;
            AudioCodecs.Frames frames;
            AudioSlots slots;
            Mp4Writer.Track out;
            long delayUs;
            boolean done;

            Copy(SourceReader.Track track) {
                this.track = track;
            }

            void begin(AudioCodecs.Frames f, Format format) throws IOException {
                frames = f;
                slots = new AudioSlots(plan, f.lengthUs());
                out = writer.addAudio(format, f.rate);
                // Encoders put a little silence first; MP4 files say how much to skip.
                if (format.encoderDelay > 0) {
                    delayUs = format.encoderDelay * 1_000_000L / format.sampleRate;
                }
            }
        }

        SourceFeed(SourceReader source, @Nullable SourceReader.Track video, long frameUs) {
            this.source = source;
            this.video = video;
            this.frameUs = frameUs;
            hevc = video != null && MimeTypes.VIDEO_H265.equals(video.format.sampleMimeType);
        }

        void add(SourceReader.Track track) throws IOException {
            Copy c = new Copy(track);
            AudioCodecs.Frames aac = AudioCodecs.aacFrames(track.format);
            // Dolby and DTS tracks are set up from their first frame.
            if (aac != null) c.begin(aac, track.format);
            copies.add(c);
        }

        boolean hasSound() {
            return !copies.isEmpty();
        }

        void start() throws IOException {
            int[] wanted = new int[copies.size() + (video == null ? 0 : 1)];
            for (int i = 0; i < copies.size(); i++) wanted[i] = copies.get(i).track.index;
            if (video != null) wanted[copies.size()] = video.index;
            source.select(wanted);
            nextSpan();
            find();
        }

        private boolean nextSpan() throws IOException {
            if (++span >= plan.kept.size()) return false;
            Span s = plan.kept.get(span);
            videoStarted = false;
            videoDone = video == null;
            for (Copy c : copies) c.done = c.slots != null && c.slots.isFull(span);
            // Read on when the next stretch is close; otherwise jump.
            if (span == 0 || newestUs >= s.startUs || source.indexedKeyframeUs(s.startUs) > newestUs) {
                source.seekTo(s.startUs);
                newestUs = Long.MIN_VALUE;
            }
            return true;
        }

        private boolean spanDone() {
            if (!videoDone) return false;
            for (Copy c : copies) if (!c.done) return false;
            return true;
        }

        /** Finds the next sample that belongs to the output. */
        private void find() throws IOException {
            sampleCopy = null;
            while (true) {
                if (span >= plan.kept.size()) {
                    outputUs = Long.MAX_VALUE;
                    return;
                }
                if (spanDone()) {
                    nextSpan();
                    continue;
                }
                Span s = plan.kept.get(span);
                sample = source.next();
                if (sample == null || newestUs > s.endUs + INTERLEAVE_US) {
                    // The end of the file, or a track that stopped before the others.
                    nextSpan();
                    continue;
                }
                newestUs = Math.max(newestUs, sample.timeUs);
                if (video != null && sample.track == video.index) {
                    if (videoDone) continue;
                    if (sample.timeUs >= s.endUs) {
                        videoDone = true;
                        continue;
                    }
                    if (sample.timeUs < s.startUs) continue;
                    if (!videoStarted) {
                        if (!sample.key || !Nal.isCleanStart(sample.data, sample.size, hevc)) continue;
                        videoStarted = true;
                        if (hevc && span > 0) Nal.markSplice(sample.data, sample.size);
                    }
                    outputUs = plan.outputStartUs(span) + sample.timeUs - s.startUs;
                    return;
                }
                for (Copy c : copies) {
                    if (c.track.index != sample.track) continue;
                    if (c.done) break;
                    if (c.frames == null) {
                        Format f = AudioCodecs.withMp4Header(c.track.format,
                                Arrays.copyOf(sample.data, sample.size));
                        c.begin(AudioCodecs.framesFrom(f, sample.data, sample.size), f);
                    }
                    long time = sample.timeUs - c.delayUs;
                    if (time >= s.endUs + (long) c.frames.lengthUs()) {
                        c.done = true;
                        break;
                    }
                    slot = c.slots.slot(span, time);
                    if (slot == AudioSlots.SKIP) {
                        c.done = c.slots.isFull(span);
                        break;
                    }
                    sampleCopy = c;
                    outputUs = (long) (slot * c.frames.lengthUs());
                    return;
                }
            }
        }

        @Override
        public long timeUs() {
            return outputUs;
        }

        @Override
        public void write() throws IOException {
            if (sampleCopy == null) {
                writeVideo(sample.data, sample.size, outputUs, frameUs, sample.key);
            } else {
                int samples = sampleCopy.frames.samples;
                sampleCopy.out.write(sample.data, sample.size, slot * samples, samples, true);
                sampleCopy.done = sampleCopy.slots.isFull(span);
            }
            find();
        }
    }

    /** Joins encoded pieces of picture. */
    private final class PieceFeed implements Feed, Closeable {
        private final List<File> pieces;
        private final long[] startsUs;
        private final long frameUs;
        private int index = -1;
        private Spool.Reader reader;
        private long outputUs;
        private byte[] headers;
        private byte[] firstHeaders;
        private boolean repeatHeaders;

        PieceFeed(List<File> pieces, long[] startsUs, long frameUs) throws IOException {
            this.pieces = pieces;
            this.startsUs = startsUs;
            this.frameUs = frameUs;
            advance();
        }

        private void advance() throws IOException {
            while (true) {
                if (reader != null && reader.advance()) {
                    outputUs = startsUs[index] + reader.timeUs;
                    return;
                }
                if (reader != null) reader.close();
                reader = null;
                if (++index >= pieces.size()) {
                    outputUs = Long.MAX_VALUE;
                    return;
                }
                reader = new Spool.Reader(pieces.get(index));
                headers = startCoded(reader.format);
                if (videoTrack == null) {
                    videoTrack = writer.addVideo(reader.format);
                    firstHeaders = headers;
                } else {
                    Format first = videoTrack.format;
                    if (first.width != reader.format.width || first.height != reader.format.height) {
                        throw new IOException("The encoder changed the picture size between pieces.");
                    }
                    // An encoder may set itself up differently after an error. From then on every
                    // keyframe carries its own headers, which all decoders honour.
                    if (!Arrays.equals(headers, firstHeaders)) repeatHeaders = true;
                }
            }
        }

        private byte[] startCoded(Format f) {
            Boxes b = new Boxes();
            for (byte[] nal : Mp4Writer.parameterSets(f)) b.u32(1).bytes(nal);
            return b.toByteArray();
        }

        @Override
        public long timeUs() {
            return outputUs;
        }

        @Override
        public void write() throws IOException {
            if (repeatHeaders && reader.key) {
                byte[] both = Arrays.copyOf(headers, headers.length + reader.size);
                System.arraycopy(reader.data, 0, both, headers.length, reader.size);
                writeVideo(both, both.length, outputUs, frameUs, true);
            } else {
                writeVideo(reader.data, reader.size, outputUs, frameUs, reader.key);
            }
            advance();
        }

        @Override
        public void close() throws IOException {
            if (reader != null) reader.close();
        }
    }

    /** Adds a sound track that was converted beforehand to exactly the planned length. */
    private final class SoundFeed implements Feed, Closeable {
        private static final int AAC_FRAME = 1024;
        private final Spool.Reader reader;
        private final Mp4Writer.Track out;
        private long firstTicks;
        private long frame = -1;
        private long outputUs;

        SoundFeed(File spool) throws IOException {
            reader = new Spool.Reader(spool);
            out = writer.addAudio(reader.format, reader.format.sampleRate);
            advance();
        }

        private void advance() throws IOException {
            if (!reader.advance()) {
                outputUs = Long.MAX_VALUE;
                return;
            }
            int rate = reader.format.sampleRate;
            // Encoded frames follow each other without gaps. Counting them is exact; their
            // timestamps are rounded.
            if (++frame == 0) firstTicks = Math.round(reader.timeUs * (double) rate / 1e6);
            outputUs = Math.max(0, (firstTicks + frame * AAC_FRAME) * 1_000_000 / rate);
        }

        @Override
        public long timeUs() {
            return outputUs;
        }

        @Override
        public void write() throws IOException {
            out.write(reader.data, reader.size, firstTicks + frame * AAC_FRAME, AAC_FRAME, true);
            advance();
        }

        @Override
        public void close() throws IOException {
            reader.close();
        }
    }
}
