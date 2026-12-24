package org.dialoguecutter.media;

import android.media.MediaCodec;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Metadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.muxer.Muxer;
import com.google.common.collect.ImmutableList;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Lets Transformer write the pictures it encodes into a {@link Spool} with their exact times. */
@UnstableApi
final class SpoolMuxer implements Muxer {
    static final class Factory implements Muxer.Factory {
        private volatile SpoolMuxer current;

        @Override
        public Muxer create(String path) {
            current = new SpoolMuxer(new File(path));
            return current;
        }

        @Override
        public ImmutableList<String> getSupportedSampleMimeTypes(@C.TrackType int trackType) {
            return trackType == C.TRACK_TYPE_VIDEO
                    ? ImmutableList.of(MimeTypes.VIDEO_H264)
                    : ImmutableList.of();
        }

        /** Time of the newest encoded frame, for the progress display. */
        long writtenUs() {
            SpoolMuxer m = current;
            Spool.Writer w = m == null ? null : m.writer;
            return w == null ? 0 : w.lastTimeUs();
        }
    }

    private static final TrackToken TOKEN = new TrackToken() {};

    private final File target;
    private volatile Spool.Writer writer;

    private SpoolMuxer(File target) {
        this.target = target;
    }

    @Override
    public TrackToken addTrack(Format format) throws MuxerException {
        try {
            writer = new Spool.Writer(target, format);
            return TOKEN;
        } catch (IOException e) {
            throw new MuxerException("Could not create a temporary file", e);
        }
    }

    @Override
    public void writeSampleData(TrackToken token, ByteBuffer data, MediaCodec.BufferInfo info)
            throws MuxerException {
        try {
            data.position(info.offset).limit(info.offset + info.size);
            writer.write(info.presentationTimeUs,
                    (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0, data);
        } catch (IOException e) {
            throw new MuxerException("Could not write a temporary file", e);
        }
    }

    @Override
    public void addMetadataEntry(Metadata.Entry entry) {}

    /**
     * Called both when an export completes and when it is cancelled, so this only closes the file.
     * {@link VideoEncoder} gives it its final name after Transformer reports success.
     */
    @Override
    public void close() throws MuxerException {
        try {
            if (writer != null) writer.closeComplete();
        } catch (IOException e) {
            throw new MuxerException("Could not finish a temporary file", e);
        }
    }
}
