package org.dialoguecutter.job;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import androidx.media3.common.util.UnstableApi;
import java.util.concurrent.CancellationException;
import org.dialoguecutter.R;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.ui.MainActivity;

/** Keeps an export going while the app is in the background or the screen is off. */
@UnstableApi
public final class ExportService extends Service {
    static final String STOP = "org.dialoguecutter.STOP";
    private static final String PROGRESS_CHANNEL = "progress";
    private static final String RESULT_CHANNEL = "result";
    private static final int PROGRESS_ID = 1;
    private static final int RESULT_ID = 2;
    private static final long WAKE_MS = 15 * 60_000;

    private NotificationManager notifications;
    private PowerManager.WakeLock wakeLock;
    private long wakeRenewed;
    private volatile ExportEngine engine;
    private volatile String stopMessage = "";
    private Exports exports;

    @Override
    public void onCreate() {
        super.onCreate();
        exports = Exports.get(this);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(
                PROGRESS_CHANNEL, "Export progress", NotificationManager.IMPORTANCE_LOW));
        notifications.createNotificationChannel(new NotificationChannel(
                RESULT_CHANNEL, "Finished exports", NotificationManager.IMPORTANCE_DEFAULT));
        wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DialogueCutter:export");
        wakeLock.setReferenceCounted(false);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            stopEngine("Stopped. Finished work is kept.");
            if (engine == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (engine != null) return START_STICKY;
        JobState job = exports.claim();
        if (job == null) {
            // Also the promise made by startForegroundService has to be kept.
            goForeground("Dialogue Cutter", 0);
            finish();
            return START_NOT_STICKY;
        }
        if (!goForeground(job.message, job.fraction)) {
            // Restarted by Android in the background, where it does not allow this any more.
            JobState stopped = job.change().status(JobState.Status.STOPPED)
                    .message("The export was interrupted. Finished work is kept.").build();
            exports.update(stopped);
            announce("Export interrupted", "Open the app to continue.");
            stopSelf();
            return START_NOT_STICKY;
        }
        notifications.cancel(RESULT_ID);
        stopMessage = "";
        keepAwake();
        Worker worker = new Worker(job);
        engine = worker.engine;
        worker.start();
        return START_STICKY;
    }

    private void stopEngine(String why) {
        ExportEngine e = engine;
        if (e == null) return;
        stopMessage = why;
        e.stop();
    }

    /** Android 15 allows media processing for six hours a day unless the app is opened. */
    @Override
    public void onTimeout(int startId, int fgsType) {
        stopEngine("Android stopped the export because it ran for a long time in the background. "
                + "Finished work is kept.");
        leaveForeground();
        stopSelf();
    }

    private final class Worker extends Thread implements ExportEngine.Listener {
        private JobState state;
        final ExportEngine engine;

        Worker(JobState job) {
            super("Export");
            state = job;
            engine = new ExportEngine(ExportService.this, job.spec, this);
        }

        @Override
        public void run() {
            try {
                ExportEngine.Result r = engine.run();
                state = state.change().status(JobState.Status.DONE).progress(1, -1).message("")
                        .result(r.names, r.movie.toString()).build();
                announce("Export finished", r.names.get(0));
            } catch (CancellationException e) {
                state = state.change().status(JobState.Status.STOPPED).progress(state.fraction, -1)
                        .message(stopMessage.isEmpty() ? "Stopped. Finished work is kept." : stopMessage)
                        .build();
            } catch (Throwable e) {
                // OutOfMemoryError included: the state must not claim that work is going on.
                Log.e("DialogueCutter", "Export failed", e);
                String what = e instanceof JobException ? e.getMessage()
                        : "The app ran into an unexpected problem. Continue to try again.";
                state = state.change().status(JobState.Status.FAILED).progress(state.fraction, -1)
                        .message(what).details(Log.getStackTraceString(e)).build();
                announce("Export stopped", what);
            }
            exports.update(state);
            finish();
        }

        @Override
        public synchronized void onPlan(CutPlan plan) {
            state = state.change().plan(plan).build();
            exports.update(state);
        }

        @Override
        public synchronized void onProgress(String message, double fraction, long secondsLeft) {
            // After a restart the engine works its way back up; do not show less than before.
            double shown = Math.max(state.fraction, fraction);
            boolean notify = !message.equals(state.message)
                    || (int) (shown * 100) != (int) (state.fraction * 100);
            state = state.change().message(message).progress(shown, secondsLeft).build();
            exports.update(state);
            if (notify) notifications.notify(PROGRESS_ID, progress(message, shown));
            if (SystemClock.elapsedRealtime() - wakeRenewed > WAKE_MS / 3) keepAwake();
        }
    }

    private void keepAwake() {
        wakeRenewed = SystemClock.elapsedRealtime();
        wakeLock.acquire(WAKE_MS);
    }

    private void finish() {
        engine = null;
        leaveForeground();
        stopSelf();
    }

    private void leaveForeground() {
        if (wakeLock.isHeld()) wakeLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    private boolean goForeground(String message, double fraction) {
        Notification n = progress(message, fraction);
        try {
            if (Build.VERSION.SDK_INT >= 35) {
                startForeground(PROGRESS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(PROGRESS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(PROGRESS_ID, n);
            }
            return true;
        } catch (RuntimeException e) {
            Log.w("DialogueCutter", "Could not run in the foreground", e);
            return false;
        }
    }

    private PendingIntent openApp() {
        return PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification progress(String message, double fraction) {
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, ExportService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        int percent = (int) (fraction * 100);
        return new Notification.Builder(this, PROGRESS_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(message)
                .setContentText(percent + "%")
                .setProgress(100, percent, false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setContentIntent(openApp())
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
    }

    private void announce(String title, String text) {
        notifications.notify(RESULT_ID, new Notification.Builder(this, RESULT_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build());
    }

    @Override
    public void onDestroy() {
        ExportEngine e = engine;
        if (e != null) e.stop();
        if (wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
