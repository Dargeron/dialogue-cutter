package org.dialoguecutter.media;

import android.content.Context;
import android.media.MediaCodec;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.SonicAudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.transformer.AudioEncoderSettings;
import androidx.media3.transformer.Codec;
import androidx.media3.transformer.DefaultDecoderFactory;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.ExportException;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.PcmCutter;
import org.dialoguecutter.cut.Span;

/**
 * Converts the kept stretches of sound tracks to AAC, cut to the sample. All tracks are converted
 * in one pass over the movie, with one decoder and one encoder each for the whole job.
 */
@UnstableApi
public final class AudioConverter {
    /** Creates codecs; replaced in tests, where no real ones exist. */
    public interface Codecs {
        Codec decoder(Format format) throws ExportException;

        Codec encoder(Format format) throws ExportException;
    }

    /** One track to convert and where to put it. */
    public static final class Job {
        final SourceReader.Track track;
        final File target;

        public Job(SourceReader.Track track, File target) {
            this.track = track;
            this.target = target;
        }
    }

    /** Decoders need a little of what came before to get going after a jump. */
    private static final long WARM_UP_US = 120_000;
    private static final long INTERLEAVE_US = 10_000_000;
    private static final long STALL_NS = 30_000_000_000L;
    private static final int HIGHEST_AAC_RATE = 48_000;

    private final Codecs codecs;
    private final CutPlan plan;
    private final Task task;

    public AudioConverter(Codecs codecs, CutPlan plan, Task task) {
        this.codecs = codecs;
        this.plan = plan;
        this.task = task;
    }

    public static Codecs deviceCodecs(Context context) {
        DefaultDecoderFactory decoders = new DefaultDecoderFactory.Builder(context)
                .setEnableDecoderFallback(true).build();
        return new Codecs() {
            @Override
            public Codec decoder(Format format) throws ExportException {
                return decoders.createForAudioDecoding(format);
            }

            @Override
            public Codec encoder(Format format) throws ExportException {
                return new DefaultEncoderFactory.Builder(context)
                        .setRequestedAudioEncoderSettings(new AudioEncoderSettings.Builder()
                                .setBitrate(format.averageBitrate).build())
                        .build()
                        .createForAudioEncoding(format);
            }
        };
    }

    public void run(SourceReader source, List<Job> jobs) throws IOException {
        List<Line> lines = new ArrayList<>();
        boolean finished = false;
        try {
            int[] indices = new int[jobs.size()];
            for (int i = 0; i < jobs.size(); i++) {
                indices[i] = jobs.get(i).track.index;
                lines.add(new Line(jobs.get(i)));
            }
            source.select(indices);
            long newest = Long.MIN_VALUE;
            for (int i = 0; i < plan.kept.size(); i++) {
                Span span = plan.kept.get(i);
                long from = Math.max(0, span.startUs - WARM_UP_US);
                if (i == 0 || newest >= from || source.indexedKeyframeUs(from) > newest) {
                    source.seekTo(from);
                    newest = Long.MIN_VALUE;
                }
                for (Line l : lines) l.passed = false;
                int waiting = lines.size();
                SourceReader.Sample s;
                while (waiting > 0 && newest < span.endUs + INTERLEAVE_US && (s = source.next()) != null) {
                    task.check();
                    newest = Math.max(newest, s.timeUs);
                    for (Line l : lines) {
                        if (l.track.index != s.track || l.passed) continue;
                        if (s.timeUs >= span.endUs + WARM_UP_US) {
                            l.passed = true;
                            waiting--;
                        } else if (s.timeUs >= from) {
                            l.decode(s);
                        }
                    }
                }
                task.progress(plan.outputEndUs(i) / (double) plan.outputUs());
            }
            for (Line l : lines) l.finish();
            finished = true;
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Converting the sound failed", e);
        } finally {
            for (Line l : lines) l.release(finished);
        }
    }

    /** Decoder, cutter and encoder of one track. */
    private final class Line {
        final SourceReader.Track track;
        final File target;
        boolean passed;

        private final Codec decoder;
        private final DecoderInputBuffer decoderInput = buffer();
        private final DecoderInputBuffer encoderInput = buffer();
        private Codec encoder;
        private int encoderChannels;
        private int encoderRate;
        private PcmCutter cutter;
        private int cutterRate;
        @Nullable private SonicAudioProcessor resampler;
        private Spool.Writer spool;
        private short[] pcm = new short[8192];
        private ByteBuffer bytes = ByteBuffer.allocateDirect(65536).order(ByteOrder.nativeOrder());
        private long encodedFrames;
        private long lastProgressNs = System.nanoTime();

