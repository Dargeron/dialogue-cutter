package org.dialoguecutter;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.content.pm.ProviderInfo;
import android.net.Uri;
import android.provider.DocumentsContract;
import androidx.test.core.app.ApplicationProvider;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import org.dialoguecutter.cut.Cue;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.Srt;
import org.dialoguecutter.job.ExportEngine;
import org.dialoguecutter.job.JobException;
import org.dialoguecutter.job.JobSpec;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Whole quick-copy exports, from picked files to the files in the chosen folder. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ExportTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final Context context = ApplicationProvider.getApplicationContext();
    private File movie;
    private File subtitles;
    private CutPlan plan;

    @Before
    public void files() throws Exception {
        assumeTrue(Ffmpeg.isAvailable());
        FakeStorage.root = folder.newFolder("Cut");
        FakeStorage.canRename = true;
        ProviderInfo info = new ProviderInfo();
        info.authority = FakeStorage.AUTHORITY;
        info.exported = true;
        info.grantUriPermissions = true;
        info.readPermission = android.Manifest.permission.MANAGE_DOCUMENTS;
        info.writePermission = android.Manifest.permission.MANAGE_DOCUMENTS;
        Robolectric.buildContentProvider(FakeStorage.class).create(info);

        movie = new File(folder.getRoot(), "Test movie #1.mkv");
        Ffmpeg.make(movie, "-f", "lavfi", "-i", "testsrc2=s=320x180:r=25:d=120",
                "-f", "lavfi", "-i", "sine=d=120", "-c:v", "libx264", "-preset", "ultrafast", "-g", "50",
                "-c:a", "aac");
        subtitles = new File(folder.getRoot(), "Test movie #1.zh.srt");
        List<Cue> cues = Arrays.asList(new Cue(20_000, 22_000, "第一句"), new Cue(60_000, 65_000, "第二句"),
                new Cue(66_000, 67_000, "第三句"), new Cue(500_000, 501_000, "太晚了"));
        StringBuilder srt = new StringBuilder();
        int n = 1;
        for (Cue c : cues) {
            srt.append(n++).append("\r\n").append(Srt.stamp(c.startMs)).append(" --> ")
                    .append(Srt.stamp(c.endMs)).append("\r\n").append(c.text).append("\r\n\r\n");
        }
        Files.write(subtitles.toPath(), srt.toString().getBytes("GB18030"));
    }

    private JobSpec spec() {
        JobSpec s = new JobSpec();
        s.id = "test";
        s.movie = Uri.fromFile(movie);
        s.movieName = movie.getName();
        s.movieSize = movie.length();
        s.folder = DocumentsContract.buildTreeDocumentUri(FakeStorage.AUTHORITY, "root:");
        s.folderName = "Cut";
        s.subtitles.add(Uri.fromFile(subtitles));
        s.subtitleNames.add(subtitles.getName());
        s.sounds.add(1);
        s.gapMs = 10_000;
        s.paddingMs = 2_000;
        s.height = 180;
        s.quick = true;
        return s;
    }

    private ExportEngine engine(JobSpec spec, double stopAt) {
        ExportEngine[] engine = new ExportEngine[1];
        engine[0] = new ExportEngine(context, spec, new ExportEngine.Listener() {
            @Override
            public void onPlan(CutPlan p) {
                plan = p;
            }

            @Override
            public void onProgress(String message, double fraction, long secondsLeft) {
                if (fraction >= stopAt) engine[0].stop();
            }
        });
        return engine[0];
    }

    private static List<String> results() {
        String[] names = FakeStorage.root.list();
        Arrays.sort(names);
        return Arrays.asList(names);
    }

    private File workspace() {
        return new File(context.getExternalFilesDir("Movies"), "job-test");
    }

    private void checkResults() throws Exception {
        assertEquals(Arrays.asList("Test movie #1 (dialogue cut).mp4", "Test movie #1 (dialogue cut).zh.srt"), results());
        assertFalse(workspace().exists());
        File out = new File(FakeStorage.root, results().get(0));
        assertEquals("", Ffmpeg.complaints(out));
        assertEquals(plan.outputUs() / 1e6,
                Double.parseDouble(Ffmpeg.probe(out, "-show_entries", "format=duration", "-of", "csv=p=0")), 0.05);
        List<Cue> cues = Srt.parse(new String(Files.readAllBytes(
                new File(FakeStorage.root, results().get(1)).toPath()), "UTF-8"));
        assertEquals(3, cues.size());
        assertEquals("第三句", cues.get(2).text);
        assertEquals(plan.toOutputUs(66_000_000) / 1000, cues.get(2).startMs);
    }

    @Test
    public void quickCopyArrivesInTheFolder() throws Exception {
        ExportEngine.Result r = engine(spec(), 2).run();
        assertEquals(results(), r.names);
        assertTrue(r.movie.toString().endsWith("mp4"));
        checkResults();
    }

    @Test
    public void storageWithoutRenamingWorksToo() throws Exception {
        FakeStorage.canRename = false;
        engine(spec(), 2).run();
        checkResults();
    }

    @Test
    public void aStoppedExportLeavesNothingBehindAndCanContinue() throws Exception {
        try {
            engine(spec(), 0.02).run();
            fail();
        } catch (CancellationException expected) {
            assertEquals(Collections.emptyList(), results());
        }
        assertTrue(new File(workspace(), "plan.json").exists());
        // The subtitles are no longer needed, because the workspace has a copy.
        assertTrue(subtitles.delete());
        // A half-written file from a killed process is removed as well.
        File left = new File(FakeStorage.root, "Test movie #1 (dialogue cut).mp4.part");
        assertTrue(left.createNewFile());
        Uri tree = spec().folder;
        Files.write(new File(workspace(), "output").toPath(), DocumentsContract.buildDocumentUriUsingTree(
                tree, "root:" + left.getName()).toString().getBytes("UTF-8"));
        engine(spec(), 2).run();
        checkResults();
    }

    @Test
    public void problemsAreExplained() throws Exception {
        JobSpec changed = spec();
        changed.movieSize++;
        failsWith(changed, "has changed");
        JobSpec gone = spec();
        gone.movie = Uri.fromFile(new File(folder.getRoot(), "gone.mkv"));
        failsWith(gone, "can no longer be opened");
        Files.write(subtitles.toPath(), "nothing here".getBytes());
        failsWith(spec(), "No subtitle timings");
        assertEquals(Collections.emptyList(), results());
    }

    private void failsWith(JobSpec spec, String words) throws Exception {
        try {
            engine(spec, 2).run();
            fail(words);
        } catch (JobException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(words));
        }
    }

    @Test
    public void namesAreNotReused() throws Exception {
        engine(spec(), 2).run();
        byte[] first = Files.readAllBytes(new File(FakeStorage.root, results().get(0)).toPath());
        engine(spec(), 2).run();
        assertEquals(4, results().size());
        assertArrayEquals(first, Files.readAllBytes(new File(FakeStorage.root, results().get(0)).toPath()));
    }
}
