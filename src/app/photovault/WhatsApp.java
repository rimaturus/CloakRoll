package app.photovault;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.*;
import java.util.*;

/**
 * WhatsApp backup, like WhatsApp's own backup to Google Drive but into the vault: WhatsApp's folder on the phone
 * (Android/media/com.whatsapp/WhatsApp: the chats database it writes every night, its settings, the media) is copied
 * into the vault, encrypted like everything else, and kept as a mirror of the phone: changed files replace their old
 * copy, files gone from the phone (or videos, if they are left out) go from the backup too.
 * The files are vault items named "WhatsApp/" + their path in that folder; the gallery never shows them.
 * Access: the folder the user picks in Android's folder picker, opened right at WhatsApp's folder.
 * Automatic runs: a scheduled job at night (Backup.onStartJob), daily, weekly or monthly, with its own copy of the
 * key sealed by the phone's secure hardware ("wa_key"), like the automatic photo backup.
 */
final class WhatsApp {
    static final String PREFIX = "WhatsApp/";
    static final String ALIAS = "photovault_wa_key";
    static final int JOB = 8;
    static final int[] FREQS = {1, 7, 30, 0}; // days between automatic backups; 0: only with "Back up now"
    private static final String AUTHORITY = "com.android.externalstorage.documents";
    private static final String HOME = "primary:Android/media/com.whatsapp/WhatsApp", MEDIA = "primary:Android/media";
    private static final String[] COLS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
    private static final List<String> VIDEO = Arrays.asList("mp4", "3gp", "mov", "mkv", "webm", "avi", "m4v");

    /** A file in WhatsApp's folder: document id, path inside the folder ("Media/WhatsApp Images/IMG-...jpg"), size, date. */
    static final class Entry { String id, path; long size, modified; }

    static boolean linked(Store st) { return st.prefs.contains("wa_tree"); }
    static int freq(Store st) { return st.prefs.getInt("wa_freq", 1); }
    static boolean mobile(Store st) { return st.prefs.getBoolean("wa_mobile", true); }
    static boolean videos(Store st) { return st.prefs.getBoolean("wa_videos", true); }
    static long last(Store st) { return st.prefs.getLong("wa_last", 0); }
    private static boolean auto(Store st) { return linked(st) && freq(st) > 0 && st.prefs.contains("wa_key"); }
    private static Uri tree(Store st) { return Uri.parse(st.prefs.getString("wa_tree", "")); }

    // ---------------------------------------------------------------- the folder

