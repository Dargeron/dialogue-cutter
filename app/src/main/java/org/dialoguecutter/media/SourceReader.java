package org.dialoguecutter.media;

import android.net.Uri;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Reads compressed samples of any number of tracks in one pass over a movie, using Media3's
 * extractors directly. Android's own MediaExtractor would read the same files, but it differs
 * between devices and cannot be tested off one.
 *
 * <p>Not thread-safe: one thread at a time.
 */
@UnstableApi
public final class SourceReader implements Closeable {
    /** One compressed sample. Valid until the next call to {@link #next}. */
    public static final class Sample {
        public int track;
        public long timeUs;
        public boolean key;
        public byte[] data = new byte[0];
        public int size;

        public ByteBuffer buffer() {
            return ByteBuffer.wrap(data, 0, size);
        }
    }

    public static final class Track {
        public final int index;
        /** {@link C#TRACK_TYPE_VIDEO}, {@link C#TRACK_TYPE_AUDIO} or another track type. */
        public final int type;
        public final Format format;

        Track(int index, int type, Format format) {
            this.index = index;
            this.type = type;
            this.format = format;
        }
    }

    private static final int BUFFER = 256 * 1024;

    private final MediaFile file;
    private final Buffered data = new Buffered();
    private final Extractor extractor;
    private final Output output = new Output();
    private final PositionHolder position = new PositionHolder();
    private final ArrayDeque<Sample> queue = new ArrayDeque<>();
    private final ArrayDeque<Sample> spare = new ArrayDeque<>();
    private final ArrayList<Lane> lanes = new ArrayList<>();
    private ExtractorInput input;
    private SeekMap seekMap;
    private boolean tracksDone;
    private boolean ended;
    private Sample lent;
    private List<Track> tracks;

    /** Opens a movie and reads its headers. */
    public SourceReader(MediaFile file, Uri name) throws IOException {
        this.file = file;
        extractor = chooseExtractor(name);
        extractor.init(output);
        input = inputAt(0);
        while (!isPrepared()) {
            if (!step()) break;
        }
        if (seekMap == null || lanes.isEmpty()) {
            throw new IOException("No video or audio was found in this file.");
        }
        List<Track> found = new ArrayList<>();
        for (Lane lane : lanes) {
            if (lane.format != null) found.add(new Track(lane.index, lane.type, lane.format));
        }
        tracks = Collections.unmodifiableList(found);
        for (Lane lane : lanes) lane.selected = false;
        queue.clear();
    }

    private Extractor chooseExtractor(Uri name) throws IOException {
        DefaultExtractorsFactory factory =
                new DefaultExtractorsFactory().setTextTrackTranscodingEnabled(false);
        for (Extractor e : factory.createExtractors(name, Collections.emptyMap())) {
            ExtractorInput probe = inputAt(0);
            try {
                if (e.sniff(probe)) return e.getUnderlyingImplementation();
            } catch (EOFException tooShort) {
                // Not this format.
            }
        }
        throw new IOException("This video format is not supported. MP4 and MKV files work best.");
    }

    private boolean isPrepared() {
        if (!tracksDone || seekMap == null) return false;
        for (Lane lane : lanes) {
            boolean matters = lane.type == C.TRACK_TYPE_VIDEO || lane.type == C.TRACK_TYPE_AUDIO;
            if (matters && lane.format == null) return false;
        }
        return true;
    }

    public List<Track> tracks() {
        return tracks;
    }

    /** The movie's length, or {@link C#TIME_UNSET} if the file does not say. */
    public long durationUs() {
        return seekMap.getDurationUs();
    }

    /** Only the given tracks are returned from {@link #next}. */
    public void select(int... indices) {
        for (Lane lane : lanes) {
            lane.selected = false;
            for (int i : indices) if (lane.index == i) lane.selected = true;
        }
    }

    /**
     * The time of the entry in the file's own index at or before {@code timeUs}. For MP4 this is
     * exactly the keyframe before it; an MKV index can be coarser. 0 if there is no index.
     */
    public long indexedKeyframeUs(long timeUs) {
        if (!seekMap.isSeekable()) return 0;
        SeekMap.SeekPoints points = seekMap.getSeekPoints(timeUs);
        return points.first.timeUs <= timeUs ? points.first.timeUs : 0;
    }

    /** Time of the first index entry at or after {@code timeUs}, or of the last one there is. */
    long nextIndexedKeyframeUs(long timeUs) {
        SeekMap.SeekPoints points = seekMap.getSeekPoints(timeUs);
        return points.first.timeUs >= timeUs ? points.first.timeUs : points.second.timeUs;
    }

    public boolean isSeekable() {
        return seekMap.isSeekable();
    }

    /**
     * Moves to the index entry at or before {@code timeUs}. In a file without an index this goes
     * back to the beginning.
     */
    public void seekTo(long timeUs) throws IOException {
        SeekMap.SeekPoints points = seekMap.getSeekPoints(timeUs);
        long at = seekMap.isSeekable() ? points.first.position : 0;
        long time = seekMap.isSeekable() ? points.first.timeUs : 0;
        extractor.seek(at, time);
        for (Lane lane : lanes) lane.reset();
        spare.addAll(queue);
        queue.clear();
        input = inputAt(at);
        ended = false;
    }

