package org.dialoguecutter.cut;

import java.util.Arrays;

/**
 * Cuts decoded audio to the plan, sample by sample. Whatever the decoder delivers, the output for
 * each kept stretch has exactly the planned number of samples: missing sound becomes silence and
 * surplus is dropped, so nothing accumulates.
 */
public final class PcmCutter {
    /** Receives finished audio: interleaved 16-bit samples. The array is reused after the call. */
    public interface Sink {
        void write(short[] samples, int count) throws Exception;
    }

    /** Timestamps are rounded in many files; smaller jumps than this are not real gaps. */
    private static final long JITTER_US = 40_000;
    /** A short ramp at each join, so that a cut does not click. */
    private static final long RAMP_US = 4_000;

    private final CutPlan plan;
    private final int rate;
    private final int channels;
    private final Sink sink;
    private final long rampFrames;

    private int span;
    /** Output frames written so far. */
    private long written;
    /** Source position, in frames, that continuous input would have next. */
    private long expected = -1;
    private short[] out = new short[8192];

    public PcmCutter(CutPlan plan, int rate, int channels, Sink sink) {
        this.plan = plan;
        this.rate = rate;
        this.channels = channels;
        this.sink = sink;
        rampFrames = Math.max(1, RAMP_US * rate / 1_000_000);
    }

    private long frames(long us) {
        return Math.round(us * (double) rate / 1_000_000);
    }

    /** Takes decoded audio in source order. */
    public void add(short[] in, int frameCount, long sourceTimeUs) throws Exception {
        long start = frames(sourceTimeUs);
        if (expected >= 0 && Math.abs(start - expected) < frames(JITTER_US)) start = expected;
        expected = start + frameCount;
        int offset = 0;
        while (offset < frameCount && span < plan.kept.size()) {
            long spanSource = frames(plan.kept.get(span).startUs);
            long spanFrom = frames(plan.outputStartUs(span));
            long spanTo = frames(plan.outputEndUs(span));
            long at = spanFrom + start + offset - spanSource;
            if (at >= spanTo) {
                finishSpan();
                continue;
            }
            if (at < written) {
                offset += (int) Math.min(frameCount - offset, written - at);
                continue;
            }
            if (at > written) silence(at - written);
            int n = (int) Math.min(frameCount - offset, spanTo - at);
            copy(in, offset, n, spanFrom, spanTo);
            offset += n;
            if (written == spanTo) span++;
        }
    }

    /** Fills whatever the source did not deliver, so that the track has its full length. */
    public void finish() throws Exception {
        while (span < plan.kept.size()) finishSpan();
    }

    public long framesWritten() {
        return written;
    }

    /** Whether every stretch is complete, and no more input is needed. */
    public boolean isDone() {
        return span >= plan.kept.size();
    }

    private void finishSpan() throws Exception {
        silence(frames(plan.outputEndUs(span)) - written);
        span++;
    }

    private void silence(long count) throws Exception {
        if (count <= 0) return;
        Arrays.fill(out, (short) 0);
        long left = count;
        while (left > 0) {
            int n = (int) Math.min(left, out.length / channels);
            sink.write(out, n * channels);
            left -= n;
        }
        written += count;
    }

    private void copy(short[] in, int offset, int count, long spanFrom, long spanTo) throws Exception {
        int samples = count * channels;
        if (out.length < samples) out = new short[samples];
        System.arraycopy(in, offset * channels, out, 0, samples);
        boolean rampIn = span > 0;
        boolean rampOut = span < plan.kept.size() - 1;
        for (int f = 0; f < count; f++) {
            long at = written + f;
            long edge = Long.MAX_VALUE;
            if (rampIn) edge = at - spanFrom;
            if (rampOut) edge = Math.min(edge, spanTo - 1 - at);
            if (edge >= rampFrames) {
                // Skip ahead to where the closing ramp begins.
                long flat = rampOut ? spanTo - 1 - rampFrames - at : count;
                if (flat > 0) f += (int) Math.min(flat, count - f) - 1;
                continue;
            }
            for (int c = 0; c < channels; c++) {
                int i = f * channels + c;
                out[i] = (short) (out[i] * edge / rampFrames);
            }
        }
        sink.write(out, samples);
        written += count;
    }
}
