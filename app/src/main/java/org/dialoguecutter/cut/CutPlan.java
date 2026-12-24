package org.dialoguecutter.cut;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The stretches of a movie that are kept, in order, and where each one lands in the shorter movie.
 *
 * <p>Every output position is computed from these exact numbers, never by adding up the measured
 * lengths of encoded pieces. That is what keeps picture, sound and subtitles together over
 * hundreds of cuts.
 */
public final class CutPlan {
    public final long sourceUs;
    public final List<Span> kept;
    private final long[] outputStartUs;
    private final long outputUs;

    public CutPlan(List<Span> kept, long sourceUs) {
        this.kept = Collections.unmodifiableList(new ArrayList<>(kept));
        this.sourceUs = sourceUs;
        outputStartUs = new long[kept.size()];
        long at = 0;
        long previousEnd = Long.MIN_VALUE;
        for (int i = 0; i < kept.size(); i++) {
            Span s = kept.get(i);
            if (s.startUs < previousEnd) {
                throw new IllegalArgumentException("Spans overlap or are out of order at " + s);
            }
            previousEnd = s.endUs;
            outputStartUs[i] = at;
            at += s.lengthUs();
        }
        outputUs = at;
    }

    public boolean isEmpty() {
        return kept.isEmpty();
    }

    /** Length of the shorter movie. */
    public long outputUs() {
        return outputUs;
    }

    /** Where kept stretch {@code i} begins in the shorter movie. */
    public long outputStartUs(int i) {
        return outputStartUs[i];
    }

    public long outputEndUs(int i) {
        return outputStartUs[i] + kept.get(i).lengthUs();
    }

    /** The stretches that are taken out, including any at the very start and end. */
    public List<Span> removed() {
        List<Span> out = new ArrayList<>();
        long at = 0;
        for (Span s : kept) {
            if (s.startUs > at) out.add(new Span(at, s.startUs));
            at = s.endUs;
        }
        if (sourceUs > at) out.add(new Span(at, sourceUs));
        return out;
    }

    /** Index of the last kept stretch that starts at or before {@code sourceTimeUs}, or -1. */
    public int indexAt(long sourceTimeUs) {
        int low = 0;
        int high = kept.size() - 1;
        int found = -1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            if (kept.get(mid).startUs <= sourceTimeUs) {
                found = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return found;
    }

    /**
     * Converts a time in the source to a time in the shorter movie. A time inside a removed
     * stretch maps to the join that replaced it, so the result never goes backwards.
     */
    public long toOutputUs(long sourceTimeUs) {
        int i = indexAt(sourceTimeUs);
        if (i < 0) return 0;
        Span s = kept.get(i);
        return outputStartUs[i] + Math.min(sourceTimeUs, s.endUs) - s.startUs;
    }

    /** Converts a time in the shorter movie back to the source. */
    public long toSourceUs(long outputTimeUs) {
        for (int i = 0; i < kept.size(); i++) {
            if (outputTimeUs < outputEndUs(i)) {
                return kept.get(i).startUs + Math.max(0, outputTimeUs - outputStartUs[i]);
            }
        }
        return kept.isEmpty() ? 0 : kept.get(kept.size() - 1).endUs;
    }

    /** Splits the plan into pieces of at most {@code maxUs}, cutting inside a stretch if needed. */
    public List<List<Span>> pieces(long maxUs) {
        List<List<Span>> out = new ArrayList<>();
        List<Span> piece = new ArrayList<>();
        long length = 0;
        for (Span s : kept) {
            long at = s.startUs;
            while (at < s.endUs) {
                long end = Math.min(s.endUs, at + maxUs - length);
                piece.add(new Span(at, end));
                length += end - at;
                at = end;
                if (length >= maxUs) {
                    out.add(piece);
                    piece = new ArrayList<>();
                    length = 0;
                }
            }
        }
        if (!piece.isEmpty()) out.add(piece);
        return out;
    }

    public static long lengthUs(List<Span> spans) {
        long total = 0;
        for (Span s : spans) total += s.lengthUs();
        return total;
    }
}
