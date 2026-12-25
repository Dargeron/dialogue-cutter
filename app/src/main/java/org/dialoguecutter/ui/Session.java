package org.dialoguecutter.ui;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.dialoguecutter.cut.Cue;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.CutPlanner;
import org.dialoguecutter.cut.Span;
import org.dialoguecutter.cut.Srt;
import org.dialoguecutter.cut.TextDecoder;
import org.dialoguecutter.job.ExportEngine;
import org.dialoguecutter.job.Exports;
import org.dialoguecutter.job.JobSpec;
import org.dialoguecutter.job.JobState;
import org.dialoguecutter.media.MediaFile;
import org.dialoguecutter.media.MovieInfo;
import org.dialoguecutter.media.QuickPlan;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the user has chosen, and what was read from those files. It outlives activities, and its
 * choices are stored at every change, so neither turning the tablet nor losing the process loses
 * anything. Used on the main thread only.
 */
@UnstableApi
public final class Session {
    public interface Observer {
        void onSessionChanged();
    }

    /** One chosen subtitle file. */
    public static final class Subtitle {
        public final Uri uri;
        public final String name;
        /** Null while the file is being read or if it cannot be. */
        @Nullable public List<Cue> cues;
        public String encoding = "";
        /** Why the file cannot be used, or "". */
        public String error = "";

        Subtitle(Uri uri, String name) {
            this.uri = uri;
            this.name = name;
        }
    }

    public static final int GAP_MIN_MS = 1_000;
    public static final int GAP_MAX_MS = 600_000;
    private static final String TAG = "DialogueCutter";
    private static Session instance;

    private final Context context;
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor(r -> new Thread(r, "Reader"));
    private final CopyOnWriteArrayList<Observer> observers = new CopyOnWriteArrayList<>();

    @Nullable private Uri movie;
    private String movieName = "";
    @Nullable private MovieInfo info;
    private String movieError = "";
    private final List<Subtitle> subtitles = new ArrayList<>();
    @Nullable private Uri folder;
    private long gapMs = 10_000;
    private long paddingMs = 2_000;
    /** 0 keeps the movie's own height. */
    private int height;
    private boolean quick;
    private final Set<Integer> leftOut = new TreeSet<>();

    // Derived; recomputed when needed.
    @Nullable private CutPlan plan;
    @Nullable private long[] talk;

    public static synchronized Session get(Context context) {
        if (instance == null) instance = new Session(context.getApplicationContext());
        return instance;
    }

    private Session(Context context) {
        this.context = context;
        preferences = context.getSharedPreferences("session", Context.MODE_PRIVATE);
        restore();
    }

    public void observe(Observer o) {
        observers.add(o);
    }

    public void unobserve(Observer o) {
        observers.remove(o);
    }

    private void changed() {
        plan = null;
        for (Observer o : observers) o.onSessionChanged();
    }

    // Storing

    private void restore() {
        String stored = preferences.getString("choices", null);
        if (stored == null) return;
        try {
            JSONObject o = new JSONObject(stored);
            gapMs = o.optLong("gapMs", gapMs);
            paddingMs = o.optLong("paddingMs", paddingMs);
            height = o.optInt("height");
            quick = o.optBoolean("quick");
            if (o.has("folder")) folder = Uri.parse(o.getString("folder"));
            JSONArray out = o.getJSONArray("leftOut");
            for (int i = 0; i < out.length(); i++) leftOut.add(out.getInt(i));
            JSONArray subs = o.getJSONArray("subtitles");
            for (int i = 0; i < subs.length(); i++) {
                JSONObject s = subs.getJSONObject(i);
                Subtitle sub = new Subtitle(Uri.parse(s.getString("uri")), s.getString("name"));
                subtitles.add(sub);
                read(sub);
            }
            if (o.has("movie")) {
                movie = Uri.parse(o.getString("movie"));
                movieName = o.getString("movieName");
                readMovie();
            }
        } catch (JSONException e) {
            Log.w(TAG, "Stored choices cannot be read", e);
        }
    }

