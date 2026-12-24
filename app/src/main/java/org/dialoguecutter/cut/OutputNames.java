package org.dialoguecutter.cut;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Names the results after the movie, and keeps what tells the subtitle files apart. */
public final class OutputNames {
    private static final Set<String> LANGUAGE_WORDS = new HashSet<>();

    static {
        for (String code : Locale.getISOLanguages()) {
            LANGUAGE_WORDS.add(code);
            LANGUAGE_WORDS.add(new Locale(code).getISO3Language());
        }
        for (String word : ("chi ger fre dut cze gre per rum slo alb arm baq bur geo ice mac mao may tib wel"
                + " chs cht cn tw english chinese mandarin cantonese spanish french german japanese korean"
                + " simplified traditional forced sdh cc").split(" ")) {
            LANGUAGE_WORDS.add(word);
        }
    }

    private static final int MAX_STEM = 120;

    private OutputNames() {}

    /** "Movie.2019.mkv" becomes "Movie.2019". */
    public static String base(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String ext = dot > 0 ? fileName.substring(dot + 1) : "";
        boolean isExtension = !ext.isEmpty() && ext.length() <= 5 && ext.matches("[A-Za-z0-9]+");
        return isExtension ? fileName.substring(0, dot) : fileName;
    }

    /** Characters that Android's or Windows' file systems refuse are replaced. */
    public static String safe(String name) {
        String s = name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", " ").replaceAll(" {2,}", " ").trim();
        if (s.length() > MAX_STEM) s = s.substring(0, MAX_STEM).trim();
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1).trim();
        return s.isEmpty() ? "Movie" : s;
    }

    /**
     * The file name stem for one export, shared by the movie and its subtitles so that players
     * pair them. A number is added when the folder already holds an export of the same movie.
     */
    public static String stem(String movieName, Set<String> existingNames) {
        Set<String> taken = new HashSet<>();
        for (String n : existingNames) taken.add(n.toLowerCase(Locale.ROOT));
        String wanted = safe(base(movieName)) + " (dialogue cut)";
        String stem = wanted;
        for (int n = 2; clashes(stem.toLowerCase(Locale.ROOT), taken); n++) {
            stem = safe(base(movieName)) + " (dialogue cut " + n + ")";
        }
        return stem;
    }

    private static boolean clashes(String stem, Set<String> taken) {
        for (String t : taken) if (t.startsWith(stem)) return true;
        return false;
    }

    /** One subtitle file name per input, in order: the stem, the language, and ".srt". */
    public static List<String> subtitles(String stem, String movieName, List<String> subtitleNames) {
        String movie = base(movieName).toLowerCase(Locale.ROOT);
        List<String> tags = new ArrayList<>();
        for (String name : subtitleNames) tags.add(tag(base(name), movie));

        List<String> out = new ArrayList<>();
        Set<String> used = new HashSet<>();
        for (int i = 0; i < tags.size(); i++) {
            String tag = tags.get(i);
            // With several files and no language in the name, the original name tells them apart.
            if (tag.isEmpty() && tags.size() > 1) {
                String original = safe(base(subtitleNames.get(i)));
                if (!original.toLowerCase(Locale.ROOT).equals(movie)) tag = original;
            }
            String name = stem + (tag.isEmpty() ? "" : "." + tag);
            String unique = name;
            for (int n = 2; !used.add(unique.toLowerCase(Locale.ROOT)); n++) unique = name + " " + n;
            out.add(unique + ".srt");
        }
        return out;
    }

    /** The part of a subtitle name that is not the movie's name: "zh-Hans", "en.forced" or "". */
    private static String tag(String subtitleBase, String movieLower) {
        if (subtitleBase.toLowerCase(Locale.ROOT).startsWith(movieLower)) {
            String rest = subtitleBase.substring(movieLower.length()).replaceAll("^[\\s._\\-]+", "");
            return rest.isEmpty() ? "" : safe(rest);
        }
        String tag = "";
        String left = subtitleBase;
        for (int dot = left.lastIndexOf('.'); dot > 0; dot = left.lastIndexOf('.')) {
            String last = left.substring(dot + 1);
            // "zh-Hans" and "pt_BR": the language is the part before the region or script.
            String language = last.split("[-_]", 2)[0].toLowerCase(Locale.ROOT);
            if (last.length() > 12 || !LANGUAGE_WORDS.contains(language)) break;
            tag = tag.isEmpty() ? last : last + "." + tag;
            left = left.substring(0, dot);
        }
        return tag;
    }
}
