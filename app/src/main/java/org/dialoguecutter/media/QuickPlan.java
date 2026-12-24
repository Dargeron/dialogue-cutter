package org.dialoguecutter.media;

import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.Span;

/**
 * Moves the cuts of a plan to places where the original, compressed picture can be cut.
 *
 * <p>Decoding can only begin at a clean keyframe, so each kept stretch starts at the last one at
 * or before the planned start. It ends at the first point at or after the planned end where every
 * picture shown before it is also stored before it. Nothing that the plan keeps is ever lost; a
 * little more is kept.
 */
@UnstableApi
public final class QuickPlan {
    /** Pictures are stored at most this far out of order. */
    private static final long REORDER_US = 2_000_000;
    /** Taking out less than this is not worth a cut. */
    private static final long SMALLEST_CUT_US = 1_000_000;

    private QuickPlan() {}

    /** Thrown when the movie cannot be cut without re-encoding. The message is for the user. */
    public static final class NotPossible extends IOException {
        NotPossible(String message) {
            super(message);
        }
    }

    /** A fast estimate from the file's keyframe index alone, for showing while settings change. */
    public static CutPlan estimate(CutPlan plan, long[] keyframesUs) {
        List<Span> moved = new ArrayList<>();
        for (Span s : plan.kept) {
            int i = java.util.Arrays.binarySearch(keyframesUs, s.startUs);
            if (i < 0) i = -i - 2;
            long start = i < 0 ? 0 : Math.min(keyframesUs[i], s.startUs);
            add(moved, start, s.endUs);
        }
        return new CutPlan(moved, plan.sourceUs);
    }

    /** The exact plan, found by looking at the stored pictures around every cut. */
    public static CutPlan find(SourceReader reader, SourceReader.Track video, CutPlan plan, Task task)
            throws IOException {
        boolean hevc = MimeTypes.VIDEO_H265.equals(video.format.sampleMimeType);
        reader.select(video.index);
        List<Span> moved = new ArrayList<>();
        for (int i = 0; i < plan.kept.size(); i++) {
            task.check();
            Span s = plan.kept.get(i);
            long start = findStart(reader, s.startUs, hevc);
            long end = findEnd(reader, s.endUs, plan.sourceUs);
            add(moved, start, end);
            task.progress((i + 1.0) / plan.kept.size());
        }
        return new CutPlan(moved, plan.sourceUs);
    }

    private static void add(List<Span> spans, long start, long end) {
        if (!spans.isEmpty()) {
            Span last = spans.get(spans.size() - 1);
            if (start - last.endUs < SMALLEST_CUT_US) {
                spans.set(spans.size() - 1, new Span(last.startUs, Math.max(last.endUs, end)));
                return;
            }
        }
        spans.add(new Span(start, end));
    }

    private static long findStart(SourceReader reader, long wanted, boolean hevc) throws IOException {
        long from = wanted;
        while (true) {
            reader.seekTo(from);
            long best = -1;
            long first = -1;
            SourceReader.Sample s;
            while ((s = reader.next()) != null) {
                if (first < 0) first = s.timeUs;
                if (s.key && s.timeUs > wanted || s.timeUs > wanted + REORDER_US) break;
                if (s.key && Nal.isCleanStart(s.data, s.size, hevc)) best = s.timeUs;
            }
            if (best >= 0) return best;
            long previous = reader.indexedKeyframeUs(from) - 1;
            if (previous < 0) {
                // Before the first picture there is nothing to decode from.
                if (first > wanted) return wanted;
                throw new NotPossible("The picture in this movie has no clean points to cut at. "
                        + "Use exact cuts.");
            }
            from = previous;
        }
    }

    private static long findEnd(SourceReader reader, long wanted, long sourceUs) throws IOException {
        if (wanted >= sourceUs) return sourceUs;
        reader.seekTo(wanted);
        List<Long> times = new ArrayList<>();
        SourceReader.Sample s;
        boolean ended = false;
        long searched = wanted + REORDER_US;
        while (true) {
            while (true) {
                s = reader.next();
                if (s == null) {
                    ended = true;
                    break;
                }
                times.add(s.timeUs);
                if (s.timeUs > searched) break;
            }
            long found = cleanEnd(times, wanted);
            if (found >= 0) return found;
            if (ended) return sourceUs;
            searched += 5_000_000;
        }
    }

    /** Earliest time at or after {@code wanted} that no earlier-stored picture reaches, or -1. */
    static long cleanEnd(List<Long> storedTimes, long wanted) {
        int n = storedTimes.size();
        long[] laterMin = new long[n + 1];
        laterMin[n] = Long.MAX_VALUE;
        for (int i = n - 1; i >= 0; i--) laterMin[i] = Math.min(laterMin[i + 1], storedTimes.get(i));
        long earlierMax = Long.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            if (laterMin[i] >= wanted && earlierMax < laterMin[i]) return laterMin[i];
            earlierMax = Math.max(earlierMax, storedTimes.get(i));
        }
        return -1;
    }
}
