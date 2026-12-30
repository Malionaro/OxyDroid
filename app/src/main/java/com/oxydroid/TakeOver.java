package com.oxydroid;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Brings the instances (game, DLC, mods, colonies) over from another OxyDroid on the same device: one
 * signed with another key cannot be updated, and deleting it deletes its games. The other app offers its
 * files through its documents provider (AppStorageProvider), so the player picks its folder in the
 * system's file picker and everything is copied. Nothing in the other app is changed.
 *
 * <p>The copy is made next to the instances and moved in when it is complete. One that was cut short
 * goes on where it stopped.
 */
public final class TakeOver {
    /** The other builds, newest kind first (AndroidManifest.xml's queries name them too). */
    private static final String[] PACKAGES = { "com.oxydroid.nativeunity", "com.oxydroid" };

    public interface Progress { void on(long doneBytes, long totalBytes); }

    private static final class Entry {
        final String id, path;
        final boolean dir;
        final long size, modified;
        Entry(String id, String path, boolean dir, long size, long modified) {
            this.id = id; this.path = path; this.dir = dir; this.size = size; this.modified = modified;
        }
    }

    private TakeOver() {}

    /** The other OxyDroid's folder, for the file picker to open at; null when there is none installed. */
    public static Uri otherApp(Context context) {
        for (String name : PACKAGES) {
            if (name.equals(context.getPackageName())) continue;
            try {
                String data = context.getPackageManager().getApplicationInfo(name, 0).dataDir;
                return DocumentsContract.buildDocumentUri(name + ".STORAGE_PROVIDER_AUTHORITY", data + "/files");
            } catch (PackageManager.NameNotFoundException ignored) {}
        }
        return null;
    }

    /** Copies the instances of the picked folder; returns their number. Not on the UI thread. */
    public static int copy(Context context, Uri tree, Progress progress) throws IOException {
        ContentResolver files = context.getContentResolver();
        Entry instances = null;
        for (Entry e : children(files, tree, DocumentsContract.getTreeDocumentId(tree), ""))
            if (e.dir && e.path.equals("instances")) instances = e;
        if (instances == null) throw new IOException(context.getString(R.string.take_over_wrong_folder));

        AppStorage storage = AppStorage.requireSingleton();
        File target = storage.getInstancesDir(), work = new File(storage.getHomePath(), "take_over");
        List<Entry> tops = children(files, tree, instances.id, "");
        List<Entry> all = new ArrayList<>();
        for (Entry top : tops) {
            if (!top.dir) continue;
            if (new File(target, top.path).exists())
                throw new IOException(context.getString(R.string.take_over_exists, top.path));
            all.add(top);
        }
        int count = all.size();
        long total = 0, missing = 0;
        for (int i = 0; i < all.size(); i++) {   // grows while it is read: every folder adds its own
            Entry e = all.get(i);
            if (e.dir) { all.addAll(children(files, tree, e.id, e.path + "/")); continue; }
            total += e.size;
            if (!done(new File(work, e.path), e)) missing += e.size;
        }
        if (!work.isDirectory() && !work.mkdirs()) throw new IOException("cannot create " + work);
        if (missing > work.getUsableSpace())
            throw new IOException(context.getString(R.string.take_over_no_space, (missing - work.getUsableSpace()) / 1_000_000 + 1));

        long copied = 0;
        byte[] buffer = new byte[1 << 18];
        for (Entry e : all) {
            File out = new File(work, e.path);
            if (e.dir) {
                if (!out.isDirectory() && !out.mkdirs()) throw new IOException("cannot create " + out);
                continue;
            }
            if (!done(out, e)) {
                Uri from = DocumentsContract.buildDocumentUriUsingTree(tree, e.id);
                try (InputStream in = files.openInputStream(from); OutputStream to = new FileOutputStream(out)) {
                    if (in == null) throw new IOException("cannot read " + e.path);
                    for (int n; (n = in.read(buffer)) > 0; ) {
                        to.write(buffer, 0, n);
                        progress.on(copied += n, total);
                    }
                }
                if (out.length() != e.size) throw new IOException("incomplete: " + e.path);
                // The launcher tells by the time whether what it built from these files is still current.
                if (!out.setLastModified(e.modified)) throw new IOException("cannot set the time of " + e.path);
            } else {
                progress.on(copied += e.size, total);
            }
        }

        if (!target.isDirectory() && !target.mkdirs()) throw new IOException("cannot create " + target);
        for (Entry top : tops)
            if (top.dir && !new File(work, top.path).renameTo(new File(target, top.path)))
                throw new IOException("cannot move " + top.path);
        //noinspection ResultOfMethodCallIgnored
        work.delete();
        return count;
    }

    /** Copied completely before: the time is set last. */
    private static boolean done(File f, Entry e) {
        return f.isFile() && f.length() == e.size && f.lastModified() / 1000 == e.modified / 1000;
    }

    private static List<Entry> children(ContentResolver files, Uri tree, String id, String prefix) throws IOException {
        List<Entry> out = new ArrayList<>();
        String[] columns = { Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED };
        try (Cursor c = files.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null)) {
            if (c == null) throw new IOException("cannot list " + prefix);
            while (c.moveToNext()) {
                String name = c.getString(1);
                // The picked folder could be any app's: a name must stay a name.
                if (name == null || name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0)
                    throw new IOException("bad file name in " + prefix);
                out.add(new Entry(c.getString(0), prefix + name, Document.MIME_TYPE_DIR.equals(c.getString(2)),
                        c.getLong(3), c.getLong(4)));
            }
        } catch (RuntimeException e) {   // what a provider in another process answers a refused or lost query with
            throw new IOException(e);
        }
        return out;
    }
}
