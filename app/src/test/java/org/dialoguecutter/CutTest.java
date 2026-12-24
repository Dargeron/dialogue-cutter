package org.dialoguecutter;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import org.dialoguecutter.cut.AudioSlots;
import org.dialoguecutter.cut.Cue;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.CutPlanner;
import org.dialoguecutter.cut.OutputNames;
import org.dialoguecutter.cut.PcmCutter;
import org.dialoguecutter.cut.Span;
import org.dialoguecutter.cut.Srt;
import org.dialoguecutter.cut.TextDecoder;
import org.junit.Test;

/** The arithmetic and text handling, which need neither Android nor a movie. */
public class CutTest {
    private static final long MS = 1000;

    private static CutPlan plan(long durationMs, long gap, long padding, long... times) {
        List<Cue> cues = new ArrayList<>();
        for (int i = 0; i < times.length; i += 2) cues.add(new Cue(times[i], times[i + 1], "x"));
        return CutPlanner.plan(Collections.singletonList(cues), durationMs * MS, gap, padding);
    }

    private static List<Span> spans(long... ms) {
        List<Span> out = new ArrayList<>();
        for (int i = 0; i < ms.length; i += 2) out.add(new Span(ms[i] * MS, ms[i + 1] * MS));
        return out;
    }

    // Planning

    @Test
    public void silencesOfTheGapOrMoreAreRemovedAndPadded() {
        // 9.999 s stays, 10 s goes.
        CutPlan p = plan(100_000, 10_000, 2_000, 5_000, 6_000, 15_999, 17_000, 27_000, 95_000);
        assertEquals(spans(0, 19_000, 25_000, 100_000), p.kept);
        assertEquals(spans(19_000, 25_000), p.removed());
        assertEquals(94_000 * MS, p.outputUs());
    }

    @Test
    public void longOpeningAndEndingAreCutToThePadding() {
        CutPlan p = plan(100_000, 10_000, 2_000, 30_000, 40_000);
        assertEquals(spans(28_000, 42_000), p.kept);
        assertEquals(2, p.removed().size());
    }

    @Test
    public void overlappingAndRepeatedCuesCountOnce() {
        CutPlan p = plan(60_000, 5_000, 1_000,
                20_000, 30_000, 21_000, 22_000, 21_000, 22_000, 29_000, 31_000, 36_500, 37_000);
        assertEquals(spans(19_000, 32_000, 35_500, 38_000), p.kept);
    }

    @Test
    public void cuesPastTheEndAreIgnoredAndLongOnesShortened() {
        CutPlan p = plan(60_000, 10_000, 2_000, 5_000, 6_000, 55_000, 90_000, 70_000, 80_000);
        assertEquals(spans(0, 8_000, 53_000, 60_000), p.kept);
        assertTrue(plan(60_000, 10_000, 2_000, 70_000, 80_000).isEmpty());
    }

    @Test
    public void paddingNeverEatsAWholeSilence() {
        CutPlan p = plan(60_000, 3_000, 9_000, 1_000, 10_000, 13_000, 60_000);
        assertEquals(1, p.removed().size());
        assertTrue(p.removed().get(0).lengthUs() >= 500 * MS);
    }

    @Test
    public void timesAreConvertedWithoutAccumulatingError() {
        Random r = new Random(1);
        List<Span> kept = new ArrayList<>();
        long at = 0;
        long out = 0;
        for (int i = 0; i < 1000; i++) {
            at += 1 + r.nextInt(30_000_000);
            Span s = new Span(at, at + 1 + r.nextInt(40_000_000));
            kept.add(s);
            at = s.endUs;
        }
        CutPlan p = new CutPlan(kept, at + 5);
        for (int i = 0; i < kept.size(); i++) {
            Span s = kept.get(i);
            assertEquals(out, p.toOutputUs(s.startUs));
            assertEquals(out + s.lengthUs() / 2, p.toOutputUs(s.startUs + s.lengthUs() / 2));
            assertEquals(s.startUs, p.toSourceUs(out));
            out += s.lengthUs();
            assertEquals(out, p.toOutputUs(s.endUs));
        }
        assertEquals(out, p.outputUs());

        // Splitting into pieces neither loses nor moves anything.
        long total = 0;
        List<List<Span>> pieces = p.pieces(300_000_000);
        for (int i = 0; i < pieces.size(); i++) {
            long n = CutPlan.lengthUs(pieces.get(i));
            assertTrue(i == pieces.size() - 1 ? n <= 300_000_000 : n == 300_000_000);
            total += n;
        }
        assertEquals(p.outputUs(), total);
    }

