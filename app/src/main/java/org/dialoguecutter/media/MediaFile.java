package org.dialoguecutter.media;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.channels.FileChannel;

/** A picked movie, held open for random access. */
public final class MediaFile implements Closeable {
    private final ParcelFileDescriptor descriptor;
    private final FileInputStream stream;
    final FileChannel channel;
    public final long size;

    private MediaFile(ParcelFileDescriptor descriptor, FileInputStream stream) throws IOException {
        this.descriptor = descriptor;
        this.stream = stream;
        channel = stream.getChannel();
        size = channel.size();
    }

    public static MediaFile open(ContentResolver resolver, Uri uri) throws IOException {
        ParcelFileDescriptor pfd;
        try {
            pfd = resolver.openFileDescriptor(uri, "r");
        } catch (SecurityException e) {
            throw new FileNotFoundException("The app no longer has permission to read this file");
        }
        if (pfd == null) throw new FileNotFoundException("The file could not be opened");
        try {
            // Cloud providers hand out pipes, which cannot jump between scenes.
            Os.lseek(pfd.getFileDescriptor(), 0, OsConstants.SEEK_SET);
        } catch (ErrnoException e) {
            pfd.close();
            throw new IOException("This file is streamed from another app and cannot be cut. "
                    + "Copy it to the device's storage and select the copy.");
        }
        return new MediaFile(pfd, new FileInputStream(pfd.getFileDescriptor()));
    }

    public static MediaFile open(File file) throws IOException {
        return new MediaFile(null, new FileInputStream(file));
    }

    @Override
    public void close() throws IOException {
        stream.close();
        if (descriptor != null) descriptor.close();
    }
}
