package org.dialoguecutter;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/** A folder on disk served the way Android serves the folder a user picks. */
public final class FakeStorage extends DocumentsProvider {
    static final String AUTHORITY = "org.dialoguecutter.test";
    static File root;
    static boolean canRename = true;

    private static File file(String id) {
        return id.equals("root:") ? root : new File(root, id.substring(5));
    }

    private static String id(File f) {
        return f.equals(root) ? "root:" : "root:" + f.getName();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public boolean isChildDocument(String parent, String child) {
        return true;
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        return new MatrixCursor(new String[] {"root_id"});
    }

    private static Cursor rows(String[] projection, File... files) {
        String[] columns = projection != null ? projection
                : new String[] {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME};
        MatrixCursor c = new MatrixCursor(columns);
        for (File f : files) {
            MatrixCursor.RowBuilder row = c.newRow();
            for (String column : columns) {
                row.add(column.equals(Document.COLUMN_DISPLAY_NAME) ? f.getName()
                        : column.equals(Document.COLUMN_DOCUMENT_ID) ? id(f) : null);
            }
        }
        return c;
    }

    @Override
    public Cursor queryDocument(String id, String[] projection) {
        return rows(projection, file(id));
    }

    @Override
    public Cursor queryChildDocuments(String parent, String[] projection, String order) {
        return rows(projection, file(parent).listFiles());
    }

    @Override
    public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        if (!file(id).exists()) throw new FileNotFoundException(id);
        return ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode));
    }

    @Override
    public String createDocument(String parent, String mime, String name) throws FileNotFoundException {
        File f = new File(file(parent), name);
        try {
            if (!f.createNewFile()) throw new FileNotFoundException("exists");
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        return id(f);
    }

    @Override
    public String renameDocument(String id, String name) {
        if (!canRename) throw new UnsupportedOperationException();
        File to = new File(root, name);
        return file(id).renameTo(to) ? id(to) : null;
    }

    @Override
    public void deleteDocument(String id) {
        file(id).delete();
    }
}