    /** Android's folder picker, opened at WhatsApp's folder (for a restore on a new phone, where it may not exist yet: at Android/media). */
    static Intent picker(boolean restore) {
        return new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(AUTHORITY, restore ? MEDIA : HOME));
    }

    /**
     * Keeps the picked folder if it is (or leads to) WhatsApp's folder. `create`: for a restore, com.whatsapp/WhatsApp
     * is made if missing. Returns false if WhatsApp's folder isn't there. `k`: the open vault's key. Background thread.
     */
    static boolean link(Context c, Store st, Uri picked, boolean create, byte[] k) throws Exception {
        ContentResolver cr = c.getContentResolver();
        cr.takePersistableUriPermission(picked, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        String root = root(cr, picked, create);
        if (root == null) { release(cr, picked); return false; }
        String old = st.prefs.getString("wa_tree", "");
        if (!old.isEmpty() && !old.equals(picked.toString())) release(cr, Uri.parse(old));
        st.prefs.edit().putString("wa_tree", picked.toString()).putString("wa_root", root).apply();
        if (freq(st) > 0) st.prefs.edit().putString("wa_key", Hw.seal(ALIAS, k)).apply();
        schedule(c, st);
        Journal.add("whatsapp: folder connected");
        return true;
    }

    /** Stops the backup and forgets the folder. What is in the vault stays. */
    static void unlink(Context c, Store st) {
        if (linked(st)) release(c.getContentResolver(), tree(st));
        st.prefs.edit().remove("wa_tree").remove("wa_root").remove("wa_key").apply();
        Hw.delete(ALIAS);
        c.getSystemService(JobScheduler.class).cancel(JOB);
        Journal.add("whatsapp: folder disconnected");
    }

    private static void release(ContentResolver cr, Uri u) {
        try { cr.releasePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION); }
        catch (Exception ignored) { }
    }

    /** The folder is still there and readable (WhatsApp uninstalled: Android deletes it). Background thread. */
    static boolean reachable(Context c, Store st) {
        if (!linked(st)) return false;
        ContentResolver cr = c.getContentResolver();
        boolean granted = false;
        for (UriPermission p : cr.getPersistedUriPermissions()) if (p.getUri().equals(tree(st)) && p.isWritePermission()) granted = true;
        if (!granted) return false;
        try { children(cr, tree(st), st.prefs.getString("wa_root", "")); return true; } catch (Exception e) { return false; }
    }

    /**
     * WhatsApp's folder inside the picked one: the picked folder if it holds Databases or Media (or is called WhatsApp),
     * else down through com.whatsapp/WhatsApp, made if `create`. Null if it isn't there.
     */
    private static String root(ContentResolver cr, Uri tree, boolean create) throws Exception {
        String id = DocumentsContract.getTreeDocumentId(tree), name = "";
        try (Cursor q = cr.query(DocumentsContract.buildDocumentUriUsingTree(tree, id), new String[]{Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (q != null && q.moveToFirst() && !q.isNull(0)) name = q.getString(0);
        }
        for (int depth = 0; depth < 3; depth++) {
            if ("WhatsApp".equals(name)) return id;
            List<String[]> ch = children(cr, tree, id);
            if (dir(ch, "Databases") != null || dir(ch, "Media") != null) return id;
            String want = dir(ch, "com.whatsapp") != null || "media".equals(name) ? "com.whatsapp" : "WhatsApp";
            String next = dir(ch, want);
            if (next == null) {
                if (!create || !("media".equals(name) || "com.whatsapp".equals(name))) return null;
                next = mkdir(cr, tree, id, want);
            }
            id = next;
            name = want;
        }
        return null;
    }

    /** {document id, name, mime type, size, last modified} of everything in a folder. */
    private static List<String[]> children(ContentResolver cr, Uri tree, String dir) throws IOException {
        List<String[]> out = new ArrayList<>();
        try (Cursor c = cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir), COLS, null, null, null)) {
            if (c == null) throw new IOException("WhatsApp's folder can't be read");
            while (c.moveToNext()) out.add(new String[]{c.getString(0), c.getString(1), c.getString(2),
                    String.valueOf(c.isNull(3) ? 0 : c.getLong(3)), String.valueOf(c.isNull(4) ? 0 : c.getLong(4))});
        } catch (SecurityException e) { throw new IOException("no access to WhatsApp's folder"); }
        return out;
    }

    private static String dir(List<String[]> ch, String name) {
        for (String[] c : ch) if (Document.MIME_TYPE_DIR.equals(c[2]) && name.equals(c[1])) return c[0];
        return null;
    }

    private static String mkdir(ContentResolver cr, Uri tree, String parent, String name) throws IOException {
        Uri u = DocumentsContract.createDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, parent), Document.MIME_TYPE_DIR, name);
        if (u == null) throw new IOException("can't create a folder in WhatsApp's folder");
        return DocumentsContract.getDocumentId(u);
    }

    static boolean isVideo(String path) {
        int dot = path.lastIndexOf('.');
        return dot > 0 && VIDEO.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * Every file to back up: all of WhatsApp's folder except hidden entries (statuses, thumbnails, trash: names that
     * start with "."), the dated older copies of the chats database (msgstore-2026-12-19.1.db...: WhatsApp keeps a
     * week of them, the current one is enough) and, if left out, videos.
     */
    static List<Entry> scan(ContentResolver cr, Uri tree, String dirId, String path, boolean videos, List<Entry> out) throws IOException {
        for (String[] c : children(cr, tree, dirId)) {
            String name = c[1];
            if (name == null || name.startsWith(".")) continue;
            String p = path + name;
            if (Document.MIME_TYPE_DIR.equals(c[2])) { scan(cr, tree, c[0], p + "/", videos, out); continue; }
            if (p.startsWith("Databases/msgstore-") || (!videos && isVideo(p))) continue;
            Entry e = new Entry();
            e.id = c[0]; e.path = p; e.size = Long.parseLong(c[3]); e.modified = Long.parseLong(c[4]);
            out.add(e);
        }
        return out;
    }

    // ---------------------------------------------------------------- settings

    /** Main thread, vault open. 0: only by hand (no key kept on the phone for it). */
    static void setFreq(Context c, Store st, int days) throws Exception {
        st.prefs.edit().putInt("wa_freq", days).apply();
        if (days > 0) st.prefs.edit().putString("wa_key", Hw.seal(ALIAS, st.key)).apply();
        else { st.prefs.edit().remove("wa_key").apply(); Hw.delete(ALIAS); }
        schedule(c, st);
    }

    static void setMobile(Context c, Store st, boolean on) { st.prefs.edit().putBoolean("wa_mobile", on).apply(); schedule(c, st); }

    static void setVideos(Store st, boolean on) { st.prefs.edit().putBoolean("wa_videos", on).apply(); }

    /** After a password change: the kept copy follows the key. */
    static void rekey(Store st, byte[] k) {
        if (!st.prefs.contains("wa_key")) return;
        try { st.prefs.edit().putString("wa_key", Hw.seal(ALIAS, k)).apply(); }
        catch (Exception e) { Journal.add("whatsapp: key copy not updated, automatic backup off: " + e); st.prefs.edit().remove("wa_key").apply(); }
    }

    // ---------------------------------------------------------------- the nightly job (run by Backup)

    /** The next run: at 3:00 at night, after WhatsApp's own nightly copy (about 2:00). */
    static void schedule(Context c, Store st) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (!auto(st)) { js.cancel(JOB); return; }
        Calendar t = Calendar.getInstance();
        t.set(Calendar.HOUR_OF_DAY, 3); t.set(Calendar.MINUTE, 0); t.set(Calendar.SECOND, 0);
        if (t.getTimeInMillis() < System.currentTimeMillis() + 60_000) t.add(Calendar.DAY_OF_YEAR, 1);
        js.schedule(new JobInfo.Builder(JOB, new ComponentName(c, Backup.class))
                .setMinimumLatency(t.getTimeInMillis() - System.currentTimeMillis())
                .setRequiredNetworkType(mobile(st) ? JobInfo.NETWORK_TYPE_ANY : JobInfo.NETWORK_TYPE_UNMETERED)
                .setRequiresBatteryNotLow(true)
                .setPersisted(true)
                .build());
    }

    /** When the app opens: a job that was stopped by hand, or lost, is put back. */
    static void ensureScheduled(Context c, Store st) {
        if (auto(st) && c.getSystemService(JobScheduler.class).getPendingJob(JOB) == null) schedule(c, st);
    }

    /** Backup.onStartJob for JOB. */
    static boolean start(final Backup svc, final JobParameters params) {
        final Store st = Store.get(svc);
        if (!auto(st)) return false;
        long days = freq(st) * 86_400_000L;
        if (System.currentTimeMillis() - last(st) < days - 6 * 3600_000L) { schedule(svc, st); return false; } // weekly, monthly: not yet
        if (st.busyJobs > 0 || st.backupRunning) { // the app or the photo backup is busy: in an hour
            svc.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(JOB, new ComponentName(svc, Backup.class))
                    .setMinimumLatency(3600_000L).setRequiredNetworkType(mobile(st) ? JobInfo.NETWORK_TYPE_ANY : JobInfo.NETWORK_TYPE_UNMETERED)
                    .setRequiresBatteryNotLow(true).setPersisted(true).build());
            return false;
        }
        if (st.base() instanceof Amazon) android.webkit.CookieManager.getInstance(); // made on the main thread before background use
        final byte[] k;
        try { k = Hw.open(ALIAS, st.prefs.getString("wa_key", "")); }
        catch (Exception e) { Journal.add("whatsapp: key copy unreadable, automatic backup off: " + e); st.prefs.edit().remove("wa_key").apply(); return false; }
        if (k == null || !st.keyIsCurrent(k)) { Journal.add("whatsapp: key copy out of date, automatic backup off"); st.prefs.edit().remove("wa_key").apply(); return false; }
        st.backupRunning = true;
        final Jobs jobs = new Jobs(svc, st, new Jobs.Host() {
            public void show(String text, int pct) { st.setStatus(text, true, false, pct); }
            public void done(String text, boolean bad) { st.setStatus(text, false, bad); }
        }, "w-");
        svc.started(jobs);
        new Thread(new Runnable() { public void run() {
            boolean stopped = false;
            try { backup(jobs, k, st.salt(), 1); stopped = jobs.cancelUpTo >= 1; }
            catch (Throwable e) { Journal.add("whatsapp backup failed: " + e); }
            finally {
                Arrays.fill(k, (byte) 0);
                st.backupRunning = false;
                svc.started(null);
                svc.jobFinished(params, false);
                if (!stopped) schedule(svc, st); // stopped: Android runs it again (onStopJob), or the app puts it back when opened
            }
        }}).start();
        return true;
    }

    // ---------------------------------------------------------------- backup and restore (background thread)

    /** Saves what changed in WhatsApp's folder, then makes the vault's copy a mirror of it. */
    static void backup(final Jobs j, byte[] k, byte[] salt, int id) {
        final Store st = j.st;
        Context c = j.ctx;
        ContentResolver cr = c.getContentResolver();
        int ok = 0, failed = 0, removed = 0;
        try {
            if (!reachable(c, st)) { j.host.done(c.getString(R.string.wa_no_access), true); return; }
            j.host.show(c.getString(R.string.wa_scanning), -1);
            Uri tree = tree(st);
            List<Entry> phone = scan(cr, tree, st.prefs.getString("wa_root", ""), "", videos(st), new ArrayList<Entry>());
            Map<String, Store.Item> have = new HashMap<>();
            for (Store.Item it : st.readIndex(k).items) if (it.wa()) have.put(it.name, it);
            List<Entry> todo = new ArrayList<>();
            final Map<String, Long> onPhone = new HashMap<>();
            long total = 0;
            boolean chats = false; // the chats database is there: the folder really is WhatsApp's, read in full
            for (Entry e : phone) {
                onPhone.put(PREFIX + e.path, e.size);
                if (e.path.startsWith("Databases/msgstore.db")) chats = true;
                Store.Item it = have.get(PREFIX + e.path);
                if (it == null || it.size != e.size) { todo.add(e); total += e.size; }
            }
            j.begin(total, todo.size(), Stats.ENC, Stats.UP);
            long before = 0;
            for (int n = 0; n < todo.size(); n++) {
                if (id <= j.cancelUpTo) break;
                Entry e = todo.get(n);
                j.jobDone = before;
                before += e.size;
                st.stats.live.file = n + 1;
                String pre = c.getString(R.string.wa_saving, n + 1, todo.size());
                j.host.show(pre, (int) (100 * j.jobDone / Math.max(1, j.jobTotal)));
                j.tick(0);
                try {
                    final Store.Item it = new Store.Item();
                    it.name = PREFIX + e.path; it.mime = "application/octet-stream"; it.salt = Store.hex(salt);
                    it.taken = e.modified > 0 ? e.modified : System.currentTimeMillis();
                    try (InputStream in = cr.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, e.id))) {
                        if (in == null) throw new IOException("file not readable");
                        j.store(k, salt, it, in, e.size, null, null, pre, id);
                    }
                    final List<String> old = new ArrayList<>();
                    st.edit(k, new Store.Edit() { public void apply(Store.Index ix) { // the new copy replaces the old one
                        for (Iterator<Store.Item> i = ix.items.iterator(); i.hasNext(); ) {
                            Store.Item x = i.next();
                            if (x.name.equals(it.name)) { old.addAll(x.nodes()); i.remove(); }
                        }
                        ix.retire.addAll(old);
                        ix.items.add(it);
                    }});
                    if (!old.isEmpty()) j.retire(k, old);
                    ok++;
                } catch (Throwable x) {
                    if (Store.isAuth(x)) throw x;
                    failed++;
                    Journal.add("whatsapp backup: one file failed: " + x);
                }
            }
            j.jobTotal = 0;
            boolean complete = id > j.cancelUpTo;
            if (complete && chats) { // mirror: what isn't on the phone any more (or isn't wanted) goes; one copy per file
                final List<String> gone = new ArrayList<>();
                final int[] files = {0};
                st.edit(k, new Store.Edit() { public void apply(Store.Index ix) {
                    // per file on the phone, the copy kept: the one as big as the file, else (not saved this time) any one
                    Map<String, Store.Item> keep = new HashMap<>();
                    for (Store.Item x : ix.items) {
                        if (!x.wa() || !onPhone.containsKey(x.name)) continue;
                        long size = onPhone.get(x.name);
                        Store.Item cur = keep.get(x.name);
                        if (cur == null || (cur.size != size && x.size == size)) keep.put(x.name, x);
                    }
                    for (Iterator<Store.Item> i = ix.items.iterator(); i.hasNext(); ) {
                        Store.Item x = i.next();
                        if (!x.wa() || keep.get(x.name) == x) continue;
                        gone.addAll(x.nodes());
                        files[0]++;
                        i.remove();
                    }
                    ix.retire.addAll(gone);
                }});
                if (!gone.isEmpty()) { removed = files[0]; j.retire(k, gone); }
            }
            if (ok > 0 || removed > 0) st.backupFolders(k); // the list in the cloud knows them: a new phone gets them back with Sync
            if (complete) st.prefs.edit().putLong("wa_last", System.currentTimeMillis()).apply();
            Journal.add("whatsapp backup: " + ok + " saved, " + failed + " failed, " + removed + " removed" + (complete ? "" : ", stopped"));
            j.host.done(ok == 0 && removed == 0 && failed == 0 ? c.getString(R.string.wa_done_none)
                    : c.getString(R.string.wa_done, ok, removed) + (failed > 0 ? j.plural(R.plurals.done_failed, failed) : ""), failed > 0 || !complete);
        } catch (Throwable e) {
            j.jobTotal = 0;
            Journal.add("whatsapp backup stopped: " + e);
            j.host.done(c.getString(R.string.wa_failed, st.explain(e)), true);
            if (Store.isAuth(e)) st.post(new Runnable() { public void run() { st.needLogin = true; st.changed(); } });
        }
    }

    /**
     * Writes the backup into WhatsApp's folder: every file the phone doesn't hold as it is in the vault. WhatsApp then
     * finds its chats database there when it is set up ("Restore").
     */
    static void restore(Jobs j, byte[] k, int id) {
        Store st = j.st;
        Context c = j.ctx;
        ContentResolver cr = c.getContentResolver();
        int ok = 0, failed = 0;
        File tmp = new File(c.getCacheDir(), "wa-restore.bin"), png = new File(c.getCacheDir(), "wa-restore.png");
        try {
            if (!reachable(c, st)) { j.host.done(c.getString(R.string.wa_no_access), true); return; }
            j.host.show(c.getString(R.string.wa_scanning), -1);
            Uri tree = tree(st);
            String root = st.prefs.getString("wa_root", "");
            Map<String, Entry> there = new HashMap<>();
            for (Entry e : scan(cr, tree, root, "", true, new ArrayList<Entry>())) there.put(PREFIX + e.path, e);
            List<Store.Item> todo = new ArrayList<>();
            long total = 0;
            for (Store.Item it : st.readIndex(k).items) {
                Entry e = there.get(it.name);
                if (it.wa() && (e == null || e.size != it.size)) { todo.add(it); total += it.size; }
            }
            Map<String, String> dirs = new HashMap<>(); // path of a folder ("Media/WhatsApp Images/") -> document id
            dirs.put("", root);
            j.begin(total, todo.size(), Stats.DOWN, Stats.DEC);
            for (int n = 0; n < todo.size(); n++) {
                if (id <= j.cancelUpTo) break;
                Store.Item it = todo.get(n);
                st.stats.live.file = n + 1;
                j.host.show(c.getString(R.string.wa_restoring, n + 1, todo.size()) + j.tick(0), (int) (100 * j.jobDone / Math.max(1, j.jobTotal)));
                try {
                    String path = it.name.substring(PREFIX.length());
                    int slash = path.lastIndexOf('/');
                    Entry e = there.get(it.name);
                    Uri dst = e != null ? DocumentsContract.buildDocumentUriUsingTree(tree, e.id)
                            : DocumentsContract.createDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, folder(cr, tree, dirs, path.substring(0, slash + 1))),
                                    "application/octet-stream", path.substring(slash + 1));
                    if (dst == null) throw new IOException("can't write to WhatsApp's folder");
                    try (OutputStream o = cr.openOutputStream(dst, "wt")) {
                        if (o == null) throw new IOException("can't write to WhatsApp's folder");
                        if (it.parts.isEmpty()) {
                            st.cloud().download(it.id, png, null);
                            Vault.Opened p = st.decrypt(png, k);
                            o.write(p.plain, p.dataOff, p.dataLen());
                        } else {
                            st.assemble(it, k, tmp, null);
                            try (InputStream in = new FileInputStream(tmp)) { Cloud.copy(in, o, tmp.length(), null); }
                        }
                    }
                    ok++;
                } catch (Throwable x) {
                    if (Store.isAuth(x)) throw x;
                    failed++;
                    Journal.add("whatsapp restore: one file failed: " + x);
                } finally { png.delete(); tmp.delete(); j.jobDone += it.size; }
            }
            j.jobTotal = 0;
            Journal.add("whatsapp restore: " + ok + " written, " + failed + " failed");
            j.host.done(c.getString(R.string.wa_restored, ok) + (failed > 0 ? j.plural(R.plurals.done_failed, failed) : ""), failed > 0 || id <= j.cancelUpTo);
        } catch (Throwable e) {
            j.jobTotal = 0;
            Journal.add("whatsapp restore stopped: " + e);
            j.host.done(c.getString(R.string.wa_restore_failed, st.explain(e)), true);
            if (Store.isAuth(e)) st.post(new Runnable() { public void run() { st.needLogin = true; st.changed(); } });
        } finally { png.delete(); tmp.delete(); }
    }

    /** The folder for `path` ("Media/WhatsApp Images/Sent/"), made where missing. */
    private static String folder(ContentResolver cr, Uri tree, Map<String, String> dirs, String path) throws IOException {
        String id = dirs.get(path);
        if (id != null) return id;
        int slash = path.lastIndexOf('/', path.length() - 2);
        String parentPath = path.substring(0, slash + 1), name = path.substring(slash + 1, path.length() - 1);
        String parent = folder(cr, tree, dirs, parentPath);
        id = dir(children(cr, tree, parent), name);
        if (id == null) id = mkdir(cr, tree, parent, name);
        dirs.put(path, id);
        return id;
    }
}
