package org.dialoguecutter.cut;

/**
 * Chooses which compressed audio frames of the source go into the shorter movie, and where.
 *
 * <p>Compressed audio can only be cut between frames (21 ms for AAC at 48 kHz), while the picture
 * is cut to the microsecond. Taking "the frames inside each stretch" therefore leaves up to a
 * frame too much or too little per cut, and over hundreds of cuts that adds up to an audible
 * offset. Here every frame is given a slot on the output's own frame grid, and at each cut the
 * frame nearest to where the plan says the sound belongs is chosen. The error is at most half a
 * frame at any cut, however many cuts came before.
 */
public final class AudioSlots {
    /** Returned by {@link #slot} for a frame that is not part of the output. */
    public static final long SKIP = -1;

    /** Source gaps longer than this many frames beyond the grid leave a gap in the output too. */
    private static final double GAP = 1.25;

    private final CutPlan plan;
    private final double frameUs;
    private long next;

    /** @param frameUs length of one compressed frame, unrounded */
    public AudioSlots(CutPlan plan, double frameUs) {
        this.plan = plan;
        this.frameUs = frameUs;
    }

    /**
     * Offers the next source frame of kept stretch {@code span}.
     *
     * @return the output frame number for it, or {@link #SKIP}
     */
    public long slot(int span, long sourceTimeUs) {
        Span s = plan.kept.get(span);
        double ideal = (plan.outputStartUs(span) + sourceTimeUs - s.startUs) / frameUs;
        if (ideal < next - 0.5) return SKIP;
        long slot = ideal > next + GAP ? Math.round(ideal) : next;
        if ((slot + 0.5) * frameUs > plan.outputEndUs(span)) return SKIP;
        next = slot + 1;
        return slot;
    }

    /** Whether stretch {@code span} needs no more frames. */
    public boolean isFull(int span) {
        return (next + 0.5) * frameUs > plan.outputEndUs(span);
    }

    /** Frames of output so far, counting any gaps. */
    public long length() {
        return next;
    }
}
