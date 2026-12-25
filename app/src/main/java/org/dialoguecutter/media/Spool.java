package org.dialoguecutter.media;

import androidx.annotation.Nullable;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * A finished piece of encoded picture or sound on disk: a header, then one record per sample with
 * its exact time. Unlike a small MP4, it cannot round or shift anything, and it needs no index.
 *
 * <p>A piece is written under a temporary name and renamed once it is complete and flushed, so a
 * file with the final name is always whole, whenever the app was killed.
 */
@UnstableApi
public final class Spool {
    private static final int MAGIC = 0x44435331;
    private static final int END = -1;

    private Spool() {}

    public static File unfinished(File target) {
        return new File(target.getPath() + ".tmp");
    }

    /** Gives a complete piece its final name. */
    static void publish(File target) throws IOException {
        if (!unfinished(target).renameTo(target)) {
            throw new IOException("Could not store " + target.getName());
        }
    }

    public static final class Writer implements Closeable {
        private final File target;
        private final FileOutputStream file;
        private final DataOutputStream out;
        private byte[] copy = new byte[65536];
        private long samples;
        private volatile long lastTimeUs;
        private boolean closed;

        public Writer(File target, Format format) throws IOException {
            this.target = target;
            file = new FileOutputStream(unfinished(target));
            out = new DataOutputStream(new BufferedOutputStream(file, 512 * 1024));
            writeFormat(out, format);
        }

        public void write(long timeUs, boolean key, ByteBuffer data) throws IOException {
            int size = data.remaining();
            if (copy.length < size) copy = new byte[size + size / 4];
            data.get(copy, 0, size);
            write(timeUs, key, copy, size);
        }

        public void write(long timeUs, boolean key, byte[] data, int size) throws IOException {
            out.writeInt(size);
            out.writeLong(timeUs);
            out.writeBoolean(key);
            out.write(data, 0, size);
            samples++;
            lastTimeUs = timeUs;
        }

        public long lastTimeUs() {
            return lastTimeUs;
        }

        public long samples() {
            return samples;
        }

        /** Completes the piece and gives it its final name. */
        public void finish() throws IOException {
            closeComplete();
            publish(target);
        }

        /** Writes the end mark and closes the file, still under its temporary name. */
        void closeComplete() throws IOException {
            if (closed) return;
            out.writeInt(END);
            out.flush();
            file.getFD().sync();
            close();
        }

        /** Without {@link #finish}, this leaves only the temporary file, which is never used. */
        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            file.close();
        }
    }

    public static final class Reader implements Closeable {
        public final Format format;
        private final DataInputStream in;
        /** The current sample, after {@link #advance} returned true. */
        public long timeUs;
        public boolean key;
        public byte[] data = new byte[65536];
        public int size;

        public Reader(File file) throws IOException {
            in = new DataInputStream(new BufferedInputStream(new FileInputStream(file), 512 * 1024));
            try {
                format = readFormat(in);
            } catch (IOException e) {
                in.close();
                throw e;
            }
        }

        /** Loads the next sample. Returns false at the end. */
        public boolean advance() throws IOException {
            int next = in.readInt();
            if (next == END) return false;
            if (next < 0) throw new IOException("A temporary file is damaged");
            size = next;
            timeUs = in.readLong();
            key = in.readBoolean();
            if (data.length < size) data = new byte[size + size / 4];
            in.readFully(data, 0, size);
            return true;
        }

        public ByteBuffer buffer() {
            return ByteBuffer.wrap(data, 0, size);
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    private static void writeFormat(DataOutputStream out, Format f) throws IOException {
        out.writeInt(MAGIC);
        out.writeUTF(text(f.sampleMimeType));
        out.writeUTF(text(f.language));
        out.writeUTF(text(f.label));
        out.writeInt(f.width);
        out.writeInt(f.height);
        out.writeInt(f.rotationDegrees);
        out.writeFloat(f.pixelWidthHeightRatio);
        out.writeInt(f.channelCount);
        out.writeInt(f.sampleRate);
        ColorInfo c = f.colorInfo;
        out.writeInt(c == null ? Format.NO_VALUE : c.colorSpace);
        out.writeInt(c == null ? Format.NO_VALUE : c.colorRange);
        out.writeInt(c == null ? Format.NO_VALUE : c.colorTransfer);
        out.writeInt(f.initializationData.size());
        for (byte[] csd : f.initializationData) {
            out.writeInt(csd.length);
            out.write(csd);
        }
    }

    private static Format readFormat(DataInputStream in) throws IOException {
        try {
            if (in.readInt() != MAGIC) throw new IOException("A temporary file is damaged");
            Format.Builder f = new Format.Builder()
                    .setSampleMimeType(orNull(in.readUTF()))
                    .setLanguage(orNull(in.readUTF()))
                    .setLabel(orNull(in.readUTF()))
                    .setWidth(in.readInt())
                    .setHeight(in.readInt())
                    .setRotationDegrees(in.readInt())
                    .setPixelWidthHeightRatio(in.readFloat())
                    .setChannelCount(in.readInt())
                    .setSampleRate(in.readInt());
            int space = in.readInt();
            int range = in.readInt();
            int transfer = in.readInt();
            if (space != Format.NO_VALUE || range != Format.NO_VALUE || transfer != Format.NO_VALUE) {
                f.setColorInfo(new ColorInfo.Builder().setColorSpace(space).setColorRange(range)
                        .setColorTransfer(transfer).build());
            }
            List<byte[]> csd = new ArrayList<>();
            int count = in.readInt();
            for (int i = 0; i < count; i++) {
                byte[] b = new byte[in.readInt()];
                in.readFully(b);
                csd.add(b);
            }
            return f.setInitializationData(csd).build();
        } catch (EOFException e) {
            throw new IOException("A temporary file is damaged", e);
        }
    }

    private static String text(@Nullable String s) {
        return s == null ? "" : s;
    }

    @Nullable
    private static String orNull(String s) {
        return s.isEmpty() ? null : s;
    }
}
