package org.dialoguecutter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.transformer.Codec;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.dialoguecutter.cut.Cue;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.CutPlanner;
import org.dialoguecutter.cut.Span;
import org.dialoguecutter.cut.Srt;
import org.dialoguecutter.media.Assembler;
import org.dialoguecutter.media.AudioConverter;
import org.dialoguecutter.media.MediaFile;
import org.dialoguecutter.media.MovieInfo;
import org.dialoguecutter.media.QuickPlan;
import org.dialoguecutter.media.SourceReader;
import org.dialoguecutter.media.Spool;
import org.dialoguecutter.media.Task;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Cuts real movies hundreds of times and measures the result. Each movie flashes white and beeps
 * at every full second, so sound that slips against the picture shows up as a number.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class EngineTest {
    @ClassRule public static final TemporaryFolder folder = new TemporaryFolder();
    private static final int SECONDS = 2400;
    private static final Task TASK = new Task() {
        @Override
        public void progress(double fraction) {
            assertTrue("" + fraction, fraction >= 0 && fraction <= 1);
        }
    };

    @Before
    public void needsFfmpeg() {
        assumeTrue(Ffmpeg.isAvailable());
    }

    private static File movie(String name, String rate, String... codecs) throws Exception {
        File f = new File(folder.getRoot(), name);
        if (f.exists()) return f;
        List<String> a = new ArrayList<>(Arrays.asList(
                "-f", "lavfi", "-i", "color=black:s=64x64:r=" + rate + ":d=" + SECONDS
                        + ",drawbox=enable='lt(mod(t+0.001,1),0.042)':c=white:t=fill",
                "-f", "lavfi", "-i", "aevalsrc='0.8*sin(2*PI*1000*t)*lt(mod(t,1),0.05)':s=48000:d=" + SECONDS));
        a.addAll(Arrays.asList(codecs));
        Ffmpeg.make(f, a.toArray(new String[0]));
        return f;
    }

    /** Short lines with random silences around the limit: about 200 cuts in 40 minutes. */
    static List<Cue> cues() {
        Random r = new Random(7);
        List<Cue> cues = new ArrayList<>();
        long at = 25_000;
        while (at < SECONDS * 1000L - 20_000) {
            long length = 700 + r.nextInt(4000);
            cues.add(new Cue(at, at + length, "line " + cues.size()));
            at += length + (r.nextInt(3) == 0 ? r.nextInt(3000) : 4000 + r.nextInt(7000));
        }
        return cues;
    }

    private static CutPlan plan(long durationUs) {
        return CutPlanner.plan(Collections.singletonList(cues()), durationUs, 5000, 600);
    }

    private File quick(File source, String name) throws Exception {
        File out = new File(folder.getRoot(), name);
        Uri uri = Uri.fromFile(source);
        MovieInfo info = MovieInfo.read(MediaFile.open(source), uri);
        assertTrue(info.canCopyPicture);
        CutPlan wanted = plan(info.durationUs);
        assertTrue("cuts: " + wanted.removed().size(), wanted.removed().size() > 150);
        try (SourceReader r = new SourceReader(MediaFile.open(source), uri);
                RandomAccessFile file = new RandomAccessFile(out, "rw")) {
            SourceReader.Track video = MovieInfo.video(r);
            CutPlan actual = QuickPlan.find(r, video, wanted, TASK);
            CutPlan estimate = QuickPlan.estimate(wanted, info.keyframesUs);
            // Everything that was asked for is still there.
            for (Span s : wanted.kept) {
                Span k = actual.kept.get(actual.indexAt(s.startUs));
                assertTrue(s + " in " + k, k.startUs <= s.startUs && k.endUs >= s.endUs);
            }
            System.out.printf("%s: wanted %.1f s, kept %.1f s, estimated %.1f s, %d cuts%n", name,
                    wanted.outputUs() / 1e6, actual.outputUs() / 1e6, estimate.outputUs() / 1e6,
                    actual.kept.size());
            List<Assembler.Sound> sounds = new ArrayList<>();
            for (SourceReader.Track t : r.tracks()) {
                if (t.type == C.TRACK_TYPE_AUDIO) sounds.add(Assembler.Sound.copied(t));
            }
            try (Assembler a = Assembler.copyingVideo(actual, r, video, info.frameUs(), sounds,
                    file.getChannel())) {
                a.run(TASK);
            }
            check(out, actual, sounds.size(), 0.030);
        }
        return out;
    }

    private static void check(File out, CutPlan plan, int sounds, double tolerance) throws Exception {
        MovieInfo read = MovieInfo.read(MediaFile.open(out), Uri.fromFile(out));
        assertEquals(plan.outputUs() / 1e6, read.durationUs / 1e6, 0.1);
        assertEquals(sounds, read.sounds.size());
        String keep = System.getProperty("keep.dir", "");
        if (!keep.isEmpty()) java.nio.file.Files.copy(out.toPath(), new File(keep, out.getName()).toPath());
        assertEquals("", Ffmpeg.complaints(out));
        double[] times = Ffmpeg.pictureTimes(out);
        assertEquals(0, times[0], 0.0001);
        for (int i = 1; i < times.length; i++) {
            assertTrue("at " + times[i], times[i] > times[i - 1] && times[i] - times[i - 1] < 0.13);
        }
        assertEquals(plan.outputUs() / 1e6, times[times.length - 1], 0.1);
        List<Double> flashes = Ffmpeg.flashes(out);
        // A flash or beep that a cut went through has no partner to compare with.
        List<Double> whole = new ArrayList<>(flashes);
        for (int i = 0; i < plan.kept.size(); i++) {
            double join = plan.outputStartUs(i) / 1e6;
            whole.removeIf(f -> Math.abs(f - join) < 0.41);
        }
        for (int s = 0; s < sounds; s++) {
            List<Double> offsets = Ffmpeg.offsets(whole, Ffmpeg.beeps(out, s));
            assertTrue(offsets.size() + " of " + whole.size(), offsets.size() > whole.size() * 0.98);
            double worst = offsets.stream().mapToDouble(Math::abs).max().orElse(9);
            double early = mean(offsets.subList(0, 60));
            double late = mean(offsets.subList(offsets.size() - 60, offsets.size()));
            System.out.printf("  sound %d: worst %.1f ms, mean of first 60 %.1f ms, of last 60 %.1f ms, "
                    + "%d pairs%n", s, worst * 1000, early * 1000, late * 1000, offsets.size());
            assertTrue("worst " + worst, worst < tolerance);
            assertEquals("drift", early, late, 0.008);
        }
        // Every line that contains a full second shows a flash at that second.
        List<Cue> cues = cues();
        List<Cue> moved = parse(Srt.retimed(cues, plan));
        assertEquals(cues.size(), moved.size());
        for (int i = 0; i < cues.size(); i++) {
            long second = (cues.get(i).startMs / 1000 + 1) * 1000;
            if (second > cues.get(i).endMs) continue;
            double expected = (moved.get(i).startMs + second - cues.get(i).startMs) / 1000.0;
            double nearest = flashes.stream().mapToDouble(f -> Math.abs(f - expected)).min().orElse(9);
            assertTrue("subtitle " + i + " off by " + nearest, nearest < tolerance);
        }
    }

    private static double mean(List<Double> values) {
        return values.stream().mapToDouble(d -> d).average().orElse(9);
    }

    private static List<Cue> parse(String s) {
        try {
            return Srt.parse(s);
        } catch (Srt.FormatException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    public void quickCopyOfMkvWithTwoSoundTracks() throws Exception {
        File source = movie("a.mkv", "25", "-map", "0:v", "-map", "1:a", "-map", "1:a",
                "-c:v", "libx264", "-preset", "veryfast", "-bf", "3", "-g", "120",
                "-c:a:0", "aac", "-c:a:1", "ac3",
                "-metadata:s:a:0", "language=chi", "-metadata:s:a:1", "language=eng");
        File out = quick(source, "quick-a.mp4");
        String tags = Ffmpeg.probe(out, "-select_streams", "a", "-show_entries",
                "stream=codec_name:stream_tags=language", "-of", "csv=p=0");
        assertEquals("aac,zho\nac3,eng", tags.replaceAll(",(?=\n|$)", ""));
    }

    @Test
    public void quickCopyOfHevcWithOpenGroups() throws Exception {
        File source = movie("b.mp4", "25", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params",
                "log-level=error:open-gop=1:keyint=75:min-keyint=20:bframes=4", "-tag:v", "hvc1",
                "-c:a", "aac", "-ar", "44100");
        quick(source, "quick-b.mp4");
    }

    /** The exact path, with an all-keyframe source standing in for the device's encoder. */
    @Test
    public void exactCutsFromEncodedPieces() throws Exception {
        File source = movie("c.mkv", "24000/1001", "-map", "0:v", "-map", "1:a", "-map", "1:a",
                "-c:v", "libx264", "-preset", "ultrafast", "-g", "1", "-c:a:0", "aac", "-c:a:1", "eac3");
        Uri uri = Uri.fromFile(source);
        MovieInfo info = MovieInfo.read(MediaFile.open(source), uri);
        CutPlan plan = plan(info.durationUs);
        List<List<Span>> pieces = plan.pieces(300_000_000);
        List<File> files = new ArrayList<>();
        long[] starts = new long[pieces.size()];
        try (SourceReader r = new SourceReader(MediaFile.open(source), uri)) {
            SourceReader.Track video = MovieInfo.video(r);
            r.select(video.index);
            long at = 0;
            for (int i = 0; i < pieces.size(); i++) {
                starts[i] = at;
                File f = new File(folder.getRoot(), "piece" + i);
                Spool.Writer w = new Spool.Writer(f, video.format);
                long inPiece = 0;
                for (Span s : pieces.get(i)) {
                    r.seekTo(s.startUs);
                    SourceReader.Sample x;
                    while ((x = r.next()) != null && x.timeUs < s.endUs) {
                        if (x.timeUs >= s.startUs) w.write(inPiece + x.timeUs - s.startUs, true, x.data, x.size);
                    }
                    inPiece += s.lengthUs();
                }
                w.finish();
                files.add(f);
                at += inPiece;
            }
        }
        File out = new File(folder.getRoot(), "exact-c.mp4");
        try (SourceReader r = new SourceReader(MediaFile.open(source), uri);
                RandomAccessFile file = new RandomAccessFile(out, "rw")) {
            List<Assembler.Sound> sounds = new ArrayList<>();
            for (SourceReader.Track t : r.tracks()) {
                if (t.type == C.TRACK_TYPE_AUDIO) sounds.add(Assembler.Sound.copied(t));
            }
            try (Assembler a = Assembler.withEncodedVideo(plan, files, starts, info.frameUs(), r, sounds,
                    file.getChannel())) {
                a.run(TASK);
            }
        }
        // At 23.976 frames per second the flash itself comes up to a frame (42 ms) after the second.
        check(out, plan, 2, 0.060);
    }

    /** Sound that has to be converted comes out at exactly the planned length and places. */
    @Test
    public void convertedSoundIsCutToTheSample() throws Exception {
        File source = movie("d.mkv", "25", "-map", "0:v", "-map", "1:a", "-map", "1:a",
                "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "pcm_s16le", "-ac:a:0", "1", "-ac:a:1", "2");
        Uri uri = Uri.fromFile(source);
        CutPlan plan = plan(MovieInfo.read(MediaFile.open(source), uri).durationUs);
        List<AudioConverter.Job> jobs = new ArrayList<>();
        File[] targets = {new File(folder.getRoot(), "s0"), new File(folder.getRoot(), "s1")};
        try (SourceReader r = new SourceReader(MediaFile.open(source), uri)) {
            for (SourceReader.Track t : r.tracks()) {
                if (t.type == C.TRACK_TYPE_AUDIO) jobs.add(new AudioConverter.Job(t, targets[jobs.size()]));
            }
            new AudioConverter(new AudioConverter.Codecs() {
                @Override
                public Codec decoder(Format format) {
                    return new FakeCodec(format, false);
                }

                @Override
                public Codec encoder(Format format) {
                    return new FakeCodec(format, true);
                }
            }, plan, TASK).run(r, jobs);
        }
        for (File target : targets) {
            Spool.Reader s = new Spool.Reader(target);
            int channels = s.format.channelCount;
            long frame = -1024;
            long quiet = 0;
            int beeps = 0;
            while (s.advance()) {
                assertEquals(frame / 48000.0, s.timeUs / 1e6, 0.0001);
                ByteBuffer b = s.buffer().order(ByteOrder.nativeOrder());
                for (int i = 0; i < 1024; i++, frame++) {
                    int v = Math.abs(b.getShort(i * channels * 2));
                    if (v > 3000) {
                        if (quiet > 9600) {
                            // The beep belongs to a full second of the source, wherever it went.
                            long outUs = frame * 1_000_000 / 48000;
                            int k = 0;
                            while (plan.outputEndUs(k) <= outUs) k++;
                            long at = plan.kept.get(k).startUs + outUs - plan.outputStartUs(k);
                            long off = at % 1_000_000;
                            boolean cutThrough = outUs - plan.outputStartUs(k) < 60_000;
                            assertTrue("off by " + off + " us at " + at, off < 1000 || off > 999_000 || cutThrough);
                            beeps++;
                        }
                        quiet = 0;
                    } else {
                        quiet++;
                    }
                }
            }
            assertTrue("" + beeps, beeps > 1000);
            assertEquals(plan.outputUs() * 48 / 1000, frame, 1024);
        }
    }

    /**
     * An output of more than 4 GB, where 32-bit positions in the file no longer reach. Too slow
     * and large for every run; set BIG_TEST_DIR to include it.
     */
    @Test
    public void outputBeyondFourGigabytes() throws Exception {
        String dir = System.getProperty("big.dir", "");
        assumeTrue(!dir.isEmpty());
        File part = new File(dir, "part.mkv");
        File source = new File(dir, "big.mkv");
        int length = 720;
        if (!source.exists()) {
            Ffmpeg.make(part, "-f", "lavfi", "-i", "testsrc2=s=1920x1080:r=25:d=20,noise=alls=60:allf=t,"
                    + "drawbox=c=black:t=fill,noise=alls=40:allf=t,"
                    + "drawbox=enable='lt(mod(t+0.001,1),0.042)':c=white:t=fill",
                    "-c:v", "libx264", "-preset", "ultrafast", "-b:v", "100M", "-g", "50", "-bf", "2");
            Ffmpeg.make(source, "-stream_loop", String.valueOf(length / 20 - 1), "-i", part.getPath(),
                    "-f", "lavfi", "-i", "aevalsrc='0.8*sin(2*PI*1000*t)*lt(mod(t,1),0.05)':s=48000:d=" + length,
                    "-map", "0:v", "-map", "1:a", "-map", "1:a", "-map", "1:a", "-c:v", "copy",
                    "-c:a:0", "aac", "-c:a:1", "ac3", "-c:a:2", "eac3");
        }
        File out = new File(dir, "big-out.mp4");
        Uri uri = Uri.fromFile(source);
        MovieInfo info = MovieInfo.read(MediaFile.open(source), uri);
        List<Cue> cues = new ArrayList<>();
        for (long at = 1000; at < length * 1000 - 10_000; at += 12_000) cues.add(new Cue(at, at + 6_000, "x"));
        CutPlan wanted = CutPlanner.plan(Collections.singletonList(cues), info.durationUs, 5000, 1000);
        long began = System.nanoTime();
        CutPlan actual;
        try (SourceReader r = new SourceReader(MediaFile.open(source), uri);
                RandomAccessFile file = new RandomAccessFile(out, "rw")) {
            SourceReader.Track video = MovieInfo.video(r);
            actual = QuickPlan.find(r, video, wanted, TASK);
            List<Assembler.Sound> sounds = new ArrayList<>();
            for (SourceReader.Track t : r.tracks()) {
                if (t.type == C.TRACK_TYPE_AUDIO) sounds.add(Assembler.Sound.copied(t));
            }
            try (Assembler a = Assembler.copyingVideo(actual, r, video, info.frameUs(), sounds, file.getChannel())) {
                a.run(TASK);
            }
        }
        double seconds = (System.nanoTime() - began) / 1e9;
        System.out.printf("  %.2f GB in, %.2f GB out, %d stretches, %.0f s%n", source.length() / 1e9,
                out.length() / 1e9, actual.kept.size(), seconds);
        assertTrue("" + out.length(), out.length() > 0xFFFFFFFFL + 100_000_000);
        assertEquals("", Ffmpeg.complaints(out));
        List<Double> flashes = Ffmpeg.flashes(out);
        for (int s = 0; s < 3; s++) {
            List<Double> offsets = Ffmpeg.offsets(flashes, Ffmpeg.beeps(out, s));
            double worst = offsets.subList(1, offsets.size()).stream().mapToDouble(Math::abs).max().orElse(9);
            System.out.printf("  sound %d: worst %.1f ms of %d pairs%n", s, worst * 1000, offsets.size());
            assertTrue("worst " + worst, worst < 0.045);
        }
        // Media3, which most Android players use, reads it as well.
        MovieInfo read = MovieInfo.read(MediaFile.open(out), Uri.fromFile(out));
        assertEquals(actual.outputUs() / 1e6, read.durationUs / 1e6, 0.1);
        assertEquals(3, read.sounds.size());
    }

    private static File piece(File source, String name) throws Exception {
        File f = new File(folder.getRoot(), name);
        try (SourceReader r = new SourceReader(MediaFile.open(source), Uri.fromFile(source))) {
            SourceReader.Track video = MovieInfo.video(r);
            r.select(video.index);
            r.seekTo(0);
            Spool.Writer w = new Spool.Writer(f, video.format);
            SourceReader.Sample x;
            while ((x = r.next()) != null) w.write(x.timeUs, x.key, x.data, x.size);
            w.finish();
        }
        return f;
    }

    /** An encoder that sets itself up differently for some pieces must not spoil the others. */
    @Test
    public void piecesWithDifferentHeadersPlayThrough() throws Exception {
        File one = new File(folder.getRoot(), "one.mp4");
        File two = new File(folder.getRoot(), "two.mp4");
        String[] input = {"-f", "lavfi", "-i", "testsrc2=s=320x180:r=25:d=8", "-f", "lavfi", "-i", "sine=d=8"};
        List<String> a = new ArrayList<>(Arrays.asList(input));
        a.addAll(Arrays.asList("-c:v", "libx264", "-profile:v", "high", "-bf", "0", "-c:a", "aac"));
        Ffmpeg.make(one, a.toArray(new String[0]));
        a = new ArrayList<>(Arrays.asList(input));
        a.addAll(Arrays.asList("-c:v", "libx264", "-profile:v", "baseline", "-refs", "1", "-c:a", "aac"));
        Ffmpeg.make(two, a.toArray(new String[0]));
        File first = piece(one, "p1");
        File second = piece(two, "p2");
        File out = new File(folder.getRoot(), "mixed.mp4");
        CutPlan plan = new CutPlan(Collections.singletonList(new Span(0, 24_000_000)), 24_000_000);
        try (SourceReader r = new SourceReader(MediaFile.open(one), Uri.fromFile(one));
                RandomAccessFile file = new RandomAccessFile(out, "rw");
                Assembler x = Assembler.withEncodedVideo(plan, Arrays.asList(first, second, first),
                        new long[] {0, 8_000_000, 16_000_000}, 40_000, r, new ArrayList<>(), file.getChannel())) {
            x.run(TASK);
        }
        assertEquals("", Ffmpeg.complaints(out));
        assertEquals(600, Ffmpeg.pictureTimes(out).length);
        // The pictures themselves are right, not only decodable.
        byte[] pictures = Ffmpeg.read(out, "-map", "0:v", "-vf", "scale=32:18,format=gray", "-f", "rawvideo");
        for (int i = 0; i < 200 * 32 * 18; i++) {
            for (int part = 1; part < 3; part++) {
                int d = (pictures[i] & 0xFF) - (pictures[i + part * 200 * 32 * 18] & 0xFF);
                assertTrue("part " + part + " differs by " + d, Math.abs(d) < 40);
            }
        }
    }

    @Test
    public void rotationShapeAndDtsSurviveQuickCopy() throws Exception {
        File plain = new File(folder.getRoot(), "plain.mp4");
        Ffmpeg.make(plain, "-f", "lavfi", "-i", "testsrc2=s=320x180:r=30:d=20,setsar=4/3", "-c:v", "libx264", "-g", "30");
        File turned = new File(folder.getRoot(), "turned.mp4");
        Ffmpeg.make(turned, "-display_rotation", "90", "-i", plain.getPath(), "-c", "copy");
        File dts = new File(folder.getRoot(), "dts.mkv");
        Ffmpeg.make(dts, "-i", plain.getPath(), "-f", "lavfi", "-i", "sine=d=20:r=48000", "-c:v", "copy",
                "-c:a", "dca", "-ac", "2", "-strict", "-2");
        for (File source : new File[] {turned, dts}) {
            File out = new File(folder.getRoot(), source.getName() + ".out.mp4");
            Uri uri = Uri.fromFile(source);
            MovieInfo info = MovieInfo.read(MediaFile.open(source), uri);
            CutPlan wanted = new CutPlan(Arrays.asList(new Span(2_500_000, 6_000_000), new Span(11_000_000,
                    15_000_000)), info.durationUs);
            try (SourceReader r = new SourceReader(MediaFile.open(source), uri);
                    RandomAccessFile file = new RandomAccessFile(out, "rw")) {
                SourceReader.Track video = MovieInfo.video(r);
                List<Assembler.Sound> sounds = new ArrayList<>();
                for (SourceReader.Track t : r.tracks()) {
                    if (t.type == C.TRACK_TYPE_AUDIO) sounds.add(Assembler.Sound.copied(t));
                }
                try (Assembler a = Assembler.copyingVideo(QuickPlan.find(r, video, wanted, TASK), r, video,
                        info.frameUs(), sounds, file.getChannel())) {
                    a.run(TASK);
                }
            }
            assertEquals("", Ffmpeg.complaints(out));
            for (String entry : new String[] {"stream=sample_aspect_ratio", "stream_side_data=rotation"}) {
                assertEquals(Ffmpeg.probe(source, "-select_streams", "v", "-show_entries", entry, "-of", "csv=p=0"),
                        Ffmpeg.probe(out, "-select_streams", "v", "-show_entries", entry, "-of", "csv=p=0"));
            }
            assertEquals(source == dts ? "dts" : "", Ffmpeg.probe(out, "-select_streams", "a",
                    "-show_entries", "stream=codec_name", "-of", "csv=p=0"));
        }
    }
}
