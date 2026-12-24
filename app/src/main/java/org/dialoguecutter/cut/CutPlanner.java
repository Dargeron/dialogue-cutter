package org.dialoguecutter.cut;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Decides what to keep from the subtitles, the shortest silence to remove, and the padding. */
public final class CutPlanner {
    private CutPlanner() {}

    /** The most padding that still leaves something to remove from a silence of {@code gapMs}. */
    public static long maxPaddingMs(long gapMs) {
        return Math.max(0, (gapMs - 500) / 2);
    }

    /**
     * Keeps every cue of every track with {@code paddingMs} on each side, and removes silences of
     * {@code gapMs} or more between them.
     *
     * <p>A lead-in or ending shorter than the gap is kept whole; a longer one is cut down to the
     * padding, like any other silence. Cues that lie past the end of the movie are ignored, since
     * there is nothing there to keep, and one that runs over the end is cut short.
     */
    public static CutPlan plan(List<List<Cue>> tracks, long durationUs, long gapMs, long paddingMs) {
        long durationMs = durationUs / 1000;
        long padding = Math.min(paddingMs, maxPaddingMs(gapMs));

        List<long[]> cues = new ArrayList<>();
        for (List<Cue> track : tracks) {
            for (Cue c : track) {
                long start = Math.max(0, c.startMs);
                long end = Math.min(durationMs, c.endMs);
                if (end > start) cues.add(new long[] {start, end});
            }
        }
        if (cues.isEmpty()) return new CutPlan(Collections.emptyList(), durationUs);
        cues.sort((a, b) -> Long.compare(a[0], b[0]));

        List<long[]> talk = new ArrayList<>();
        for (long[] c : cues) {
            long[] last = talk.isEmpty() ? null : talk.get(talk.size() - 1);
            if (last == null || c[0] - last[1] >= gapMs) {
                talk.add(new long[] {c[0], c[1]});
            } else {
                last[1] = Math.max(last[1], c[1]);
            }
        }

        List<Span> kept = new ArrayList<>();
        for (int i = 0; i < talk.size(); i++) {
            long[] t = talk.get(i);
            boolean keepOpening = i == 0 && t[0] < gapMs;
            boolean keepEnding = i == talk.size() - 1 && durationMs - t[1] < gapMs;
            long start = keepOpening ? 0 : (t[0] - padding) * 1000;
            long end = keepEnding ? durationUs : (t[1] + padding) * 1000;
            kept.add(new Span(start, Math.min(end, durationUs)));
        }
        return new CutPlan(kept, durationUs);
    }
}
