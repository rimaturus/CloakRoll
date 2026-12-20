package app.photovault;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The background jobs: upload, Sync, re-encryption after a password change, missing previews. Run by SyncService
 * (foreground, with a notification) and, for uploads, by the automatic backup (Backup, a scheduled job).
 * Each job works with its own copy of the key, wiped by the caller when the job ends. Texts never name files.
 */
final class Jobs {
    interface Host {
        /** Progress: `pct` -1 for unknown. Any thread. */
        void show(String text, int pct);
        /** The job ended. `bad`: failed or stopped early. */
        void done(String text, boolean bad);
    }

    final Context ctx;
    final Store st;
    final Host host;
    private final String tmp;  // prefix of this runner's temporary files: two runners never share one
    volatile int cancelUpTo;   // jobs with an id up to this one stop
    long jobTotal, jobDone;    // bytes of all the files of the job, and of the ones already through (for the time left)
    String[] jobSteps = {};    // the steps the rest of them goes through (Stats kinds), for the estimate before the job's own speed is known
    private final ArrayDeque<long[]> samples = new ArrayDeque<>(); // {when, bytes through}: the job's speed over the last minute
    Cloud from;                // a move: files are downloaded from here and uploaded to the storage in use

    private volatile String lastDone; // the last job's result, shown again after a quiet smart-search indexing
    private volatile boolean lastBad;

    Jobs(Context ctx, Store st, final Host h, String tmp) {
        this.ctx = ctx; this.st = st; this.tmp = tmp;
        host = new Host() {
            public void show(String text, int pct) { h.show(text, pct); }
            public void done(String text, boolean bad) { lastDone = text; lastBad = bad; h.done(text, bad); }
        };
    }

    /** A job begins: `total` bytes in `files` files, each going through `steps`. */
    void begin(long total, int files, String... steps) {
        jobTotal = total; jobDone = 0; jobSteps = steps;
        samples.clear();
        st.stats.live.start(total, files);
    }

    /**
     * `sent` bytes into the current file. Returns " · about 3 min left" for the rest of the job, from the speed of this
     * job over the last minute (encryption, transfer and everything in between, as they really went), or from the
     * remembered speeds of each step until it has been going for a few seconds. "" if not known yet.
     */
    String tick(long sent) {
        Stats.Live l = st.stats.live;
        long now = SystemClock.elapsedRealtime(), moved = jobDone + sent;
        samples.addLast(new long[]{now, moved});
        while (samples.size() > 2 && now - samples.peekFirst()[0] > 60_000) samples.pollFirst();
        long[] first = samples.peekFirst();
        long span = now - first[0], rest = Math.max(0, jobTotal - moved);
        double rate = span >= 5000 && moved > first[1] ? (moved - first[1]) * 1000.0 / span : 0;
        long secs = jobTotal <= 0 ? -1 : rate > 0 ? Math.round(Math.ceil(rest / rate)) : st.stats.seconds(rest, jobSteps);
        l.moved = moved; l.rate = rate; l.eta = secs;
        return st.left(secs);
    }

