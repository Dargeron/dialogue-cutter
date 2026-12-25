package org.dialoguecutter;

import android.media.MediaCodec;
import android.view.Surface;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.transformer.Codec;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

/**
 * Stands in for a device's codecs. As a decoder it passes PCM through; as an encoder it repacks
 * PCM into 1024-sample packets behind one packet of priming, the way AAC encoders do. It refuses
 * input and withholds output now and then, as real ones do.
 */
final class FakeCodec implements Codec {
    private static final int PACKET = 1024;
    private final boolean encoder;
    private final Format output;
    private final int frameBytes;
    private final ArrayDeque<byte[]> ready = new ArrayDeque<>();
    private final ArrayDeque<Long> times = new ArrayDeque<>();
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private byte[] pending = new byte[0];
    private long packets = -1;
    private boolean ended;
    private int calls;

    FakeCodec(Format input, boolean encoder) {
        this.encoder = encoder;
        frameBytes = input.channelCount * 2;
        output = encoder ? input : input.buildUpon().setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setPcmEncoding(C.ENCODING_PCM_16BIT).build();
        if (encoder) emit(new byte[PACKET * frameBytes]);
    }

    private void emit(byte[] packet) {
        ready.add(packet);
        times.add(packets++ * PACKET * 1_000_000 / output.sampleRate);
    }

    @Override
    public boolean maybeDequeueInputBuffer(DecoderInputBuffer b) {
        if (++calls % 7 == 0 || ready.size() > 5) return false;
        b.clear();
        b.data = ByteBuffer.allocateDirect(encoder ? 4096 : 65536).order(ByteOrder.nativeOrder());
        return true;
    }

    @Override
    public void queueInputBuffer(DecoderInputBuffer b) {
        byte[] bytes = new byte[b.data.remaining()];
        b.data.get(bytes);
        if (!encoder) {
            if (bytes.length > 0) {
                ready.add(bytes);
                times.add(b.timeUs);
            }
        } else {
            byte[] all = java.util.Arrays.copyOf(pending, pending.length + bytes.length);
            System.arraycopy(bytes, 0, all, pending.length, bytes.length);
            int size = PACKET * frameBytes;
            int at = 0;
            for (; all.length - at >= size; at += size) emit(java.util.Arrays.copyOfRange(all, at, at + size));
            pending = java.util.Arrays.copyOfRange(all, at, all.length);
            if (b.isEndOfStream() && pending.length > 0) emit(java.util.Arrays.copyOf(pending, size));
        }
        if (b.isEndOfStream()) ended = true;
    }

    @Override
    public ByteBuffer getOutputBuffer() {
        if (getOutputBufferInfo() == null) return null;
        return ByteBuffer.wrap(ready.peek());
    }

    @Override
    public MediaCodec.BufferInfo getOutputBufferInfo() {
        if (ready.isEmpty()) return null;
        info.set(0, ready.peek().length, times.peek(), 0);
        return info;
    }

    @Override
    public void releaseOutputBuffer(boolean render) {
        ready.remove();
        times.remove();
    }

    @Override
    public void releaseOutputBuffer(long time) {
        releaseOutputBuffer(true);
    }

    @Override
    public Format getOutputFormat() {
        return output;
    }

    @Override
    public boolean isEnded() {
        return ended && ready.isEmpty();
    }

    @Override
    public Format getConfigurationFormat() {
        return output;
    }

    @Override
    public String getName() {
        return "fake";
    }

    @Override
    public Surface getInputSurface() {
        throw new UnsupportedOperationException();
    }

    @Override
    public void signalEndOfInputStream() {}

    @Override
    public void release() {}
}
