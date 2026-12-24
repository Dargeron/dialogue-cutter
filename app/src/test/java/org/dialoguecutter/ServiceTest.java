package org.dialoguecutter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import androidx.test.core.app.ApplicationProvider;
import java.io.File;
import java.util.function.BooleanSupplier;
import org.dialoguecutter.job.ExportService;
import org.dialoguecutter.job.Exports;
import org.dialoguecutter.job.JobSpec;
import org.dialoguecutter.job.JobState;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;

/** What becomes of an export when the process or the service goes away. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ServiceTest {
    private final Application app = ApplicationProvider.getApplicationContext();

    @After
    public void forget() throws Exception {
        ScreenTest.set(Exports.class, null, "instance", null);
    }

    private static JobSpec spec() {
        JobSpec s = new JobSpec();
        s.id = "service-test";
        s.movie = Uri.fromFile(new File("/nowhere/movie.mkv"));
        s.movieName = "movie.mkv";
        s.movieSize = 1;
        s.folder = Uri.parse("content://org.dialoguecutter.test/tree/root%3A");
        s.folderName = "Cut";
        s.gapMs = 10_000;
        s.paddingMs = 2_000;
        s.height = 1080;
        return s;
    }

    private static void await(BooleanSupplier condition) throws Exception {
        for (int i = 0; i < 500 && !condition.getAsBoolean(); i++) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10);
        }
        assertTrue("timed out", condition.getAsBoolean());
    }

    /** Behaves as a new process would: everything in memory is gone, the files remain. */
    private Exports afterProcessDeath() throws Exception {
        File stored = new File(app.getFilesDir(), "export.json");
        await(() -> stored.exists() && stored.length() > 0);
        Thread.sleep(200);
        forget();
        return Exports.get(app);
    }

    @Test
    public void anInterruptedExportIsOfferedAgain() throws Exception {
        Exports.get(app).start(spec());
        assertEquals(JobState.Status.RUNNING, Exports.get(app).state().status);
        Exports again = afterProcessDeath();
        assertFalse(again.isRunning());
        assertEquals(JobState.Status.STOPPED, again.state().status);
        assertEquals("movie.mkv", again.state().spec.movieName);
        Shadows.shadowOf(app).clearStartedServices();
        again.resume();
        assertTrue(again.isRunning());
        assertNotNull(Shadows.shadowOf(app).getNextStartedService());
        // Given up, it is forgotten for good.
        ScreenTest.set(Exports.class, again, "running", false);
        again.clear();
        assertNull(again.state());
        await(() -> !new File(app.getFilesDir(), "export.json").exists());
    }

    @Test
    public void theServiceCarriesOnWhenAndroidRestartsItAndReportsFailure() throws Exception {
        Exports.get(app).start(spec());
        Exports again = afterProcessDeath();
        ServiceController<ExportService> c = Robolectric.buildService(ExportService.class).create();
        // Android passes no intent when it restarts a service by itself.
        c.get().onStartCommand(null, 0, 1);
        assertNotNull(Shadows.shadowOf(c.get()).getLastForegroundNotification());
        await(() -> !again.isRunning());
        JobState s = again.state();
        assertEquals(JobState.Status.FAILED, s.status);
        assertTrue(s.message, s.message.contains("can no longer be opened"));
        assertFalse(s.message.contains("Exception"));
        assertTrue(s.details.contains("FileNotFoundException"));
        await(() -> Shadows.shadowOf(c.get()).isStoppedBySelf());
        c.destroy();
        assertEquals(JobState.Status.FAILED, afterProcessDeath().state().status);
    }

    @Test
    public void withoutAnExportTheServiceEnds() {
        ServiceController<ExportService> c = Robolectric.buildService(ExportService.class, new Intent()).create();
        c.get().onStartCommand(new Intent(), 0, 1);
        assertTrue(Shadows.shadowOf(c.get()).isStoppedBySelf());
        c.destroy();
    }
}
