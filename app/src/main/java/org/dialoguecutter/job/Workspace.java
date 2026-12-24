package org.dialoguecutter.job;

import android.content.Context;
import android.os.Environment;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The folder with one export's temporary files. */
final class Workspace {
    private static final String PREFIX = "job-";
    /** Folders that versions before 2.0 left behind when an export did not finish. */
    private static final String OLD_PREFIX = "chunks-";

    final File dir;

    Workspace(Context context, String id) throws IOException {
        dir = new File(root(context), PREFIX + id);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new JobException("The app could not create its temporary folder. "
                    + "Check that the device's storage is not full.");
        }
    }

    static File root(Context context) {
        File external = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        return external != null ? external : context.getFilesDir();
    }

    File file(String name) {
        return new File(dir, name);
    }

    String readText(String name) throws IOException {
        File f = file(name);
        if (!f.isFile()) return null;
        byte[] b = new byte[(int) f.length()];
        try (FileInputStream in = new FileInputStream(f)) {
            int at = 0;
            int n;
            while (at < b.length && (n = in.read(b, at, b.length - at)) > 0) at += n;
        }
        return new String(b, StandardCharsets.UTF_8);
    }

    /** Writes a small file so that it is either complete or absent. */
    void writeText(String name, String text) throws IOException {
        File unfinished = file(name + ".tmp");
        try (FileOutputStream out = new FileOutputStream(unfinished)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!unfinished.renameTo(file(name))) throw new IOException("Could not store " + name);
    }

    void delete() {
        delete(dir);
    }

    private static void delete(File f) {
        File[] inside = f.listFiles();
        if (inside != null) for (File i : inside) delete(i);
        f.delete();
    }

    /** Temporary folders that no current export uses. */
    static List<File> abandoned(Context context, String currentId) {
        List<File> out = new ArrayList<>();
        File[] all = root(context).listFiles();
        if (all == null) return out;
        for (File f : all) {
            boolean ours = f.getName().startsWith(PREFIX) || f.getName().startsWith(OLD_PREFIX);
            if (f.isDirectory() && ours && !f.getName().equals(PREFIX + currentId)) out.add(f);
        }
        return out;
    }

    static long size(List<File> files) {
        long total = 0;
        for (File f : files) {
            File[] inside = f.listFiles();
            if (inside == null) {
                total += f.length();
            } else {
                List<File> list = new ArrayList<>();
                java.util.Collections.addAll(list, inside);
                total += size(list);
            }
        }
        return total;
    }

    static void deleteAll(List<File> files) {
        for (File f : files) delete(f);
    }
}