    void upload(byte[] k, byte[] salt, List<Uri> uris, String into, int id) throws Exception {
        int ok = 0, failed = 0;
        long[] sizes = new long[uris.size()];
        long before = 0, total = 0; // bytes of the files before this one
        for (int n = 0; n < sizes.length; n++) total += sizes[n] = size(ctx, uris.get(n));
        begin(total, uris.size(), Stats.ENC, Stats.UP);
        for (int n = 0; n < uris.size(); n++) {
            if (id <= cancelUpTo) break;
            Uri u = uris.get(n);
            jobDone = before; // also after a file that failed half way
            before += sizes[n];
            st.stats.live.file = n + 1;
            String pre = ctx.getString(R.string.adding, n + 1, uris.size());
            host.show(pre, (int) (100 * jobDone / Math.max(1, jobTotal)));
            tick(0);
            try {
                String name = "item", mime = ctx.getContentResolver().getType(u);
                long taken = 0;
                try (Cursor c = ctx.getContentResolver().query(u, null, null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (i >= 0 && !c.isNull(i)) name = c.getString(i);
                        i = c.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN);
                        if (i >= 0 && !c.isNull(i) && c.getLong(i) > 0) taken = c.getLong(i);
                    }
                }
                name = Names.pickerName(name, u.getLastPathSegment(), taken);
                if (taken == 0) taken = System.currentTimeMillis();
                if (mime == null) mime = "application/octet-stream";
                Store.Item it = new Store.Item();
                boolean undated = into.isEmpty() && Names.date(name) == 0; // the main view is in order of the dates in the names
                it.name = name; it.mime = mime; it.taken = taken; it.folder = undated ? ctx.getString(R.string.folder_no_date) : into; it.salt = Store.hex(salt);
                byte[] thumb;
                try (InputStream in = ctx.getContentResolver().openInputStream(u)) { thumb = store(k, salt, it, in, sizes[n], u, null, pre, id); }
                st.saveThumb(it.id, k, thumb);
                st.add(k, it, undated);
                ok++;
            } catch (Throwable e) {
                failed++;
                Journal.add("upload " + (n + 1) + "/" + uris.size() + " failed: " + e);
                if (Store.isAuth(e)) { st.post(new Runnable() { public void run() { st.needLogin = true; st.changed(); } }); break; }
            }
        }
        jobTotal = 0;
        int skipped = uris.size() - ok - failed;
        if (ok > 0) st.backupFolders(k); // the list in the cloud knows the new items: another phone gets them without downloading
        host.done(plural(into.isEmpty() ? R.plurals.done_added : R.plurals.done_added_folder, ok)
                + (failed > 0 ? plural(R.plurals.done_failed, failed) : "") + (skipped > 0 ? plural(R.plurals.done_not_started, skipped) : ""),
                failed > 0 || skipped > 0);
    }

    /**
     * Encrypts and uploads one file of `size` bytes (0: unknown) for `it` (name, mime, taken set): one PNG, or parts
     * if bigger than Store.CHUNK. Sets it.id, it.parts, it.size. Returns its preview; `u` or `f` is the file itself.
     */
    byte[] store(byte[] k, byte[] salt, Store.Item it, InputStream in, long size, Uri u, File f, String pre, int job) throws Exception {
        // as big as the file, not a whole part for every photo (one byte more shows a file longer than it said)
        byte[] first = new byte[(int) Math.min(Store.CHUNK, size > 0 ? size + 1 : Store.CHUNK)];
        int len = readUpTo(in, first);
        byte[] second = len < first.length ? null : new byte[Store.CHUNK];
        int len2 = second == null ? 0 : readUpTo(in, second);
        if (len2 > 0) { // parts
            byte[] thumb = it.wa() ? null : Store.makeThumb(ctx, u, f, it.video());
            uploadParts(k, salt, it, first, second, len2, in, thumb, pre, job);
            return thumb;
        }
        String meta = new JSONObject().put("name", it.name).put("taken", it.taken).put("mime", it.mime).toString();
        byte[] plain = Vault.plainBuffer(meta, len);
        System.arraycopy(first, 0, plain, plain.length - len, len);
        first = null;
        byte[] thumb = it.wa() ? null : Store.makeThumb(plain, plain.length - len, len, it.video());
        it.id = put(k, salt, plain, Store.hex(Vault.random(8)) + ".png", ctx.getString(R.string.up_single, pre));
        it.size = len;
        return thumb;
    }

    String plural(int id, int n) { return ctx.getResources().getQuantityString(id, n, n); }

    /** Size of a picked file, 0 if the gallery doesn't say. */
    static long size(Context ctx, Uri u) {
        try (Cursor c = ctx.getContentResolver().query(u, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) { }
        return 0;
    }

    /** Reads until `buf` is full or the stream ends. */
    static int readUpTo(InputStream in, byte[] buf) throws IOException {
        int n = 0;
        for (int r; n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0; ) n += r;
        return n;
    }

    /** Encrypts one plaintext (meta + data) as a noise PNG, uploads it, returns the cloud's id for it. */
    String put(byte[] k, byte[] salt, byte[] plain, String name, final String label) throws Exception {
        File png = new File(ctx.getCacheDir(), tmp + "upload.png");
        try {
            long t0 = SystemClock.elapsedRealtime();
            try (OutputStream o = new BufferedOutputStream(new FileOutputStream(png), 1 << 16)) { Vault.encryptToPng(k, salt, plain, o); }
            st.stats.add(Stats.ENC, plain.length, SystemClock.elapsedRealtime() - t0);
            final long total = png.length();
            String id = st.cloud().upload(png, name, st.folder(), new Cloud.Progress() {
                public void on(long d, long t) {
                    tick(d);
                    host.show(label + " " + (int) (100 * d / Math.max(1, total)) + "%", (int) (100 * (jobDone + d) / Math.max(1, jobTotal)));
                }
            }).getString("id");
            jobDone += plain.length;
            return id;
        } finally { png.delete(); }
    }

    /**
     * A big file as several PNGs: parts 1..n-1 first, part 0 last, because part 0 carries the list of the others
     * (and name, date, size, a small preview). Every part holds a random group id and its index, inside the
     * encryption, so parts can't be swapped or mixed up unnoticed. If anything fails, the parts already
     * uploaded are trashed.
     */
    void uploadParts(byte[] k, byte[] salt, Store.Item it, byte[] first, byte[] next, int nextLen, InputStream in,
                     byte[] thumb, String pre, int job) throws Exception {
        String group = Store.hex(Vault.random(8));
        List<String> ids = new ArrayList<>();
        long total = first.length;
        try {
            for (int part = 1; nextLen > 0; part++) {
                if (job <= cancelUpTo) throw new IOException("stopped");
                String meta = new JSONObject().put("group", group).put("part", part).toString();
                byte[] plain = Vault.plainBuffer(meta, nextLen);
                System.arraycopy(next, 0, plain, plain.length - nextLen, nextLen);
                ids.add(put(k, salt, plain, Store.hex(Vault.random(8)) + ".png", ctx.getString(R.string.up_part, pre, Store.human(total))));
                total += nextLen;
                nextLen = readUpTo(in, next);
            }
            JSONObject m = new JSONObject().put("name", it.name).put("taken", it.taken).put("mime", it.mime)
                    .put("group", group).put("part", 0).put("parts", ids.size() + 1).put("size", total).put("ids", new JSONArray(ids));
            String small = Store.embeddedThumb(thumb);
            if (small != null && m.toString().length() + small.length() < 60_000) m.put("thumb", small);
            if (m.toString().getBytes("UTF-8").length > 65_000) throw new IOException("file too big (over about 80 GB)");
            byte[] plain = Vault.plainBuffer(m.toString(), first.length);
            System.arraycopy(first, 0, plain, plain.length - first.length, first.length);
            it.id = put(k, salt, plain, Store.hex(Vault.random(8)) + ".png", ctx.getString(R.string.up_finish, pre, Store.human(total)));
            it.parts.add(it.id);
            it.parts.addAll(ids);
            it.size = total;
        } catch (Throwable e) {
            if (!ids.isEmpty()) try { retireNow(ids); } catch (Exception x) { Journal.add("parts left in the cloud, Sync removes them: " + x); }
            throw e;
        }
    }

    /** Trashes cloud files in batches (no index involved). */
    void retireNow(List<String> ids) throws Exception { st.cloud().trashAll(ids); }

    static final class SyncResult {
        final Set<String> unopenable = new HashSet<>(); // files neither the current nor the previous key opens
        int retry;                                        // temporary failures: another Sync may restore them
        boolean ok;                                       // ran to the end
    }

    SyncResult sync(final byte[] k, int id) throws Exception {
        SyncResult res = new SyncResult();
        int restored = 0, skipped = 0, retry = 0, removed = 0, fetched = 0; // fetched: restored by downloading the file
        try {
            final Cloud cloud = st.cloud();
            host.show(ctx.getString(R.string.sync_listing, cloud.name()), -1);
            Cloud.Listing listing = cloud.listFiles(st.folder(), 1_000_000);
            List<JSONObject> nodes = listing.files;
            final Set<String> remote = new HashSet<>(), local = new HashSet<>();
            for (JSONObject n : nodes) remote.add(n.getString("id"));
            begin(0, nodes.size());
            Store.Index before = st.readIndex(k);
            for (Store.Item it : before.items) local.add(it.id);
            final Set<String> skip = new HashSet<>();
            for (Store.Item it : before.items) skip.addAll(it.nodes());
            skip.addAll(before.retire); // old copies replaced during a password change: to be trashed, never restored
            // files no key of this vault opens (found by an earlier Sync): known without downloading them again
            final Set<String> foreign = new HashSet<>(st.prefs.getStringSet("unopenable", Collections.<String>emptySet()));
            // files of this vault that didn't open once: a second time, they are damaged in the cloud (see below)
            final Set<String> suspect = new HashSet<>(st.prefs.getStringSet("suspect", Collections.<String>emptySet()));
            if (listing.complete) { foreign.retainAll(remote); suspect.retainAll(remote); }
            for (String x : foreign) if (remote.contains(x) && skip.add(x)) { res.unopenable.add(x); skipped++; }
            // drop items deleted on the cloud's website or app (only if it listed everything; not while a move is still
            // bringing items over from the previous storage: they aren't here yet)
            if (listing.complete && !st.moving()) {
                final List<String> gone = new ArrayList<>();
                for (String x : local) if (!remote.contains(x)) gone.add(x);
                removed = gone.size();
                if (removed > 0) st.edit(k, new Store.Edit() { public void apply(Store.Index ix) {
                    Iterator<Store.Item> i = ix.items.iterator();
                    while (i.hasNext()) if (gone.contains(i.next().id)) i.remove();
                }});
                if (removed > 0 && cloud instanceof Transfers) { // their copies on the phone go too
                    List<String> files = new ArrayList<>();
                    for (Store.Item it : before.items) if (gone.contains(it.id)) files.addAll(it.nodes());
                    ((Transfers) cloud).dropCopies(files);
                }
            }
            // folders saved in the cloud: fill in items that aren't in a folder here (new phone, reinstall).
            // Skipped if the phone has newer folder changes that aren't in the cloud yet, unless a restore is under way.
            final boolean restoring = st.prefs.getBoolean("restore_pending", false);
            JSONObject fb = null;
            boolean noList = false; // the cloud has no list of the items yet (made by an older version): this Sync saves one
            if (restoring || !st.foldersDirty())
                try { fb = st.readFoldersBackup(k); noList = fb == null || !fb.has("items"); }
                catch (Exception e) { if (Store.isAuth(e)) throw e; Journal.add("sync: folders backup not readable: " + e); }
            final JSONObject map = fb == null || fb.optJSONObject("map") == null ? new JSONObject() : fb.getJSONObject("map");
            final JSONArray remoteFolders = fb == null || fb.optJSONArray("folders") == null ? new JSONArray() : fb.getJSONArray("folders");
            // files the list in the cloud knows: added as they are written there, without downloading them.
            // Their previews are made when they are opened, or all together (Settings).
            final List<Store.Item> listed = new ArrayList<>();
            try {
                JSONArray l = fb == null ? null : fb.optJSONArray("items");
                for (int i = 0; l != null && i < l.length(); i++) {
                    Store.Item it = Store.item(l.getJSONObject(i));
                    if (!l.getJSONObject(i).has("salt")) it.salt = fb.optString("salt");
                    it.folder = map.optString(it.id, "");
                    if (!skip.contains(it.id) && remote.containsAll(it.nodes())) listed.add(it);
                }
            } catch (Exception e) { listed.clear(); Journal.add("sync: list in the cloud not readable, files are looked at one by one: " + e); }
            for (Store.Item it : listed) skip.addAll(it.nodes());
            restored += listed.size();
            if (fb != null) st.edit(k, new Store.Edit() { public void apply(Store.Index ix) {
                Set<String> have = new HashSet<>();
                for (Store.Item it : ix.items) have.add(it.id);
                for (Store.Item it : listed) if (have.add(it.id)) {
                    if (!it.folder.isEmpty()) { it.folder = ix.canonical(it.folder); if (!ix.folders.contains(it.folder)) ix.folders.add(it.folder); }
                    ix.items.add(it);
                }
                if (!restoring && st.foldersDirty()) return; // changed on the phone while the backup was downloading
                for (int i = 0; i < remoteFolders.length(); i++) {
                    String f = remoteFolders.optString(i);
                    if (!f.isEmpty() && !ix.hasFolder(f)) ix.folders.add(f);
                }
                for (Store.Item it : ix.items) if (it.folder.isEmpty()) it.folder = map.optString(it.id, "");
            }});
            // newest first: part 0 of a big file is uploaded last, and it lists the other parts, which are then skipped
            List<JSONObject> ordered = new ArrayList<>(nodes);
            Collections.sort(ordered, new Comparator<JSONObject>() { public int compare(JSONObject a, JSONObject b) {
                return b.optString("createdDate").compareTo(a.optString("createdDate"));
            }});
            List<String> strayParts = new ArrayList<>();
            Map<String, String> strayGroup = new HashMap<>();
            Set<String> heads = new HashSet<>(); // groups that have a part 0 in the cloud
            SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
            iso.setTimeZone(TimeZone.getTimeZone("UTC"));
            String twoDaysAgo = iso.format(new Date(System.currentTimeMillis() - 48L * 3600_000));
            int n = 0, todo = 0, looked = 0; // files to look at, and looked at: the time left goes by how long these took
            for (JSONObject node : ordered) if (!skip.contains(node.getString("id"))) todo++;
            long began = SystemClock.elapsedRealtime();
            for (JSONObject node : ordered) {
                n++;
                if (id <= cancelUpTo) break;
                String nid = node.getString("id");
                if (skip.contains(nid)) continue;
                st.stats.live.file = n;
                host.show(ctx.getString(R.string.sync_restoring, n, nodes.size())
                        + st.left(looked < 3 ? -1 : (SystemClock.elapsedRealtime() - began) * todo / looked / 1000), 100 * n / nodes.size());
                looked++;
                todo--;
                File f = new File(ctx.getCacheDir(), tmp + "sync.png");
                try {
                    try { cloud.download(nid, f, null); }
                    catch (IOException e) {
                        if (Store.isAuth(e)) throw e;
                        Journal.add("sync: download failed, retried on the next Sync: " + e);
                        retry++;
                        continue;
                    }
                    Vault.Opened o;
                    try { o = st.decrypt(f, k); }
                    catch (Exception e) {
                        String s = "";
                        try (InputStream in = new FileInputStream(f)) { s = Store.hex(Vault.readSalt(in)); } catch (Exception ignored) { }
                        if (s.equals(Store.hex(st.salt())) || s.equals(st.prefs.getString("old_salt", "-"))) {
                            if (suspect.add(nid)) { // the first time: it may be the download
                                Journal.add("sync: a file of this vault didn't open (damaged download?), retried on the next Sync: " + e);
                                retry++;
                                continue;
                            }
                            // on two Syncs: damaged where it is stored. Its own key doesn't open it, so no key is kept for it
                            // and nothing waits for it; the file stays in the cloud, only Sync passes it by from now on
                            Journal.add("sync: a file of this vault is damaged in the cloud (didn't open on two Syncs): left there, skipped from now on: " + e);
                        } else Journal.add("sync: skipped a file this vault's key can't open: " + e); // another key, or not PhotoVault's
                        suspect.remove(nid);
                        res.unopenable.add(nid);
                        foreign.add(nid);
                        skipped++;
                        continue;
                    }
                    suspect.remove(nid);
                    JSONObject m = new JSONObject(o.meta);
                    Store.Item it = new Store.Item();
                    it.id = nid; it.name = m.optString("name", "item"); it.mime = m.optString("mime", "");
                    it.taken = m.optLong("taken", System.currentTimeMillis()); it.size = o.dataLen(); it.folder = map.optString(nid, "");
                    it.salt = Store.hex(o.salt);
                    byte[] thumb;
                    if (m.has("group")) { // part of a big file
                        if (m.optInt("part", -1) != 0) { // listed by its part 0 (seen later), or left over by an interrupted upload
                            if (node.optString("createdDate").compareTo(twoDaysAgo) < 0) { strayParts.add(nid); strayGroup.put(nid, m.optString("group")); }
                            continue;
                        }
                        heads.add(m.optString("group"));
                        JSONArray ids = m.optJSONArray("ids");
                        List<String> missing = new ArrayList<>();
                        it.parts.add(nid);
                        for (int i = 0; ids != null && i < ids.length(); i++) {
                            it.parts.add(ids.getString(i));
                            if (!remote.contains(ids.getString(i))) missing.add(ids.getString(i));
                        }
                        for (String p : it.parts) if (skip.add(p) && remote.contains(p) && !p.equals(nid)) todo--; // not looked at
                        if (ids == null || it.parts.size() != m.optInt("parts") || !missing.isEmpty()) {
                            Journal.add("sync: a big file has " + missing.size() + " missing parts in the cloud: not restored");
                            if (Arrays.equals(o.salt, st.salt())) res.unopenable.addAll(it.parts); // with the old key: keep it
                            skipped++;
                            continue;
                        }
                        it.size = m.optLong("size");
                        String small = m.optString("thumb", "");
                        thumb = small.isEmpty() ? null : Base64.decode(small, Base64.NO_WRAP);
                    } else thumb = Store.makeThumb(o.plain, o.dataOff, o.dataLen(), it.video());
                    st.saveThumb(nid, k, thumb);
                    st.add(k, it, true);
                    restored++;
                    fetched++;
                } catch (Throwable e) {
                    if (Store.isAuth(e)) throw e;
                    Journal.add("sync: could not restore a file, retried on the next Sync: " + e);
                    retry++;
                } finally { f.delete(); }
            }
            st.prefs.edit().putStringSet("unopenable", foreign).putStringSet("suspect", suspect).apply();
            // parts no part 0 refers to: an upload that was interrupted. Removed once the cloud has listed everything
            strayParts.removeAll(skip);
            for (Iterator<String> i = strayParts.iterator(); i.hasNext(); ) if (heads.contains(strayGroup.get(i.next()))) i.remove();
            if (!strayParts.isEmpty() && listing.complete && retry == 0 && id > cancelUpTo) {
                try {
                    cloud.trashAll(strayParts);
                    Journal.add("sync: removed " + strayParts.size() + " parts of an interrupted upload");
                } catch (Exception e) { if (Store.isAuth(e)) throw e; Journal.add("sync: leftover parts not removed yet: " + e); }
            }
            // restore finished: everything that can be restored is here (files other keys made never will be)
            if (restoring && retry == 0 && id > cancelUpTo) {
                st.prefs.edit().putBoolean("restore_pending", false).commit();
                if (st.foldersDirty() || noList || fetched > 0) st.backupFolders(k);
            } else if (!restoring && (st.foldersDirty() || noList || fetched > 0)) st.backupFolders(k); // also: retry an upload that failed
            host.done(ctx.getString(R.string.sync_done, restored, removed)
                    + (skipped > 0 ? ctx.getString(R.string.sync_skipped, skipped) : "")
                    + (retry > 0 ? ctx.getString(R.string.sync_retry, retry) : ""), retry > 0 || id <= cancelUpTo);
            res.retry = retry;
            res.ok = id > cancelUpTo;
        } catch (Throwable e) {
            Journal.add("sync failed: " + e);
            host.done(ctx.getString(R.string.sync_failed, st.explain(e)), true);
            if (Store.isAuth(e)) st.post(new Runnable() { public void run() { st.needLogin = true; st.changed(); } });
        }
        return res;
    }

    /**
     * After a password change: every file still made with the previous key is downloaded, re-encrypted with the
     * current key, uploaded again, and the old copy moved to the cloud's trash. Resumes where it stopped. The previous
     * key is deleted only when the cloud's complete listing shows no file that still needs it.
     */
    void reencrypt(final byte[] k, int id) throws Exception {
        if (!st.reencrypting()) return;
        final byte[] salt = st.salt();
        final String cur = Store.hex(salt);
        int ok = 0, failed = 0;
        try {
            st.applyPendingPreviews(k);
            // 1. replacements uploaded but never recorded (app killed in between): named "r" + old id + "-" + random
            Store.Index ix = st.readIndex(k);
            Set<String> oldIds = new HashSet<>();
            for (Store.Item it : ix.items) if (!cur.equals(it.salt)) oldIds.addAll(it.nodes());
            final List<String> orphans = new ArrayList<>();
            for (JSONObject n : st.cloud().listFiles(st.folder(), 1_000_000).files) {
                String name = n.optString("name");
                int dash = name.lastIndexOf('-'); // ids can contain '-' too; the random suffix comes last
                if (name.startsWith("r") && dash > 1 && oldIds.contains(name.substring(1, dash))) orphans.add(n.getString("id"));
            }
            if (!orphans.isEmpty()) { // recorded first, so Sync never restores them as duplicates
                st.edit(k, new Store.Edit() { public void apply(Store.Index x) { x.retire.addAll(orphans); } });
                retire(k, orphans);
            }
            // 2. old copies already replaced
            if (!ix.retire.isEmpty()) retire(k, new ArrayList<>(ix.retire));
            // 3. the list must know every file first (new phone, website uploads...), so none is forgotten
            SyncResult sr = sync(k, id);
            if (!sr.ok) throw new IOException("the vault could not be listed completely");
            // 4. re-encrypt
            ix = st.readIndex(k);
            List<Store.Item> todo = new ArrayList<>();
            for (Store.Item it : ix.items) if (!cur.equals(it.salt)) todo.add(it);
            long before = 0, total = 0; // bytes of the files before this one
            for (Store.Item it : todo) total += it.size;
            begin(total, todo.size(), Stats.DOWN, Stats.DEC, Stats.ENC, Stats.UP);
            for (int n = 0; n < todo.size(); n++) {
                if (id <= cancelUpTo) break;
                final Store.Item it = todo.get(n);
                jobDone = before;
                before += it.size;
                st.stats.live.file = n + 1;
                host.show(ctx.getString(R.string.reenc_progress, n + 1, todo.size(), tick(0)), 100 * n / todo.size());
                File cached = st.blobFile(it.id);
                try {
                    final List<String> fresh = reencryptItem(k, salt, it, id);
                    if (fresh == null) { // already made with the current key: just note it
                        st.edit(k, new Store.Edit() { public void apply(Store.Index x) {
                            for (Store.Item i : x.items) if (i.id.equals(it.id)) i.salt = cur;
                        }});
                        ok++;
                        continue;
                    }
                    final boolean[] found = {false};
                    st.edit(k, new Store.Edit() { public void apply(Store.Index x) {
                        for (Store.Item i : x.items) if (i.id.equals(it.id)) {
                            i.id = fresh.get(0);
                            i.parts = fresh.size() > 1 ? new ArrayList<>(fresh) : new ArrayList<String>();
                            i.salt = cur;
                            found[0] = true;
                        }
                        x.retire.addAll(found[0] ? it.nodes() : fresh); // item deleted meanwhile: the new copy goes too
                    }});
                    if (found[0]) { st.renamed.put(it.id, fresh.get(0)); st.thumbFile(it.id).renameTo(st.thumbFile(fresh.get(0))); }
                    cached.delete();
                    retire(k, found[0] ? new ArrayList<>(it.nodes()) : fresh);
                    ok++;
                    if (ok % 25 == 0) st.backupFolders(k); // the folders file refers to item ids, which change
                } catch (Throwable e) {
                    if (Store.isAuth(e)) throw e;
                    Journal.add("re-encryption of one file failed, retried later: " + e);
                    cached.delete(); // a damaged cached copy must not be reused
                    failed++;
                    if (e instanceof javax.crypto.AEADBadTagException) damaged(k, it, cur);
                }
            }
            jobTotal = 0;
            st.backupFolders(k);
            // 5. finished only if the cloud lists every file and none needs the old key any more
            Cloud.Listing all = st.cloud().listFiles(st.folder(), 1_000_000);
            Store.Index after = st.readIndex(k);
            Set<String> fine = new HashSet<>(after.retire);
            fine.addAll(sr.unopenable); // opened by neither key: they don't depend on the old one
            for (Store.Item i : after.items) if (cur.equals(i.salt)) fine.addAll(i.nodes());
            int unknown = 0;
            for (JSONObject n : all.files) if (!fine.contains(n.getString("id"))) unknown++;
            int left = st.toReencrypt(after);
            if (all.complete && unknown == 0 && left == 0 && after.retire.isEmpty()) {
                st.finishPasswordChange();
                Journal.add("password change complete: every file uses the new key");
                host.done(ctx.getString(R.string.reenc_complete), false);
            } else if (!all.complete) {
                host.done(ctx.getResources().getQuantityString(R.plurals.reenc_incomplete_list, ok, ok, st.cloud().name()), false);
            } else {
                int n = Math.max(left, unknown);
                host.done(ctx.getResources().getQuantityString(R.plurals.reenc_paused, n, n, failed > 0 ? " " + plural(R.plurals.reenc_failed_part, failed) : ""), true);
            }
        } catch (Throwable e) {
            jobTotal = 0;
            Journal.add("re-encryption stopped: " + e);
            host.done(ctx.getString(R.string.reenc_paused_err, st.explain(e)), true);
            if (Store.isAuth(e)) st.post(new Runnable() { public void run() { st.needLogin = true; st.changed(); } });
        }
    }

    /**
     * An item whose file arrived but its own key doesn't open it. The first time it may be the download; the second
     * time the file is damaged where it is stored: no key opens it, so the previous one isn't kept for it and the
     * password change doesn't wait for it. It stays in the list and in the cloud as it is.
     */
    void damaged(byte[] k, final Store.Item it, final String cur) throws Exception {
        Set<String> suspect = new HashSet<>(st.prefs.getStringSet("suspect", Collections.<String>emptySet()));
        if (suspect.add(it.id)) { st.prefs.edit().putStringSet("suspect", suspect).apply(); return; }
        Journal.add("a file is damaged in the cloud (didn't open twice): left as it is, the password change goes on without it");
        st.edit(k, new Store.Edit() { public void apply(Store.Index x) {
            for (Store.Item i : x.items) if (i.id.equals(it.id)) i.salt = cur;
        }});
    }

    /**
     * Makes the previews that are missing (items that came from the list in the cloud): each file is downloaded once,
     * a big file only its first part, which carries a small preview.
     */
    void previews(byte[] k, int id) {
        int made = 0, failed = 0;
        try {
            List<Store.Item> todo = st.withoutPreview(st.readIndex(k).items);
            long total = 0;
            for (Store.Item it : todo) total += Math.min(it.size, Store.CHUNK);
            begin(total, todo.size(), Stats.DOWN, Stats.DEC);
            for (int n = 0; n < todo.size(); n++) {
                if (id <= cancelUpTo) break;
                Store.Item it = todo.get(n);
                st.stats.live.file = n + 1;
                host.show(ctx.getString(R.string.previews_progress, n + 1, todo.size()) + tick(0), 100 * n / todo.size());
                jobDone += Math.min(it.size, Store.CHUNK);
                File cached = st.blobFile(it.id), f = cached.exists() ? cached : new File(ctx.getCacheDir(), tmp + "preview.png");
                try {
                    if (f != cached) st.cloud().download(it.id, f, null);
                    Vault.Opened o = st.decrypt(f, k);
                    String small = new JSONObject(o.meta).optString("thumb", "");
                    st.saveThumb(it.id, k, !it.parts.isEmpty() ? small.isEmpty() ? null : Base64.decode(small, Base64.NO_WRAP)
                            : Store.makeThumb(o.plain, o.dataOff, o.dataLen(), it.video()));
                    made++;
                } catch (Throwable e) {
                    if (Store.isAuth(e)) throw e;
                    Journal.add("preview not made: " + e);
                    failed++;
                } finally { if (f != cached) f.delete(); }
            }
            st.post(new Runnable() { public void run() { st.items = new ArrayList<>(st.items); st.changed(); } }); // the gallery draws its tiles again
            host.done(ctx.getString(R.string.previews_done, made) + (failed > 0 ? plural(R.plurals.done_failed, failed) : ""), failed > 0 || id <= cancelUpTo);
        } catch (Throwable e) {
            Journal.add("previews stopped: " + e);
            host.done(ctx.getString(R.string.v_error, st.explain(e)), true);
            if (Store.isAuth(e)) st.post(new Runnable() { public void run() { st.needLogin = true; st.changed(); } });
        }
    }

    /**
     * Smart search: downloads the model if it isn't on the phone yet, then turns each new preview into a vector and
     * flags the junk among them. `quiet` (after an upload): says something only if junk turned up, otherwise the
     * upload's own result stays shown.
     */
    void index(byte[] k, int id, boolean quiet) {
        Clip c = st.clip;
        if (!c.on() || id <= cancelUpTo) return;
        final String before = lastDone;
        final boolean beforeBad = lastBad;
        try {
            if (!c.ready()) c.download(new Cloud.Progress() { public void on(long d, long t) {
                host.show(ctx.getString(R.string.clip_downloading, Store.human(d), Store.human(t)), (int) (100 * d / Math.max(1, t)));
            }});
            List<Store.Item> items = st.readIndex(k).items;
            Set<String> all = new HashSet<>();
            for (Store.Item it : items) all.add(it.id);
            boolean pruned = c.keepOnly(k, all);
            Map<String, float[]> have = c.snapshot(k);
            List<String> fresh = new ArrayList<>();
            for (Store.Item it : items) {
                if (id <= cancelUpTo || !c.on()) break;
                if (have.containsKey(it.id) || !st.thumbFile(it.id).exists()) continue;
                host.show(ctx.getString(R.string.clip_progress, fresh.size() + 1), -1);
                Bitmap b = st.thumb(it.id, k);
                c.put(k, it.id, b == null ? new float[0] : c.image(b));
                fresh.add(it.id);
                if (fresh.size() % 200 == 0) c.save(k);
            }
            if (!fresh.isEmpty() || pruned) c.save(k);
            c.closeImage();
            int junk = fresh.isEmpty() ? 0 : c.junk(k, fresh).size();
            if (junk > 0) host.done(plural(R.plurals.clip_junk, junk), false);
            else if (!quiet) host.done(plural(R.plurals.clip_done, fresh.size()), id <= cancelUpTo);
            else if (!fresh.isEmpty() && before != null) host.done(before, beforeBad);
        } catch (Throwable e) {
            Journal.add("search index stopped: " + e);
            c.closeImage();
            if (!quiet) host.done(ctx.getString(R.string.v_error, st.explain(e)), true);
            else if (before != null) host.done(before, beforeBad);
        }
    }

    /**
     * Re-encrypts one item with the current key and uploads the new copy (named "r" + old id, so an interrupted run
     * can find it). Returns the new cloud ids (part 0 first), or null if the file already uses the current key.
     * The old copy is left alone: the caller records the swap, then trashes it.
     */
    List<String> reencryptItem(byte[] k, byte[] salt, Store.Item it, int job) throws Exception {
        File cached = st.blobFile(it.id), down = new File(ctx.getCacheDir(), tmp + "reenc-down.png");
        List<String> fresh = new ArrayList<>();
        Cloud src = from != null ? from : st.cloud(); // a move: the old copy is on the previous storage
        try {
            List<String> olds = it.nodes();
            String group = null, label = ctx.getString(from != null ? R.string.move_uploading : R.string.reenc_uploading);
            for (int p = 1; p < olds.size(); p++) { // parts 1..n-1 of a big file: same content, new key
                if (job <= cancelUpTo) throw new IOException("stopped");
                src.download(olds.get(p), down, null);
                Vault.Opened o = st.decrypt(down, k);
                JSONObject m = new JSONObject(o.meta);
                if (group == null) group = m.optString("group");
                if (m.optInt("part", -1) != p || !group.equals(m.optString("group"))) throw new IOException("part " + (p + 1) + " doesn't belong to this file");
                fresh.add(put(k, salt, o.plain, "r" + olds.get(p) + "-" + Store.hex(Vault.random(4)) + ".png", label));
            }
            File f = cached.exists() ? cached : down;
            if (f == down) src.download(it.id, down, null);
            Vault.Opened o = st.decrypt(f, k);
            if (from == null && olds.size() == 1 && Arrays.equals(o.salt, salt)) return null;
            if (olds.size() > 1 && (new JSONObject(o.meta).optInt("part", -1) != 0 || !new JSONObject(o.meta).optString("group").equals(group)))
                throw new IOException("part 1 doesn't belong to this file");
            byte[] plain = o.plain;
            if (olds.size() > 1) { // part 0 lists the other parts: point it to the new ones
                String meta = new JSONObject(o.meta).put("ids", new JSONArray(fresh)).toString();
                plain = Vault.plainBuffer(meta, o.dataLen());
                System.arraycopy(o.plain, o.dataOff, plain, plain.length - o.dataLen(), o.dataLen());
            }
            fresh.add(0, put(k, salt, plain, "r" + it.id + "-" + Store.hex(Vault.random(4)) + ".png", label));
            return fresh;
        } catch (Throwable e) {
            cached.delete(); // a damaged cached copy must not be reused
            if (!fresh.isEmpty()) try { retireNow(fresh); } catch (Exception x) { Journal.add("new copies left, removed on the next run: " + x); }
            throw e;
        } finally { down.delete(); }
    }

    /**
     * The vault was pointed at another storage (Settings): every item still on the previous one is brought over, one
     * file at a time (downloaded, re-encrypted with the current key, uploaded), and the list on the phone follows the new
     * ids. Resumes where it stopped: items whose files the new storage already lists are done. The files on the previous
     * storage are left as they are; the user deletes them there when they like.
     */
    void move(final byte[] k, int id) throws Exception {
        final String fromBackend = st.prefs.getString("move_from", "");
        if (fromBackend.isEmpty()) return;
        final Cloud old = st.cloudFor(fromBackend), to = st.cloud();
        final byte[] salt = st.salt();
        final String cur = Store.hex(salt);
        int ok = 0, failed = 0, left = 0;
        try {
            host.show(ctx.getString(R.string.move_listing, to.name()), -1);
            Cloud.Listing listing = to.listFiles(st.folder(), 1_000_000);
            Set<String> there = new HashSet<>();
            for (JSONObject n : listing.files) there.add(n.getString("id"));
            Store.Index ix = st.readIndex(k);
            List<Store.Item> todo = new ArrayList<>();
            Set<String> oldNodes = new HashSet<>();
            for (Store.Item it : ix.items) if (!there.containsAll(it.nodes())) { todo.add(it); oldNodes.addAll(it.nodes()); }
            // uploads of an interrupted run that were never recorded (named "r" + old id + "-" + random): removed, done again
            List<String> orphans = new ArrayList<>();
            for (JSONObject n : listing.files) {
                String name = n.optString("name");
                int dash = name.lastIndexOf('-');
                if (name.startsWith("r") && dash > 1 && oldNodes.contains(name.substring(1, dash))) orphans.add(n.getString("id"));
            }
            if (!orphans.isEmpty()) to.trashAll(orphans);
            long before = 0, total = 0;
            for (Store.Item it : todo) total += it.size;
            begin(total, todo.size(), Stats.DOWN, Stats.DEC, Stats.ENC, Stats.UP); // ponytail: the download speed is booked on the new storage, not the old one
            from = old;
            left = todo.size();
            for (int n = 0; n < todo.size(); n++) {
                if (id <= cancelUpTo) break;
                final Store.Item it = todo.get(n);
                jobDone = before;
                before += it.size;
                st.stats.live.file = n + 1;
                st.prefs.edit().putInt("move_left", todo.size() - n).apply();
                host.show(ctx.getString(R.string.move_progress, n + 1, todo.size(), to.name()) + tick(0), (int) (100 * jobDone / Math.max(1, jobTotal)));
                File cached = st.blobFile(it.id);
                try {
                    final List<String> fresh = reencryptItem(k, salt, it, id);
                    st.edit(k, new Store.Edit() { public void apply(Store.Index x) {
                        for (Store.Item i : x.items) if (i.id.equals(it.id)) {
                            i.id = fresh.get(0);
                            i.parts = fresh.size() > 1 ? new ArrayList<>(fresh) : new ArrayList<String>();
                            i.salt = cur;
                        }
                    }});
                    st.renamed.put(it.id, fresh.get(0));
                    st.thumbFile(it.id).renameTo(st.thumbFile(fresh.get(0)));
                    cached.delete();
                    if (!"local".equals(fromBackend) && old instanceof Transfers) ((Transfers) old).dropCopies(it.nodes()); // the new copy is under the new id
                    ok++;
                    left--;
                    if (ok % 25 == 0) st.backupFolders(k); // the list in the cloud refers to item ids, which change
                } catch (Throwable e) {
                    if (Store.isAuth(e)) throw e;
                    Journal.add("move of one file failed, retried later: " + e);
                    cached.delete();
                    failed++;
                }
            }
            from = null;
            jobTotal = 0;
            if (ok > 0 || todo.isEmpty()) st.backupFolders(k);
            if (left == 0 && id > cancelUpTo) {
                st.prefs.edit().remove("move_from").remove("move_from_folder").remove("move_left").apply();
                Journal.add("move complete: every item is on " + to.name());
                host.done(ctx.getString(R.string.move_done, ok, to.name(), old.name()), false);
            } else host.done(plural(R.plurals.move_paused, left) + (failed > 0 ? " " + plural(R.plurals.done_failed, failed) : ""), true);
        } catch (Throwable e) {
            from = null;
            jobTotal = 0;
            Journal.add("move stopped: " + e);
            host.done(ctx.getString(R.string.move_failed, st.explain(e)), true);
            if (Store.isAuth(e)) st.post(new Runnable() { public void run() { st.needLogin = true; st.changed(); } });
        }
    }

    /**
     * Amazon: items with a file Amazon doesn't count as a photo (it bills it in the 5 GB of the free plan, as "Other")
     * are uploaded again in today's smaller parts; the old copy goes to the trash once the new one is recorded.
     * Checked first against Amazon's own counters, so a listing that misreads the classification can't start
     * re-uploading the whole vault. Files uploaded in the last day are left alone: Amazon may still be reading them.
     */
    void reupload(final byte[] k, final byte[] salt, int id) {
        int ok = 0, failed = 0;
        try {
            Amazon amz = (Amazon) st.base();
            host.show(ctx.getString(R.string.sync_listing, amz.name()), -1);
            SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
            iso.setTimeZone(TimeZone.getTimeZone("UTC"));
            String dayAgo = iso.format(new Date(System.currentTimeMillis() - 24L * 3600_000));
            Set<String> bad = new HashSet<>();
            Map<String, Integer> types = new TreeMap<>();
            long badBytes = 0, smallest = Long.MAX_VALUE;
            for (JSONObject n : st.cloud().listFiles(st.folder(), 1_000_000).files) {
                if (n.optBoolean("photo", true) || n.optString("createdDate").compareTo(dayAgo) > 0) continue;
                bad.add(n.getString("id"));
                badBytes += n.optLong("size");
                smallest = Math.min(smallest, n.optLong("size"));
                String t = n.optString("type");
                types.put(t, types.containsKey(t) ? types.get(t) + 1 : 1);
            }
            long billed = amz.nonPhoto();
            Journal.add("reupload: " + bad.size() + " files not counted as photos, " + Store.human(badBytes)
                    + (bad.isEmpty() ? "" : ", smallest " + Store.human(smallest) + ", types " + types)
                    + "; Amazon bills " + Store.human(billed) + " outside photos");
            if (badBytes > billed + billed / 10 + (100L << 20)) {
                host.done(ctx.getString(R.string.reup_mismatch, Store.human(badBytes), Store.human(billed)), true);
                return;
            }
            Store.Index ix = st.readIndex(k);
            if (!ix.retire.isEmpty()) retire(k, new ArrayList<>(ix.retire)); // old copies of an earlier run
            List<Store.Item> todo = new ArrayList<>();
            long total = 0;
            for (Store.Item it : ix.items) if (!Collections.disjoint(it.nodes(), bad)) { todo.add(it); total += it.size; }
            if (todo.isEmpty()) { host.done(ctx.getString(R.string.reup_none), false); return; }
            begin(total, todo.size(), Stats.DOWN, Stats.DEC, Stats.ENC, Stats.UP);
            long before = 0;
            for (int n = 0; n < todo.size(); n++) {
                if (id <= cancelUpTo) break;
                final Store.Item it = todo.get(n);
                jobDone = before;
                before += it.size;
                st.stats.live.file = n + 1;
                String pre = ctx.getString(R.string.reup_progress, n + 1, todo.size());
                host.show(pre + tick(0), (int) (100 * jobDone / Math.max(1, jobTotal)));
                File cached = st.blobFile(it.id), down = new File(ctx.getCacheDir(), tmp + "reup.png"), data = new File(ctx.getCacheDir(), tmp + "reup.bin");
                try {
                    if (it.parts.isEmpty()) { // one PNG: its data part
                        File f = cached.exists() ? cached : down;
                        if (f == down) st.cloud().download(it.id, down, null);
                        Vault.Opened o = st.decrypt(f, k);
                        try (OutputStream out = new FileOutputStream(data)) { out.write(o.plain, o.dataOff, o.dataLen()); }
                    } else st.assemble(it, k, data, null);
                    final Store.Item fresh = new Store.Item();
                    fresh.name = it.name; fresh.mime = it.mime; fresh.taken = it.taken; fresh.salt = Store.hex(salt);
                    try (InputStream in = new BufferedInputStream(new FileInputStream(data), 1 << 16)) { store(k, salt, fresh, in, data.length(), null, data, pre, id); }
                    final boolean[] found = {false};
                    st.edit(k, new Store.Edit() { public void apply(Store.Index x) {
                        for (Store.Item i : x.items) if (i.id.equals(it.id)) {
                            i.id = fresh.id; i.parts = fresh.parts; i.size = fresh.size; i.salt = fresh.salt;
                            found[0] = true;
                        }
                        x.retire.addAll(found[0] ? it.nodes() : fresh.nodes()); // item deleted meanwhile: the new copy goes too
                    }});
                    if (found[0]) { st.renamed.put(it.id, fresh.id); st.thumbFile(it.id).renameTo(st.thumbFile(fresh.id)); }
                    cached.delete();
                    retire(k, new ArrayList<>(found[0] ? it.nodes() : fresh.nodes()));
                    ok++;
                    if (ok % 25 == 0) st.backupFolders(k); // the list in the cloud refers to item ids, which change
                } catch (Throwable e) {
                    if (Store.isAuth(e)) throw e;
                    Journal.add("reupload of one file failed: " + e);
                    cached.delete();
                    failed++;
                } finally { down.delete(); data.delete(); }
            }
            jobTotal = 0;
            if (ok > 0) st.backupFolders(k);
            host.done(ctx.getString(R.string.reup_done, ok) + (failed > 0 ? plural(R.plurals.done_failed, failed) : ""), failed > 0 || id <= cancelUpTo);
        } catch (Throwable e) {
            jobTotal = 0;
            Journal.add("reupload stopped: " + e);
            host.done(ctx.getString(R.string.v_error, st.explain(e)), true);
            if (Store.isAuth(e)) st.post(new Runnable() { public void run() { st.needLogin = true; st.changed(); } });
        }
    }

    /** Moves replaced files to the cloud's trash and forgets them. Kept for another try if the cloud refuses. */
    void retire(byte[] k, List<String> ids) throws Exception {
        final List<String> done = new ArrayList<>();
        Cloud cloud = st.cloud();
        for (int i = 0; i < ids.size(); i += 50) {
            List<String> batch = ids.subList(i, Math.min(ids.size(), i + 50));
            try { cloud.trash(batch); done.addAll(batch); }
            catch (Cloud.ApiError e) {
                if (e.isAuth()) throw e;
                for (String one : batch) // one at a time: only "not found" counts as already gone
                    try { cloud.trash(Collections.singletonList(one)); done.add(one); }
                    catch (Cloud.ApiError x) {
                        if (x.isAuth()) throw x;
                        if (x.code == 404) done.add(one);
                        else Journal.add("old copy not trashed yet, retried later: " + x.getMessage());
                    }
            }
        }
        if (!done.isEmpty()) st.edit(k, new Store.Edit() { public void apply(Store.Index x) { x.retire.removeAll(done); } });
    }
}
