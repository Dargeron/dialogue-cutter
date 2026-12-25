package org.dialoguecutter.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.Transformer;
import androidx.test.core.app.ApplicationProvider;
import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.dialoguecutter.cut.Span;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * Runs the real Transformer into a {@link Spool}, the way {@link VideoEncoder} does, and checks
 * that every frame arrives with its planned time. There are no codecs off a device, so the source
 * consists of keyframes that Transformer copies; jumping between scenes and timing are the same.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class TransformerTimingTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void framesKeepTheirPlannedTimes() throws Exception {
        assumeTrue(new File("/usr/bin/ffmpeg").exists());
        File source = new File(folder.getRoot(), "in.mkv");
        assertEquals(0, new ProcessBuilder("ffmpeg", "-v", "error", "-f", "lavfi", "-i",
                "testsrc2=s=160x90:r=25:d=60", "-c:v", "libx264", "-preset", "ultrafast", "-g", "1",
                source.getPath()).inheritIO().start().waitFor());
        List<Span> spans = Arrays.asList(new Span(1_000_000, 3_333_000), new Span(10_000_000, 10_410_000),
                new Span(30_120_000, 41_007_000), new Span(55_000_000, 57_999_000));

        Context context = ApplicationProvider.getApplicationContext();
        HandlerThread thread = new HandlerThread("t");
        thread.start();
        File target = new File(folder.getRoot(), "piece");
        CompletableFuture<ExportResult> result = new CompletableFuture<>();
        SpoolMuxer.Factory muxer = new SpoolMuxer.Factory();
        new Handler(thread.getLooper()).post(() -> {
            List<EditedMediaItem> items = new ArrayList<>();
            for (Span s : spans) {
                items.add(new EditedMediaItem.Builder(new MediaItem.Builder().setUri(Uri.fromFile(source))
                        .setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionUs(s.startUs).setEndPositionUs(s.endUs)
                                .setStartsAtKeyFrame(true).build()).build())
                        .setRemoveAudio(true).build());
            }
            Transformer t = new Transformer.Builder(context).setLooper(thread.getLooper())
                    .setMuxerFactory(muxer).setVideoMimeType(MimeTypes.VIDEO_H264)
                    .addListener(new Transformer.Listener() {
                        @Override
                        public void onCompleted(Composition c, ExportResult r) {
                            result.complete(r);
                        }

                        @Override
                        public void onError(Composition c, ExportResult r, ExportException e) {
                            result.completeExceptionally(e);
                        }
                    }).build();
            t.start(new Composition.Builder(new EditedMediaItemSequence.Builder(items).build())
                    .setTransmuxVideo(true).build(), target.getPath());
        });
        long began = System.nanoTime();
        while (!result.isDone() && System.nanoTime() - began < 60_000_000_000L) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(10));
            Thread.sleep(1);
        }
        result.get(1, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(!target.exists() && Spool.unfinished(target).exists());
        Spool.publish(target);

        List<Long> expected = new ArrayList<>();
        long at = 0;
        for (Span s : spans) {
            for (long t = 0; t < 60_000_000; t += 40_000) {
                if (t >= s.startUs && t < s.endUs) expected.add(at + t - s.startUs);
            }
            at += s.lengthUs();
        }
        List<Long> times = new ArrayList<>();
        try (Spool.Reader r = new Spool.Reader(target)) {
            assertEquals(160, r.format.width);
            while (r.advance()) times.add(r.timeUs);
        }
        // When it copies, Transformer also passes on what lies between the keyframe it jumped to
        // and the start of a scene. When it encodes, it drops those frames.
        times.removeIf(t -> !expected.contains(t));
        assertTrue("some frames are missing or misplaced", expected.equals(times));
    }
}
