package org.dialoguecutter.job;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.OsConstants;
import android.util.Log;
import androidx.media3.common.util.UnstableApi;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import org.dialoguecutter.cut.Cue;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.CutPlanner;
import org.dialoguecutter.cut.OutputNames;
import org.dialoguecutter.cut.Span;
import org.dialoguecutter.cut.Srt;
import org.dialoguecutter.cut.TextDecoder;
import org.dialoguecutter.media.Assembler;
import org.dialoguecutter.media.AudioConverter;
import org.dialoguecutter.media.MediaFile;
import org.dialoguecutter.media.MovieInfo;
import org.dialoguecutter.media.QuickPlan;
import org.dialoguecutter.media.SourceReader;
import org.dialoguecutter.media.Task;
import org.dialoguecutter.media.VideoEncoder;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Carries out one export from start to finish on the calling thread.
 *
 * <p>Every step leaves its finished work in the job's workspace, and looks there first. Running
 * the same job again therefore continues where it was interrupted, however that happened.
 */
@UnstableApi
public final class ExportEngine {
    /** Receives progress. Called on the engine's threads. */
    public interface Listener {
        void onPlan(CutPlan plan);

        void onProgress(String message, double fraction, long secondsLeft);
    }

    public static final class Result {
        public final List<String> names;
        public final Uri movie;

        Result(List<String> names, Uri movie) {
            this.names = names;
            this.movie = movie;
        }
    }

    private static final String TAG = "DialogueCutter";
    private static final long PIECE_US = 300_000_000;
    /** A piece that keeps failing is halved until it is this short. */
    private static final long SMALLEST_PIECE_US = 15_000_000;
    private static final long[] RETRY_AFTER_MS = {2_000, 10_000};
    private static final long SPACE_MARGIN = 200L * 1024 * 1024;

    private final Context context;
    private final JobSpec spec;
    private final Listener listener;
    private final Task task;
    private final OutputFolder folder;
    private Workspace workspace;
    private MovieInfo movie;
    private CutPlan plan;
    private List<List<Cue>> cues;

    private String message = "";
    private double stepFrom;
    private double stepTo;
    private double fraction;
    private double startFraction = -1;
    private long startTime;
    private long nextReport;

    public ExportEngine(Context context, JobSpec spec, Listener listener) {
        this.context = context;
        this.spec = spec;
        this.listener = listener;
        folder = new OutputFolder(context, spec.folder);
        task = new Task() {
            @Override
            public void progress(double f) {
                report(stepFrom + (stepTo - stepFrom) * f);
            }
        };
    }

    /** Asks the engine to stop soon. {@link #run} then throws {@link CancellationException}. */
    public void stop() {
        task.stop();
    }

    public Result run() throws IOException {
        try {
            workspace = new Workspace(context, spec.id);
            step("Reading the movie", 0, 0);
            prepare();
            boolean converts = !missingConversions().isEmpty();
            if (spec.quick) {
                double copyFrom = 0.02;
                if (converts) {
                    copyFrom = 0.6;
                    step("Converting the sound", 0.02, copyFrom);
                    convertSounds(task);
                }
                step("Copying the kept scenes", copyFrom, 0.99);
                return save(Collections.emptyList(), null);
            }
            return encodeAndSave();
        } catch (CancellationException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            if (task.isStopped()) throw new CancellationException();
            throw explain(e);
        }
    }

    // Preparing

    private void prepare() throws IOException {
        try (MediaFile file = openMovie()) {
            if (file.size != spec.movieSize) {
                throw new JobException("The movie file has changed since this export was started. "
                        + "Discard the export and start a new one.");
            }
            movie = MovieInfo.read(file, MovieInfo.nameUri(spec.movieName));
        }
        cues = new ArrayList<>();
        for (int i = 0; i < spec.subtitles.size(); i++) cues.add(subtitles(i));

        String saved = workspace.readText("plan.json");
        if (saved != null) {
            try {
                plan = JobState.planFromJson(new JSONObject(saved));
            } catch (JSONException e) {
                Log.w(TAG, "Unreadable plan, making it again", e);
            }
        }
        if (plan == null) {
            plan = CutPlanner.plan(cues, movie.durationUs, spec.gapMs, spec.paddingMs);
            if (plan.isEmpty()) {
                throw new JobException("None of the subtitles lie within the movie. "
                        + "Check that they belong to it.");
            }
            if (spec.quick) {
                step("Finding clean places to cut", 0, 0.02);
                try (MediaFile file = openMovie()) {
                    SourceReader reader = new SourceReader(file, MovieInfo.nameUri(spec.movieName));
                    plan = QuickPlan.find(reader, MovieInfo.video(reader), plan, task);
                }
            }
            try {
                workspace.writeText("plan.json", JobState.planToJson(plan).toString());
            } catch (JSONException e) {
                throw new IOException(e);
            }
        }
        listener.onPlan(plan);
        checkSpace();
    }

