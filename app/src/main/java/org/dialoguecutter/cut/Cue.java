package org.dialoguecutter.cut;

/** One subtitle: when it shows, and what it says. Times are milliseconds in the source movie. */
public final class Cue {
    public final long startMs;
    public final long endMs;
    public final String text;
    /** Anything after the end time on the timing line, such as "X1:40 Y1:20", or "". */
    public final String settings;

    public Cue(long startMs, long endMs, String text, String settings) {
        this.startMs = startMs;
        this.endMs = endMs;
        this.text = text;
        this.settings = settings;
    }

    public Cue(long startMs, long endMs, String text) {
        this(startMs, endMs, text, "");
    }
}
