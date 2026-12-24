package org.dialoguecutter.job;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStatVfs;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.Set;

/** The folder the user chose for the results. */
final class OutputFolder {
    static final String BINARY = "application/octet-stream";

    private final ContentResolver resolver;
    private final Uri tree;
    private final Uri folder;

    OutputFolder(Context context, Uri tree) {
        resolver = context.getContentResolver();
        this.tree = tree;
        folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
    }

    /** Whether the folder is on the same storage as the app's own files. */
    boolean isOnMainStorage() {
        return DocumentsContract.getTreeDocumentId(tree).startsWith("primary:");
    }

    Set<String> names() throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, DocumentsContract.getTreeDocumentId(tree));
        Set<String> names = new HashSet<>();
        try (Cursor c = resolver.query(children, new String[] {Document.COLUMN_DISPLAY_NAME},
                null, null)) {
            while (c != null && c.moveToNext()) if (!c.isNull(0)) names.add(c.getString(0));
        } catch (RuntimeException e) {
            throw unavailable(e);
        }
        return names;
    }

    Uri create(String name, String mime) throws IOException {
        try {
            Uri uri = DocumentsContract.createDocument(resolver, folder, mime, name);
            if (uri == null) throw unavailable(null);
            return uri;
        } catch (IOException | RuntimeException e) {
            throw unavailable(e);
        }
    }

    private static JobException unavailable(Throwable cause) {
        return new JobException("The output folder cannot be written to. Choose it again, or choose "
                + "another folder.", cause);
    }

    void deleteQuietly(Uri document) {
        try {
            DocumentsContract.deleteDocument(resolver, document);
        } catch (Exception alreadyGone) {
            // Nothing left to remove.
        }
    }

    /** Free space where the document is, or -1 if the storage does not say. */
    long freeSpace(Uri document) {
        try (ParcelFileDescriptor fd = resolver.openFileDescriptor(document, "rw")) {
            StructStatVfs s = Os.fstatvfs(fd.getFileDescriptor());
            return s.f_bavail * s.f_frsize;
        } catch (Exception e) {
            return -1;
        }
    }

    /** Opens a document for writing at any position, or returns null if the storage cannot. */
    ParcelFileDescriptor openForRandomAccess(Uri document) throws IOException {
        ParcelFileDescriptor fd;
        try {
            fd = resolver.openFileDescriptor(document, "rw");
        } catch (RuntimeException e) {
            return null;
        } catch (IOException e) {
            return null;
        }
        if (fd == null) return null;
        try {
            Os.lseek(fd.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            return fd;
        } catch (ErrnoException pipe) {
            fd.close();
            return null;
        }
    }

    /** Gives a finished document its final name and returns its address. */
    Uri rename(Uri document, String from, String to, String mime) throws IOException {
        try {
            Uri renamed = DocumentsContract.renameDocument(resolver, document, to);
            if (renamed != null) return renamed;
            Set<String> names = names();
            if (names.contains(to) && !names.contains(from)) return document;
        } catch (Exception unsupported) {
            // Some storage providers cannot rename. Copy instead.
        }
        Uri target = create(to, mime);
        try (InputStream in = resolver.openInputStream(document)) {
            copy(in, target);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(target);
            throw e;
        }
        deleteQuietly(document);
        return target;
    }

    void copy(File source, Uri target) throws IOException {
        try (FileInputStream in = new FileInputStream(source)) {
            copy(in, target);
        }
    }

    private void copy(InputStream in, Uri target) throws IOException {
        try (OutputStream out = resolver.openOutputStream(target, "w")) {
            if (in == null || out == null) throw unavailable(null);
            byte[] b = new byte[1024 * 1024];
            int n;
            while ((n = in.read(b)) != -1) out.write(b, 0, n);
            if (out instanceof FileOutputStream) ((FileOutputStream) out).getFD().sync();
        }
    }

    void write(Uri target, byte[] bytes) throws IOException {
        copy(new java.io.ByteArrayInputStream(bytes), target);
    }
}
