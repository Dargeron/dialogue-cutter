package org.dialoguecutter.cut;

/** A stretch of the source movie, in microseconds, from start (included) to end (excluded). */
public final class Span {
    public final long startUs;
    public final long endUs;

    public Span(long startUs, long endUs) {
        if (endUs <= startUs) {
            throw new IllegalArgumentException("Empty span " + startUs + " to " + endUs);
        }
        this.startUs = startUs;
        this.endUs = endUs;
    }

    public long lengthUs() {
        return endUs - startUs;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Span && ((Span) o).startUs == startUs && ((Span) o).endUs == endUs;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(startUs * 31 + endUs);
    }

    @Override
    public String toString() {
        return "[" + startUs + ", " + endUs + ")";
    }
}