    /** The next sample of a selected track in file order, or null at the end. */
    @Nullable
    public Sample next() throws IOException {
        if (lent != null) {
            spare.add(lent);
            lent = null;
        }
        while (queue.isEmpty() && !ended) step();
        lent = queue.poll();
        return lent;
    }

    /** Runs the extractor once. Returns false at the end of the file. */
    private boolean step() throws IOException {
        int result = extractor.read(input, position);
        if (result == Extractor.RESULT_SEEK) {
            input = inputAt(position.position);
        } else if (result == Extractor.RESULT_END_OF_INPUT) {
            ended = true;
            return false;
        }
        return true;
    }

    private ExtractorInput inputAt(long at) {
        data.position = at;
        return new DefaultExtractorInput(data, at, file.size);
    }

    @Override
    public void close() throws IOException {
        extractor.release();
        file.close();
    }

    /** Reads ahead, because extractors ask for headers a few bytes at a time. */
    private final class Buffered implements DataReader {
        private final ByteBuffer buffer = ByteBuffer.allocateDirect(BUFFER);
        private long bufferStart;
        long position;

        Buffered() {
            buffer.limit(0);
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            if (length == 0) return 0;
            long inside = position - bufferStart;
            if (inside < 0 || inside >= buffer.limit()) {
                if (length >= BUFFER) {
                    int n = file.channel.read(ByteBuffer.wrap(target, offset, length), position);
                    if (n <= 0) return C.RESULT_END_OF_INPUT;
                    position += n;
                    return n;
                }
                buffer.clear();
                int n = file.channel.read(buffer, position);
                bufferStart = position;
                buffer.limit(Math.max(0, n));
                if (n <= 0) return C.RESULT_END_OF_INPUT;
                inside = 0;
            }
            buffer.position((int) inside);
            int n = Math.min(length, buffer.remaining());
            buffer.get(target, offset, n);
            position += n;
            return n;
        }
    }

    private final class Output implements ExtractorOutput {
        @Override
        public TrackOutput track(int id, int type) {
            for (Lane lane : lanes) if (lane.id == id) return lane;
            Lane lane = new Lane(lanes.size(), id, type);
            lanes.add(lane);
            return lane;
        }

        @Override
        public void endTracks() {
            tracksDone = true;
        }

        @Override
        public void seekMap(SeekMap map) {
            seekMap = map;
        }
    }

    /** Collects the bytes of one track and cuts them into samples. */
    private final class Lane implements TrackOutput {
        final int index;
        final int id;
        final int type;
        Format format;
        boolean selected;
        private byte[] bytes = new byte[0];
        private int length;
        private final byte[] scratch = new byte[8192];

        Lane(int index, int id, int type) {
            this.index = index;
            this.id = id;
            this.type = type;
        }

        void reset() {
            length = 0;
        }

        @Override
        public void format(Format f) {
            format = f;
        }

        private void ensure(int extra) {
            if (bytes.length - length >= extra) return;
            byte[] bigger = new byte[Math.max(length + extra, bytes.length * 2)];
            System.arraycopy(bytes, 0, bigger, 0, length);
            bytes = bigger;
        }

        @Override
        public int sampleData(DataReader in, int count, boolean allowEndOfInput, int part)
                throws IOException {
            int n;
            if (selected) {
                ensure(count);
                n = in.read(bytes, length, count);
                if (n > 0) length += n;
            } else {
                n = in.read(scratch, 0, Math.min(count, scratch.length));
            }
            if (n == C.RESULT_END_OF_INPUT && !allowEndOfInput) throw new EOFException();
            return n;
        }

        @Override
        public void sampleData(ParsableByteArray in, int count, int part) {
            if (selected) {
                ensure(count);
                in.readBytes(bytes, length, count);
                length += count;
            } else {
                in.skipBytes(count);
            }
        }

        @Override
        public void sampleMetadata(
                long timeUs, int flags, int size, int offset, @Nullable CryptoData crypto) {
            if (!selected) return;
            int end = length - offset;
            int start = end - size;
            if (start < 0) {
                // The track was selected in the middle of a sample.
                length = 0;
                return;
            }
            Sample s = spare.isEmpty() ? new Sample() : spare.poll();
            if (s.data.length < size) s.data = new byte[size + size / 4];
            System.arraycopy(bytes, start, s.data, 0, size);
            s.size = size;
            s.track = index;
            s.timeUs = timeUs;
            s.key = (flags & C.BUFFER_FLAG_KEY_FRAME) != 0;
            queue.add(s);
            if (offset > 0) System.arraycopy(bytes, end, bytes, 0, offset);
            length = offset;
        }
    }

    /** Whether {@code format} is a kind of picture that can be copied into an MP4 unchanged. */
    public static boolean canCopyVideo(Format format) {
        return MimeTypes.VIDEO_H264.equals(format.sampleMimeType)
                || MimeTypes.VIDEO_H265.equals(format.sampleMimeType);
    }
}