    private void store() {
        try {
            JSONArray subs = new JSONArray();
            for (Subtitle s : subtitles) {
                subs.put(new JSONObject().put("uri", s.uri.toString()).put("name", s.name));
            }
            JSONObject o = new JSONObject()
                    .put("gapMs", gapMs)
                    .put("paddingMs", paddingMs)
                    .put("height", height)
                    .put("quick", quick)
                    .put("leftOut", new JSONArray(leftOut))
                    .put("subtitles", subs);
            if (folder != null) o.put("folder", folder.toString());
            if (movie != null) o.put("movie", movie.toString()).put("movieName", movieName);
            preferences.edit().putString("choices", o.toString()).apply();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    // Choosing

    public void setMovie(Uri uri) {
        keepPermission(uri, false);
        movie = uri;
        movieName = nameOf(uri, "Movie");
        height = 0;
        leftOut.clear();
        releasePermissions();
        store();
        readMovie();
        changed();
    }

    public void addSubtitles(List<Uri> uris) {
        for (Uri uri : uris) {
            boolean known = false;
            for (Subtitle s : subtitles) known |= s.uri.equals(uri);
            if (known) continue;
            keepPermission(uri, false);
            Subtitle s = new Subtitle(uri, nameOf(uri, "Subtitles"));
            subtitles.add(s);
            read(s);
        }
        store();
        changed();
    }

    public void removeSubtitle(Subtitle s) {
        subtitles.remove(s);
        talk = null;
        releasePermissions();
        store();
        changed();
    }

    public void setFolder(Uri tree) {
        keepPermission(tree, true);
        folder = tree;
        releasePermissions();
        store();
        changed();
    }

    public void setGapMs(long ms) {
        gapMs = Math.max(GAP_MIN_MS, Math.min(GAP_MAX_MS, ms));
        store();
        changed();
    }

    public void setPaddingMs(long ms) {
        paddingMs = Math.max(0, Math.min(maxPaddingMs(), ms));
        store();
        changed();
    }

    public void setHeight(int h) {
        height = h;
        store();
        changed();
    }

    public void setQuick(boolean q) {
        quick = q;
        store();
        changed();
    }

    public void setKept(int track, boolean kept) {
        if (kept) leftOut.remove(track); else leftOut.add(track);
        store();
        changed();
    }

    private void keepPermission(Uri uri, boolean write) {
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                | (write ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
        try {
            context.getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (SecurityException e) {
            // Some file apps only grant access until the process ends.
            Log.w(TAG, "No lasting permission for " + uri.getAuthority());
        }
    }

    /** Android allows a limited number of lasting permissions, so unused ones are given back. */
    private void releasePermissions() {
        Set<Uri> used = new HashSet<>();
        if (movie != null) used.add(movie);
        if (folder != null) used.add(folder);
        for (Subtitle s : subtitles) used.add(s.uri);
        JobState job = Exports.get(context).state();
        if (job != null) {
            used.add(job.spec.movie);
            used.add(job.spec.folder);
            used.addAll(job.spec.subtitles);
        }
        ContentResolver resolver = context.getContentResolver();
        for (UriPermission p : resolver.getPersistedUriPermissions()) {
            if (used.contains(p.getUri())) continue;
            int flags = (p.isReadPermission() ? Intent.FLAG_GRANT_READ_URI_PERMISSION : 0)
                    | (p.isWritePermission() ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
            try {
                resolver.releasePersistableUriPermission(p.getUri(), flags);
            } catch (SecurityException alreadyGone) {
                // Nothing to give back.
            }
        }
    }

    private String nameOf(Uri uri, String otherwise) {
        try (Cursor c = context.getContentResolver().query(
                uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (RuntimeException e) {
            Log.w(TAG, "No name for a file", e);
        }
        return uri.getLastPathSegment() != null ? uri.getLastPathSegment() : otherwise;
    }

    // Reading

    private void readMovie() {
        info = null;
        movieError = "";
        Uri uri = movie;
        String name = movieName;
        reader.execute(() -> {
            MovieInfo read = null;
            String error = "";
            try (MediaFile file = MediaFile.open(context.getContentResolver(), uri)) {
                read = MovieInfo.read(file, MovieInfo.nameUri(name));
            } catch (java.io.FileNotFoundException e) {
                error = "This file can no longer be opened. Choose it again.";
            } catch (IOException e) {
                error = e.getMessage() != null ? e.getMessage() : "This movie cannot be read.";
            } catch (RuntimeException e) {
                Log.w(TAG, "Unreadable movie", e);
                error = "This movie cannot be read. The file may be damaged.";
            }
            MovieInfo result = read;
            String problem = error;
            main.post(() -> {
                if (!uri.equals(movie)) return;
                info = result;
                movieError = problem;
                changed();
            });
        });
    }

    private void read(Subtitle s) {
        reader.execute(() -> {
            List<Cue> cues = null;
            String encoding = "";
            String error = "";
            try {
                TextDecoder d = TextDecoder.decode(ExportEngine.readAll(context, s.uri));
                encoding = d.encoding;
                cues = Srt.parse(d.text);
            } catch (Srt.FormatException | IOException e) {
                error = e.getMessage() != null ? e.getMessage() : "This file cannot be read.";
            } catch (RuntimeException e) {
                Log.w(TAG, "Unreadable subtitles", e);
                error = "This file cannot be read.";
            }
            List<Cue> result = cues;
            String charset = encoding;
            String problem = error;
            main.post(() -> {
                s.cues = result;
                s.encoding = charset;
                s.error = problem;
                talk = null;
                changed();
            });
        });
    }

    // Results

    public boolean hasMovie() {
        return movie != null;
    }

    public String movieName() {
        return movieName;
    }

    /** Null while the movie is being read or if it cannot be. */
    @Nullable
    public MovieInfo info() {
        return info;
    }

    public String movieError() {
        return movieError;
    }

    public List<Subtitle> subtitles() {
        return subtitles;
    }

    public boolean hasFolder() {
        return folder != null;
    }

    public String folderName() {
        return folder == null ? "" : folderName(folder);
    }

    public static String folderName(Uri tree) {
        String id;
        try {
            id = DocumentsContract.getTreeDocumentId(tree);
        } catch (IllegalArgumentException e) {
            return "Chosen folder";
        }
        int colon = id.indexOf(':');
        String path = id.substring(colon + 1);
        if (!path.isEmpty()) return path;
        return id.startsWith("primary") ? "Internal storage" : "Memory card";
    }

    public long gapMs() {
        return gapMs;
    }

    /** The padding in use: the chosen one, or less if the shortest silence leaves no room for it. */
    public long paddingMs() {
        return Math.min(paddingMs, maxPaddingMs());
    }

    public long maxPaddingMs() {
        // Half seconds only, which is what the control offers.
        return CutPlanner.maxPaddingMs(gapMs) / 500 * 500;
    }

    /** The chosen height, or 0 for the movie's own. */
    public int height() {
        return height;
    }

    public int outputHeight() {
        return height > 0 ? height : info == null ? 0 : info.height;
    }

    public boolean isQuick() {
        return quick && (info == null || info.canCopyPicture);
    }

    public boolean isKept(MovieInfo.Sound s) {
        return s.handling != MovieInfo.Handling.UNUSABLE && !leftOut.contains(s.track);
    }

    /** Whether every subtitle file has been read. */
    private boolean subtitlesReady() {
        if (subtitles.isEmpty()) return false;
        for (Subtitle s : subtitles) if (s.cues == null) return false;
        return true;
    }

    private CutPlan exactPlan() {
        List<List<Cue>> tracks = new ArrayList<>();
        for (Subtitle s : subtitles) if (s.cues != null) tracks.add(s.cues);
        return CutPlanner.plan(tracks, info.durationUs, gapMs, paddingMs());
    }

    /**
     * What the current choices keep; for quick copy an estimate from the keyframe index. The whole
     * movie as long as there are no subtitles, and null as long as there is no movie.
     */
    @Nullable
    public CutPlan plan() {
        if (info == null) return null;
        if (plan == null) {
            plan = exactPlan();
            if (plan.isEmpty() && talk().length == 0) {
                plan = new CutPlan(java.util.Collections.singletonList(
                        new Span(0, info.durationUs)), info.durationUs);
            } else if (isQuick()) {
                plan = QuickPlan.estimate(plan, info.keyframesUs);
            }
        }
        return plan;
    }

    /** How much longer the result gets with quick copy than with exact cuts. */
    public long quickExtraUs() {
        CutPlan exact = exactPlan();
        return QuickPlan.estimate(exact, info.keyframesUs).outputUs() - exact.outputUs();
    }

    /** Start and end of every stretch in which someone speaks, in turn, merged and in order. */
    public long[] talk() {
        if (talk == null) {
            List<Cue> all = new ArrayList<>();
            for (Subtitle s : subtitles) if (s.cues != null) all.addAll(s.cues);
            talk = merged(all);
        }
        return talk;
    }

    static long[] merged(List<Cue> cues) {
        List<Cue> all = new ArrayList<>(cues);
        all.sort((a, b) -> Long.compare(a.startMs, b.startMs));
        long[] out = new long[all.size() * 2];
        int n = 0;
        for (Cue c : all) {
            long start = c.startMs * 1000;
            long end = c.endMs * 1000;
            if (n > 0 && start <= out[n - 1]) {
                out[n - 1] = Math.max(out[n - 1], end);
            } else {
                out[n++] = start;
                out[n++] = end;
            }
        }
        return java.util.Arrays.copyOf(out, n);
    }

    /** What is said at a time in the movie, by every track, or "". */
    public String spokenAt(long timeUs) {
        StringBuilder b = new StringBuilder();
        for (Subtitle s : subtitles) {
            if (s.cues == null) continue;
            for (Cue c : s.cues) {
                if (c.startMs * 1000 <= timeUs && timeUs < c.endMs * 1000) {
                    if (b.length() > 0) b.append('\n');
                    b.append(c.text.replaceAll("<[^>]*>|\\{[^}]*\\}", "").replace('\n', ' ').trim());
                    break;
                }
            }
        }
        return b.toString();
    }

    public long estimatedSize() {
        int sounds = 0;
        for (MovieInfo.Sound s : info.sounds) if (isKept(s)) sounds++;
        return ExportEngine.estimateSize(info, plan(), isQuick(), outputHeight(), sounds);
    }

    /** Whether an export can start. */
    public boolean isReady() {
        return info != null && folder != null && subtitlesReady() && talk().length > 0
                && !plan().isEmpty();
    }

    public JobSpec newJob() {
        JobSpec spec = new JobSpec();
        spec.id = UUID.randomUUID().toString();
        spec.movie = movie;
        spec.movieName = movieName;
        spec.movieSize = info.fileSize;
        spec.folder = folder;
        spec.folderName = folderName();
        for (Subtitle s : subtitles) {
            spec.subtitles.add(s.uri);
            spec.subtitleNames.add(s.name);
        }
        for (MovieInfo.Sound s : info.sounds) if (isKept(s)) spec.sounds.add(s.track);
        spec.gapMs = gapMs;
        spec.paddingMs = paddingMs();
        spec.height = outputHeight();
        spec.quick = isQuick();
        return spec;
    }
}