        Line(Job job) throws ExportException {
            track = job.track;
            target = job.target;
            decoder = codecs.decoder(track.format);
        }

        private DecoderInputBuffer buffer() {
            return new DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED);
        }

        void decode(SourceReader.Sample s) throws Exception {
            while (!decoder.maybeDequeueInputBuffer(decoderInput)) {
                if (!drainDecoder()) rest();
            }
            if (s.size > decoderInput.data.capacity()) return;
            decoderInput.data.put(s.data, 0, s.size);
            decoderInput.timeUs = s.timeUs;
            decoderInput.flip();
            decoder.queueInputBuffer(decoderInput);
            moved();
            while (drainDecoder()) {}
        }

        /** Passes on one buffer of decoded sound, if there is one. */
        private boolean drainDecoder() throws Exception {
            ByteBuffer decoded = decoder.getOutputBuffer();
            if (decoded == null) return false;
            MediaCodec.BufferInfo info = decoder.getOutputBufferInfo();
            Format format = decoder.getOutputFormat();
            long time = info.presentationTimeUs;
            int count = read(decoded, format);
            decoder.releaseOutputBuffer(false);
            moved();
            if (count == 0) return true;
            if (cutter == null) begin(format);
            if (format.sampleRate != cutterRate) {
                throw new IOException("The sound changes its sample rate during the movie.");
            }
            if (format.channelCount != encoderChannels) {
                pcm = Mixer.mix(pcm, count, format.channelCount, encoderChannels);
            }
            cutter.add(pcm, count, time);
            return true;
        }

        /** Copies decoded sound into {@link #pcm} as 16-bit samples and returns the frame count. */
        private int read(ByteBuffer decoded, Format format) throws IOException {
            decoded.order(ByteOrder.nativeOrder());
            int samples;
            switch (format.pcmEncoding) {
                case C.ENCODING_PCM_16BIT -> {
                    samples = decoded.remaining() / 2;
                    if (pcm.length < samples) pcm = new short[samples];
                    decoded.asShortBuffer().get(pcm, 0, samples);
                }
                case C.ENCODING_PCM_FLOAT -> {
                    samples = decoded.remaining() / 4;
                    if (pcm.length < samples) pcm = new short[samples];
                    for (int i = 0; i < samples; i++) pcm[i] = clip(decoded.getFloat() * 32767f);
                }
                case C.ENCODING_PCM_32BIT -> {
                    samples = decoded.remaining() / 4;
                    if (pcm.length < samples) pcm = new short[samples];
                    for (int i = 0; i < samples; i++) pcm[i] = (short) (decoded.getInt() >> 16);
                }
                case C.ENCODING_PCM_24BIT -> {
                    samples = decoded.remaining() / 3;
                    if (pcm.length < samples) pcm = new short[samples];
                    for (int i = 0; i < samples; i++) {
                        decoded.get();
                        pcm[i] = decoded.getShort();
                    }
                }
                default -> throw new IOException("The decoder returned an unknown sound format.");
            }
            return samples / Math.max(1, format.channelCount);
        }

        private void begin(Format decoded) throws Exception {
            cutterRate = decoded.sampleRate;
            encoderRate = Math.min(cutterRate, HIGHEST_AAC_RATE);
            encoderChannels = Math.min(decoded.channelCount, 6);
            if (encoderChannels > 2) {
                try {
                    encoder = codecs.encoder(encoderFormat());
                } catch (ExportException stereoOnly) {
                    encoderChannels = 2;
                }
            }
            if (encoder == null) encoder = codecs.encoder(encoderFormat());
            if (encoderRate != cutterRate) {
                resampler = new SonicAudioProcessor();
                resampler.setOutputSampleRateHz(encoderRate);
                resampler.configure(new AudioProcessor.AudioFormat(
                        cutterRate, encoderChannels, C.ENCODING_PCM_16BIT));
                resampler.flush();
            }
            cutter = new PcmCutter(plan, cutterRate, encoderChannels, this::take);
        }

        private Format encoderFormat() {
            int bitrate = encoderChannels == 1 ? 96_000 : encoderChannels == 2 ? 192_000 : 384_000;
            return new Format.Builder()
                    .setSampleMimeType(MimeTypes.AUDIO_AAC)
                    .setSampleRate(encoderRate)
                    .setChannelCount(encoderChannels)
                    .setAverageBitrate(bitrate)
                    .build();
        }

