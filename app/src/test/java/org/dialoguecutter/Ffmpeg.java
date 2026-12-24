package org.dialoguecutter;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Makes test movies and examines results. Tests that need it are skipped where it is missing. */
final class Ffmpeg {
    private Ffmpeg() {}

    static boolean isAvailable() {
        try {
            return new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.to(new File("/dev/null"))).start().waitFor() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    /** The movies' own folders are part of what is tested, so messages go elsewhere. */
    private static File log() throws IOException {
        File f = File.createTempFile("ffmpeg", ".log");
        f.deleteOnExit();
        return f;
    }

    private static byte[] run(File errors, List<String> command) throws Exception {
        Process p = new ProcessBuilder(command).redirectError(errors)
                .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null"))).start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            in.transferTo(out);
        }
        if (p.waitFor() != 0) {
            throw new IOException(command + "\n" + new String(java.nio.file.Files.readAllBytes(errors.toPath())));
        }
        return out.toByteArray();
    }

    static void make(File target, String... arguments) throws Exception {
        List<String> c = new ArrayList<>(Arrays.asList("ffmpeg", "-y", "-v", "error"));
        c.addAll(Arrays.asList(arguments));
        c.add(target.getPath());
        run(log(), c);
    }

    static byte[] read(File file, String... arguments) throws Exception {
        List<String> c = new ArrayList<>(Arrays.asList("ffmpeg", "-v", "error", "-i", file.getPath()));
        c.addAll(Arrays.asList(arguments));
        c.add("-");
        return run(log(), c);
    }

    /** Everything the decoders complain about in the whole file. */
    static String complaints(File file) throws Exception {
        File log = log();
        run(log, Arrays.asList("ffmpeg", "-v", "warning", "-i", file.getPath(),
                "-map", "0", "-f", "null", "-"));
        StringBuilder out = new StringBuilder();
        for (String line : java.nio.file.Files.readAllLines(log.toPath())) {
            // The test's own sink rounds times to whole frames, and objects to two in one.
            if (!line.startsWith("[null @")) out.append(line).append('\n');
        }
        return out.toString().trim();
    }

    static String probe(File file, String... arguments) throws Exception {
        List<String> c = new ArrayList<>(Arrays.asList("ffprobe", "-v", "error"));
        c.addAll(Arrays.asList(arguments));
        c.add(file.getPath());
        return new String(run(log(), c), StandardCharsets.UTF_8).trim();
    }

    /** Presentation times of all pictures in seconds, in the order shown. */
    static double[] pictureTimes(File file) throws Exception {
        String s = probe(file, "-select_streams", "v:0", "-show_entries", "frame=pts_time", "-of", "csv=p=0");
        return s.lines().map(l -> l.replace(",", "").trim()).filter(l -> !l.isEmpty())
                .mapToDouble(Double::parseDouble).toArray();
    }

    /** Times at which the picture turns white. */
    static List<Double> flashes(File file) throws Exception {
        double[] times = pictureTimes(file);
        byte[] gray = read(file, "-map", "0:v:0", "-fps_mode", "passthrough", "-vf",
                "scale=1:1:flags=area,format=gray", "-f", "rawvideo");
        if (gray.length != times.length) {
            throw new IOException(gray.length + " pictures but " + times.length + " times");
        }
        List<Double> out = new ArrayList<>();
        boolean was = true;
        for (int i = 0; i < gray.length; i++) {
            boolean white = (gray[i] & 0xFF) > 128;
            if (white && !was) out.add(times[i]);
            was = white;
        }
        return out;
    }

    /** Times at which a beep starts in sound track {@code track}. */
    static List<Double> beeps(File file, int track) throws Exception {
        byte[] raw = read(file, "-map", "0:a:" + track, "-af", "aresample=async=1:first_pts=0",
                "-ac", "1", "-ar", "48000", "-f", "s16le");
        ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        List<Double> out = new ArrayList<>();
        int quiet = 0;
        for (int i = 0; b.remaining() >= 2; i++) {
            if (Math.abs(b.getShort()) > 6000) {
                if (quiet > 9600) out.add(i / 48000.0);
                quiet = 0;
            } else {
                quiet++;
            }
        }
        return out;
    }

    /** Differences between each flash and the beep that belongs to it, in seconds. */
    static List<Double> offsets(List<Double> flashes, List<Double> beeps) {
        List<Double> out = new ArrayList<>();
        for (double f : flashes) {
            double best = Double.MAX_VALUE;
            for (double b : beeps) if (Math.abs(b - f) < Math.abs(best)) best = b - f;
            if (Math.abs(best) < 0.4) out.add(best);
        }
        return out;
    }
}