    // Sound

    @Test
    public void copiedSoundStaysWithinHalfAFrameOverHundredsOfCuts() {
        for (double frameUs : new double[] {1024e6 / 48000, 1024e6 / 44100, 1536e6 / 48000}) {
            Random r = new Random(5);
            List<Span> kept = new ArrayList<>();
            long at = 0;
            for (int i = 0; i < 600; i++) {
                at += 5_000_000 + r.nextInt(20_000_000);
                kept.add(new Span(at, at + 300_000 + r.nextInt(20_000_000)));
                at = kept.get(i).endUs;
            }
            CutPlan p = new CutPlan(kept, at);
            AudioSlots slots = new AudioSlots(p, frameUs);
            long previous = -1;
            for (int i = 0; i < kept.size(); i++) {
                Span s = kept.get(i);
                for (long n = (long) (s.startUs / frameUs) - 3; ; n++) {
                    // MKV rounds times to the millisecond.
                    long time = Math.round(n * frameUs / 1000) * 1000;
                    if (time > s.endUs + frameUs) break;
                    long slot = slots.slot(i, time);
                    if (slot == AudioSlots.SKIP) continue;
                    assertEquals("no holes", previous + 1, slot);
                    previous = slot;
                    double placed = slot * frameUs;
                    double belongs = p.outputStartUs(i) + n * frameUs - s.startUs;
                    assertTrue("off by " + (placed - belongs) / frameUs + " frames",
                            Math.abs(placed - belongs) < 0.53 * frameUs);
                }
                assertTrue(slots.isFull(i));
            }
            assertEquals(p.outputUs(), slots.length() * frameUs, frameUs);
        }
    }

    @Test
    public void aHoleInTheSourceSoundStaysAHole() {
        CutPlan p = new CutPlan(spans(0, 10_000), 10_000 * MS);
        AudioSlots slots = new AudioSlots(p, 20_000);
        assertEquals(0, slots.slot(0, 0));
        assertEquals(1, slots.slot(0, 20_000));
        assertEquals(50, slots.slot(0, 1_000_000));
        assertEquals(51, slots.slot(0, 1_020_000));
        assertEquals(AudioSlots.SKIP, slots.slot(0, 1_000_000));
    }

    @Test
    public void decodedSoundIsPaddedAndTrimmedToThePlan() throws Exception {
        CutPlan p = new CutPlan(spans(1_000, 1_100, 2_000, 2_050), 3_000 * MS);
        List<Short> out = new ArrayList<>();
        PcmCutter cutter = new PcmCutter(p, 10_000, 2, (samples, n) -> {
            for (int i = 0; i < n; i++) out.add(samples[i]);
        });
        short[] loud = new short[2 * 300];
        Arrays.fill(loud, (short) 1000);
        for (int frame = 9_700; frame < 11_200; frame += 300) cutter.add(loud, 300, frame * 100L);
        assertEquals(1_000 * 2, out.size());
        // Nothing at all arrives for the second stretch.
        cutter.finish();
        assertEquals(1_500 * 2, out.size());
        assertEquals(1000, (int) out.get(0));
        assertEquals(1000, (int) out.get(1000));
        // The end of the first stretch is a real cut, so it fades; the missing sound is silent.
        assertTrue(Math.abs(out.get(1999)) < 100);
        assertEquals(0, (int) out.get(2500));
    }

    // Subtitles

    @Test
    public void untidySubtitlesAreRead() throws Exception {
        List<Cue> cues = Srt.parse("\uFEFF1\r\n00:00:01,500 --> 00:00:02,5 X1:10\r\nOne\r\n\r\nstill one\r\n\r\n"
                + "2\r\n0:00:03.000-->0:00:04.000\r\n42\r\n3\r\n01:05,000 --> 01:04,000\r\nbackwards\r\n\r\n"
                + "99\r\n00:02:00,000 --> 00:02:01,000\r\n\r\n");
        assertEquals(4, cues.size());
        assertEquals("One\n\nstill one", cues.get(0).text);
        assertEquals(2_500, cues.get(0).endMs);
        assertEquals("X1:10", cues.get(0).settings);
        assertEquals("42", cues.get(1).text);
        assertEquals(3_000, cues.get(1).startMs);
        assertEquals(66_000, cues.get(2).endMs);
        assertEquals("", cues.get(3).text);
        try {
            Srt.parse("[Script Info]\nDialogue: 0,0:00:01.00,0:00:02.00,x");
            fail();
        } catch (Srt.FormatException e) {
            assertTrue(e.getMessage().contains("ASS"));
        }
    }

