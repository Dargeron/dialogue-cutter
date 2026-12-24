package org.dialoguecutter.cut;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads and writes SubRip subtitles, tolerating the small faults that real files have. */
public final class Srt {
    /** How long a cue is shown if its end is missing or not after its start. */
    private static final long REPAIRED_CUE_MS = 1000;

    private static final String TIME = "(?:(\\d{1,3}):)?(\\d{1,2}):(\\d{1,2})(?:[,.:](\\d{1,3}))?";
    private static final Pattern TIMING =
            Pattern.compile("^\\s*" + TIME + "\\s*-{1,2}>\\s*" + TIME + "(.*)$");

    private Srt() {}

    /** Thrown when text holds no subtitles that can be read. The message is meant for the user. */
    public static final class FormatException extends Exception {
        public FormatException(String message) {
            super(message);
        }
    }

    /**
     * Parses subtitles. A cue starts at its timing line and runs to the next one, so blank lines
     * inside a cue, missing blank lines between cues and missing numbers all work. WebVTT files
     * parse too, because their timing lines only differ in the decimal mark.
     */
    public static List<Cue> parse(String text) throws FormatException {
        String[] lines = text.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<Integer> starts = new ArrayList<>();
        List<Matcher> timings = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].contains(">")) continue;
            Matcher m = TIMING.matcher(lines[i]);
            if (m.matches()) {
                starts.add(i);
                timings.add(m);
            }
        }
        if (starts.isEmpty()) {
            if (text.contains("[Script Info]") || text.contains("Dialogue:")) {
                throw new FormatException("This is an ASS/SSA file. Convert it to SRT first.");
            }
            throw new FormatException(text.trim().isEmpty()
                    ? "The file is empty."
                    : "No subtitle timings were found. The file has to be SRT.");
        }

        List<Cue> cues = new ArrayList<>(starts.size());
        for (int i = 0; i < starts.size(); i++) {
            int from = starts.get(i) + 1;
            int to = i + 1 < starts.size() ? starts.get(i + 1) : lines.length;
            // The number of the next cue sits on the line above its timing line.
            if (i + 1 < starts.size() && to > from && isNumber(lines[to - 1])) to--;
            while (to > from && lines[to - 1].trim().isEmpty()) to--;
            while (from < to && lines[from].trim().isEmpty()) from++;
            StringBuilder body = new StringBuilder();
            for (int l = from; l < to; l++) {
                if (l > from) body.append('\n');
                body.append(lines[l]);
            }
            Matcher m = timings.get(i);
            long start = millis(m, 1);
            long end = millis(m, 5);
            if (end <= start) end = start + REPAIRED_CUE_MS;
            cues.add(new Cue(start, end, body.toString(), m.group(9).trim()));
        }
        return cues;
    }

    private static boolean isNumber(String line) {
        String s = line.trim();
        if (s.isEmpty() || s.length() > 9) return false;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        }
        return true;
    }

    private static long millis(Matcher m, int group) {
        long hours = m.group(group) == null ? 0 : Long.parseLong(m.group(group));
        long ms = 0;
        String fraction = m.group(group + 3);
        if (fraction != null) {
            ms = Long.parseLong(fraction);
            // ",5" means half a second, not five milliseconds.
            for (int i = fraction.length(); i < 3; i++) ms *= 10;
        }
        return ((hours * 60 + Long.parseLong(m.group(group + 1))) * 60
                + Long.parseLong(m.group(group + 2))) * 1000 + ms;
    }

    /**
     * Writes the cues of one track on the clock of the shorter movie. Start and end are converted
     * separately, so a cue that reaches into a removed stretch is shortened, not lost; only cues
     * that fall entirely outside the kept stretches are left out.
     */
    public static String retimed(List<Cue> cues, CutPlan plan) {
        StringBuilder out = new StringBuilder(cues.size() * 64);
        int number = 1;
        for (Cue c : cues) {
            long start = Math.round(plan.toOutputUs(c.startMs * 1000) / 1000.0);
            long end = Math.round(plan.toOutputUs(c.endMs * 1000) / 1000.0);
            if (end <= start) continue;
            out.append(number++).append('\n').append(stamp(start)).append(" --> ").append(stamp(end));
            if (!c.settings.isEmpty()) out.append(' ').append(c.settings);
            out.append('\n').append(c.text).append("\n\n");
        }
        return out.toString();
    }

    /** How many cues lie wholly after the end of the movie, and so cannot be used. */
    public static int countPastEnd(List<Cue> cues, long durationUs) {
        int n = 0;
        for (Cue c : cues) if (c.startMs * 1000 >= durationUs) n++;
        return n;
    }

    public static String stamp(long ms) {
        StringBuilder b = new StringBuilder(12);
        two(b, ms / 3_600_000).append(':');
        two(b, ms / 60_000 % 60).append(':');
        two(b, ms / 1000 % 60).append(',');
        long f = ms % 1000;
        if (f < 100) b.append('0');
        if (f < 10) b.append('0');
        return b.append(f).toString();
    }

    private static StringBuilder two(StringBuilder b, long n) {
        if (n < 10) b.append('0');
        return b.append(n);
    }
}