    private MediaFile openMovie() throws IOException {
        try {
            return MediaFile.open(context.getContentResolver(), spec.movie);
        } catch (FileNotFoundException e) {
            throw new JobException("The movie can no longer be opened. It may have been moved or "
                    + "deleted. Put it back and continue, or discard this export.", e);
        }
    }

    /** The subtitles are copied into the workspace first, so that a restart does not need them. */
    private List<Cue> subtitles(int i) throws IOException {
        String name = "subtitles-" + i + ".srt";
        String text = workspace.readText(name);
        if (text == null) {
            text = TextDecoder.decode(readAll(context, spec.subtitles.get(i))).text;
            workspace.writeText(name, text);
        }
        try {
            return Srt.parse(text);
        } catch (Srt.FormatException e) {
            throw new JobException(spec.subtitleNames.get(i) + ": " + e.getMessage());
        }
    }

    public static byte[] readAll(Context context, Uri uri) throws IOException {
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new FileNotFoundException();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[16384];
            int n;
            while ((n = in.read(b)) != -1) {
                out.write(b, 0, n);
                if (out.size() > 20_000_000) throw new JobException("This file is too large to be subtitles.");
            }
            return out.toByteArray();
        } catch (FileNotFoundException | SecurityException e) {
            throw new JobException("A subtitle file can no longer be opened. Select it again.", e);
        }
    }

    // Storage

    /** Bytes the finished movie is likely to need. */
    public static long estimateSize(MovieInfo movie, CutPlan plan, boolean quick, int height, int sounds) {
        double seconds = plan.outputUs() / 1e6;
        if (quick) return (long) (movie.fileSize * (plan.outputUs() / (double) movie.durationUs));
        return (long) (seconds * (VideoEncoder.bitrate(movie, height) + sounds * 192_000L) / 8);
    }

    private void checkSpace() throws IOException {
        long movieBytes = estimateSize(movie, plan, spec.quick, spec.height, spec.sounds.size());
        long pieces = 0;
        for (Piece p : allPieces()) if (!p.file.exists()) pieces += p.lengthUs();
        long temporary = spec.quick ? 0
                : (long) (pieces / 8e6 * VideoEncoder.bitrate(movie, spec.height));

        // Also proves, before an hour of work, that the folder can be written to.
        Uri probe = folder.create(".dialogue-cutter-test", OutputFolder.BINARY);
        long freeInFolder = folder.freeSpace(probe);
        folder.deleteQuietly(probe);
        long freeInApp = workspace.dir.getUsableSpace();

        boolean shared = folder.isOnMainStorage();
        long neededInApp = temporary + (shared ? movieBytes : 0) + SPACE_MARGIN;
        if (freeInApp < neededInApp) throw tooFull(neededInApp, freeInApp, "");
        if (!shared && freeInFolder >= 0 && freeInFolder < movieBytes + SPACE_MARGIN) {
            throw tooFull(movieBytes + SPACE_MARGIN, freeInFolder, " in the output folder");
        }
    }

    private static JobException tooFull(long needed, long free, String where) {
        return new JobException(String.format(Locale.ENGLISH, "There is not enough free space%s. This "
                + "export needs about %s, and %s is free.", where, gigabytes(needed), gigabytes(free)));
    }

    public static String gigabytes(long bytes) {
        return bytes >= 1_000_000_000 ? String.format(Locale.ENGLISH, "%.1f GB", bytes / 1e9)
                : Math.max(1, bytes / 1_000_000) + " MB";
    }

    // Sound

    private File soundFile(int track) {
        return workspace.file("sound-" + track);
    }

    private MovieInfo.Handling handling(int track) throws IOException {
        for (MovieInfo.Sound s : movie.sounds) if (s.track == track) return s.handling;
        throw new JobException("The movie no longer has the selected sound tracks. "
                + "Discard the export and start a new one.");
    }

    private List<Integer> missingConversions() throws IOException {
        List<Integer> out = new ArrayList<>();
        for (int track : spec.sounds) {
            if (handling(track) == MovieInfo.Handling.CONVERTED && !soundFile(track).exists()) out.add(track);
        }
        return out;
    }

    private void convertSounds(Task t) throws IOException {
        List<Integer> tracks = missingConversions();
        if (tracks.isEmpty()) return;
        try (MediaFile file = openMovie()) {
            SourceReader reader = new SourceReader(file, MovieInfo.nameUri(spec.movieName));
            List<AudioConverter.Job> jobs = new ArrayList<>();
            for (int i : tracks) jobs.add(new AudioConverter.Job(MovieInfo.track(reader, i), soundFile(i)));
            new AudioConverter(AudioConverter.deviceCodecs(context), plan, t).run(reader, jobs);
        }
    }

    // Picture

    /** Part of the picture that is encoded in one go. */
    private static final class Piece {
        final List<Span> spans;
        final File file;

        Piece(List<Span> spans, File file) {
            this.spans = spans;
            this.file = file;
        }

        long lengthUs() {
            return CutPlan.lengthUs(spans);
        }
    }

    /** All pieces in order, with those that an earlier attempt had to halve already halved. */
    private List<Piece> allPieces() {
        List<Piece> out = new ArrayList<>();
        if (spec.quick) return out;
        List<List<Span>> whole = plan.pieces(PIECE_US);
        for (int i = 0; i < whole.size(); i++) {
            addPiece(out, new Piece(whole.get(i), workspace.file("piece-" + i)));
        }
        return out;
    }

    private static void addPiece(List<Piece> out, Piece p) {
        if (!splitMark(p).exists()) {
            out.add(p);
            return;
        }
        List<Span> left = new ArrayList<>();
        List<Span> right = new ArrayList<>();
        long room = p.lengthUs() / 2;
        for (Span s : p.spans) {
            long n = s.lengthUs();
            if (room <= 0) {
                right.add(s);
            } else if (room >= n) {
                left.add(s);
            } else {
                left.add(new Span(s.startUs, s.startUs + room));
                right.add(new Span(s.startUs + room, s.endUs));
            }
            room -= n;
        }
        addPiece(out, new Piece(left, new File(p.file.getPath() + "a")));
        addPiece(out, new Piece(right, new File(p.file.getPath() + "b")));
    }

    private static File splitMark(Piece p) {
        return new File(p.file.getPath() + ".split");
    }

    private static final class SoundFailed extends RuntimeException {}

    private Result encodeAndSave() throws IOException {
        // Sound is converted on the processor while the picture is encoded on the video chip.
        AtomicReference<IOException> soundFailure = new AtomicReference<>();
        AtomicReference<Double> soundProgress = new AtomicReference<>(0.0);
        Task soundTask = new Task() {
            @Override
            public void progress(double f) {
                soundProgress.set(f);
            }

            @Override
            public void check() {
                if (task.isStopped()) stop();
                super.check();
            }
        };
        Thread sound = new Thread(() -> {
            try {
                convertSounds(soundTask);
            } catch (CancellationException stopped) {
                // The picture side reports it.
            } catch (IOException | RuntimeException e) {
                soundFailure.set(isDiskFull(e) ? new IOException(e) : new JobException("One of the sound tracks could not be converted. Discard "
                                + "this export and start again without it.", e));
            }
        }, "Sound");
        // There is no point in encoding for an hour if the sound has already failed.
        Task picture = new Task() {
            @Override
            public void progress(double f) {
                task.progress(f);
            }

            @Override
            public void check() {
                task.check();
                if (soundFailure.get() != null) throw new SoundFailed();
            }
        };
        sound.start();
        try {
            encodePieces(picture);
            if (sound.isAlive()) {
                step("Converting the sound", 0.92, 0.93);
                while (sound.isAlive()) {
                    task.check();
                    task.progress(soundProgress.get());
                    sound.join(500);
                }
            }
        } catch (SoundFailed e) {
            throw soundFailure.get();
        } catch (InterruptedException e) {
            throw new CancellationException();
        } finally {
            soundTask.stop();
            boolean interrupted = Thread.interrupted();
            try {
                sound.join(15_000);
            } catch (InterruptedException e) {
                interrupted = true;
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
        if (soundFailure.get() != null) throw soundFailure.get();

        List<Piece> pieces = allPieces();
        List<File> files = new ArrayList<>();
        long[] starts = new long[pieces.size()];
        long at = 0;
        for (int i = 0; i < starts.length; i++) {
            files.add(pieces.get(i).file);
            starts[i] = at;
            at += pieces.get(i).lengthUs();
        }
        step("Saving the movie", 0.93, 0.99);
        return save(files, starts);
    }

    private void encodePieces(Task picture) throws IOException {
        double total = plan.outputUs();
        try (VideoEncoder encoder = new VideoEncoder(context, spec.movie, spec.height,
                VideoEncoder.bitrate(movie, spec.height))) {
            int failures = 0;
            while (true) {
                // Looked up afresh each time, because a failure can halve a piece.
                List<Piece> pieces = allPieces();
                Piece next = null;
                long done = 0;
                for (Piece p : pieces) {
                    if (p.file.exists()) done += p.lengthUs();
                    else if (next == null) next = p;
                }
                if (next == null) return;
                step("Encoding the picture", 0.92 * done / total, 0.92 * (done + next.lengthUs()) / total);
                try {
                    encoder.encode(next.spans, next.file, picture);
                    failures = 0;
                } catch (IOException e) {
                    if (isDiskFull(e) || !new File(workspace.dir.getPath()).isDirectory()) throw e;
                    Log.w(TAG, "Piece failed: " + next.file.getName(), e);
                    openMovie().close();
                    if (failures < RETRY_AFTER_MS.length) {
                        // Often another app is holding the video chip, and a moment later it is free.
                        pause(RETRY_AFTER_MS[failures++]);
                    } else if (next.lengthUs() > SMALLEST_PIECE_US) {
                        if (!splitMark(next).createNewFile()) throw e;
                        failures = 1;
                    } else {
                        throw new JobException("This device could not re-encode the scene at "
                                + clock(next.spans.get(0).startUs) + ". Try the quick copy method, "
                                + "which leaves the picture as it is.", e);
                    }
                }
            }
        }
    }

    private void pause(long ms) {
        for (long waited = 0; waited < ms; waited += 200) {
            task.check();
            SystemClock.sleep(200);
        }
    }

    public static String clock(long us) {
        long s = us / 1_000_000;
        return String.format(Locale.ENGLISH, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60);
    }

    // Saving

    private Result save(List<File> pieces, long[] starts) throws IOException {
        removeUnfinishedOutput();
        String stem = OutputNames.stem(spec.movieName, folder.names());
        String movieName = stem + ".mp4";
        String partName = movieName + ".part";
        Uri part = folder.create(partName, OutputFolder.BINARY);
        workspace.writeText("output", part.toString());
        List<Uri> created = new ArrayList<>();
        try {
            ParcelFileDescriptor fd = folder.openForRandomAccess(part);
            if (fd != null) {
                try (ParcelFileDescriptor open = fd;
                        FileOutputStream out = new FileOutputStream(open.getFileDescriptor())) {
                    assemble(out.getChannel(), pieces, starts);
                }
            } else {
                // Some storage only takes a file from beginning to end.
                File local = workspace.file("movie");
                try (FileOutputStream out = new FileOutputStream(local)) {
                    assemble(out.getChannel(), pieces, starts);
                }
                folder.copy(local, part);
            }
            step("Saving the subtitles", 0.99, 1);
            List<String> names = new ArrayList<>();
            names.add(movieName);
            List<String> subtitleNames = OutputNames.subtitles(stem, spec.movieName, spec.subtitleNames);
            for (int i = 0; i < cues.size(); i++) {
                Uri srt = folder.create(subtitleNames.get(i), "application/x-subrip");
                created.add(srt);
                folder.write(srt, Srt.retimed(cues.get(i), plan).getBytes(StandardCharsets.UTF_8));
                names.add(subtitleNames.get(i));
            }
            Uri done = folder.rename(part, partName, movieName, "video/mp4");
            workspace.delete();
            return new Result(names, done);
        } catch (IOException | RuntimeException e) {
            // Nothing half-finished stays in the user's folder.
            for (Uri u : created) folder.deleteQuietly(u);
            folder.deleteQuietly(part);
            throw e;
        }
    }

    private void removeUnfinishedOutput() throws IOException {
        String left = workspace.readText("output");
        if (left == null) return;
        folder.deleteQuietly(Uri.parse(left));
        workspace.file("output").delete();
    }

    private void assemble(FileChannel target, List<File> pieces, long[] starts) throws IOException {
        try (MediaFile file = openMovie()) {
            SourceReader reader = new SourceReader(file, MovieInfo.nameUri(spec.movieName));
            List<Assembler.Sound> sounds = new ArrayList<>();
            for (int track : spec.sounds) {
                sounds.add(handling(track) == MovieInfo.Handling.CONVERTED
                        ? Assembler.Sound.converted(soundFile(track))
                        : Assembler.Sound.copied(MovieInfo.track(reader, track)));
            }
            try (Assembler a = spec.quick
                    ? Assembler.copyingVideo(plan, reader, MovieInfo.video(reader), movie.frameUs(),
                            sounds, target)
                    : Assembler.withEncodedVideo(plan, pieces, starts, movie.frameUs(), reader,
                            sounds, target)) {
                a.run(task);
            }
        }
    }

    /** Removes everything an export that will not be continued has left behind. */
    static void discard(Context context, JobSpec spec) {
        try {
            Workspace w = new Workspace(context, spec.id);
            String left = w.readText("output");
            if (left != null) new OutputFolder(context, spec.folder).deleteQuietly(Uri.parse(left));
            w.delete();
        } catch (IOException e) {
            Log.w(TAG, "Could not clean up", e);
        }
    }

    // Progress and errors

    private void step(String text, double from, double to) {
        message = text;
        stepFrom = from;
        stepTo = to;
        nextReport = 0;
        report(from);
        task.check();
    }

    private void report(double f) {
        fraction = Math.max(fraction, Math.min(1, f));
        long now = SystemClock.elapsedRealtime();
        if (now < nextReport) return;
        nextReport = now + 500;
        // Reading and planning say nothing about the speed of what follows.
        if (startFraction < 0 && stepTo > 0.02) {
            startFraction = fraction;
            startTime = now;
        }
        double gained = startFraction < 0 ? 0 : fraction - startFraction;
        long elapsed = now - startTime;
        long left = gained > 0.004 && elapsed > 10_000
                ? (long) (elapsed / gained * (1 - fraction) / 1000) : -1;
        listener.onProgress(message, fraction, left);
    }

    private static boolean isDiskFull(Throwable t) {
        for (; t != null; t = t.getCause()) {
            if (t instanceof ErrnoException && ((ErrnoException) t).errno == OsConstants.ENOSPC) return true;
            if (t.getMessage() != null && t.getMessage().contains("ENOSPC")) return true;
        }
        return false;
    }

    private JobException explain(Exception e) {
        if (e instanceof JobException) return (JobException) e;
        if (e instanceof QuickPlan.NotPossible) return new JobException(e.getMessage(), e);
        if (isDiskFull(e)) {
            return new JobException("The storage is full. Free some space and continue; finished work "
                    + "is kept.", e);
        }
        if (e instanceof SecurityException) {
            return new JobException("Android has withdrawn access to one of the files. Discard this "
                    + "export and select the files again.", e);
        }
        String doing = message.isEmpty() ? "working"
                : message.substring(0, 1).toLowerCase(Locale.ROOT) + message.substring(1);
        return new JobException("Something went wrong while " + doing + ". Continue to try again; "
                + "finished work is kept.", e);
    }
}
