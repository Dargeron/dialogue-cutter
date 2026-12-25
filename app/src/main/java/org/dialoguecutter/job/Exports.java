package org.dialoguecutter.job;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The one export there can be at a time: its state, on disk and in memory, and who watches it.
 * Lives as long as the process; activities come and go around it.
 */
@UnstableApi
public final class Exports {
    public interface Observer {
        /** Called on the main thread. {@code state} is null when there is no export. */
        void onExport(@Nullable JobState state);
    }

    private static final String TAG = "DialogueCutter";
    private static final long STORE_EVERY_MS = 5_000;
    private static Exports instance;

    private final Context context;
    private final AtomicFile file;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService disk = Executors.newSingleThreadExecutor(r -> new Thread(r, "Exports"));
    private final CopyOnWriteArrayList<Observer> observers = new CopyOnWriteArrayList<>();
    @Nullable private volatile JobState state;
    private volatile boolean running;
    private long storedAt;

    public static synchronized Exports get(Context context) {
        if (instance == null) instance = new Exports(context.getApplicationContext());
        return instance;
    }

    private Exports(Context context) {
        this.context = context;
        file = new AtomicFile(new File(context.getFilesDir(), "export.json"));
        // A few kilobytes, read once per process, before anything can be shown.
        try {
            state = JobState.fromJson(new JSONObject(
                    new String(file.readFully(), StandardCharsets.UTF_8)));
        } catch (IOException none) {
            state = null;
        } catch (JSONException | RuntimeException e) {
            Log.w(TAG, "The stored export cannot be read", e);
            file.delete();
        }
    }

    @Nullable
    public JobState state() {
        JobState s = state;
        if (s != null && s.status == JobState.Status.RUNNING && !running) {
            // The app was killed in the middle, and Android has not brought the service back.
            return s.change().status(JobState.Status.STOPPED)
                    .message("The export was interrupted. Finished work is kept.").build();
        }
        return s;
    }

    public boolean isRunning() {
        return running;
    }

    public void observe(Observer o) {
        observers.add(o);
        o.onExport(state());
    }

    public void unobserve(Observer o) {
        observers.remove(o);
    }

    public void start(JobSpec spec) {
        if (running) return;
        JobState s = new JobState.Builder(spec).message("Starting").build();
        begin(s);
    }

    /** Goes on with an export that was stopped, interrupted or failed. */
    public void resume() {
        JobState s = state;
        if (running || s == null || s.status == JobState.Status.DONE) return;
        begin(s.change().status(JobState.Status.RUNNING).message("Starting").details("")
                .progress(s.fraction, -1).build());
    }

    private void begin(JobState s) {
        running = true;
        set(s, true);
        try {
            context.startForegroundService(new Intent(context, ExportService.class));
        } catch (RuntimeException e) {
            // Android only allows this while the app is on screen.
            running = false;
            set(s.change().status(JobState.Status.STOPPED)
                    .message("Android did not let the export start. Try again.")
                    .details(Log.getStackTraceString(e)).build(), true);
        }
    }

    public void stop() {
        Intent i = new Intent(context, ExportService.class).setAction(ExportService.STOP);
        if (running) context.startService(i);
    }

    /** Forgets a finished export, or gives up one that is not running and frees its space. */
    public void clear() {
        JobState s = state;
        if (running || s == null) return;
        state = null;
        disk.execute(() -> {
            file.delete();
            if (s.status != JobState.Status.DONE) {
                ExportEngine.discard(context, s.spec);
                notifyObservers();
            }
        });
        notifyObservers();
    }

    // For the service

    /** Returns the export that should be running, or null. */
    @Nullable
    JobState claim() {
        JobState s = state;
        if (s == null || s.status != JobState.Status.RUNNING) return null;
        running = true;
        notifyObservers();
        return s;
    }

    void update(JobState s) {
        if (s.status != JobState.Status.RUNNING) running = false;
        set(s, s.status != JobState.Status.RUNNING
                || SystemClock.elapsedRealtime() - storedAt > STORE_EVERY_MS);
    }

    private void set(JobState s, boolean store) {
        state = s;
        if (store) {
            storedAt = SystemClock.elapsedRealtime();
            disk.execute(() -> store(s));
        }
        notifyObservers();
    }

    private void store(JobState s) {
        FileOutputStream out = null;
        try {
            out = file.startWrite();
            out.write(s.toJson().toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
        } catch (IOException | JSONException e) {
            Log.w(TAG, "The export's state could not be stored", e);
            if (out != null) file.failWrite(out);
        }
    }

    private void notifyObservers() {
        main.post(() -> {
            JobState s = state();
            for (Observer o : observers) o.onExport(s);
        });
    }

    // Leftovers

    public interface SpaceCallback {
        void onSize(long bytes);
    }

    /** Measures the temporary files of exports that no longer exist. */
    public void measureLeftovers(SpaceCallback callback) {
        JobState s = state;
        String id = s == null || s.status == JobState.Status.DONE ? "" : s.spec.id;
        disk.execute(() -> {
            long size = Workspace.size(Workspace.abandoned(context, id));
            main.post(() -> callback.onSize(size));
        });
    }

    public void deleteLeftovers(Runnable done) {
        JobState s = state;
        String id = s == null || s.status == JobState.Status.DONE ? "" : s.spec.id;
        disk.execute(() -> {
            Workspace.deleteAll(Workspace.abandoned(context, id));
            main.post(done);
        });
    }
}