    @Test
    public void subtitlesMoveWithTheCuts() {
        CutPlan p = new CutPlan(spans(1_000, 5_000, 20_000, 30_000), 60_000 * MS);
        String out = Srt.retimed(Arrays.asList(new Cue(2_000, 3_000, "a"), new Cue(4_500, 21_000, "across"),
                new Cue(6_000, 7_000, "gone"), new Cue(29_000, 40_000, "end")), p);
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\na\n\n2\n00:00:03,500 --> 00:00:05,000\nacross\n\n"
                + "3\n00:00:13,000 --> 00:00:14,000\nend\n\n", out);
    }

    @Test
    public void encodingsAreRecognised() {
        String simplified = "1\n00:00:01,000 --> 00:00:02,000\n你昨天去哪儿了？我一直在找你。\n\n"
                + "2\n00:00:03,000 --> 00:00:04,000\n没什么，就是随便走走。\n";
        String traditional = "1\n00:00:01,000 --> 00:00:02,000\n你昨天去哪兒了？我一直在找你。\n\n"
                + "2\n00:00:03,000 --> 00:00:04,000\n沒什麼，這是我們的事情。\n";
        String french = "1\n00:00:01,000 --> 00:00:02,000\nÇa a été très différent, là-bas, à l’hôtel.\n";
        Object[][] files = {
            {simplified, "UTF-8", "UTF-8"}, {simplified, "GB18030", "GB18030"}, {simplified, "UTF-16LE", "UTF-16"},
            {simplified, "UTF-16BE", "UTF-16"}, {simplified, "UTF-16", "UTF-16"},
            {traditional, "Big5", "Big5"}, {traditional, "GB18030", "GB18030"}, {traditional, "UTF-8", "UTF-8"},
            {french, "windows-1252", "Windows-1252"}, {french, "UTF-8", "UTF-8"},
            {"1\n00:00:01,000 --> 00:00:02,000\nHello\n", "US-ASCII", "UTF-8"},
        };
        for (Object[] f : files) {
            TextDecoder d = TextDecoder.decode(((String) f[0]).getBytes(Charset.forName((String) f[1])));
            assertEquals(f[1] + ": " + f[0], f[2], d.encoding);
            assertEquals(f[0], d.text.replace("\uFEFF", ""));
        }
        // Cut off in the middle of a character.
        byte[] b = simplified.getBytes(StandardCharsets.UTF_8);
        assertEquals("UTF-8", TextDecoder.decode(Arrays.copyOf(b, b.length - 3)).encoding);
    }

    // Names

    @Test
    public void resultsAreNamedAfterTheMovie() {
        String stem = OutputNames.stem("Rain: 2019.mkv", Collections.emptySet());
        assertEquals("Rain 2019 (dialogue cut)", stem);
        assertEquals("Rain 2019 (dialogue cut 3)", OutputNames.stem("Rain: 2019.mkv", new HashSet<>(Arrays.asList(
                "rain 2019 (Dialogue Cut).mp4", "Rain 2019 (dialogue cut 2).zh.srt"))));
        assertEquals(Arrays.asList("S.zh-Hans.srt", "S.en.forced.srt", "S.commentary track.srt", "S.chs.srt"),
                OutputNames.subtitles("S", "Rain.2019.mkv", Arrays.asList("rain.2019.zh-Hans.srt",
                        "Rain.2019.en.forced.srt", "commentary track.srt", "Something.else.chs.srt")));
        assertEquals(Collections.singletonList("S.srt"),
                OutputNames.subtitles("S", "Rain.mkv", Collections.singletonList("download (3).srt")));
        assertEquals(Arrays.asList("S.en.srt", "S.en 2.srt"),
                OutputNames.subtitles("S", "Rain.mkv", Arrays.asList("Rain.en.srt", "other.en.srt")));
        assertFalse(OutputNames.stem("x".repeat(400) + ".mp4", Collections.emptySet()).length() > 150);
        assertArrayEquals(new String[] {"Movie", "a.b"}, new String[] {OutputNames.safe("/"), OutputNames.base("a.b.ts")});
    }
}