        private void take(short[] samples, int count) throws Exception {
            if (bytes.capacity() < count * 2) {
                bytes = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder());
            }
            bytes.clear().limit(count * 2);
            bytes.asShortBuffer().put(samples, 0, count);
            if (resampler == null) {
                encode(bytes);
                return;
            }
            while (bytes.hasRemaining()) {
                resampler.queueInput(bytes);
                encode(resampler.getOutput());
            }
        }

        private void encode(ByteBuffer sound) throws Exception {
            int frameBytes = encoderChannels * 2;
            while (sound.hasRemaining()) {
                while (!encoder.maybeDequeueInputBuffer(encoderInput)) {
                    if (!drainEncoder()) rest();
                }
                int room = encoderInput.data.capacity() / frameBytes * frameBytes;
                int n = Math.min(room, sound.remaining());
                ByteBuffer part = sound.duplicate();
                part.limit(part.position() + n);
                encoderInput.data.put(part);
                sound.position(sound.position() + n);
                encoderInput.timeUs = encodedFrames * 1_000_000 / encoderRate;
                encodedFrames += n / frameBytes;
                encoderInput.flip();
                encoder.queueInputBuffer(encoderInput);
                moved();
                while (drainEncoder()) {}
            }
        }

        private boolean drainEncoder() throws Exception {
            ByteBuffer encoded = encoder.getOutputBuffer();
            if (encoded == null) return false;
            if (spool == null) {
                Format f = encoder.getOutputFormat().buildUpon()
                        .setSampleMimeType(MimeTypes.AUDIO_AAC)
                        .setLanguage(track.format.language)
                        .setLabel(track.format.label)
                        .build();
                spool = new Spool.Writer(target, f);
            }
            spool.write(encoder.getOutputBufferInfo().presentationTimeUs, true, encoded);
            encoder.releaseOutputBuffer(false);
            moved();
            return true;
        }

        void finish() throws Exception {
            while (!decoder.maybeDequeueInputBuffer(decoderInput)) {
                if (!drainDecoder()) rest();
            }
            decoderInput.addFlag(C.BUFFER_FLAG_END_OF_STREAM);
            decoderInput.flip();
            decoder.queueInputBuffer(decoderInput);
            while (!decoder.isEnded()) if (!drainDecoder()) rest();
            if (cutter == null) throw new IOException("A sound track could not be decoded.");
            cutter.finish();
            if (resampler != null) {
                resampler.queueEndOfStream();
                while (!resampler.isEnded()) encode(resampler.getOutput());
            }
            while (!encoder.maybeDequeueInputBuffer(encoderInput)) {
                if (!drainEncoder()) rest();
            }
            encoderInput.timeUs = encodedFrames * 1_000_000 / encoderRate;
            encoderInput.addFlag(C.BUFFER_FLAG_END_OF_STREAM);
            encoderInput.flip();
            encoder.queueInputBuffer(encoderInput);
            while (!encoder.isEnded()) if (!drainEncoder()) rest();
            if (spool == null) throw new IOException("The sound encoder produced nothing.");
        }

        private void moved() {
            lastProgressNs = System.nanoTime();
        }

        /** Waits briefly for a codec, and gives up on one that has stopped responding. */
        private void rest() throws IOException, InterruptedException {
            task.check();
            if (System.nanoTime() - lastProgressNs > STALL_NS) {
                throw new IOException("The sound converter stopped responding.");
            }
            Thread.sleep(1);
        }

        void release(boolean complete) throws IOException {
            decoder.release();
            if (encoder != null) encoder.release();
            if (spool == null) return;
            if (complete) spool.finish(); else spool.close();
        }
    }

    private static short clip(float v) {
        return (short) Math.max(-32768, Math.min(32767, Math.round(v)));
    }

    /** Changes the number of channels. */
    static final class Mixer {
        private Mixer() {}

        static short[] mix(short[] in, int frames, int from, int to) {
            short[] out = new short[frames * to];
            for (int f = 0; f < frames; f++) {
                int i = f * from;
                int o = f * to;
                if (to == 2 && from >= 5) {
                    // Front, centre and surround; the usual order is L R C LFE Ls Rs.
                    float centre = in[i + 2] * 0.707f;
                    int surround = from >= 6 ? 4 : 3;
                    out[o] = clip((in[i] + centre + in[i + surround] * 0.707f) * 0.7f);
                    out[o + 1] = clip((in[i + 1] + centre + in[i + surround + 1] * 0.707f) * 0.7f);
                } else if (to == 1) {
                    int sum = 0;
                    for (int c = 0; c < from; c++) sum += in[i + c];
                    out[o] = (short) (sum / from);
                } else {
                    for (int c = 0; c < to; c++) out[o + c] = c < from ? in[i + c] : from == 1 ? in[i] : 0;
                }
            }
            return out;
        }
    }
}
