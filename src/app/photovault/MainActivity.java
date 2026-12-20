package app.photovault;

import static app.photovault.Store.hex;
import static app.photovault.Store.human;
import static app.photovault.Store.isAuth;
import static app.photovault.Store.readFile;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.LocaleManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.text.Editable;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.RelativeSizeSpan;
import android.util.Base64;
import android.util.Size;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.io.*;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import java.text.DateFormat;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

public class MainActivity extends Activity {
    static final String VERIFY = Store.VERIFY, BIO_ALIAS = "photovault_fingerprint", REDIRECT_SCHEME = "io.github.rimaturus.photovault";
    static final int BIO_NEGATIVE_BUTTON = 13; // BiometricPrompt.BIOMETRIC_ERROR_NEGATIVE_BUTTON, which the SDK jar hides
    static final int REQ_PICK = 1, REQ_NOTIF = 2, REQ_MEDIA = 3, REQ_FREE = 4, REQ_DEL_PHONE = 5, REQ_WA = 6, REQ_WA_RESTORE = 7, REQ_TREE = 10, RUN = 1, OK = 2, WARN = 3, BAD = 4, INFO_TEXT = 0xB3FFFFFF, INFO_ERROR = 0xFFFF9A93;
    static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    static final List<String> VAULT_SCREENS = Arrays.asList("gallery", "viewer", "settings", "about", "changepw", "stats", "tour", "activity", "whatsapp");
    /** Screens opened from Settings: coming back from them, Settings is shown where it was scrolled to. */
    static final List<String> FROM_SETTINGS = Arrays.asList("settings", "about", "changepw", "stats", "log", "privacy", "whatsapp");
    static final int TOUR_PAGES = 6;
    /** App languages ("" = the phone's). Also in res/xml/locales_config.xml. */
    static final String[] LANGS = {"", "en", "it", "es", "de", "fr", "pt"};

    Store st;
    SharedPreferences prefs;
    Ui u;
    final ExecutorService io = Executors.newSingleThreadExecutor();     // setup, unlock, self-test
    final ExecutorService viewIo = Executors.newSingleThreadExecutor(); // viewer
    final ExecutorService thumbIo = Executors.newFixedThreadPool(2);
    final Handler ui = new Handler(Looper.getMainLooper());
    final Runnable onChange = new Runnable() { public void run() { refresh(); } };
    final Runnable autoBio = new Runnable() { public void run() { if (started && "unlock".equals(screen) && bioEnabled()) bioUnlock(); } };
    String screen = "";
    int tourPage;
    /** What the folder picker is open for; its index is added to REQ_TREE, so the answer survives a restart of the screen. */
    static final String[] TREE_FOR = {"vault", "copy", "copy_settings"};
    boolean picking, connecting, testing, started, askingMove;
    List<String> afterPhoneDelete; // items to delete from the vault once Android has deleted the phone's copies
    long nextLoginTry, nextAutoBackup; // the automatic backup looks for new files at most every 30 s
    volatile int viewToken;
    WebView web;
    TextView titleView, subtitleView, loginStatus, loginHost, odStatus;
    ImageView loginHostIcon;
    View odFallback;
    LinearLayout banner;
    TextView bannerText, bannerDetail, bannerAction;
    ImageView bannerIcon;
    ProgressBar bannerSpin, bannerBar;
    final Runnable activityTick = new Runnable() { public void run() { if ("activity".equals(screen)) { fillActivity.run(); ui.postDelayed(this, 1000); } } };
    Runnable fillActivity = new Runnable() { public void run() { } }; // set by showActivity: writes the live figures into its views
    BaseAdapter adapter;
    GridView grid;
    int cellSize;
    String openFolder = "";                               // "" = top level
    List<Object> cells = new ArrayList<>();               // what the grid shows: folder names (String), then items
    List<Store.Item> shownItems;                          // the lists `cells` was built from
    List<String> shownFolders;
    final Map<String, Integer> counts = new HashMap<>();  // folder -> number of items
    final Map<String, Store.Item> covers = new HashMap<>(); // folder -> newest item
    final Set<String> selected = new LinkedHashSet<>();   // ids selected with a long press
    final Map<String, int[]> scrollPos = new HashMap<>(); // folder -> grid position, restored when coming back
    final Map<String, String> renames = new HashMap<>();  // folder renamed while open: old -> new name
    String query = "";                                    // search by name; from the top level it looks into every folder
    boolean searching;                                    // the search field is shown
    List<String> hits;                                    // smart search or junk: the items found, best first; null = by name
    EditText searchField;
    int kind, order;                                      // filter: KINDS; sort: ORDERS
    static final int[] KINDS = {R.string.filter_all, R.string.filter_photos, R.string.filter_videos};
    static final int[] ORDERS = {R.string.sort_newest, R.string.sort_oldest, R.string.sort_name, R.string.sort_size};
    List<Store.Item> viewList = new ArrayList<>();        // what the viewer swipes through
    int viewIndex;
    String lastViewedId;
    GestureDetector swipe;
    Zoom zoom; // the viewer's photo: while zoomed in, swipes pan it instead of changing the item
    File playing;
    ScrollView settingsScroll; // Settings as last shown, and how far it was scrolled
    int settingsY;

    // ================================================================ lifecycle

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE); // own top bar: predictable under Android 15+ edge-to-edge
        getWindow().setDecorFitsSystemWindows(false);   // same edge-to-edge layout on Android 13/14; insets handled in setScreen
        st = Store.get(this);
        prefs = st.prefs;
        u = new Ui(this);
        if (!st.allowScreenshots) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE); // no screenshots, blank in "recent apps"
        CookieManager.getInstance(); // initialise on the UI thread before background use
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackInvokedCallback() { public void onBackInvoked() { back(); } });
        st.onChange = onChange; // also while stopped: an auto-lock must clear decrypted content from the screen
        swipe = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (a == null || !"viewer".equals(screen) || (zoom != null && zoom.busy())) return false;
                float dx = b.getX() - a.getX(), dy = b.getY() - a.getY();
                if (Math.abs(dx) < u.dp(60) || Math.abs(dx) < 1.5f * Math.abs(dy) || Math.abs(vx) < u.dp(250)) return false;
                swipeTo(dx < 0 ? 1 : -1);
                return true;
            }
        });
        start();
        if (b == null) handleRedirect(getIntent());
    }

    void start() {
        String again = st.reopen; // the screen was restarted by a language or theme change: show it again
        st.reopen = null;
        if (!prefs.contains("verifier")) showWelcome();
        else if (st.key == null) showUnlock();
        else if ("settings".equals(again)) showSettings();
        else if ("about".equals(again)) showAbout();
        else if ("changepw".equals(again)) showChangePassword();
        else if ("log".equals(again)) showLog();
        else if ("stats".equals(again)) showStats();
        else if ("tour".equals(again)) showTour();
        else if ("activity".equals(again)) showActivity();
        else if ("whatsapp".equals(again)) showWhatsApp();
        else showGallery();
    }

    long lockAfter() { return picking ? Store.PICKER_LOCK_MS : Store.AUTO_LOCK_MS; }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        st.ui.removeCallbacks(st.autoLock);
        // the timer below doesn't run while the phone sleeps: this check is what really enforces the lock
        if (st.key != null && st.backgroundSince > 0 && SystemClock.elapsedRealtime() - st.backgroundSince > lockAfter()) st.lock();
        st.backgroundSince = 0;
        picking = false; // back from the photo picker or the sign-in browser: normal auto-lock delay again
        st.onChange = onChange;
        refresh();
        if ("unlock".equals(screen) && bioEnabled()) { ui.removeCallbacks(autoBio); ui.postDelayed(autoBio, 400); }
        autoBackup();
        WhatsApp.ensureScheduled(this, st);
    }

    /** Automatic backup while the app is open and unlocked: new photos and videos go to the upload service now. */
    void autoBackup() {
        if (st.key == null || !Backup.on(st) || !Backup.allowed(this) || st.busyJobs > 0 || st.backupRunning || st.moving() || st.changing()
                || SystemClock.elapsedRealtime() < nextAutoBackup || !Backup.networkOk(this, st)) return;
        nextAutoBackup = SystemClock.elapsedRealtime() + 30_000;
        final List<Store.Item> items = new ArrayList<>(st.items);
        io.execute(new Runnable() { public void run() {
            if (Backup.pending(MainActivity.this, st, items, new long[1]).isEmpty()) return; // nothing new: no service started for nothing
            post(new Runnable() { public void run() {
                if (st.key == null || st.busyJobs > 0 || st.backupRunning) return;
                startJob(SyncService.BACKUP); // the service lists the new files itself: no limit on how many
            }});
        }});
    }

    /** Queues picked files for the upload service. */
    void startUploads(List<Uri> uris, String into) {
        try { SyncService.start(this, SyncService.UPLOAD, uris, into); }
        catch (Exception e) { toast(s(R.string.upload_start_failed, explain(e))); }
    }

    @Override protected void onStop() {
        super.onStop();
        started = false;
        // armed even if still locked: an unlock that completes in the background is covered too
        st.backgroundSince = SystemClock.elapsedRealtime();
        st.ui.postDelayed(st.autoLock, lockAfter());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handleRedirect(i);
    }

    @Override protected void onDestroy() {
        if (isChangingConfigurations() && st.reopen == null) st.reopen = screen;
        viewToken++; // a viewer download still running stops and deletes what it decrypted
        if (st.onChange == onChange) st.onChange = null;
        ui.removeCallbacksAndMessages(null);
        if (web != null) { web.destroy(); web = null; }
        screen = "";
        deletePlaying();
        io.shutdown();
        viewIo.shutdown();
        thumbIo.shutdown();
        super.onDestroy();
    }

    /** Reacts to shared state: lock, new items, background progress, expired sign-in. */
    void refresh() {
        if (st.key == null) { // locked: forget everything decrypted that the screens hold
            openFolder = "";
            query = "";
            searching = false;
            hits = null;
            selected.clear();
            scrollPos.clear();
            renames.clear();
            counts.clear();
            covers.clear();
            cells = new ArrayList<>();
            viewList = new ArrayList<>();
            lastViewedId = null;
            shownItems = null;
            shownFolders = null;
        }
        if (st.key == null && VAULT_SCREENS.contains(screen)) { closeViewer(); showUnlock(); return; }
        if (st.needLogin && started) { st.needLogin = false; askRelogin(); }
        if (started && st.status != null && !st.jobRunning && st.busyJobs == 0) autoBackup(); // a job ended: the next batch, if any
        if ("gallery".equals(screen)) {
            if (shownItems != st.items || shownFolders != st.folders) {
                String before = openFolder;
                boolean wasSelecting = !selected.isEmpty();
                rebuildCells();
                if (!before.equals(openFolder)) { showGallery(); return; } // the open folder was renamed or deleted
                if (wasSelecting && selected.isEmpty()) { saveScroll(); showGallery(); return; } // selected items are gone
                adapter.notifyDataSetChanged();
                if (selected.isEmpty()) subtitleView.setText(gallerySubtitle());
                else titleView.setText(q(R.plurals.selected, selected.size()));
            }
            banner.setVisibility(st.status == null ? View.GONE : View.VISIBLE);
            if (st.status != null) {
                bannerText.setText(st.status);
                String line = st.jobRunning ? st.liveLine() : "";
                bannerDetail.setText(line);
                bannerDetail.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE);
                bannerBar.setVisibility(st.jobRunning && st.statusPct >= 0 ? View.VISIBLE : View.GONE);
                bannerBar.setProgress(Math.max(0, st.statusPct));
                bannerSpin.setVisibility(st.jobRunning ? View.VISIBLE : View.GONE);
                bannerIcon.setVisibility(st.jobRunning ? View.GONE : View.VISIBLE);
                bannerIcon.setImageDrawable(new Ui.Icon(st.statusBad ? Ui.ALERT : Ui.CHECK, st.statusBad ? u.warn : u.ok));
                bannerAction.setText(st.jobRunning ? R.string.stop : R.string.ok);
            }
        }
    }

    /** The Stop button of the banner and of the Activity screen: after the current file. */
    void askStop() {
        new AlertDialog.Builder(this).setMessage(R.string.stop_job_q)
                .setPositiveButton(R.string.stop, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { SyncService.stop(MainActivity.this); Backup.stop(); } })
                .setNegativeButton(R.string.continue_, null).show();
    }

    void back() {
        switch (screen) {
            case "viewer": closeViewer(); showGallery(); break;
            case "gallery":
                saveScroll();
                if (!selected.isEmpty()) { selected.clear(); showGallery(); }
                else if (searching) { searching = false; query = ""; hits = null; showGallery(); }
                else if (!openFolder.isEmpty()) { openFolder = ""; showGallery(); }
                else finish();
                break;
            case "settings": case "activity": showGallery(); break;
            case "about": case "changepw": case "stats": case "whatsapp": showSettings(); break;
            case "tour": if (tourPage > 0) { tourPage--; showTour(); } else endTour(); break;
            case "privacy": if (st.key != null) showSettings(); else if (prefs.contains("verifier")) start(); else showWelcome(); break;
            case "log":
                if (!prefs.contains("verifier")) showSignIn();
                else if (st.key != null) showSettings();
                else start();
                break;
            case "login":
                if (web != null && web.canGoBack()) { web.goBack(); break; }
                // fall through
            case "odlogin": if (st.changing()) cancelChange(); else if (prefs.contains("verifier")) start(); else showChoose(); break;
            case "choose": if (st.changing()) cancelChange(); else showWelcome(); break;
            case "selftest": if (!testing) { if (st.key != null) showGallery(); else start(); } break;
            case "create": case "restore": showChoose(); break;
            default: finish();
        }
    }

    // ================================================================ screen frame and small helpers

    /**
     * Every screen: top bar + content, padded away from status bar, navigation bar, camera cutout and keyboard.
     * `left`: 0, Ui.BACK or Ui.CLOSE. `actions`: icon buttons on the right.
     */
    void setScreen(String name, String title, String subtitle, int left, View content, View... actions) {
        if (web != null) { // the sign-in screen makes a new one after this
            if (web.getParent() != null) ((ViewGroup) web.getParent()).removeView(web);
            web.destroy();
            web = null;
        }
        viewToken++; // abandons a viewer download that is still running
        deletePlaying();
        if ("settings".equals(screen) && settingsScroll != null) settingsY = FROM_SETTINGS.contains(name) ? settingsScroll.getScrollY() : 0;
        screen = name;
        banner = null;
        boolean dark = "viewer".equals(name);
        int fg = dark ? Color.WHITE : u.text;
        LinearLayout root = u.vbox();
        root.setBackgroundColor(dark ? Color.BLACK : u.bg);
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            public WindowInsets onApplyWindowInsets(View v, WindowInsets in) {
                Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return WindowInsets.CONSUMED;
            }
        });
        LinearLayout bar = u.hbox();
        bar.setMinimumHeight(u.dp(60));
        bar.setPadding(left != 0 ? u.dp(4) : u.dp(20), u.dp(4), u.dp(4), u.dp(4));
        if (left != 0) bar.addView(u.iconButton(left, fg, s(left == Ui.CLOSE ? R.string.cancel : R.string.back), new View.OnClickListener() { public void onClick(View v) { back(); } }));
        LinearLayout texts = u.vbox();
        texts.setPadding(left != 0 ? u.dp(6) : 0, 0, u.dp(8), 0);
        titleView = u.label(texts, title, 21, fg, true);
        titleView.setSingleLine();
        titleView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        subtitleView = u.label(texts, subtitle, 13, dark ? INFO_TEXT : u.muted, false);
        subtitleView.setSingleLine();
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        subtitleView.setVisibility(subtitle == null ? View.GONE : View.VISIBLE);
        bar.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));
        for (View a : actions) bar.addView(a);
        root.addView(bar);
        root.addView(content, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        setContentView(root);
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) c.setSystemBarsAppearance(u.night || dark ? 0 : light, light);
    }

    View menuButton() { return u.iconButton(Ui.MORE, u.text, s(R.string.menu), new View.OnClickListener() { public void onClick(View v) { menu(v); } }); }

    View logButton() { return u.iconButton(Ui.LIST, u.text, s(R.string.log), new View.OnClickListener() { public void onClick(View v) { showLog(); } }); }

    void menu(final View anchor) {
        PopupMenu p = new PopupMenu(this, anchor);
        Menu m = p.getMenu();
        if (openFolder.isEmpty()) m.add(0, 1, 0, R.string.menu_new_folder);
        else { m.add(0, 2, 0, R.string.menu_rename_folder); m.add(0, 3, 0, R.string.menu_delete_folder); }
        m.add(0, 7, 0, R.string.filter);
        m.add(0, 8, 0, R.string.select_all);
        if (openFolder.isEmpty()) m.add(0, 9, 0, R.string.menu_classify);
        if (st.clip.on() && st.clip.ready()) m.add(0, 10, 0, R.string.menu_junk);
        m.add(0, 4, 0, s(R.string.menu_sync, cloudName()));
        m.add(0, 5, 0, R.string.settings);
        if (!Config.DONATE_URL.isEmpty()) m.add(0, 6, 0, R.string.menu_support);
        p.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() { public boolean onMenuItemClick(MenuItem i) {
            switch (i.getItemId()) {
                case 1: newFolder(); break;
                case 2: renameFolder(openFolder); break;
                case 3: deleteFolder(openFolder); break;
                case 4: startSync(); break;
                case 5: showSettings(); break;
                case 6: openUrl(Config.DONATE_URL); break;
                case 7: filterMenu(anchor); break;
                case 8: select(1); break;
                case 9: classify(null); break;
                case 10: findJunk(); break;
            }
            return true;
        }});
        p.show();
    }

    /** Like a file manager's: which kind of item is shown, and in what order. */
    void filterMenu(View anchor) {
        PopupMenu p = new PopupMenu(this, anchor);
        Menu m = p.getMenu();
        for (int i = 0; i < KINDS.length; i++) m.add(1, i, 0, KINDS[i]);
        for (int i = 0; i < ORDERS.length; i++) m.add(2, 10 + i, 0, ORDERS[i]);
        m.setGroupCheckable(1, true, true);
        m.setGroupCheckable(2, true, true);
        m.setGroupDividerEnabled(true);
        m.findItem(kind).setChecked(true);
        m.findItem(10 + order).setChecked(true);
        p.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() { public boolean onMenuItemClick(MenuItem i) {
            if (i.getItemId() < 10) kind = i.getItemId(); else order = i.getItemId() - 10;
            scrollPos.remove(openFolder); // other items, or another order: from the top
            showGallery();
            return true;
        }});
        p.show();
    }

    /** In selection mode: all, none, the opposite; and sorting just the selected items into folders by type. */
    void selectMenu(View anchor) {
        PopupMenu p = new PopupMenu(this, anchor);
        Menu m = p.getMenu();
        m.add(0, 1, 0, R.string.select_all);
        m.add(0, 2, 0, R.string.select_none);
        m.add(0, 3, 0, R.string.select_invert);
        m.add(0, 4, 0, R.string.menu_classify);
        p.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() { public boolean onMenuItemClick(MenuItem i) {
            if (i.getItemId() == 4) classify(new HashSet<>(selected)); else select(i.getItemId());
            return true;
        }});
        p.show();
    }

    /** 1: every item shown (what a search or filter hides stays out), 2: none, 3: the opposite of now. */
    void select(int how) {
        boolean was = !selected.isEmpty();
        for (Store.Item it : cellItems()) {
            if (how == 1) selected.add(it.id);
            else if (how == 2 || !selected.add(it.id)) selected.remove(it.id);
        }
        if (was && !selected.isEmpty()) selectionChanged();
        else if (was || !selected.isEmpty()) { saveScroll(); showGallery(); } // selection mode starts or ends
    }

    /** A text of the app in the current language. */
    String s(int id, Object... args) { return args.length == 0 ? getString(id) : getString(id, args); }

    /** A text that depends on a number (1 item, 2 items); `count` is also the first placeholder. */
    String q(int id, int count, Object... more) {
        Object[] a = new Object[more.length + 1];
        a[0] = count;
        System.arraycopy(more, 0, a, 1, more.length);
        return getResources().getQuantityString(id, count, a);
    }

    String explain(Throwable e) { return st.explain(e); }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    void post(final Runnable r) { ui.post(new Runnable() { public void run() { if (!isDestroyed()) r.run(); } }); }

    static String date(long ms) { return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(ms)); }

    String version() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; }
    }

    void openUrl(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception e) { toast(s(R.string.no_browser, url)); }
    }

    byte[] keyCopy() { return st.key == null ? null : st.key.clone(); }

    String cloudName() { return st.cloud().name(); }

    /** Where the vault is, in words. */
    String vaultPlace() {
        Cloud c = st.base();
        if (c instanceof OneDrive) return s(((OneDrive) c).allFiles() ? R.string.place_od_all : R.string.place_od_app);
        return s(by(R.string.place_amazon, 0, R.string.place_google, R.string.place_local));
    }

    /** The text for the storage in use. */
    int by(int amazon, int oneDrive, int google, int local) {
        switch (st.backend()) {
            case "onedrive": return oneDrive;
            case "google": return google;
            case "local": return local;
            default: return amazon;
        }
    }

    /** " · about 40 s left" to move `bytes` through these steps, from the measured speeds; "" until they are known. */
    String left(long bytes, String... kinds) { return st.left(st.stats.seconds(bytes, kinds)); }

    void askRelogin() {
        if (st.base() instanceof Local) {
            new AlertDialog.Builder(this).setTitle(R.string.local_lost_t).setMessage(R.string.local_lost_d)
                    .setPositiveButton(R.string.local_choose, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { showSignIn(); } })
                    .setNegativeButton(R.string.later, null).show();
            return;
        }
        new AlertDialog.Builder(this).setTitle(s(R.string.relogin_title, cloudName()))
                .setMessage(s(R.string.relogin_msg, cloudName()))
                .setPositiveButton(R.string.sign_in, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { showSignIn(); } })
                .setNegativeButton(R.string.later, null).show();
    }

    // ---------------------------------------------------------------- language

    String currentLanguage() {
        LocaleList l = getSystemService(LocaleManager.class).getApplicationLocales();
        return l.isEmpty() ? "" : l.get(0).getLanguage();
    }

    /** "Italiano", "Deutsch"...: each language in its own words. */
    String languageName(String tag) {
        if (tag.isEmpty()) return s(R.string.lang_system);
        Locale l = Locale.forLanguageTag(tag);
        String n = l.getDisplayLanguage(l);
        return n.substring(0, 1).toUpperCase(l) + n.substring(1);
    }

    /** Android's per-app language (the same setting as in the phone's app settings). The screen restarts in the new language. */
    void chooseLanguage() {
        final String cur = currentLanguage();
        String[] names = new String[LANGS.length];
        int checked = 0;
        for (int i = 0; i < LANGS.length; i++) { names[i] = languageName(LANGS[i]); if (LANGS[i].equals(cur)) checked = i; }
        new AlertDialog.Builder(this).setTitle(R.string.language)
                .setSingleChoiceItems(names, checked, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    d.dismiss();
                    if (LANGS[w].equals(cur)) return;
                    st.reopen = screen;
                    getSystemService(LocaleManager.class).setApplicationLocales(LANGS[w].isEmpty() ? LocaleList.getEmptyLocaleList() : LocaleList.forLanguageTags(LANGS[w]));
                }})
                .setNegativeButton(R.string.cancel, null).show();
    }

    // ================================================================ setup: welcome, choice of storage

    void showWelcome() {
        LinearLayout l = u.page();
        l.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView hero = u.badge(Ui.LOCK, u.onAccent, u.accent, 88);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(u.dp(88), u.dp(88));
        hp.topMargin = u.dp(16);
        l.addView(hero, hp);
        u.title(l, "Cloakroll").setGravity(Gravity.CENTER);
        u.note(l, s(R.string.welcome_tagline)).setGravity(Gravity.CENTER);
        LinearLayout k = u.card(l);
        u.feature(k, Ui.LOCK, s(R.string.f_encrypt_t), s(R.string.f_encrypt_d));
        u.feature(k, Ui.NOISE, s(R.string.f_noise_t), s(R.string.f_noise_d));
        u.feature(k, Ui.SHIELD, s(R.string.f_free_t), s(R.string.f_free_d));
        u.feature(k, Ui.KEY, s(R.string.f_key_t), s(R.string.f_key_d));
        u.button(l, s(R.string.get_started), Ui.PRIMARY, new View.OnClickListener() { public void onClick(View v) { showChoose(); } });
        u.note(l, s(R.string.welcome_steps)).setGravity(Gravity.CENTER);
        u.button(l, s(R.string.privacy_t), Ui.TEXT, new View.OnClickListener() { public void onClick(View v) { showPrivacy(); } });
        setScreen("welcome", "", null, 0, u.scroll(l),
                u.iconButton(Ui.GLOBE, u.text, s(R.string.language), new View.OnClickListener() { public void onClick(View v) { chooseLanguage(); } }));
    }

    void showChoose() {
        final boolean changing = st.changing(); // from Settings: another storage for an existing vault
        LinearLayout l = u.page();
        if (!changing) u.steps(l, 1, 3);
        u.title(l, s(changing ? R.string.change_choose_title : R.string.choose_title));
        u.note(l, s(changing ? R.string.change_choose_note : R.string.choose_note));
        if (!changing) {
            LinearLayout copy = u.card(l);
            copy.setPadding(u.dp(6), u.dp(4), u.dp(6), u.dp(4));
            final Switch sw = u.toggle(prefs.getBoolean("local_copy", false));
            u.row(copy, Ui.PHONE, s(R.string.copy_t), s(R.string.copy_setup_d), sw, new View.OnClickListener() { public void onClick(View v) {
                sw.setChecked(!sw.isChecked());
                prefs.edit().putBoolean("local_copy", sw.isChecked()).apply();
            }});
        }
        option(l, Ui.CLOUD, "Amazon Photos", s(R.string.amazon_tag), s(R.string.amazon_detail), true, "amazon");
        option(l, Ui.CLOUD, "OneDrive", s(R.string.od_tag), s(R.string.od_detail) + (OneDrive.configured() ? "" : "\n\n" + s(R.string.not_in_build, "Microsoft")),
                OneDrive.configured(), "onedrive");
        option(l, Ui.CLOUD, "Google Drive", s(R.string.gd_tag), s(R.string.gd_detail) + (GoogleDrive.configured() ? "" : "\n\n" + s(R.string.not_in_build, "Google")),
                GoogleDrive.configured(), "google");
        option(l, Ui.PHONE, s(R.string.local_title), s(R.string.local_tag), s(R.string.local_detail), true, "local");
        LinearLayout n = u.notice(l, u.field);
        u.heading(n, s(R.string.google_t));
        u.note(n, s(R.string.google_d));
        setScreen("choose", s(R.string.storage_title), changing ? s(R.string.storage_now, st.baseFor(prefs.getString("changing", "")).name()) : s(R.string.step_n, 1), Ui.BACK, u.scroll(l));
    }

    void option(LinearLayout parent, int icon, String name, String tag, String detail, boolean enabled, final String backend) {
        if (st.changing() && backend.equals(prefs.getString("changing", ""))) { enabled = false; detail = s(R.string.change_same); } // a move needs two accounts signed in: not the same service twice
        LinearLayout k = u.card(parent);
        LinearLayout head = u.hbox();
        head.addView(u.badge(icon, u.accent, u.accentSoft, 44), new LinearLayout.LayoutParams(u.dp(44), u.dp(44)));
        LinearLayout t = u.vbox();
        t.setPadding(u.dp(14), 0, 0, 0);
        u.label(t, name, 18, u.text, true);
        u.label(t, tag, 13, u.accent, true);
        head.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1f));
        k.addView(head);
        u.note(k, detail).setPadding(0, u.dp(10), 0, 0);
        k.setAlpha(enabled ? 1f : 0.55f);
        if (!enabled) return;
        k.setBackground(u.ripple(Ui.round(u.surface, u.dp(20)), u.dp(20)));
        k.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            prefs.edit().putString("backend", backend).apply();
            if ("local".equals(backend)) pickFolder("vault");
            else if (prefs.getBoolean("local_copy", false) && !st.changing()) pickFolder("copy");
            else showSignIn();
        }});
    }

    void showSignIn() {
        Cloud c = st.base();
        if (c instanceof OAuthCloud) showOAuthLogin();
        else if (c instanceof Local) pickFolder("vault");
        else if (!prefs.contains("amazon_site")) pickAmazonSite();
        else showLogin();
    }

    /** Amazon accounts belong to one site (amazon.com, amazon.it...): the sign-in page and the file servers follow it. */
    void pickAmazonSite() {
        String[] names = new String[Amazon.SITES.length];
        int cur = 0;
        for (int i = 0; i < names.length; i++) {
            names[i] = "amazon." + Amazon.SITES[i][0] + "  ·  " + Amazon.SITES[i][2];
            if (Amazon.SITES[i][0].equals(Amazon.tld)) cur = i;
        }
        new AlertDialog.Builder(this).setTitle(R.string.amazon_site_t)
                .setSingleChoiceItems(names, cur, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    d.dismiss();
                    Amazon.tld = Amazon.SITES[w][0];
                    prefs.edit().putString("amazon_site", Amazon.tld).apply();
                    showLogin();
                }})
                .setNegativeButton(R.string.cancel, null).show();
    }

    /** Android's folder picker: the app gets access to the chosen folder only. The answer arrives in onActivityResult. */
    void pickFolder(String what) {
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION), REQ_TREE + Arrays.asList(TREE_FOR).indexOf(what));
            picking = true; // longer auto-lock while the picker is in front
        } catch (Exception e) { toast(s(R.string.no_folder_picker)); }
    }

    /** A folder was picked (or not) for the vault, for the copy during setup, or for the copy from Settings. */
    void folderPicked(String what, Uri tree) {
        if (tree != null) try { st.local.setTree(tree); }
        catch (Exception e) { Journal.add("folder not usable: " + e.getClass().getSimpleName()); toast(s(R.string.local_failed, explain(e))); tree = null; }
        if ("vault".equals(what)) {
            if (tree == null) return; // stays where it was: pick again or choose something else
            connect(screen, new Failed() { public void run(Exception e) { toast(s(R.string.local_failed, explain(e))); } });
        } else if ("copy".equals(what)) {
            if (tree == null) { prefs.edit().putBoolean("local_copy", false).apply(); toast(s(R.string.copy_off_no_folder)); }
            showSignIn();
        } else if ("copy_settings".equals(what) && tree != null) {
            prefs.edit().putBoolean("local_copy", true).apply();
            Journal.add("copy on the phone switched on");
            if (st.key != null) showSettings(); else start();
        }
    }

    interface Failed { void run(Exception e); }

    /**
     * Background: finds or makes the vault folder on the signed-in account, then: new vault, existing vault, or back
     * to the vault after a new sign-in. `from` is the screen that asked; nothing happens if it was left meanwhile.
     */
    void connect(final String from, final Failed failed) {
        connecting = true;
        io.execute(new Runnable() { public void run() {
            try {
                final Cloud c = st.cloud();
                final String folder = c.vaultFolder();
                final List<JSONObject> first = c.listFiles(folder, 1).files;
                Journal.add("connected: " + c.name() + " vault folder ready");
                post(new Runnable() { public void run() {
                    if (!from.equals(screen)) { connecting = false; return; }
                    String old = prefs.getString("folder", "");
                    if (!prefs.contains("verifier") || old.isEmpty() || old.equals(folder) || st.changing()) { connecting = false; useFolder(folder, first); return; }
                    // `connecting` stays true while the question is open: the sign-in page doesn't connect again meanwhile
                    new AlertDialog.Builder(MainActivity.this).setTitle(R.string.other_account_t)
                            .setMessage(st.base() instanceof Local ? s(R.string.other_folder_d) : s(R.string.other_account_d, c.name()))
                            .setPositiveButton(R.string.sign_out, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { connecting = false; signOut(); } })
                            .setNegativeButton(R.string.use_this_account, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { connecting = false; useFolder(folder, first); } })
                            .setCancelable(false).show();
                }});
            } catch (final Exception e) {
                Journal.add("connect failed: " + e);
                post(new Runnable() { public void run() {
                    connecting = false;
                    if (from.equals(screen)) failed.run(e);
                }});
            }
        }});
    }

    void useFolder(String folder, List<JSONObject> first) {
        prefs.edit().putString("folder", folder).apply();
        if (st.changing() && prefs.contains("verifier")) askMove();
        else if (prefs.contains("verifier")) { if (!(st.base() instanceof Local)) toast(s(R.string.signed_in_to, cloudName())); start(); }
        else if (first.isEmpty()) showCreatePassword();
        else showRestorePassword(first.get(0).optString("id"));
    }

    // ---------------------------------------------------------------- another storage for an existing vault

    /** Settings: the vault goes to another service or folder. The current one is remembered until the user decides what happens to the files. */
    void changeStorage() {
        long bytes = 0;
        for (Store.Item it : st.items) bytes += it.size;
        new AlertDialog.Builder(this).setTitle(R.string.change_storage_t)
                .setMessage(s(R.string.change_storage_d, st.items.size(), human(bytes), cloudName()))
                .setPositiveButton(R.string.continue_, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    prefs.edit().putString("changing", st.backend()).putString("changing_folder", st.folder()).apply();
                    showChoose();
                }})
                .setNegativeButton(R.string.cancel, null).show();
    }

    /** Back to the storage the vault was on, nothing changed. */
    void cancelChange() {
        prefs.edit().putString("backend", prefs.getString("changing", "")).putString("folder", prefs.getString("changing_folder", ""))
                .remove("changing").remove("changing_folder").apply();
        if (st.key != null) showSettings(); else start();
    }

    /**
     * Signed in to the new storage: move the items there (the encrypted files are copied in the background), or start
     * empty there (they stay where they are). Asked again after an unlock if the vault locked meanwhile.
     */
    void askMove() {
        if (st.key == null) { showUnlock(); return; }
        if (askingMove) return; // the question is on screen already
        askingMove = true;
        long bytes = 0;
        for (Store.Item it : st.items) bytes += it.size;
        final String oldName = st.baseFor(prefs.getString("changing", "")).name(), newName = cloudName();
        String eta = st.eta(st.stats.seconds(bytes, Stats.DOWN, Stats.DEC, Stats.ENC, Stats.UP));
        new AlertDialog.Builder(this).setTitle(s(R.string.move_q, newName))
                .setMessage(s(R.string.move_d, st.items.size(), human(bytes), oldName, newName) + (eta.isEmpty() ? "" : "\n\n" + s(R.string.move_eta, eta)))
                .setPositiveButton(R.string.move_btn, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    askingMove = false;
                    SharedPreferences.Editor e = prefs.edit().putString("move_from", prefs.getString("changing", "")).putString("move_from_folder", prefs.getString("changing_folder", ""))
                            .putInt("move_left", st.items.size()).remove("changing").remove("changing_folder");
                    if (st.baseFor(prefs.getString("changing", "")) instanceof Local) e.putBoolean("local_copy", false); // the phone folder was the vault, not a copy folder: no copies go there
                    e.apply();
                    Journal.add("vault moved to " + newName + " from " + oldName + ": the files follow in the background");
                    startJob(SyncService.MOVE);
                    showGallery();
                }})
                .setNeutralButton(R.string.move_empty, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { askingMove = false; startEmpty(); } })
                .setNegativeButton(R.string.cancel, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { askingMove = false; cancelChange(); } })
                .setCancelable(false).show();
    }

    /** The vault on the new storage starts with nothing: the list on the phone is emptied (the files stay on the previous storage). */
    void startEmpty() {
        final byte[] k = keyCopy();
        if (k == null) { showUnlock(); return; }
        io.execute(new Runnable() { public void run() {
            try {
                st.edit(k, new Store.Edit() { public void apply(Store.Index ix) { ix.items.clear(); ix.folders.clear(); ix.retire.clear(); } });
                prefs.edit().remove("changing").remove("changing_folder").remove("unopenable").remove("suspect").apply();
                Journal.add("vault now on " + cloudName() + ", started empty");
                post(new Runnable() { public void run() { showGallery(); } });
            } catch (final Exception e) {
                post(new Runnable() { public void run() { toast(explain(e)); } });
            } finally { Arrays.fill(k, (byte) 0); }
        }});
    }

    void signOut() {
        final Cloud c = st.base();
        c.signOut();
        if (!(c instanceof Local)) toast(s(R.string.signed_out, c.name()));
        if (c instanceof Amazon) prefs.edit().remove("amazon_site").apply(); // the site is asked again: it may be another account
        if (c instanceof Amazon) // cookies are removed in the background: open the sign-in page after that
            CookieManager.getInstance().removeAllCookies(new ValueCallback<Boolean>() { public void onReceiveValue(Boolean b) { if (!isDestroyed()) showSignIn(); } });
        else showSignIn();
    }

    // ================================================================ setup 1a: Amazon sign-in in a WebView

    void showLogin() {
        LinearLayout l = u.vbox();
        LinearLayout head = u.vbox();
        head.setPadding(u.dp(16), 0, u.dp(16), u.dp(8));
        if (!prefs.contains("verifier")) u.steps(head, 1, 3);
        u.note(head, s(R.string.amazon_login_note));
        LinearLayout hostRow = u.hbox();
        hostRow.setBackground(Ui.round(u.field, u.dp(12)));
        hostRow.setPadding(u.dp(10), u.dp(6), u.dp(12), u.dp(6));
        loginHostIcon = new ImageView(this);
        hostRow.addView(loginHostIcon, new LinearLayout.LayoutParams(u.dp(18), u.dp(18)));
        loginHost = u.label(hostRow, "", 13, u.muted, false);
        loginHost.setTypeface(Typeface.MONOSPACE);
        loginHost.setPadding(u.dp(8), 0, 0, 0);
        loginHost.setSingleLine();
        head.addView(hostRow, u.wide(u.dp(6)));
        loginStatus = u.label(head, s(R.string.waiting_sign_in), 14, u.text, true);
        loginStatus.setPadding(u.dp(4), u.dp(8), 0, 0);
        l.addView(head);
        setScreen("login", s(R.string.amazon_login_title), prefs.contains("verifier") ? s(R.string.refresh_session) : s(R.string.step_n, 1),
                Ui.BACK, l, logButton());

        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setUserAgentString(Amazon.UA); // desktop site: the one the API calls belong to
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri x = r.getUrl();
                if (!r.isForMainFrame() || ("https".equals(x.getScheme()) && Amazon.isAmazonHost(x.getHost()))) return false;
                Journal.add("login page: blocked navigation to " + x.getScheme() + "://" + x.getHost());
                if (r.isForMainFrame() && ("https".equals(x.getScheme()) || "http".equals(x.getScheme()))) openUrl(x.toString());
                return true;
            }
            @Override public void onPageStarted(WebView v, String url, Bitmap icon) { showHost(url); }
            @Override public void onPageFinished(WebView v, String url) { showHost(url); checkLogin(); }
        });
        l.addView(web, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        web.loadUrl(Amazon.web() + "/photos");
        connecting = false;
        nextLoginTry = 0;
        ui.removeCallbacks(pollLogin);
        ui.postDelayed(pollLogin, 2000);
    }

    void showHost(String url) {
        if (loginHost == null || url == null || !"login".equals(screen)) return;
        Uri x = Uri.parse(url);
        boolean safe = "https".equals(x.getScheme()) && Amazon.isAmazonHost(x.getHost());
        loginHost.setText(s(safe ? R.string.host_amazon : R.string.host_not_amazon, x.getScheme() + "://" + x.getHost()));
        loginHost.setTextColor(safe ? u.ok : u.bad);
        loginHostIcon.setImageDrawable(new Ui.Icon(safe ? Ui.LOCK : Ui.ALERT, safe ? u.ok : u.bad));
    }

    final Runnable pollLogin = new Runnable() {
        public void run() { if ("login".equals(screen)) { checkLogin(); ui.postDelayed(this, 2000); } }
    };

    void checkLogin() {
        if (connecting || !"login".equals(screen) || SystemClock.elapsedRealtime() < nextLoginTry || !st.cloud().hasSession()) return;
        CookieManager.getInstance().flush();
        loginStatus.setText(R.string.amazon_checking);
        connect("login", new Failed() { public void run(Exception e) {
            nextLoginTry = SystemClock.elapsedRealtime() + 15_000;
            loginStatus.setText(s(R.string.amazon_not_yet, explain(e)));
        }});
    }

    // ================================================================ setup 1b: OneDrive sign-in in the browser

    /** Sign-in for OneDrive or Google Drive: in the phone's browser, which comes back to the app (handleRedirect). */
    void showOAuthLogin() {
        final boolean setup = !prefs.contains("verifier");
        final Cloud c = st.base();
        LinearLayout l = u.page();
        if (setup) u.steps(l, 1, 3);
        LinearLayout k;
        if (c instanceof GoogleDrive) {
            u.title(l, s(R.string.gd_title));
            k = u.card(l);
            u.feature(k, Ui.KEY, s(R.string.gd_pw_t), s(R.string.gd_pw_d));
        } else {
            u.title(l, s(R.string.od_title));
            k = u.card(l);
            u.feature(k, Ui.KEY, s(R.string.od_pw_t), s(((OneDrive) c).allFiles() ? R.string.od_pw_d_all : R.string.od_pw_d_app));
        }
        u.feature(k, Ui.LOCK, s(R.string.od_token_t), s(R.string.od_token_d));
        u.button(l, s(c instanceof GoogleDrive ? R.string.gd_sign_in : R.string.od_sign_in), Ui.PRIMARY, new View.OnClickListener() { public void onClick(View v) {
            openAuth(c instanceof OneDrive && ((OneDrive) c).allFiles());
        }});
        odStatus = u.note(l, "");
        odStatus.setVisibility(View.GONE);
        odFallback = null;
        if (c instanceof GoogleDrive) {
            setScreen("odlogin", c.name(), setup ? s(R.string.step_n, 1) : s(R.string.sign_in_again), Ui.BACK, u.scroll(l), logButton());
            return;
        }
        LinearLayout fb = u.notice(l, u.warnSoft);
        u.heading(fb, s(R.string.od_refused_t));
        u.body(fb, s(R.string.od_refused_d));
        u.button(fb, s(R.string.od_full), Ui.TONAL, new View.OnClickListener() { public void onClick(View v) { openAuth(true); } });
        fb.setVisibility(View.GONE);
        odFallback = fb;
        setScreen("odlogin", "OneDrive", setup ? s(R.string.step_n, 1) : s(R.string.sign_in_again), Ui.BACK, u.scroll(l), logButton());
    }

    void odMessage(String text, int color) {
        if (odStatus == null || !"odlogin".equals(screen)) return;
        odStatus.setText(text);
        odStatus.setTextColor(color);
        odStatus.setVisibility(View.VISIBLE);
    }

    void openAuth(boolean allFiles) {
        try {
            Cloud c = st.base();
            String url = c instanceof GoogleDrive ? ((GoogleDrive) c).authUrl() : ((OneDrive) c).authUrl(allFiles);
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            picking = true; // longer auto-lock while the browser is in front
            odMessage(s(R.string.od_waiting), u.muted);
        } catch (Exception e) { toast(s(R.string.no_browser_open, explain(e))); }
    }

    /** The way around Microsoft refusing app folders for some app registrations. Only offered during setup. */
    void offerAllFiles(OneDrive od) {
        if (!prefs.contains("verifier") && !od.allFiles() && odFallback != null && "odlogin".equals(screen)) odFallback.setVisibility(View.VISIBLE);
    }

    /**
     * The browser comes back with the sign-in answer: Microsoft to io.github.rimaturus.photovault://auth?code=..., Google to
     * io.github.rimaturus.photovault:/oauth2redirect?code=... Only the answer to the sign-in started here is used.
     */
    void handleRedirect(Intent i) {
        final Uri x = i == null ? null : i.getData();
        if (x == null || !REDIRECT_SCHEME.equals(x.getScheme())) return;
        setIntent(new Intent()); // handled once
        Cloud b = st.base();
        boolean microsoft = "auth".equals(x.getHost()) && b instanceof OneDrive;
        boolean google = TextUtils.isEmpty(x.getHost()) && "/oauth2redirect".equals(x.getPath()) && b instanceof GoogleDrive;
        if (!(microsoft || google) || !((OAuthCloud) b).expects(x)) return; // not the answer to a sign-in started here: ignored
        final OAuthCloud oc = (OAuthCloud) b;
        final String error = x.getQueryParameter("error");
        if (!"odlogin".equals(screen)) showOAuthLogin();
        if (connecting) return;
        connecting = true;
        odMessage(s(R.string.od_finishing), u.muted);
        io.execute(new Runnable() { public void run() {
            try {
                oc.redeem(x);
                post(new Runnable() { public void run() {
                    odMessage(s(R.string.od_opening, oc.name()), u.muted);
                    connect("odlogin", new Failed() { public void run(Exception e) {
                        odMessage(s(R.string.od_folder_failed, oc.name(), explain(e)), u.bad);
                        int code = e instanceof Cloud.ApiError ? ((Cloud.ApiError) e).code : 0;
                        if (oc instanceof OneDrive && (code == 400 || code == 403 || code == 404)) offerAllFiles((OneDrive) oc); // app folder refused
                    }});
                }});
            } catch (final Exception e) {
                Journal.add(oc.name() + " sign-in failed: " + e);
                post(new Runnable() { public void run() {
                    connecting = false;
                    odMessage(s(R.string.od_not_completed, explain(e)), u.bad);
                    if (oc instanceof OneDrive && ("invalid_scope".equals(error) || "unauthorized_client".equals(error))) offerAllFiles((OneDrive) oc);
                }});
            }
        }});
    }

    // ================================================================ setup 2: vault password

    void showCreatePassword() {
        LinearLayout l = u.page();
        u.steps(l, 2, 3);
        u.title(l, s(R.string.create_title));
        u.note(l, s(R.string.create_note));
        LinearLayout k = u.card(l);
        final EditText p1 = u.password(k, s(R.string.hint_password), null);
        u.strength(p1, k);
        final EditText p2 = u.password(k, s(R.string.hint_repeat), null);
        final CheckBox ok = u.check(k, s(R.string.create_confirm));
        final TextView err = u.note(l, "");
        u.button(l, s(R.string.create_btn), Ui.PRIMARY, new View.OnClickListener() { public void onClick(final View btn) {
            final String a = p1.getText().toString(), b = p2.getText().toString();
            err.setTextColor(u.bad);
            if (a.length() < 10) { err.setText(R.string.err_short); return; }
            if (!a.equals(b)) { err.setText(R.string.err_mismatch); return; }
            if (!ok.isChecked()) { err.setText(R.string.err_confirm); return; }
            btn.setEnabled(false);
            err.setTextColor(u.muted);
            err.setText(R.string.deriving_slow);
            io.execute(new Runnable() { public void run() {
                try {
                    final byte[] salt = Vault.random(16), k = Vault.deriveKey(a, salt);
                    prefs.edit().putString("salt", hex(salt))
                            .putString("verifier", Base64.encodeToString(Vault.seal(k, VERIFY.getBytes("UTF-8")), Base64.NO_WRAP))
                            .remove("unopenable").remove("suspect").apply();
                    st.writeIndex(k, new Store.Index());
                    Journal.add("new vault created");
                    post(new Runnable() { public void run() { st.key = k; st.items = new ArrayList<>(); st.folders = new ArrayList<>(); showSelfTest(); } });
                } catch (final Exception e) {
                    post(new Runnable() { public void run() { btn.setEnabled(true); err.setTextColor(u.bad); err.setText(explain(e)); } });
                }
            }});
        }});
        setScreen("create", s(R.string.new_vault), s(R.string.step_n, 2), Ui.BACK, u.scroll(l), logButton());
    }

    void showRestorePassword(final String sampleId) {
        LinearLayout l = u.page();
        u.steps(l, 2, 3);
        u.title(l, s(R.string.restore_title));
        u.note(l, st.base() instanceof Local ? s(R.string.restore_note_local) : s(R.string.restore_note, cloudName()));
        final TextView[] go = new TextView[1];
        final EditText p = u.password(l, s(R.string.hint_password), new Runnable() { public void run() { if (go[0].isEnabled()) go[0].performClick(); } });
        final TextView err = u.note(l, "");
        go[0] = u.button(l, s(R.string.restore_btn), Ui.PRIMARY, new View.OnClickListener() { public void onClick(final View btn) {
            final String pw = p.getText().toString();
            btn.setEnabled(false);
            err.setTextColor(u.muted);
            err.setText(R.string.restore_working);
            io.execute(new Runnable() { public void run() {
                File f = new File(getCacheDir(), "sample.png");
                try {
                    Cloud c = st.cloud();
                    // the folders file always uses the newest key (also during a password change); then one photo
                    List<String> candidates = new ArrayList<>();
                    JSONObject newest = null;
                    for (JSONObject b : c.listFiles(st.indexFolder(), 1000).files)
                        if (newest == null || b.optString("createdDate").compareTo(newest.optString("createdDate")) > 0) newest = b;
                    if (newest != null) candidates.add(newest.getString("id"));
                    candidates.add(sampleId);
                    byte[] key = null, salt = null;
                    Throwable wrong = null;
                    for (String x : candidates) {
                        c.download(x, f, null);
                        byte[] sl;
                        try (InputStream in = new FileInputStream(f)) { sl = Vault.readSalt(in); }
                        byte[] kk = Vault.deriveKey(pw, sl);
                        try (InputStream in = new FileInputStream(f)) { Vault.decryptPng(in, kk); key = kk; salt = sl; break; }
                        catch (AEADBadTagException e) { wrong = e; Arrays.fill(kk, (byte) 0); }
                    }
                    if (key == null) throw wrong;
                    final byte[] k = key;
                    prefs.edit().putString("salt", hex(salt))
                            .putString("verifier", Base64.encodeToString(Vault.seal(k, VERIFY.getBytes("UTF-8")), Base64.NO_WRAP))
                            .remove("unopenable").remove("suspect").apply();
                    st.writeIndex(k, new Store.Index());
                    prefs.edit().putBoolean("restore_pending", true).putBoolean("folders_dirty", false).commit();
                    Journal.add("existing vault unlocked");
                    post(new Runnable() { public void run() { st.key = k; st.items = new ArrayList<>(); st.folders = new ArrayList<>(); showSelfTest(); } });
                } catch (final Throwable e) {
                    post(new Runnable() { public void run() {
                        btn.setEnabled(true);
                        err.setTextColor(u.bad);
                        err.setText(e instanceof AEADBadTagException ? s(R.string.wrong_password) : explain(e));
                    }});
                } finally { f.delete(); }
            }});
        }});
        setScreen("restore", s(R.string.existing_vault), s(R.string.step_n, 2), Ui.BACK, u.scroll(l), logButton());
    }

    // ================================================================ setup 3: self-test on the real account

    final class StepRow { ImageView icon; ProgressBar spin; TextView detail; }

    void showSelfTest() {
        final Cloud c = st.base(); // the storage itself: the phone copy must not stand in for it
        LinearLayout l = u.page();
        boolean setup = !prefs.contains("done_selftest");
        if (setup) u.steps(l, 3, 3);
        u.title(l, s(R.string.selftest_title));
        u.note(l, s(R.string.selftest_note, c.name()));
        LinearLayout pics = u.hbox();
        ImageView mine = new ImageView(this), theirs = new ImageView(this);
        String[] caps = {s(R.string.cap_mine), s(R.string.cap_theirs, c.name())};
        ImageView[] ivs = {mine, theirs};
        for (int i = 0; i < 2; i++) {
            LinearLayout k = u.vbox();
            k.setBackground(Ui.round(u.surface, u.dp(16)));
            k.setPadding(u.dp(8), u.dp(8), u.dp(8), u.dp(8));
            ivs[i].setScaleType(ImageView.ScaleType.CENTER_CROP);
            ivs[i].setBackground(Ui.round(u.field, u.dp(10)));
            ivs[i].setClipToOutline(true);
            k.addView(ivs[i], new LinearLayout.LayoutParams(MATCH, u.dp(110)));
            u.label(k, caps[i], 13, u.muted, true).setPadding(u.dp(4), u.dp(6), 0, 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1f);
            if (i == 1) lp.leftMargin = u.dp(10);
            pics.addView(k, lp);
        }
        l.addView(pics, u.wide(u.dp(12)));
        String[] labels = {
                s(R.string.st1), s(R.string.st2, c.name()), s(R.string.st3), s(R.string.st4), s(R.string.st5), s(R.string.st6),
                s(c instanceof Amazon ? R.string.st7_amazon : R.string.st7_other), s(R.string.st8)};
        LinearLayout k = u.card(l);
        StepRow[] rows = new StepRow[labels.length];
        for (int i = 0; i < labels.length; i++) {
            StepRow r = rows[i] = new StepRow();
            LinearLayout row = u.hbox();
            row.setGravity(Gravity.TOP);
            row.setPadding(0, u.dp(7), 0, u.dp(7));
            FrameLayout mark = new FrameLayout(this);
            r.icon = new ImageView(this);
            r.icon.setImageDrawable(new Ui.Icon(Ui.CIRCLE, (u.muted & 0x00FFFFFF) | 0x66000000));
            mark.addView(r.icon, new FrameLayout.LayoutParams(MATCH, MATCH));
            r.spin = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
            r.spin.setIndeterminateTintList(ColorStateList.valueOf(u.accent));
            r.spin.setVisibility(View.GONE);
            mark.addView(r.spin, new FrameLayout.LayoutParams(u.dp(20), u.dp(20), Gravity.CENTER));
            row.addView(mark, new LinearLayout.LayoutParams(u.dp(24), u.dp(24)));
            LinearLayout texts = u.vbox();
            texts.setPadding(u.dp(12), u.dp(1), 0, 0);
            u.label(texts, labels[i], 15, u.text, false);
            r.detail = u.label(texts, "", 13, u.muted, false);
            r.detail.setVisibility(View.GONE);
            row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));
            k.addView(row);
        }
        LinearLayout actions = u.vbox();
        l.addView(actions);
        setScreen("selftest", s(R.string.selftest_title), setup ? s(R.string.step_n, 3) : c.name(), 0, u.scroll(l));
        runSelfTest(c, rows, mine, theirs, actions);
    }

    /** Any thread. */
    void mark(final StepRow r, final int state, final String detail) {
        post(new Runnable() { public void run() {
            r.spin.setVisibility(state == RUN ? View.VISIBLE : View.GONE);
            r.icon.setVisibility(state == RUN ? View.GONE : View.VISIBLE);
            int color = state == OK ? u.ok : state == WARN ? u.warn : u.bad;
            r.icon.setImageDrawable(new Ui.Icon(state == OK ? Ui.CHECK : state == WARN ? Ui.ALERT : Ui.CLOSE, color));
            if (detail != null) {
                r.detail.setText(detail);
                r.detail.setTextColor(state == OK || state == RUN ? u.muted : color);
                r.detail.setVisibility(View.VISIBLE);
            }
        }});
    }

    /** Marks step `i` and starts the next one. */
    void passed(StepRow[] rows, int i, int state, String detail) {
        mark(rows[i], state, detail);
        if (i + 1 < rows.length) mark(rows[i + 1], RUN, null);
    }

    void runSelfTest(final Cloud c, final StepRow[] rows, final ImageView mine, final ImageView theirs, final LinearLayout actions) {
        final byte[] k = keyCopy(), salt = st.salt();
        if (k == null) { showUnlock(); return; }
        testing = true;
        mark(rows[0], RUN, null);
        io.execute(new Runnable() { public void run() {
            int i = 0;
            String nodeId = null;
            boolean ok = true;
            File up = new File(getCacheDir(), "selftest-up.png"), down = new File(getCacheDir(), "selftest-down.png");
            try {
                long t = SystemClock.elapsedRealtime();
                final Bitmap img = testImage();
                ByteArrayOutputStream jpg = new ByteArrayOutputStream();
                img.compress(Bitmap.CompressFormat.JPEG, 90, jpg);
                byte[] orig = jpg.toByteArray();
                String meta = new JSONObject().put("name", "selftest.jpg").put("taken", System.currentTimeMillis()).put("mime", "image/jpeg").toString();
                byte[] plain = Vault.plainBuffer(meta, orig.length);
                System.arraycopy(orig, 0, plain, plain.length - orig.length, orig.length);
                try (OutputStream o = new BufferedOutputStream(new FileOutputStream(up))) { Vault.encryptToPng(k, salt, plain, o); }
                post(new Runnable() { public void run() { mine.setImageBitmap(img); } });
                passed(rows, i++, OK, s(R.string.d_encrypted, human(orig.length), human(up.length()), SystemClock.elapsedRealtime() - t));

                t = SystemClock.elapsedRealtime();
                JSONObject node = c.upload(up, hex(Vault.random(8)) + ".png", st.folder(), null);
                nodeId = node.getString("id");
                passed(rows, i++, OK, s(R.string.d_ms, SystemClock.elapsedRealtime() - t));

                String type = node.optString("type");
                if (type.startsWith("image/")) passed(rows, i++, OK, s(R.string.d_type, type));
                else passed(rows, i++, WARN, s(R.string.d_type_warn, c.name(), type));

                t = SystemClock.elapsedRealtime();
                c.download(nodeId, down, null);
                passed(rows, i++, OK, s(R.string.d_download, human(down.length()), SystemClock.elapsedRealtime() - t));

                byte[] a = readFile(up), b = readFile(down);
                String h1 = Vault.sha256(a, 0, a.length), h2 = Vault.sha256(b, 0, b.length);
                if (!h1.equals(h2)) throw new IOException(s(R.string.d_differs, c.name()));
                passed(rows, i++, OK, h1.substring(0, 16) + "...");

                Vault.Opened o;
                try (InputStream in = new FileInputStream(down)) { o = Vault.decryptPng(in, k); }
                if (!Vault.sha256(o.plain, o.dataOff, o.dataLen()).equals(Vault.sha256(orig, 0, orig.length))) throw new IOException(s(R.string.d_decrypt_bad));
                final Bitmap noise = BitmapFactory.decodeFile(down.getPath());
                post(new Runnable() { public void run() { theirs.setImageBitmap(noise); } });
                passed(rows, i++, OK, s(R.string.d_decrypt_ok));

                try {
                    String[] r = c.storage();
                    passed(rows, i++, "ok".equals(r[0]) ? OK : WARN, r[1]);
                } catch (Exception e) { passed(rows, i++, WARN, s(R.string.d_storage_fail, explain(e))); }

                c.trash(Collections.singletonList(nodeId));
                nodeId = null;
                passed(rows, i++, OK, s(R.string.d_trash, c.trashName()));
                prefs.edit().putBoolean("done_selftest", true).apply();
            } catch (final Throwable e) {
                ok = false;
                Journal.add("self-test failed: " + e);
                if (i < rows.length) mark(rows[i], BAD, explain(e));
                if (nodeId != null) try { c.trash(Collections.singletonList(nodeId)); } catch (Exception ignored) { }
            } finally {
                up.delete();
                down.delete();
                Arrays.fill(k, (byte) 0);
            }
            final boolean fok = ok;
            post(new Runnable() { public void run() {
                testing = false;
                if (!"selftest".equals(screen)) return;
                if (fok) {
                    LinearLayout n = u.notice(actions, u.okSoft);
                    u.label(n, s(R.string.selftest_ok, c.name()), 15, u.ok, true);
                    if (bioAvailable() && !bioEnabled())
                        u.button(actions, s(R.string.bio_on_recommended), Ui.TONAL, new View.OnClickListener() { public void onClick(View v) { enableBio(); } });
                    u.button(actions, s(R.string.open_vault), Ui.PRIMARY, new View.OnClickListener() { public void onClick(View v) { openMyVault(); } });
                } else {
                    LinearLayout n = u.notice(actions, u.badSoft);
                    u.label(n, s(R.string.selftest_bad), 15, u.bad, true);
                    u.button(actions, s(R.string.retry), Ui.PRIMARY, new View.OnClickListener() { public void onClick(View v) { showSelfTest(); } });
                    u.button(actions, s(R.string.sign_in_to_again, c.name()), Ui.TONAL, new View.OnClickListener() { public void onClick(View v) { showSignIn(); } });
                    u.button(actions, s(R.string.show_log_report), Ui.TEXT, new View.OnClickListener() { public void onClick(View v) { showLog(); } });
                }
            }});
        }});
    }

    /** After setup: a vault restored on a new phone starts rebuilding its list from the cloud right away. */
    void openMyVault() {
        if (prefs.getBoolean("restore_pending", false) && st.items.isEmpty()) startSync();
        prefs.edit().putLong("seen_version", versionCode()).apply(); // a fresh install: what's new is what the tour shows
        if (prefs.getBoolean("tour_done", false)) showGallery();
        else { tourPage = 0; showTour(); }
    }

    long versionCode() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode(); } catch (Exception e) { return 0; }
    }

    // ================================================================ tour (first open) and what's new (after an update)

    /** Six pages on how the app works: at the first open of the vault, and from Settings > About. */
    void showTour() {
        final int[] icons = {Ui.PLUS, Ui.IMAGE, Ui.FOLDER, Ui.LOCK, Ui.CLOUD, Ui.KEY};
        final int[] titles = {R.string.tour1_t, R.string.tour2_t, R.string.tour3_t, R.string.tour4_t, R.string.tour5_t, R.string.tour6_t};
        final int[] texts = {R.string.tour1_d, R.string.tour2_d, R.string.tour3_d, R.string.tour4_d, R.string.tour5_d, R.string.tour6_d};
        final boolean last = tourPage == TOUR_PAGES - 1;
        LinearLayout l = u.page();
        l.setGravity(Gravity.CENTER_HORIZONTAL);
        u.steps(l, tourPage + 1, TOUR_PAGES);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(u.dp(88), u.dp(88));
        hp.topMargin = u.dp(28);
        l.addView(u.badge(icons[tourPage], u.accent, u.accentSoft, 88), hp);
        u.title(l, s(titles[tourPage])).setGravity(Gravity.CENTER);
        u.body(l, s(texts[tourPage])).setGravity(Gravity.CENTER);
        u.button(l, s(last ? R.string.open_vault : R.string.tour_next), Ui.PRIMARY, new View.OnClickListener() { public void onClick(View v) {
            if (last) endTour(); else { tourPage++; showTour(); }
        }});
        if (!last) u.button(l, s(R.string.tour_skip), Ui.TEXT, new View.OnClickListener() { public void onClick(View v) { endTour(); } });
        setScreen("tour", s(R.string.tour_title), s(R.string.v_pos, tourPage + 1, TOUR_PAGES), tourPage > 0 ? Ui.BACK : 0, u.scroll(l));
    }

    void endTour() {
        prefs.edit().putBoolean("tour_done", true).apply();
        showGallery();
    }

    /** Once ever, when the vault reaches 100 items: the app lives on donations, and the source and photovault.py are on GitHub (GitHub build only). */
    void askDonation() {
        if (Config.DONATE_URL.isEmpty() || st.items.size() < 100 || prefs.getBoolean("donation_asked", false)) return;
        prefs.edit().putBoolean("donation_asked", true).apply();
        new AlertDialog.Builder(this).setTitle(R.string.donate_ask_t).setMessage(R.string.donate_ask_d)
                .setPositiveButton(R.string.donate_ask_yes, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { openUrl(Config.DONATE_URL); }})
                .setNeutralButton(Config.SOURCE_URL.isEmpty() ? null : s(R.string.donate_ask_src), new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { openUrl(Config.SOURCE_URL); }})
                .setNegativeButton(R.string.donate_ask_no, null).show();
    }

    /** After an update, once: what changed in this version. "Don't show after updates" keeps it quiet from then on. */
    void whatsNew() {
        long now = versionCode(), seen = prefs.getLong("seen_version", 0);
        if (now == 0 || seen == now) return;
        prefs.edit().putLong("seen_version", now).apply();
        if (prefs.getBoolean("no_whats_new", false) || s(R.string.whats_new).isEmpty()) return;
        LinearLayout box = u.vbox();
        box.setPadding(u.dp(24), u.dp(8), u.dp(24), 0);
        u.body(box, s(R.string.whats_new));
        final CheckBox quiet = u.check(box, s(R.string.whats_new_off));
        new AlertDialog.Builder(this).setTitle(s(R.string.whats_new_t, version())).setView(u.scroll(box))
                .setPositiveButton(R.string.ok, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    if (quiet.isChecked()) prefs.edit().putBoolean("no_whats_new", true).apply();
                }}).show();
    }

    Bitmap testImage() {
        Bitmap b = Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, 640, 400, 0xFF0B7A6C, 0xFF3DD9C1, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, 640, 400, p);
        p.setShader(null);
        p.setColor(0x55FFFFFF);
        c.drawCircle(520, 90, 60, p);
        c.drawCircle(560, 330, 110, p);
        p.setColor(Color.WHITE);
        p.setTextSize(44);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        c.drawText("Cloakroll self-test", 40, 190, p);
        p.setTextSize(28);
        p.setTypeface(Typeface.DEFAULT);
        c.drawText(date(System.currentTimeMillis()), 40, 240, p);
        return b;
    }

    // ================================================================ unlock (password or fingerprint)

    void showUnlock() {
        LinearLayout l = u.page();
        l.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(u.dp(88), u.dp(88));
        hp.topMargin = u.dp(40);
        l.addView(u.badge(Ui.LOCK, u.accent, u.accentSoft, 88), hp);
        u.title(l, s(R.string.locked_title)).setGravity(Gravity.CENTER);
        u.note(l, s(R.string.locked_note)).setGravity(Gravity.CENTER);
        final TextView[] go = new TextView[1];
        final EditText p = u.password(l, s(R.string.hint_password), new Runnable() { public void run() { if (go[0].isEnabled()) go[0].performClick(); } });
        final TextView err = u.note(l, "");
        err.setGravity(Gravity.CENTER);
        go[0] = u.button(l, s(R.string.unlock), Ui.PRIMARY, new View.OnClickListener() { public void onClick(final View btn) {
            final String pw = p.getText().toString();
            btn.setEnabled(false);
            err.setTextColor(u.muted);
            err.setText(R.string.deriving);
            io.execute(new Runnable() { public void run() {
                byte[] k = null;
                try { k = Vault.deriveKey(pw, st.salt()); } catch (Exception ignored) { }
                openVault(k, new Runnable() { public void run() { btn.setEnabled(true); err.setTextColor(u.bad); err.setText(R.string.wrong_password); } });
            }});
        }});
        if (bioEnabled()) u.button(l, s(R.string.use_fingerprint), Ui.TONAL, new View.OnClickListener() { public void onClick(View v) { bioUnlock(); } });
        if (st.status != null && st.jobRunning) u.note(l, s(R.string.background_status, st.status)).setGravity(Gravity.CENTER);
        setScreen("unlock", "", null, 0, u.scroll(l), logButton());
        if (bioEnabled() && started) { ui.removeCallbacks(autoBio); ui.postDelayed(autoBio, 400); }
    }

    /** Background thread: checks the key against the stored verifier, loads the encrypted index, opens the gallery. */
    void openVault(final byte[] k, final Runnable wrong) {
        boolean good;
        try { good = k != null && Arrays.equals(Vault.open(k, Base64.decode(prefs.getString("verifier", ""), Base64.NO_WRAP)), VERIFY.getBytes("UTF-8")); }
        catch (Exception e) { good = false; }
        if (!good) { post(wrong); return; }
        synchronized (st) { // a background job can't change the index between this read and the list shown
            Store.Index l;
            try {
                l = st.readIndex(k);
                boolean filed = fileUndated(l);
                st.writeIndex(k, l); // also upgrades an older index to the current, encrypted format, and puts it in today's order
                prefs.edit().putBoolean("undated_filed", true).apply();
                if (filed) st.backupFolders(k);
            } catch (Exception e) { Journal.add("local list unreadable, use Sync: " + e); l = new Store.Index(); }
            final Store.Index ix = l;
            post(new Runnable() { public void run() {
                st.key = k;
                st.show(ix);
                showGallery();
                whatsNew();
                if (st.reencrypting()) startJob(SyncService.REENCRYPT); // a password change still being applied
                if (st.moving()) startJob(SyncService.MOVE);            // a move to another storage still under way
                if (st.changing()) askMove();                           // signed in to another storage, locked before deciding
            }});
        }
    }

    /**
     * Once, for a vault filled before items were sorted by the date in their name: those of the main view that have no
     * date there go to the folder new ones go to (Jobs.upload). True if any was moved.
     */
    boolean fileUndated(Store.Index ix) {
        if (prefs.getBoolean("undated_filed", false)) return false;
        String f = ix.canonical(s(R.string.folder_no_date));
        int n = 0;
        for (Store.Item it : ix.items) if (it.folder.isEmpty() && !it.wa() && Names.date(it.name) == 0) { it.folder = f; n++; }
        if (n > 0 && !ix.folders.contains(f)) ix.folders.add(f);
        if (n > 0) Journal.add(n + " items without a date in their name moved to their own folder");
        return n > 0;
    }

    boolean bioAvailable() {
        BiometricManager m = getSystemService(BiometricManager.class);
        return m != null && m.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS;
    }

    boolean bioEnabled() { return prefs.contains("bio_ct"); }

    interface CipherDone { void run(Cipher c) throws Exception; }

    void bioPrompt(String title, Cipher c, final CipherDone done) {
        new BiometricPrompt.Builder(this).setTitle(title)
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .setNegativeButton(s(R.string.cancel), getMainExecutor(), new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { } })
                .build()
                .authenticate(new BiometricPrompt.CryptoObject(c), new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                        if (isDestroyed()) return;
                        try { done.run(r.getCryptoObject().getCipher()); } catch (Exception e) { toast(s(R.string.fingerprint_err, explain(e))); }
                    }
                    @Override public void onAuthenticationError(int code, CharSequence msg) {
                        if (code != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED && code != BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                                && code != BIO_NEGATIVE_BUTTON) toast(String.valueOf(msg));
                    }
                });
    }

    /** Wraps the vault key with a hardware-backed Keystore key that only a fingerprint can unlock. */
    void enableBio() {
        try {
            KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            g.init(new KeyGenParameterSpec.Builder(BIO_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                    .setInvalidatedByBiometricEnrollment(true).build());
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, g.generateKey());
            bioPrompt(s(R.string.bio_enable_title), c, new CipherDone() { public void run(Cipher c) throws Exception {
                if (st.key == null) return;
                byte[] ct = c.doFinal(st.key);
                prefs.edit().putString("bio_iv", Base64.encodeToString(c.getIV(), Base64.NO_WRAP))
                        .putString("bio_ct", Base64.encodeToString(ct, Base64.NO_WRAP)).apply();
                toast(s(R.string.bio_enabled));
                if ("settings".equals(screen)) showSettings(); else openMyVault();
            }});
        } catch (Exception e) { toast(s(R.string.bio_enable_failed, explain(e))); }
    }

    void disableBio() {
        prefs.edit().remove("bio_iv").remove("bio_ct").apply();
        try { KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null); ks.deleteEntry(BIO_ALIAS); } catch (Exception ignored) { }
    }

    void bioUnlock() {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            SecretKey k = (SecretKey) ks.getKey(BIO_ALIAS, null);
            if (k == null) throw new KeyPermanentlyInvalidatedException();
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, Base64.decode(prefs.getString("bio_iv", ""), Base64.NO_WRAP)));
            bioPrompt(s(R.string.bio_unlock_title), c, new CipherDone() { public void run(Cipher c) throws Exception {
                final byte[] key = c.doFinal(Base64.decode(prefs.getString("bio_ct", ""), Base64.NO_WRAP));
                io.execute(new Runnable() { public void run() {
                    openVault(key, new Runnable() { public void run() { toast(s(R.string.bio_mismatch)); } });
                }});
            }});
        } catch (KeyPermanentlyInvalidatedException e) {
            disableBio();
            toast(s(R.string.bio_reset));
            showUnlock();
        } catch (Exception e) { toast(s(R.string.fingerprint_err, explain(e))); }
    }

    // ================================================================ gallery: folders and items

    /**
     * Top level: folder tiles, then items not in a folder. Inside a folder: its items. Of those, the ones the search
     * and the filter let through, in the chosen order (the list itself is newest first). Main thread.
     */
    void rebuildCells() {
        shownItems = st.items;
        shownFolders = st.folders;
        if (!openFolder.isEmpty() && !st.folders.contains(openFolder)) {
            String n = renames.remove(openFolder);
            if (n != null && st.folders.contains(n)) { scrollPos.put(n, scrollPos.remove(openFolder)); openFolder = n; } else openFolder = "";
        }
        Set<String> known = new HashSet<>(st.folders), ids = new HashSet<>();
        counts.clear();
        covers.clear();
        List<Object> c = new ArrayList<>();
        List<Store.Item> shown = new ArrayList<>();
        String q = query.trim().toLowerCase(Locale.ROOT);
        boolean everywhere = openFolder.isEmpty() && !q.isEmpty();
        if (openFolder.isEmpty()) for (String f : st.folders) if (f.toLowerCase(Locale.ROOT).contains(q)) c.add(f);
        Map<String, Integer> rank = new HashMap<>(); // smart search or junk: everywhere, best first
        if (hits != null) { c.clear(); for (String id : hits) rank.put(id, rank.size()); }
        for (Store.Item it : st.items) {
            String f = known.contains(it.folder) ? it.folder : ""; // unknown folder name: show it at the top level
            if (!f.isEmpty()) {
                Integer n = counts.get(f);
                counts.put(f, n == null ? 1 : n + 1);
                if (!covers.containsKey(f)) covers.put(f, it);
            }
            if (hits != null ? rank.containsKey(it.id) && (kind == 0 || it.video() == (kind == 2))
                    : (everywhere || f.equals(openFolder)) && (kind == 0 || it.video() == (kind == 2)) && it.name.toLowerCase(Locale.ROOT).contains(q)) {
                shown.add(it);
                ids.add(it.id);
            }
        }
        final Map<String, Integer> r = rank;
        if (hits != null) Collections.sort(shown, new Comparator<Store.Item>() { public int compare(Store.Item a, Store.Item b) {
            return r.get(a.id) - r.get(b.id);
        }});
        else if (order != 0) Collections.sort(shown, new Comparator<Store.Item>() { public int compare(Store.Item a, Store.Item b) {
            return order == 1 ? Long.compare(a.when(), b.when()) : order == 2 ? a.name.compareToIgnoreCase(b.name) : Long.compare(b.size, a.size);
        }});
        c.addAll(shown);
        selected.retainAll(ids);
        cells = c;
    }

    List<Store.Item> cellItems() {
        List<Store.Item> l = new ArrayList<>();
        for (Object o : cells) if (o instanceof Store.Item) l.add((Store.Item) o);
        return l;
    }

    boolean filtering() { return searching || kind != 0; }

    String gallerySubtitle() {
        if (filtering()) return q(R.plurals.items, cellItems().size()) + (kind == 0 ? "" : " • " + s(KINDS[kind]));
        if (!openFolder.isEmpty()) return q(R.plurals.items_in_folder, cellItems().size());
        return q(R.plurals.items_encrypted_on, st.items.size(), cloudName()) + (st.folders.isEmpty() ? "" : " • " + q(R.plurals.folders, st.folders.size()));
    }

    void showGallery() {
        if (st.key == null) { showUnlock(); return; }
        rebuildCells();
        final boolean selecting = !selected.isEmpty();
        FrameLayout frame = new FrameLayout(this);
        LinearLayout col = u.vbox();
        frame.addView(col, new FrameLayout.LayoutParams(MATCH, MATCH));

        // background job status: what is happening, bytes / speed / time left, a progress bar, Stop. Tap it for the details
        LinearLayout b = u.vbox();
        b.setBackground(Ui.round(u.surface, u.dp(16)));
        LinearLayout row = u.hbox();
        row.setPadding(u.dp(14), u.dp(6), u.dp(4), u.dp(2));
        FrameLayout mark = new FrameLayout(this);
        bannerSpin = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        bannerSpin.setIndeterminateTintList(ColorStateList.valueOf(u.accent));
        mark.addView(bannerSpin, new FrameLayout.LayoutParams(u.dp(20), u.dp(20), Gravity.CENTER));
        bannerIcon = new ImageView(this);
        mark.addView(bannerIcon, new FrameLayout.LayoutParams(u.dp(20), u.dp(20), Gravity.CENTER));
        row.addView(mark, new LinearLayout.LayoutParams(u.dp(22), u.dp(22)));
        LinearLayout texts = u.vbox();
        texts.setPadding(u.dp(12), u.dp(6), u.dp(8), u.dp(6));
        texts.setBackground(u.ripple(null, u.dp(12)));
        texts.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { showActivity(); } });
        bannerText = u.label(texts, "", 14, u.text, false);
        bannerDetail = u.label(texts, "", 12, u.muted, false);
        bannerDetail.setPadding(0, u.dp(2), 0, 0);
        row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));
        bannerAction = u.label(row, "", 14, u.accent, true);
        bannerAction.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(12));
        bannerAction.setBackground(u.ripple(null, u.dp(12)));
        bannerAction.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            if (st.jobRunning) askStop(); else { st.status = null; refresh(); }
        }});
        b.addView(row);
        bannerBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bannerBar.setMax(100);
        bannerBar.setProgressTintList(ColorStateList.valueOf(u.accent));
        bannerBar.setProgressBackgroundTintList(ColorStateList.valueOf(u.line));
        LinearLayout.LayoutParams barP = new LinearLayout.LayoutParams(MATCH, u.dp(4));
        barP.setMargins(u.dp(14), 0, u.dp(14), u.dp(8));
        b.addView(bannerBar, barP);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(MATCH, WRAP);
        bp.setMargins(u.dp(12), 0, u.dp(12), u.dp(8));
        col.addView(b, bp);

        searchField = null;
        if (searching && !selecting) { // search by name, as you type
            LinearLayout sr = u.hbox();
            sr.setBackground(Ui.round(u.field, u.dp(14)));
            final EditText e = searchField = new EditText(this);
            final boolean smart = st.clip.on() && st.clip.ready();
            e.setHint(smart ? R.string.search_hint_smart : R.string.search_hint);
            e.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
            e.setOnEditorActionListener(new TextView.OnEditorActionListener() { public boolean onEditorAction(TextView v, int a, KeyEvent k) {
                if (smart && !query.trim().isEmpty()) smartSearch(query.trim());
                return true;
            }});
            e.setHintTextColor(u.muted);
            e.setTextColor(u.text);
            e.setTextSize(16);
            e.setBackground(null);
            e.setSingleLine();
            e.setPadding(u.dp(16), u.dp(12), u.dp(8), u.dp(12));
            e.setText(query);
            e.setSelection(query.length());
            e.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence t, int a, int n, int c) { }
                public void onTextChanged(CharSequence t, int a, int n, int c) { }
                public void afterTextChanged(Editable t) {
                    query = t.toString();
                    hits = null; // typing: back to the search by name
                    rebuildCells();
                    adapter.notifyDataSetChanged();
                    subtitleView.setText(gallerySubtitle());
                }
            });
            sr.addView(e, new LinearLayout.LayoutParams(0, WRAP, 1f));
            sr.addView(u.iconButton(Ui.FILTER, u.text, s(R.string.filter), new View.OnClickListener() { public void onClick(View v) { filterMenu(v); } }));
            sr.addView(u.iconButton(Ui.CLOSE, u.text, s(R.string.cancel), new View.OnClickListener() { public void onClick(View v) { back(); } }));
            LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(MATCH, WRAP);
            sp.setMargins(u.dp(12), 0, u.dp(12), u.dp(8));
            col.addView(sr, sp);
        }

        FrameLayout body = new FrameLayout(this);
        cellSize = (getResources().getDisplayMetrics().widthPixels - u.dp(16)) / 3;
        grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(u.dp(4));
        grid.setVerticalSpacing(u.dp(4));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setPadding(u.dp(4), 0, u.dp(4), u.dp(96)); // room for the Add button
        grid.setClipToPadding(false);
        grid.setDrawSelectorOnTop(true);
        grid.setSelector(u.ripple(null, u.dp(10)));
        adapter = new BaseAdapter() {
            public int getCount() { return cells.size(); }
            public Object getItem(int p) { return cells.get(p); }
            public long getItemId(int p) { return p; }
            public View getView(int p, View convert, ViewGroup parent) { return cell(convert, cells.get(p)); }
        };
        grid.setAdapter(adapter);
        grid.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> a, View v, int p, long id) { tap(p); }
        });
        grid.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> a, View v, int p, long id) { longTap(p); return true; }
        });
        body.addView(grid, new FrameLayout.LayoutParams(MATCH, MATCH));
        View empty = emptyState();
        body.addView(empty, new FrameLayout.LayoutParams(MATCH, MATCH));
        grid.setEmptyView(empty);
        col.addView(body, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        if (!selecting) { // Add: photos and videos, into the folder that is open
            LinearLayout fab = u.hbox();
            fab.setBackground(u.ripple(Ui.round(u.accent, u.dp(28)), u.dp(28)));
            fab.setElevation(u.dp(6));
            fab.setPadding(u.dp(18), u.dp(16), u.dp(24), u.dp(16));
            ImageView plus = new ImageView(this);
            plus.setImageDrawable(new Ui.Icon(Ui.PLUS, u.onAccent));
            fab.addView(plus, new LinearLayout.LayoutParams(u.dp(24), u.dp(24)));
            TextView add = u.label(fab, s(R.string.add), 16, u.onAccent, true);
            add.setPadding(u.dp(10), 0, 0, 0);
            add.setIncludeFontPadding(false);
            fab.setContentDescription(s(R.string.add_media));
            fab.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pick(); } });
            FrameLayout.LayoutParams fp = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.END);
            fp.setMargins(0, 0, u.dp(20), u.dp(20));
            frame.addView(fab, fp);
        }

        if (selecting) setScreen("gallery", q(R.plurals.selected, selected.size()), s(R.string.tap_more), Ui.CLOSE, frame,
                u.iconButton(Ui.MOVE, u.text, s(R.string.move_to_folder), new View.OnClickListener() { public void onClick(View v) { moveSelected(); } }),
                u.iconButton(Ui.TRASH, u.text, s(R.string.delete), new View.OnClickListener() { public void onClick(View v) { confirmDeleteSelected(); } }),
                u.iconButton(Ui.MORE, u.text, s(R.string.menu), new View.OnClickListener() { public void onClick(View v) { selectMenu(v); } }));
        else {
            View lock = u.iconButton(Ui.LOCK, u.text, s(R.string.lock_now), new View.OnClickListener() { public void onClick(View v) { st.lock(); st.changed(); } });
            View search = u.iconButton(Ui.SEARCH, u.text, s(R.string.search), new View.OnClickListener() { public void onClick(View v) { openSearch(); } });
            View[] actions = Config.DONATE_URL.isEmpty() ? new View[] {search, lock, menuButton()} : new View[] {u.iconButton(Ui.HEART, u.accent, s(R.string.menu_support),
                    new View.OnClickListener() { public void onClick(View v) { openUrl(Config.DONATE_URL); } }), search, lock, menuButton()};
            setScreen("gallery", openFolder.isEmpty() ? "Cloakroll" : openFolder, gallerySubtitle(), openFolder.isEmpty() ? 0 : Ui.BACK, frame, actions);
            askDonation();
        }
        banner = b;
        restoreScroll();
        refresh();
        if (st.changing()) askMove(); // signed in to another storage, and the question was lost (screen restarted)
    }

    /** Smart search: the items whose content matches the text, best first. */
    void smartSearch(final String text) {
        final byte[] k = keyCopy();
        if (k == null) return;
        final List<Store.Item> all = st.items;
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) c.hide(WindowInsets.Type.ime());
        subtitleView.setText(s(R.string.clip_searching));
        thumbIo.execute(new Runnable() { public void run() {
            try {
                final List<String> found = st.clip.search(k, text);
                final int missing = st.clip.missing(k, all);
                post(new Runnable() { public void run() {
                    if (!"gallery".equals(screen) || !searching || !text.equals(query.trim())) return; // left or typed meanwhile
                    if (missing > 0 && !st.jobRunning) { startJob(SyncService.INDEX); toast(q(R.plurals.clip_missing, missing)); }
                    else if (found.isEmpty()) toast(s(R.string.clip_none));
                    hits = found;
                    scrollPos.remove(openFolder);
                    showGallery();
                }});
            } catch (final Exception e) {
                Journal.add("smart search failed: " + e);
                post(new Runnable() { public void run() { toast(s(R.string.v_error, explain(e))); } });
            } finally { Arrays.fill(k, (byte) 0); }
        }});
    }

    /** The items that look like junk (screenshots, memes, greeting images), selected, for a check before deleting them. */
    void findJunk() {
        final byte[] k = keyCopy();
        if (k == null) return;
        final List<Store.Item> all = st.items;
        final List<String> ids = new ArrayList<>();
        for (Store.Item it : all) ids.add(it.id);
        toast(s(R.string.clip_searching));
        thumbIo.execute(new Runnable() { public void run() {
            try {
                final List<String> junk = st.clip.junk(k, ids);
                final int missing = st.clip.missing(k, all);
                post(new Runnable() { public void run() {
                    if (st.key == null) return;
                    if (missing > 0 && !st.jobRunning) { startJob(SyncService.INDEX); toast(q(R.plurals.clip_missing, missing)); }
                    if (junk.isEmpty()) { if (missing == 0) toast(s(R.string.junk_none)); return; }
                    saveScroll();
                    searching = true;
                    query = "";
                    hits = junk;
                    selected.clear();
                    selected.addAll(junk);
                    showGallery();
                    new AlertDialog.Builder(MainActivity.this).setTitle(q(R.plurals.junk_found_t, junk.size()))
                            .setMessage(R.string.junk_found_d).setPositiveButton(R.string.ok, null).show();
                }});
            } catch (final Exception e) {
                Journal.add("junk search failed: " + e);
                post(new Runnable() { public void run() { toast(s(R.string.v_error, explain(e))); } });
            } finally { Arrays.fill(k, (byte) 0); }
        }});
    }

    /** The search field, with the keyboard up. */
    void openSearch() {
        saveScroll();
        searching = true;
        showGallery();
        if (searchField == null) return; // locked meanwhile
        searchField.requestFocus();
        searchField.post(new Runnable() { public void run() {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null && "gallery".equals(screen)) c.show(WindowInsets.Type.ime());
        }});
    }

    /** Shown instead of the grid when there is nothing in it. */
    View emptyState() {
        LinearLayout l = u.vbox();
        l.setGravity(Gravity.CENTER);
        l.setPadding(u.dp(32), u.dp(24), u.dp(32), u.dp(96));
        if (filtering()) { // nothing passes the search or the filter
            l.addView(u.badge(Ui.SEARCH, u.accent, u.accentSoft, 72), new LinearLayout.LayoutParams(u.dp(72), u.dp(72)));
            u.heading(l, s(R.string.no_match)).setPadding(0, u.dp(16), 0, u.dp(4));
            return u.scroll(l);
        }
        boolean top = openFolder.isEmpty();
        l.addView(u.badge(top ? Ui.IMAGE : Ui.FOLDER, u.accent, u.accentSoft, 72), new LinearLayout.LayoutParams(u.dp(72), u.dp(72)));
        TextView t = u.heading(l, s(top ? R.string.empty_top_t : R.string.empty_folder_t));
        t.setPadding(0, u.dp(16), 0, u.dp(4));
        t.setGravity(Gravity.CENTER);
        u.note(l, top ? s(R.string.empty_top_d, cloudName()) : s(R.string.empty_folder_d)).setGravity(Gravity.CENTER);
        u.button(l, s(top ? R.string.add_media : R.string.add_here), Ui.PRIMARY, new View.OnClickListener() { public void onClick(View v) { pick(); } });
        if (top) u.button(l, s(R.string.restore_from, cloudName()), Ui.TEXT, new View.OnClickListener() { public void onClick(View v) { startSync(); } });
        return u.scroll(l);
    }

    View cell(View convert, Object o) {
        FrameLayout f = (FrameLayout) convert;
        if (f == null) {
            f = new FrameLayout(this);
            f.setLayoutParams(new AbsListView.LayoutParams(MATCH, cellSize));
            f.setBackground(Ui.round(u.field, u.dp(10)));
            f.setClipToOutline(true);
            ImageView iv = new ImageView(this);
            f.addView(iv, new FrameLayout.LayoutParams(MATCH, MATCH));
            TextView label = u.label(null, "", 14, Color.WHITE, true);
            label.setGravity(Gravity.BOTTOM);
            label.setPadding(u.dp(10), u.dp(8), u.dp(10), u.dp(8));
            label.setMaxLines(3);
            label.setEllipsize(TextUtils.TruncateAt.END);
            f.addView(label, new FrameLayout.LayoutParams(MATCH, MATCH));
            ImageView mark = new ImageView(this);
            mark.setPadding(u.dp(4), u.dp(4), u.dp(4), u.dp(4));
            FrameLayout.LayoutParams mp = new FrameLayout.LayoutParams(u.dp(26), u.dp(26), Gravity.TOP | Gravity.END);
            mp.setMargins(0, u.dp(6), u.dp(6), 0);
            f.addView(mark, mp);
        }
        ImageView iv = (ImageView) f.getChildAt(0);
        TextView label = (TextView) f.getChildAt(1);
        ImageView mark = (ImageView) f.getChildAt(2);
        Store.Item it;
        if (o instanceof String) { // folder tile: cover, name and count on a dark gradient, folder mark
            String name = (String) o;
            Integer n = counts.get(name);
            String sub = q(R.plurals.items, n == null ? 0 : n);
            SpannableString sp = new SpannableString(name + "\n" + sub);
            sp.setSpan(new RelativeSizeSpan(0.85f), name.length() + 1, sp.length(), 0);
            label.setText(sp);
            label.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0, 0x22000000, 0xB0000000}));
            mark.setImageDrawable(new Ui.Icon(Ui.FOLDER, Color.WHITE));
            mark.setBackground(u.oval(0x66000000));
            mark.setVisibility(View.VISIBLE);
            it = covers.get(name);
            f.setForeground(null);
        } else {
            it = (Store.Item) o;
            label.setText(null);
            label.setBackground(null);
            boolean on = selected.contains(it.id);
            if (selected.isEmpty()) mark.setVisibility(View.GONE);
            else {
                mark.setVisibility(View.VISIBLE);
                mark.setImageDrawable(on ? new Ui.Icon(Ui.CHECK, u.onAccent) : null);
                if (on) mark.setBackground(u.oval(u.accent));
                else {
                    GradientDrawable ring = u.oval(0x33000000);
                    ring.setStroke(u.dp(2), Color.WHITE);
                    mark.setBackground(ring);
                }
            }
            if (on) {
                GradientDrawable g = Ui.round((u.accent & 0x00FFFFFF) | 0x40000000, u.dp(10));
                g.setStroke(u.dp(3), u.accent);
                f.setForeground(g);
            } else f.setForeground(null);
        }
        String id = it == null ? null : it.id;
        iv.setTag(id);
        if (id == null) { // empty folder
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setPadding(cellSize / 4, cellSize / 5, cellSize / 4, cellSize / 3);
            iv.setImageDrawable(new Ui.Icon(Ui.FOLDER, u.accent));
            return f;
        }
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setPadding(0, 0, 0, 0);
        Bitmap bm = st.thumbs.get(id);
        iv.setImageBitmap(bm);
        if (bm == null) loadThumb(id, iv, o instanceof String ? null : label, it.name);
        return f;
    }

    void tap(int p) {
        Object o = cells.get(p);
        if (o instanceof String) {
            if (!selected.isEmpty()) { toast(s(R.string.tap_folder_icon)); return; }
            saveScroll();
            openFolder = (String) o;
            showGallery();
            return;
        }
        Store.Item it = (Store.Item) o;
        if (!selected.isEmpty()) { toggle(it); return; }
        saveScroll();
        viewList = cellItems();
        viewIndex = viewList.indexOf(it);
        showViewer(it);
    }

    void longTap(int p) {
        Object o = cells.get(p);
        if (o instanceof String) { if (selected.isEmpty()) folderOptions((String) o); return; }
        Store.Item it = (Store.Item) o;
        if (!selected.isEmpty()) { toggle(it); return; }
        saveScroll();
        selected.add(it.id);
        showGallery();
    }

    void toggle(Store.Item it) {
        if (!selected.remove(it.id)) selected.add(it.id);
        if (selected.isEmpty()) { saveScroll(); showGallery(); return; }
        selectionChanged();
    }

    void selectionChanged() {
        titleView.setText(q(R.plurals.selected, selected.size()));
        adapter.notifyDataSetChanged();
    }

    /** Remembers where the grid was, per folder, so coming back doesn't jump to the top. */
    void saveScroll() {
        if (grid == null || !"gallery".equals(screen)) return;
        View first = grid.getChildAt(0);
        scrollPos.put(openFolder, new int[]{grid.getFirstVisiblePosition(), first == null ? 0 : first.getTop(), grid.getChildCount()});
    }

    /** Back where the grid was; if the viewer was swiped to an item that was off screen, that item is shown instead. */
    void restoreScroll() {
        int[] p = scrollPos.get(openFolder);
        int target = -1;
        if (lastViewedId != null)
            for (int i = 0; i < cells.size(); i++)
                if (cells.get(i) instanceof Store.Item && ((Store.Item) cells.get(i)).id.equals(lastViewedId)) target = i;
        lastViewedId = null;
        if (target >= 0 && (p == null || target < p[0] || target >= p[0] + p[2])) grid.setSelection(target);
        else if (p != null) { // not setSelectionFromTop: on a GridView in touch mode it goes back to the top
            final GridView g = grid;
            final int off = -p[1];
            g.setSelection(p[0]);
            g.post(new Runnable() { public void run() { g.scrollListBy(off); } }); // after the layout: the part of the row that was hidden
        }
    }

    // ---------------------------------------------------------------- folder actions

    interface NameDone { void run(String name); }

    void askFolderName(String title, final String current, final boolean mustBeNew, final NameDone done) {
        final EditText e = new EditText(this);
        e.setSingleLine();
        e.setHint(R.string.folder_name);
        e.setText(current);
        e.setSelection(current.length());
        FrameLayout box = new FrameLayout(this);
        box.setPadding(u.dp(20), u.dp(8), u.dp(20), 0);
        box.addView(e);
        new AlertDialog.Builder(this).setTitle(title).setView(box)
                .setPositiveButton(R.string.ok, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    String n = e.getText().toString().trim().replaceAll("\\s+", " ");
                    if (n.isEmpty() || n.equals(current)) return;
                    if (n.length() > 60) { toast(s(R.string.max60)); return; }
                    if (mustBeNew && !n.equalsIgnoreCase(current))
                        for (String f : st.folders) if (f.equalsIgnoreCase(n)) { toast(s(R.string.folder_exists, f)); return; }
                    done.run(n);
                }})
                .setNegativeButton(R.string.cancel, null).show();
    }

    /** Changes the local list in the background, then saves the folders (encrypted) to the cloud. */
    void editFolders(final Store.Edit e, final String doneMessage) {
        final byte[] k = keyCopy();
        if (k == null) return;
        io.execute(new Runnable() { public void run() {
            try {
                st.markFoldersDirty();
                st.edit(k, e);
                st.backupFolders(k);
                if (doneMessage != null) post(new Runnable() { public void run() { toast(doneMessage); } });
            } catch (final Exception x) {
                post(new Runnable() { public void run() { toast(s(R.string.could_not_save, explain(x))); } });
            } finally { Arrays.fill(k, (byte) 0); }
        }});
    }

    void newFolder() {
        askFolderName(s(R.string.menu_new_folder), "", true, new NameDone() { public void run(final String name) {
            editFolders(new Store.Edit() { public void apply(Store.Index ix) { if (!ix.hasFolder(name)) ix.folders.add(name); } }, null);
        }});
    }

    void folderOptions(final String name) {
        new AlertDialog.Builder(this).setTitle(name)
                .setItems(new String[]{s(R.string.folder_opt_rename), s(R.string.folder_opt_delete)}, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { if (w == 0) renameFolder(name); else deleteFolder(name); }
                }).show();
    }

    void renameFolder(final String old) {
        askFolderName(s(R.string.menu_rename_folder), old, true, new NameDone() { public void run(final String name) {
            editFolders(new Store.Edit() { public void apply(Store.Index ix) {
                int i = ix.folders.indexOf(old);
                if (i >= 0) ix.folders.set(i, name);
                for (Store.Item it : ix.items) if (it.folder.equals(old)) it.folder = name;
            }}, null);
            if (old.equals(openFolder)) renames.put(old, name);
        }});
    }

    void deleteFolder(final String name) {
        Integer n = counts.get(name);
        new AlertDialog.Builder(this).setTitle(s(R.string.delete_folder_q, name))
                .setMessage(n == null ? s(R.string.folder_empty) : q(R.plurals.folder_kept, n))
                .setPositiveButton(R.string.menu_delete_folder, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    editFolders(new Store.Edit() { public void apply(Store.Index ix) {
                        ix.folders.remove(name);
                        for (Store.Item it : ix.items) if (it.folder.equals(name)) it.folder = "";
                    }}, null);
                }})
                .setNegativeButton(R.string.cancel, null).show();
    }

    /**
     * Sorts items into folders by what their names say they are (Screenshot_..., IMG-...-WA0001, PXL_...), without
     * looking at the pictures: the main view's (`only` null), or the selected ones. Asks first, with the numbers.
     */
    void classify(final Set<String> only) {
        final String[] names = new String[Names.TYPES];
        names[Names.SCREENSHOT] = s(R.string.folder_screenshots); names[Names.RECORDING] = s(R.string.folder_recordings);
        names[Names.WHATSAPP] = "WhatsApp"; names[Names.TELEGRAM] = "Telegram"; names[Names.SOCIAL] = "Social";
        names[Names.CAMERA] = s(R.string.folder_camera); names[Names.VIDEO] = "Video";
        final Set<String> ids = new HashSet<>();
        if (only != null) for (String id : only) ids.add(st.currentId(id));
        int[] n = new int[Names.TYPES];
        int all = 0;
        for (Store.Item it : st.items) {
            int t = (only == null ? it.folder.isEmpty() : ids.contains(it.id)) ? Names.type(it.name, it.mime) : -1;
            if (t >= 0 && !names[t].equalsIgnoreCase(it.folder)) { n[t]++; all++; }
        }
        if (all == 0) { toast(s(R.string.classify_none)); return; }
        StringBuilder b = new StringBuilder();
        for (int t = 0; t < n.length; t++) if (n[t] > 0) b.append(names[t]).append(": ").append(n[t]).append("\n");
        final int total = all;
        new AlertDialog.Builder(this).setTitle(R.string.menu_classify).setMessage(b + "\n" + s(only == null ? R.string.classify_d : R.string.classify_sel_d))
                .setPositiveButton(R.string.ok, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    editFolders(new Store.Edit() { public void apply(Store.Index ix) {
                        for (Store.Item it : ix.items) {
                            int t = (only == null ? it.folder.isEmpty() && !it.wa() : ids.contains(it.id)) ? Names.type(it.name, it.mime) : -1;
                            if (t < 0) continue;
                            it.folder = ix.canonical(names[t]);
                            if (!ix.folders.contains(it.folder)) ix.folders.add(it.folder);
                        }
                    }}, s(R.string.classify_done, total));
                    if (only != null) { saveScroll(); selected.clear(); showGallery(); }
                }})
                .setNegativeButton(R.string.cancel, null).show();
    }

    void moveSelected() {
        final List<String> options = new ArrayList<>();
        options.add(s(R.string.main_view));
        options.addAll(st.folders);
        options.add(s(R.string.new_folder_dots));
        new AlertDialog.Builder(this).setTitle(q(R.plurals.move_n_to, selected.size()))
                .setItems(options.toArray(new String[0]), new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    if (w == options.size() - 1)
                        askFolderName(s(R.string.menu_new_folder), "", false, new NameDone() { public void run(String name) { moveTo(name); } });
                    else moveTo(w == 0 ? "" : options.get(w));
                }}).show();
    }

    void moveTo(final String folder) {
        final Set<String> ids = new HashSet<>();
        for (String id : selected) ids.add(st.currentId(id));
        editFolders(new Store.Edit() { public void apply(Store.Index ix) {
            String f = folder;
            for (String x : ix.folders) if (x.equalsIgnoreCase(folder)) f = x; // same name, different case: use the existing one
            if (!f.isEmpty() && !ix.folders.contains(f)) ix.folders.add(f);
            for (Store.Item it : ix.items) if (ids.contains(it.id)) it.folder = f;
        }}, folder.isEmpty() ? q(R.plurals.moved_main, ids.size()) : q(R.plurals.moved_to, ids.size(), folder));
        saveScroll();
        selected.clear();
        showGallery();
    }

    void confirmDeleteSelected() {
        List<String> ids = new ArrayList<>(selected);
        askDelete(ids, q(R.plurals.delete_n_q, ids.size()), s(R.string.delete_files_msg, st.cloud().trashName()));
    }

    /**
     * Asks before deleting. If the phone still holds copies of these files (same name and size), offers to delete them
     * too: first from the phone (Android asks), then from the vault, so the automatic backup can't upload them again.
     */
    void askDelete(final List<String> ids, String title, String msg) {
        final List<Uri> onPhone = new ArrayList<>();
        long[] bytes = {0};
        if (Backup.allowed(this)) {
            Set<String> want = new HashSet<>();
            for (String r : ids) want.add(st.currentId(r));
            List<Store.Item> its = new ArrayList<>();
            for (Store.Item it : st.items) if (want.contains(it.id)) its.add(it);
            onPhone.addAll(Backup.backedUp(this, its, bytes));
        }
        LinearLayout box = u.vbox();
        box.setPadding(u.dp(24), u.dp(8), u.dp(24), 0);
        u.body(box, msg);
        final CheckBox phone = onPhone.isEmpty() ? null : u.check(box, s(R.string.delete_phone_too, onPhone.size(), human(bytes[0])));
        new AlertDialog.Builder(this).setTitle(title).setView(box)
                .setPositiveButton(R.string.delete, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    if (phone == null || !phone.isChecked()) { deleteItems(ids); return; }
                    afterPhoneDelete = ids;
                    deleteFromPhone(onPhone, REQ_DEL_PHONE);
                }})
                .setNegativeButton(R.string.cancel, null).show();
    }

    /** Moves items to the cloud's trash, then removes them from the list and their local previews. */
    void deleteItems(List<String> requested) {
        final Map<String, List<String>> files = new LinkedHashMap<>(); // item id -> its files in the cloud (big files: parts)
        for (String r : requested) {
            String id = st.currentId(r); // replaced meanwhile by a password change
            List<String> nodes = Collections.singletonList(id);
            for (Store.Item it : st.items) if (it.id.equals(id)) nodes = new ArrayList<>(it.nodes());
            Collections.reverse(nodes = new ArrayList<>(nodes)); // part 0 last: a half-finished delete stays visible
            files.put(id, nodes);
        }
        final byte[] k = keyCopy();
        if (k == null) return;
        final Cloud cloud = st.cloud();
        final int total = files.size();
        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(total);
        bar.setProgressTintList(ColorStateList.valueOf(u.accent));
        FrameLayout pad = new FrameLayout(this);
        pad.setPadding(u.dp(24), u.dp(8), u.dp(24), u.dp(8));
        pad.addView(bar);
        final AlertDialog progress = new AlertDialog.Builder(this).setMessage(s(R.string.deleting, 0, total)).setView(pad).setCancelable(false).show();
        viewIo.execute(new Runnable() { public void run() {
            final Set<String> gone = new HashSet<>();
            try {
                List<String> batch = new ArrayList<>(), waiting = new ArrayList<>();
                for (Map.Entry<String, List<String>> e : files.entrySet()) {
                    for (String n : e.getValue()) {
                        batch.add(n);
                        if (batch.size() == 50) {
                            cloud.trashAll(batch); batch.clear(); gone.addAll(waiting); waiting.clear();
                            final int done = gone.size();
                            post(new Runnable() { public void run() { bar.setProgress(done); progress.setMessage(s(R.string.deleting, done, total)); } });
                        }
                    }
                    if (batch.isEmpty()) gone.add(e.getKey()); else waiting.add(e.getKey());
                }
                if (!batch.isEmpty()) cloud.trashAll(batch);
                gone.addAll(waiting);
            } catch (final Exception e) {
                post(new Runnable() { public void run() { toast(s(R.string.delete_failed, explain(e))); if (isAuth(e)) askRelogin(); } });
            }
            try {
                if (!gone.isEmpty()) st.edit(k, new Store.Edit() { public void apply(Store.Index ix) {
                    Iterator<Store.Item> i = ix.items.iterator();
                    while (i.hasNext()) if (gone.contains(i.next().id)) i.remove();
                }});
                for (String id : gone) { st.thumbFile(id).delete(); st.blobFile(id).delete(); }
                if (!gone.isEmpty()) st.backupFolders(k); // their names leave the list in the cloud too
            } catch (final Exception e) {
                Journal.add("delete: list not updated, Sync fixes it: " + e);
            } finally { Arrays.fill(k, (byte) 0); }
            post(new Runnable() { public void run() {
                if (!isDestroyed()) progress.dismiss();
                for (String id : gone) st.thumbs.remove(id);
                Iterator<Store.Item> i = viewList.iterator();
                while (i.hasNext()) if (gone.contains(i.next().id)) i.remove();
                if ("viewer".equals(screen) && gone.contains(lastViewedId)) { closeViewer(); showGallery(); }
                else if ("viewer".equals(screen)) {
                    for (int n = 0; n < viewList.size(); n++) if (viewList.get(n).id.equals(lastViewedId)) viewIndex = n;
                }
            }});
        }});
    }

    // ---------------------------------------------------------------- previews, adding, sync

    /** `label`: where the item's name goes if it has no preview (restored from the list in the cloud, not opened yet); may be null. */
    void loadThumb(final String id, final ImageView iv, final TextView label, final String name) {
        final byte[] k = keyCopy();
        if (k == null) return;
        thumbIo.execute(new Runnable() { public void run() {
            final Bitmap b = st.thumb(id, k);
            Arrays.fill(k, (byte) 0);
            post(new Runnable() { public void run() {
                if (st.key == null || !id.equals(iv.getTag())) return;
                if (b != null) { st.thumbs.put(id, b); iv.setImageBitmap(b); }
                else if (label != null) {
                    label.setText(name);
                    label.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0, 0x22000000, 0xB0000000}));
                }
            }});
        }});
    }

    void pick() {
        picking = true;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("asked_notif", false)) {
            prefs.edit().putBoolean("asked_notif", true).apply(); // asked once: needed only to show upload progress
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            return;
        }
        launchPicker();
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == REQ_NOTIF) launchPicker();
        if (req == REQ_MEDIA) { if (Backup.allowed(this)) askBackupScope(); else toast(s(R.string.auto_no_perm)); }
    }

    // ---------------------------------------------------------------- automatic backup, free up space

    /** The toggle in Settings: asks for access to the phone's photos first, then what to back up. */
    void enableBackup() {
        if (Backup.allowed(this)) askBackupScope();
        else requestPermissions(Backup.PERMISSIONS, REQ_MEDIA);
    }

    /** Everything on the phone, or only what is added from now on. Counts what is there first (background). */
    void askBackupScope() {
        final List<Store.Item> items = new ArrayList<>(st.items);
        io.execute(new Runnable() { public void run() {
            final long[] bytes = {0};
            st.prefs.edit().putLong("auto_since", 0).apply(); // counted from the beginning
            final int all = Backup.pending(MainActivity.this, st, items, bytes).size();
            post(new Runnable() { public void run() {
                if (st.key == null) return;
                new AlertDialog.Builder(MainActivity.this).setTitle(R.string.auto_scope_t).setMessage(R.string.auto_scope_d)
                        .setPositiveButton(s(R.string.auto_all, all, human(bytes[0])), new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { askBackupNetwork(0); } })
                        .setNeutralButton(R.string.auto_new, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { askBackupNetwork(System.currentTimeMillis() / 1000); } })
                        .setNegativeButton(R.string.cancel, null).show();
            }});
        }});
    }

    /** Wi-Fi only, or mobile data too. */
    void askBackupNetwork(final long since) {
        new AlertDialog.Builder(this).setTitle(R.string.auto_net_t).setMessage(R.string.auto_net_d)
                .setPositiveButton(R.string.auto_net_wifi, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { turnOnBackup(since, false); } })
                .setNeutralButton(R.string.auto_net_any, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { turnOnBackup(since, true); } })
                .setNegativeButton(R.string.cancel, null).show();
    }

    void turnOnBackup(long since, boolean anyNetwork) {
        try {
            Backup.turnOn(this, st, since, anyNetwork);
            Journal.add("automatic backup switched on");
            nextAutoBackup = 0;
            autoBackup();
            showSettings();
        } catch (Exception e) { toast(explain(e)); }
    }

    /** Android's own dialog asks before the phone's copies of backed-up files are deleted; the answer comes to onActivityResult as `req`. */
    void deleteFromPhone(List<Uri> uris, int req) {
        try {
            startIntentSenderForResult(MediaStore.createDeleteRequest(getContentResolver(), uris.subList(0, Math.min(uris.size(), 500))).getIntentSender(),
                    req, null, 0, 0, 0);
            picking = true;
        } catch (Exception e) { toast(explain(e)); }
    }

    void launchPicker() {
        Intent i = new Intent(MediaStore.ACTION_PICK_IMAGES); // Android photo picker: no storage permission needed
        i.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit());
        picking = true;
        startActivityForResult(i, REQ_PICK);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        picking = false;
        if (req == REQ_WA || req == REQ_WA_RESTORE) { waPicked(req == REQ_WA_RESTORE, res == RESULT_OK && data != null ? data.getData() : null); return; }
        if (req == REQ_FREE) { if (res == RESULT_OK) { toast(s(R.string.free_done)); if (st.key != null) showSettings(); } return; }
        if (req == REQ_DEL_PHONE) { // Android's dialog cancelled: nothing is deleted, from the vault either
            List<String> ids = afterPhoneDelete;
            afterPhoneDelete = null;
            if (res == RESULT_OK && ids != null) deleteItems(ids);
            return;
        }
        if (req >= REQ_TREE && req < REQ_TREE + TREE_FOR.length) {
            folderPicked(TREE_FOR[req - REQ_TREE], res == RESULT_OK && data != null ? data.getData() : null);
            return;
        }
        if (req != REQ_PICK || res != RESULT_OK || data == null) return;
        if (st.key == null) { toast(s(R.string.locked_toast)); return; }
        List<Uri> uris = new ArrayList<>();
        ClipData c = data.getClipData();
        if (c != null) for (int i = 0; i < c.getItemCount(); i++) uris.add(c.getItemAt(i).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        if (uris.isEmpty()) return;
        queuePicked(uris, openFolder);
    }

    /** Picked files go to the upload service; on mobile data, more than 50 MB is confirmed first, with the size. */
    void queuePicked(final List<Uri> uris, final String into) {
        io.execute(new Runnable() { public void run() {
            long sum = 0;
            for (Uri u : uris) sum += Jobs.size(MainActivity.this, u);
            final long bytes = sum;
            post(new Runnable() { public void run() {
                if (st.key == null) { toast(s(R.string.locked_toast)); return; }
                final Runnable go = new Runnable() { public void run() {
                    startUploads(uris, into);
                    toast(into.isEmpty() ? q(R.plurals.queued, uris.size()) : q(R.plurals.queued_for, uris.size(), into));
                }};
                if (!metered() || bytes < (50L << 20)) { go.run(); return; }
                new AlertDialog.Builder(MainActivity.this).setTitle(R.string.mobile_q).setMessage(s(R.string.mobile_d, human(bytes)))
                        .setPositiveButton(R.string.mobile_now, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { go.run(); } })
                        .setNegativeButton(R.string.cancel, null).show();
            }});
        }});
    }

    boolean metered() {
        android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
        return cm != null && cm.isActiveNetworkMetered();
    }

    /** "Wi-Fi", "Mobile data (metered)"...: the connection in use, and what it says it can do. */
    String[] connection() {
        android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
        android.net.Network n = cm == null ? null : cm.getActiveNetwork();
        android.net.NetworkCapabilities c = n == null ? null : cm.getNetworkCapabilities(n);
        if (c == null) return new String[]{s(R.string.net_none), null};
        String kind = s(c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ? R.string.net_wifi
                : c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ? R.string.net_mobile : R.string.net_other);
        int down = c.getLinkDownstreamBandwidthKbps(), up = c.getLinkUpstreamBandwidthKbps();
        return new String[]{cm.isActiveNetworkMetered() ? s(R.string.net_metered, kind) : kind,
                down <= 0 && up <= 0 ? null : s(R.string.net_link, human(down * 125L), human(up * 125L))};
    }

    void startSync() { startJob(SyncService.SYNC); }

    void startJob(String action) {
        try { SyncService.start(this, action, null, ""); }
        catch (Exception e) { toast(s(R.string.job_start_failed, explain(e))); }
    }

    // ================================================================ viewer

    /** Horizontal swipe in the viewer: next / previous item of the folder it was opened from. */
    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if ("viewer".equals(screen)) swipe.onTouchEvent(e);
        return super.dispatchTouchEvent(e);
    }

    void swipeTo(int d) {
        int i = viewIndex + d;
        if (i < 0 || i >= viewList.size()) return;
        viewIndex = i;
        showViewer(viewList.get(i));
    }

    /** Opens with the small preview kept on the phone. The original is downloaded only when asked (Original, Save). */
    void showViewer(final Store.Item it) {
        LinearLayout l = u.vbox();
        FrameLayout box = new FrameLayout(this);
        ImageView iv = zoom = new Zoom(this);
        box.addView(iv, new FrameLayout.LayoutParams(MATCH, MATCH));
        l.addView(box, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        TextView info = u.label(l, "", 13, INFO_TEXT, false);
        info.setPadding(u.dp(20), u.dp(10), u.dp(20), u.dp(4));
        LinearLayout row = u.hbox();
        row.setPadding(u.dp(8), u.dp(4), u.dp(8), u.dp(8));
        LinearLayout original = u.action(row, Ui.IMAGE, s(R.string.v_original), Color.WHITE, null);
        LinearLayout cloudView = u.action(row, Ui.NOISE, s(R.string.v_cloud), Color.WHITE, null);
        LinearLayout save = u.action(row, Ui.SAVE, s(R.string.v_save), Color.WHITE, null);
        u.action(row, Ui.TRASH, s(R.string.delete), Color.WHITE, new View.OnClickListener() { public void onClick(View v) { confirmDelete(it); } });
        l.addView(row, u.wide(0));
        setScreen("viewer", it.name, (viewList.size() > 1 ? s(R.string.v_pos, viewIndex + 1, viewList.size()) + " • " : "")
                + date(it.when()) + " • " + human(it.size), Ui.BACK, l);
        lastViewedId = it.id;
        Bitmap pre = st.thumbs.get(it.id);
        iv.setTag(it.id);
        if (pre != null) iv.setImageBitmap(pre);
        else loadThumb(it.id, iv, null, null);
        new Viewer(it, box, iv, info, original, cloudView, save).start();
    }

    /** The item open in the viewer. Nothing goes over the network until asked: Original, Cloud view or Save to phone. */
    final class Viewer {
        final Store.Item it;
        final int token = viewToken; // made after setScreen: a newer screen makes this one stop
        final FrameLayout box;
        final ImageView iv;
        final TextView info;
        final LinearLayout original, cloudView, save;
        final File png;                // the encrypted PNG as stored (big file: its part 0), kept in the download cache
        final Cloud cloud = st.cloud();
        Vault.Opened o;                // small file, decrypted in memory
        File whole;                    // big file or video, decrypted in app-private storage, deleted on close
        boolean loading;
        Runnable after;                // asked for while the original was still loading (Save to phone)
        ImageView noise;               // cloud view shown on top
        CharSequence infoBefore;

        Viewer(Store.Item it, FrameLayout box, ImageView iv, TextView info, LinearLayout original, LinearLayout cloudView, LinearLayout save) {
            this.it = it; this.box = box; this.iv = iv; this.info = info; this.original = original; this.cloudView = cloudView; this.save = save;
            png = st.blobFile(it.id);
        }

        boolean open() { return token == viewToken; }

        boolean loaded() { return o != null || whole != null; }

        void start() {
            original.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { original(null); } });
            cloudView.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { toggleCloudView(); } });
            save.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                original(new Runnable() { public void run() { saveToPhone(it, o, whole); } });
            }});
            if (it.parts.isEmpty() && !it.video() && png.exists()) original(null); // already on the phone: no download needed
            else info.setText(s(it.video() ? R.string.v_preview_video : R.string.v_preview, human(it.size)));
        }

        /**
         * A line for the info text of `owner`: the cloud view it belongs to, or null for the photo. Shown if that view is
         * the one on screen; the photo's line is kept for when the cloud view is closed. Main thread.
         */
        void say(ImageView owner, String text, boolean error) {
            if (noise == owner) { info.setText(text); info.setTextColor(error ? INFO_ERROR : INFO_TEXT); }
            else if (owner == null) infoBefore = text;
        }

        /** Download progress; stops the download if the viewer was left. Any thread. */
        Cloud.Progress progress(final ImageView owner) {
            final long began = SystemClock.elapsedRealtime();
            return new Cloud.Progress() { public void on(final long d, final long total) {
                if (!open()) throw new CancellationException();
                long ms = SystemClock.elapsedRealtime() - began; // this download's own speed once it says something, the remembered one until then
                final double rate = ms >= 2000 && d >= (1 << 20) ? d * 1000.0 / ms : st.stats.speed(Stats.DOWN);
                post(new Runnable() { public void run() {
                    if (open()) say(owner, s(R.string.v_downloading, total > 0 ? 100 * d / total + "%" : human(d))
                            + (total > 0 && rate > 0 ? st.left(Math.round(Math.ceil((total - d) / rate))) : ""), false);
                }});
            }};
        }

        void failed(final Throwable e, final ImageView owner) {
            Journal.add("view failed: " + e);
            png.delete(); // a damaged download must not be reused
            post(new Runnable() { public void run() {
                if (!open()) return;
                if (owner == null) { loading = false; after = null; original.setEnabled(!loaded()); }
                say(owner, s(R.string.v_error, explain(e)), true);
                if (isAuth(e)) askRelogin();
            }});
        }

        /** Downloads (unless cached) and decrypts the original, shows it, then runs `then`. */
        void original(final Runnable then) {
            if (loaded()) { if (then != null) then.run(); return; }
            if (loading) { if (then != null) after = then; return; }
            final byte[] k = keyCopy();
            if (k == null) return;
            loading = true;
            original.setEnabled(false);
            final boolean play = then == null; // Save to phone doesn't start the video
            if (!png.exists() || !it.parts.isEmpty()) say(null, s(R.string.v_downloading, "") + left(it.size, Stats.DOWN, Stats.DEC), false);
            viewIo.execute(new Runnable() { public void run() {
                File f = null;
                try {
                    if (!open()) return;
                    String ext = it.name.contains(".") ? it.name.substring(it.name.lastIndexOf('.')) : it.video() ? ".mp4" : "";
                    final Vault.Opened oo;
                    final File w;
                    final String line;
                    long t = SystemClock.elapsedRealtime();
                    if (!it.parts.isEmpty()) {
                        f = new File(getCacheDir(), "play-" + it.id + ext);
                        st.assemble(it, k, f, new Cloud.Progress() {
                            public void on(final long d, final long total) {
                                if (!open()) throw new CancellationException(); // viewer closed: stop downloading
                                post(new Runnable() { public void run() {
                                    if (open()) say(null, s(R.string.v_parts, (int) d + 1, (int) total)
                                            + left(it.size * (total - d) / Math.max(1, total), Stats.DOWN, Stats.DEC), false);
                                }});
                            }
                        });
                        st.trimBlobCache();
                        oo = null;
                        w = f;
                        line = s(R.string.v_done_parts, it.parts.size(), human(it.size), cloud.name());
                    } else {
                        if (!png.exists()) {
                            cloud.download(it.id, png, progress(null));
                            st.trimBlobCache();
                        } else png.setLastModified(System.currentTimeMillis());
                        if (!open()) return;
                        post(new Runnable() { public void run() { if (open()) say(null, s(R.string.v_decrypting) + left(png.length(), Stats.DEC), false); } });
                        oo = st.decrypt(png, k);
                        line = s(R.string.v_done, SystemClock.elapsedRealtime() - t, human(oo.dataLen()), cloud.name(), human(png.length()));
                        if (it.video()) {
                            f = new File(getCacheDir(), "play-" + it.id + ext);
                            try (OutputStream out = new FileOutputStream(f)) { out.write(oo.plain, oo.dataOff, oo.dataLen()); }
                        }
                        w = f;
                    }
                    if (!open()) { if (w != null) w.delete(); return; } // closed meanwhile
                    if (!st.thumbFile(it.id).exists()) try { // came from the list in the cloud: its preview is made now
                        st.saveThumb(it.id, k, w != null ? Store.makeThumb(MainActivity.this, null, w, it.video())
                                : Store.makeThumb(oo.plain, oo.dataOff, oo.dataLen(), false));
                    } catch (Exception e) { Journal.add("preview not saved: " + e.getClass().getSimpleName()); }
                    if (it.video()) {
                        post(new Runnable() { public void run() {
                            if (!open()) { w.delete(); return; }
                            deletePlaying();
                            playing = w;
                            o = oo;
                            whole = w;
                            VideoView vv = new VideoView(MainActivity.this);
                            MediaController mc = new MediaController(MainActivity.this);
                            mc.setAnchorView(vv);
                            vv.setMediaController(mc);
                            vv.setVideoPath(w.getPath());
                            box.addView(vv, 0, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER));
                            box.removeView(iv);
                            if (play) vv.start();
                            ready(line, then);
                        }});
                    } else {
                        ImageDecoder.Source src = w != null ? ImageDecoder.createSource(w)
                                : ImageDecoder.createSource(ByteBuffer.wrap(oo.plain, oo.dataOff, oo.dataLen()).slice());
                        final Bitmap bm = ImageDecoder.decodeBitmap(src, new ImageDecoder.OnHeaderDecodedListener() {
                            public void onHeaderDecoded(ImageDecoder d, ImageDecoder.ImageInfo inf, ImageDecoder.Source sr) {
                                Size z = inf.getSize();
                                d.setTargetSampleSize(Math.max(1, Math.max(z.getWidth(), z.getHeight()) / 4096 + 1));
                            }
                        });
                        if (!open()) { if (w != null) w.delete(); return; }
                        post(new Runnable() { public void run() {
                            if (!open()) { if (w != null) w.delete(); return; }
                            if (w != null) { deletePlaying(); playing = w; }
                            o = oo;
                            whole = w;
                            iv.setTag(null); // a late preview must not replace the full image
                            iv.setImageBitmap(bm);
                            ready(line, then);
                        }});
                    }
                } catch (final Throwable e) {
                    if (f != null) f.delete();
                    if (!(e instanceof CancellationException)) failed(e, null);
                } finally { Arrays.fill(k, (byte) 0); }
            }});
        }

        void ready(String line, Runnable then) {
            loading = false;
            say(null, line, false);
            Runnable r = then != null ? then : after;
            after = null;
            if (r != null) r.run();
        }

        /** The exact PNG the cloud stores, on top of the photo; tap again to go back. Downloads it if needed. */
        void toggleCloudView() {
            final TextView label = (TextView) cloudView.getChildAt(1);
            if (noise != null) {
                box.removeView(noise);
                noise = null;
                label.setText(R.string.v_cloud);
                info.setText(infoBefore);
                info.setTextColor(INFO_TEXT);
                return;
            }
            final ImageView n = noise = new ImageView(MainActivity.this);
            n.setBackgroundColor(Color.BLACK);
            n.setScaleType(ImageView.ScaleType.FIT_CENTER);
            box.addView(n, new FrameLayout.LayoutParams(MATCH, MATCH));
            label.setText(R.string.v_my_photo);
            infoBefore = info.getText();
            say(n, png.exists() ? "" : s(R.string.v_downloading, ""), false);
            viewIo.execute(new Runnable() { public void run() {
                try {
                    if (!open()) return;
                    if (!png.exists()) {
                        cloud.download(it.id, png, progress(n));
                        st.trimBlobCache();
                    }
                    BitmapFactory.Options op = new BitmapFactory.Options();
                    op.inSampleSize = png.length() > (8 << 20) ? 4 : 1;
                    final Bitmap b = BitmapFactory.decodeFile(png.getPath(), op);
                    post(new Runnable() { public void run() {
                        if (!open() || noise != n) return;
                        n.setImageBitmap(b);
                        say(n, s(R.string.v_cloud_shown, cloud.name(), human(png.length())), false);
                    }});
                } catch (final Throwable e) {
                    if (!(e instanceof CancellationException)) failed(e, n);
                }
            }});
        }
    }

    /** Writes a decrypted copy to the phone's gallery: from memory (small files) or from the decrypted file. */
    void saveToPhone(final Store.Item it, final Vault.Opened o, final File whole) {
        viewIo.execute(new Runnable() { public void run() {
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, it.name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, it.mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, (it.video() ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES) + "/Cloakroll");
                v.put(MediaStore.MediaColumns.DATE_TAKEN, it.taken);
                Uri x = getContentResolver().insert(it.video() ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (x == null) throw new IOException("gallery refused the file");
                try (OutputStream out = getContentResolver().openOutputStream(x)) {
                    if (whole != null) try (InputStream in = new FileInputStream(whole)) { Cloud.copy(in, out, -1, null); }
                    else out.write(o.plain, o.dataOff, o.dataLen());
                } catch (Exception e) { getContentResolver().delete(x, null, null); throw e; } // no empty file in the gallery
                post(new Runnable() { public void run() { toast(s(R.string.saved, it.video() ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES)); } });
            } catch (final Exception e) { post(new Runnable() { public void run() { toast(s(R.string.save_failed, explain(e))); } }); }
        }});
    }

    void confirmDelete(Store.Item it) {
        askDelete(Collections.singletonList(it.id), s(R.string.delete_one_q), s(R.string.delete_one_msg, st.cloud().trashName()));
    }

    void closeViewer() { viewToken++; deletePlaying(); }

    /** Decrypted videos exist on disk only while you watch them (app-private cache). */
    void deletePlaying() { if (playing != null) { playing.delete(); playing = null; } }

    // ================================================================ settings

    void showSettings() {
        LinearLayout l = u.page();
        String fp = "";
        try { fp = Vault.sha256(st.key, 0, st.key.length).substring(0, 16); } catch (Exception ignored) { }
        LinearLayout top = u.card(l);
        LinearLayout head = u.hbox();
        head.addView(u.badge(Ui.SHIELD, u.accent, u.accentSoft, 48), new LinearLayout.LayoutParams(u.dp(48), u.dp(48)));
        LinearLayout t = u.vbox();
        t.setPadding(u.dp(14), 0, 0, 0);
        u.label(t, q(R.plurals.s_items_on, st.items.size(), cloudName()), 18, u.text, true);
        u.label(t, s(R.string.s_fp, fp), 13, u.muted, false);
        u.label(t, s(R.string.s_autolock), 13, u.muted, false);
        head.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1f));
        top.addView(head);

        u.section(l, s(R.string.sec_security).toUpperCase(getResources().getConfiguration().getLocales().get(0)));
        LinearLayout sec = u.card(l);
        sec.setPadding(u.dp(6), u.dp(4), u.dp(6), u.dp(4));
        if (st.reencrypting()) {
            int left = 0;
            String cur = prefs.getString("salt", "");
            for (Store.Item it : st.items) if (!cur.equals(it.salt)) left++;
            u.row(sec, Ui.KEY, s(R.string.pw_in_progress_t), q(R.plurals.pw_in_progress_d, left), null,
                    new View.OnClickListener() { public void onClick(View v) { startJob(SyncService.REENCRYPT); showGallery(); } });
        } else u.row(sec, Ui.KEY, s(R.string.change_pw_t), s(R.string.change_pw_d), null,
                new View.OnClickListener() { public void onClick(View v) { showChangePassword(); } });
        if (bioEnabled() || bioAvailable())
            u.row(sec, Ui.FINGER, s(R.string.bio_t), s(bioEnabled() ? R.string.on : R.string.off), u.toggle(bioEnabled()), new View.OnClickListener() { public void onClick(View v) {
                if (bioEnabled()) { disableBio(); showSettings(); } else enableBio();
            }});
        u.row(sec, Ui.EYE, s(R.string.screenshots_t), s(R.string.screenshots_d), u.toggle(st.allowScreenshots),
                new View.OnClickListener() { public void onClick(View v) {
                    st.allowScreenshots = !st.allowScreenshots;
                    if (st.allowScreenshots) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
                    else getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                    showSettings();
                }});
        u.row(sec, Ui.LOCK, s(R.string.lock_now), null, null, new View.OnClickListener() { public void onClick(View v) { st.lock(); st.changed(); } });

        u.section(l, s(R.string.storage_title).toUpperCase(getResources().getConfiguration().getLocales().get(0)));
        LinearLayout sto = u.card(l);
        sto.setPadding(u.dp(6), u.dp(4), u.dp(6), u.dp(4));
        if (st.moving()) u.row(sto, Ui.MOVE, s(R.string.move_t, cloudName()), q(R.plurals.move_left, prefs.getInt("move_left", 0), st.baseFor(prefs.getString("move_from", "")).name()), null,
                new View.OnClickListener() { public void onClick(View v) { startJob(SyncService.MOVE); showGallery(); } });
        else u.row(sto, st.base() instanceof Local ? Ui.PHONE : Ui.CLOUD, s(R.string.storage_now, cloudName()), s(R.string.storage_change_d), null,
                new View.OnClickListener() { public void onClick(View v) { changeStorage(); } });
        u.row(sto, Ui.SYNC, s(R.string.menu_sync, cloudName()), s(R.string.sync_d), null,
                new View.OnClickListener() { public void onClick(View v) { startSync(); showGallery(); } });
        if (st.status != null) u.row(sto, Ui.CHART, s(R.string.act_t), st.status, null,
                new View.OnClickListener() { public void onClick(View v) { showActivity(); } });
        final boolean auto = Backup.on(st);
        u.row(sto, Ui.IMAGE, s(R.string.auto_t), s(!auto ? R.string.auto_off_d : Backup.anyNetwork(st) ? R.string.auto_on_any_d : R.string.auto_on_d), u.toggle(auto), new View.OnClickListener() { public void onClick(View v) {
            if (auto) { Backup.turnOff(MainActivity.this, st); showSettings(); } else enableBackup();
        }});
        u.row(sto, Ui.SAVE, s(R.string.wa_t), waSummary(), null, new View.OnClickListener() { public void onClick(View v) { showWhatsApp(); } });
        if (Backup.allowed(this)) {
            long[] bytes = {0};
            final List<Uri> held = Backup.backedUp(this, st.items, bytes);
            if (!held.isEmpty()) u.row(sto, Ui.TRASH, s(R.string.free_t), s(R.string.free_d, held.size(), human(bytes[0])), null,
                    new View.OnClickListener() { public void onClick(View v) { deleteFromPhone(held, REQ_FREE); } });
        }
        u.row(sto, Ui.CHECK, s(R.string.selftest_t), s(R.string.selftest_d), null,
                new View.OnClickListener() { public void onClick(View v) { showSelfTest(); } });
        u.row(sto, Ui.CHART, s(R.string.stats_t), s(R.string.stats_d), null,
                new View.OnClickListener() { public void onClick(View v) { showStats(); } });
        List<Store.Item> bare = st.withoutPreview(st.items);
        if (!bare.isEmpty()) {
            long bytes = 0;
            for (Store.Item it : bare) bytes += Math.min(it.size, Store.CHUNK);
            u.row(sto, Ui.IMAGE, s(R.string.previews_t), s(R.string.previews_d, bare.size(), human(bytes)), null,
                    new View.OnClickListener() { public void onClick(View v) { startJob(SyncService.PREVIEWS); showGallery(); } });
        }
        final boolean smart = st.clip.on();
        u.row(sto, Ui.FILTER, s(R.string.clip_t), s(smart ? R.string.clip_on_d : R.string.clip_off_d), u.toggle(smart),
                new View.OnClickListener() { public void onClick(View v) {
                    new AlertDialog.Builder(MainActivity.this).setTitle(R.string.clip_t)
                            .setMessage(smart ? s(R.string.clip_off_q) : s(R.string.clip_on_q, human(Clip.modelBytes())))
                            .setPositiveButton(smart ? R.string.clip_turn_off : R.string.clip_turn_on, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                                prefs.edit().putBoolean("smart_search", !smart).apply();
                                if (smart) st.clip.remove(); else startJob(SyncService.INDEX);
                                showSettings();
                            }})
                            .setNegativeButton(R.string.cancel, null).show();
                }});
        if (st.base() instanceof Amazon && !st.reencrypting() && !st.moving())
            u.row(sto, Ui.CLOUD, s(R.string.reup_t), s(R.string.reup_d), null,
                    new View.OnClickListener() { public void onClick(View v) { startJob(SyncService.REUPLOAD); showGallery(); } });
        if (st.base() instanceof Local) {
            u.row(sto, Ui.FOLDER, s(R.string.local_change_t), s(R.string.local_change_d), null,
                    new View.OnClickListener() { public void onClick(View v) { pickFolder("vault"); } });
        } else {
            final boolean copying = st.keepsCopy();
            u.row(sto, Ui.PHONE, s(R.string.copy_t), s(copying ? R.string.copy_on_d : R.string.copy_off_d), u.toggle(copying), new View.OnClickListener() { public void onClick(View v) {
                if (!copying) { pickFolder("copy_settings"); return; }
                prefs.edit().putBoolean("local_copy", false).apply(); // the copies already made stay in the folder
                st.local.signOut();
                Journal.add("copy on the phone switched off");
                showSettings();
            }});
            u.row(sto, Ui.CLOUD, s(R.string.signout_t, cloudName()), s(R.string.signout_d), null, new View.OnClickListener() { public void onClick(View v) {
                new AlertDialog.Builder(MainActivity.this).setTitle(s(R.string.signout_q, cloudName()))
                        .setMessage(R.string.signout_msg)
                        .setPositiveButton(R.string.sign_out, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { signOut(); } })
                        .setNegativeButton(R.string.cancel, null).show();
            }});
        }

        u.section(l, s(R.string.sec_about).toUpperCase(getResources().getConfiguration().getLocales().get(0)));
        LinearLayout ab = u.card(l);
        ab.setPadding(u.dp(6), u.dp(4), u.dp(6), u.dp(4));
        u.row(ab, Ui.GLOBE, s(R.string.language), languageName(currentLanguage()), null,
                new View.OnClickListener() { public void onClick(View v) { chooseLanguage(); } });
        u.row(ab, Ui.SHIELD, s(R.string.about_row_t), s(R.string.about_row_d), null,
                new View.OnClickListener() { public void onClick(View v) { showAbout(); } });
        u.row(ab, Ui.SHIELD, s(R.string.privacy_t), s(R.string.privacy_d), null,
                new View.OnClickListener() { public void onClick(View v) { showPrivacy(); } });
        u.row(ab, Ui.IMAGE, s(R.string.tour_again), null, null,
                new View.OnClickListener() { public void onClick(View v) { tourPage = 0; showTour(); } });
        u.row(ab, Ui.LIST, s(R.string.log), s(R.string.log_d), null,
                new View.OnClickListener() { public void onClick(View v) { showLog(); } });
        if (!Config.DONATE_URL.isEmpty())
            u.row(ab, Ui.HEART, s(R.string.menu_support), s(R.string.support_d), null,
                    new View.OnClickListener() { public void onClick(View v) { openUrl(Config.DONATE_URL); } });
        if (!Config.SOURCE_URL.isEmpty())
            u.row(ab, Ui.CODE, s(R.string.source_t), s(R.string.source_d), null,
                    new View.OnClickListener() { public void onClick(View v) { openUrl(Config.SOURCE_URL); } });
        TextView foot = u.note(l, s(R.string.footer, version()));
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(u.dp(16), u.dp(20), u.dp(16), 0);
        final ScrollView sc = u.scroll(l);
        setScreen("settings", s(R.string.settings), null, Ui.BACK, sc);
        settingsScroll = sc;
        final int y = settingsY;
        sc.post(new Runnable() { public void run() { sc.scrollTo(0, y); } }); // back from a setting: where it was, not at the top
    }

    // ================================================================ WhatsApp backup

    /** "Last backup: 20 Dec 2026, 03:04 · 8.95 GB", or what to do. */
    String waSummary() {
        if (!WhatsApp.linked(st)) return s(R.string.wa_off_d);
        long bytes = 0;
        for (Store.Item it : st.waItems) bytes += it.size;
        long last = WhatsApp.last(st);
        return last == 0 ? s(R.string.wa_never) : s(R.string.wa_last_d, android.text.format.DateUtils.formatDateTime(this, last,
                android.text.format.DateUtils.FORMAT_SHOW_DATE | android.text.format.DateUtils.FORMAT_SHOW_TIME), human(bytes), st.waItems.size());
    }

    String freqName(int days) {
        int[] names = {R.string.wa_daily, R.string.wa_weekly, R.string.wa_monthly, R.string.wa_manual};
        for (int i = 0; i < WhatsApp.FREQS.length; i++) if (WhatsApp.FREQS[i] == days) return s(names[i]);
        return s(R.string.wa_daily);
    }

    /** Like WhatsApp's own backup screen: last backup, Back up, how often, mobile data, videos; and the way back in. */
    void showWhatsApp() {
        LinearLayout l = u.page();
        LinearLayout k = u.card(l);
        if (!WhatsApp.linked(st)) {
            u.heading(k, s(R.string.wa_t));
            u.body(k, s(R.string.wa_intro));
            u.button(l, s(R.string.wa_link), Ui.PRIMARY, new View.OnClickListener() { public void onClick(View v) { askWaLink(); } });
            if (!st.waItems.isEmpty()) u.button(l, s(R.string.wa_restore_t), Ui.TONAL, new View.OnClickListener() { public void onClick(View v) { askWaRestore(); } });
        } else {
            u.heading(k, s(R.string.wa_last_t));
            u.body(k, waSummary());
            u.note(k, s(R.string.wa_where, cloudName()));
            u.button(l, s(R.string.wa_now), Ui.PRIMARY, new View.OnClickListener() { public void onClick(View v) {
                startJob(SyncService.WA_BACKUP);
                showGallery();
            }});
            LinearLayout o = u.card(l);
            o.setPadding(u.dp(6), u.dp(4), u.dp(6), u.dp(4));
            u.row(o, Ui.SYNC, s(R.string.wa_freq_t), freqName(WhatsApp.freq(st)), null, new View.OnClickListener() { public void onClick(View v) { askWaFreq(); } });
            final boolean mobile = WhatsApp.mobile(st), videos = WhatsApp.videos(st);
            u.row(o, Ui.CLOUD, s(R.string.wa_mobile_t), null, u.toggle(mobile), new View.OnClickListener() { public void onClick(View v) {
                WhatsApp.setMobile(MainActivity.this, st, !mobile);
                showWhatsApp();
            }});
            long vbytes = 0;
            for (Store.Item it : st.waItems) if (WhatsApp.isVideo(it.name)) vbytes += it.size;
            u.row(o, Ui.IMAGE, s(R.string.wa_videos_t), videos ? s(R.string.wa_videos_on, human(vbytes)) : s(R.string.wa_videos_off), u.toggle(videos),
                    new View.OnClickListener() { public void onClick(View v) {
                        WhatsApp.setVideos(st, !videos);
                        showWhatsApp();
                    }});
            LinearLayout r = u.card(l);
            r.setPadding(u.dp(6), u.dp(4), u.dp(6), u.dp(4));
            u.row(r, Ui.SAVE, s(R.string.wa_restore_t), s(R.string.wa_restore_d), null, new View.OnClickListener() { public void onClick(View v) { askWaRestore(); } });
            u.row(r, Ui.FOLDER, s(R.string.wa_unlink_t), s(R.string.wa_unlink_d), null, new View.OnClickListener() { public void onClick(View v) {
                WhatsApp.unlink(MainActivity.this, st);
                showWhatsApp();
            }});
        }
        setScreen("whatsapp", s(R.string.wa_t), null, Ui.BACK, u.scroll(l));
    }

    void askWaFreq() {
        String[] names = new String[WhatsApp.FREQS.length];
        int cur = 0;
        for (int i = 0; i < names.length; i++) { names[i] = freqName(WhatsApp.FREQS[i]); if (WhatsApp.FREQS[i] == WhatsApp.freq(st)) cur = i; }
        new AlertDialog.Builder(this).setTitle(R.string.wa_freq_t).setSingleChoiceItems(names, cur, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
            d.dismiss();
            if (st.key == null) return;
            try { WhatsApp.setFreq(MainActivity.this, st, WhatsApp.FREQS[w]); } catch (Exception e) { toast(explain(e)); }
            showWhatsApp();
        }}).setNegativeButton(R.string.cancel, null).show();
    }

    /** Says what Cloakroll will read, then opens Android's folder picker right at WhatsApp's folder. */
    void askWaLink() {
        // a backup already in the vault (new phone, WhatsApp reinstalled): the first backup of this phone would replace it
        boolean held = !st.waItems.isEmpty();
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(R.string.wa_consent_t)
                .setMessage(s(R.string.wa_consent_d) + (held ? "\n\n" + s(R.string.wa_replace_d) : ""))
                .setPositiveButton(R.string.continue_, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { pickWa(false); } })
                .setNegativeButton(R.string.cancel, null);
        if (held) b.setNeutralButton(R.string.wa_restore_btn, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) { askWaRestore(); } });
        b.show();
    }

    void pickWa(boolean restore) {
        try {
            startActivityForResult(WhatsApp.picker(restore), restore ? REQ_WA_RESTORE : REQ_WA);
            picking = true;
        } catch (Exception e) { toast(s(R.string.no_folder_picker)); }
    }

    /** The folder came back from the picker: kept if it is WhatsApp's, then the first backup (or the restore) starts. */
    void waPicked(final boolean restore, final Uri tree) {
        if (tree == null) return;
        if (st.key == null) { toast(s(R.string.locked_toast)); return; }
        final byte[] k = st.key.clone();
        io.execute(new Runnable() { public void run() {
            boolean ok;
            try { ok = WhatsApp.link(MainActivity.this, st, tree, restore, k); }
            catch (Exception e) { Journal.add("whatsapp: folder not usable: " + e); ok = false; }
            finally { Arrays.fill(k, (byte) 0); }
            final boolean linked = ok;
            post(new Runnable() { public void run() {
                if (!linked) { toast(s(restore ? R.string.wa_bad_folder_restore : R.string.wa_bad_folder)); return; }
                if (st.key == null) return;
                startJob(restore ? SyncService.WA_RESTORE : SyncService.WA_BACKUP);
                showGallery(); // the banner shows how it goes
            }});
        }});
    }

    /** The steps, then the restore: into the connected folder, or one picked now (new phone, WhatsApp reinstalled). */
    void askWaRestore() {
        if (st.waItems.isEmpty()) { toast(s(R.string.wa_empty)); return; }
        long bytes = 0;
        for (Store.Item it : st.waItems) bytes += it.size;
        new AlertDialog.Builder(this).setTitle(R.string.wa_restore_t).setMessage(s(R.string.wa_restore_steps, human(bytes)))
                .setPositiveButton(R.string.wa_restore_btn, new DialogInterface.OnClickListener() { public void onClick(DialogInterface d, int w) {
                    io.execute(new Runnable() { public void run() {
                        final boolean there = WhatsApp.reachable(MainActivity.this, st);
                        post(new Runnable() { public void run() {
                            if (st.key == null) return;
                            if (!there) { toast(s(R.string.wa_pick_hint)); pickWa(true); return; }
                            startJob(SyncService.WA_RESTORE);
                            showGallery();
                        }});
                    }});
                }})
                .setNegativeButton(R.string.cancel, null).show();
    }

    /**
     * The figures behind the banner, refreshed every second: how far the job under way (or the last one) is, its speed,
     * how long each step has taken, and the connection in use.
     */
    void showActivity() {
        final Stats.Live l = st.stats.live;
        LinearLayout p = u.page();
        LinearLayout k = u.card(p);
        final TextView head = u.heading(k, "");
        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgressTintList(ColorStateList.valueOf(u.accent));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(u.line));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(MATCH, u.dp(6));
        bp.setMargins(0, u.dp(8), 0, u.dp(10));
        k.addView(bar, bp);
        final int[] names = {R.string.act_files, R.string.act_data, R.string.act_elapsed, R.string.act_left, R.string.act_now, R.string.act_avg};
        final TextView[] values = new TextView[names.length];
        for (int i = 0; i < names.length; i++) values[i] = pair(k, s(names[i]));
        final TextView stop = u.button(p, s(R.string.stop), Ui.TONAL, new View.OnClickListener() { public void onClick(View v) { askStop(); } });

        LinearLayout steps = u.card(p);
        u.heading(steps, s(R.string.act_steps));
        final int[] titles = {R.string.act_up, R.string.act_down, R.string.act_enc, R.string.act_dec}; // Stats.KINDS order
        final TextView[] step = new TextView[titles.length];
        for (int i = 0; i < titles.length; i++) step[i] = pair(steps, s(titles[i]));
        u.note(steps, s(R.string.act_steps_note));

        LinearLayout net = u.card(p);
        u.heading(net, s(R.string.act_net));
        final TextView netKind = u.body(net, ""), netLink = u.note(net, "");
        u.button(p, s(R.string.stats_t), Ui.TEXT, new View.OnClickListener() { public void onClick(View v) { showStats(); } });

        fillActivity = new Runnable() { public void run() {
            boolean running = st.jobRunning;
            head.setText(st.status == null ? s(R.string.act_idle) : st.status);
            bar.setVisibility(running && st.statusPct >= 0 ? View.VISIBLE : View.GONE);
            bar.setProgress(Math.max(0, st.statusPct));
            stop.setVisibility(running ? View.VISIBLE : View.GONE);
            long secs = l.elapsed() / 1000;
            values[0].setText(l.files == 0 ? "–" : l.file + " / " + l.files);
            values[1].setText(l.total == 0 ? "–" : s(R.string.live_bytes, human(l.moved), human(l.total)) + " (" + (100 * l.moved / Math.max(1, l.total)) + "%)");
            values[2].setText(l.began == 0 ? "–" : st.eta(secs));
            values[3].setText(running && l.eta >= 0 ? st.eta(l.eta) : "–");
            values[4].setText(running && l.rate > 0 ? s(R.string.live_rate, human((long) l.rate)) : "–");
            values[5].setText(l.moved > 0 && secs > 0 ? s(R.string.live_rate, human(l.moved / secs)) : "–");
            for (int i = 0; i < step.length; i++) {
                long b = l.bytes[i], ms = l.ms[i];
                ((View) step[i].getParent()).setVisibility(b > 0 ? View.VISIBLE : View.GONE);
                if (b > 0) step[i].setText(s(R.string.act_step_line, human(b), st.eta(Math.max(1, (ms + 500) / 1000)), human(b * 1000 / Math.max(1, ms))));
            }
            String[] c = connection();
            netKind.setText(c[0]);
            netLink.setText(c[1] == null ? "" : c[1]);
            netLink.setVisibility(c[1] == null ? View.GONE : View.VISIBLE);
        }};
        setScreen("activity", s(R.string.act_t), null, Ui.BACK, u.scroll(p));
        ui.removeCallbacks(activityTick);
        activityTick.run();
    }

    /** A "label        value" line of the Activity screen. Returns the value view. */
    TextView pair(LinearLayout parent, String name) {
        LinearLayout r = u.hbox();
        r.setPadding(0, u.dp(5), 0, u.dp(5));
        u.label(r, name, 14, u.muted, false).setLayoutParams(new LinearLayout.LayoutParams(0, WRAP, 1f));
        TextView v = u.label(r, "", 14, u.text, true);
        v.setGravity(Gravity.END);
        parent.addView(r, u.wide(0));
        return v;
    }

    /** Measured speeds and what they mean for typical files. */
    void showStats() {
        LinearLayout l = u.page();
        u.note(l, s(R.string.stats_note));
        LinearLayout k = u.card(l);
        k.setPadding(u.dp(6), u.dp(4), u.dp(6), u.dp(4));
        String[] titles = {s(R.string.stat_up, cloudName()), s(R.string.stat_down, cloudName()), s(R.string.stat_enc), s(R.string.stat_dec)};
        int[] icons = {Ui.CLOUD, Ui.SAVE, Ui.LOCK, Ui.KEY};
        for (int i = 0; i < Stats.KINDS.length; i++) {
            String kind = Stats.KINDS[i];
            long n = st.stats.count(kind);
            u.row(k, icons[i], titles[i], n == 0 ? s(R.string.stat_none)
                    : s(R.string.stat_line, human((long) st.stats.speed(kind)), human(st.stats.bytes(kind)), st.eta(st.stats.millis(kind) / 1000)), null, null);
        }
        LinearLayout e = u.card(l);
        u.heading(e, s(R.string.est_t));
        StringBuilder b = new StringBuilder();
        for (long size : new long[]{5L << 20, 100L << 20, 1L << 30}) {
            String add = st.eta(st.stats.seconds(size, Stats.ENC, Stats.UP)), open = st.eta(st.stats.seconds(size, Stats.DOWN, Stats.DEC));
            if (b.length() > 0) b.append("\n");
            b.append(s(R.string.est_line, human(size), add.isEmpty() ? "?" : add, open.isEmpty() ? "?" : open));
        }
        u.body(e, b.toString());
        u.note(e, s(R.string.est_note));
        u.button(l, s(R.string.stats_reset), Ui.TEXT, new View.OnClickListener() { public void onClick(View v) { st.stats.reset(); showStats(); } });
        setScreen("stats", s(R.string.stats_t), cloudName(), Ui.BACK, u.scroll(l));
    }

    void showAbout() {
        LinearLayout l = u.page();
        Cloud c = st.base();
        boolean phone = c instanceof Local;
        about(l, s(R.string.promise_t), s(R.string.promise_d, c.name()));
        about(l, s(R.string.where_t), (phone ? s(R.string.where_local, vaultPlace(), q(R.plurals.pngs, st.items.size()))
                : s(R.string.where_cloud, c.name(), vaultPlace(), q(R.plurals.pngs, st.items.size()))) + "\n"
                + (st.keepsCopy() ? s(R.string.where_copy) + "\n" : "")
                + s(R.string.where_folders) + "\n" + s(R.string.where_phone) + "\n"
                + s(by(R.string.where_signin_amazon, R.string.where_signin_od, R.string.where_signin_google, R.string.where_signin_local)) + "\n"
                + s(bioEnabled() ? R.string.where_key_bio : R.string.where_key) + (Backup.on(st) ? "\n" + s(R.string.where_key_auto) : ""));
        about(l, s(R.string.crypto_t), s(R.string.crypto_d, prefs.getString("salt", "")));
        about(l, s(R.string.recovery_t), s(R.string.recovery_d, c.name()));
        about(l, s(R.string.limits_t), s(R.string.limits_d) + "\n" + s(by(R.string.limits_amazon, R.string.limits_od, R.string.limits_google, R.string.limits_local)));
        setScreen("about", s(R.string.about_title), null, Ui.BACK, u.scroll(l));
    }

    void about(LinearLayout l, String title, String text) {
        LinearLayout k = u.card(l);
        u.heading(k, title);
        u.body(k, text);
    }

    // ================================================================ change password

    String duration(long secs) {
        if (secs < 90) return s(R.string.dur_min);
        if (secs < 90 * 60) return s(R.string.dur_mins, (int) Math.round(secs / 60.0));
        return s(R.string.dur_hours, (int) Math.round(secs / 3600.0));
    }

    void showChangePassword() {
        LinearLayout l = u.page();
        Cloud cloud = st.cloud();
        u.title(l, s(R.string.change_pw_t));
        long bytes = 0;
        for (Store.Item it : st.items) bytes += it.size;
        int n = st.items.size();
        if (n == 0) u.note(l, s(R.string.changepw_empty));
        else {
            long secs = st.stats.seconds(bytes, Stats.DOWN, Stats.DEC, Stats.ENC, Stats.UP); // as measured on this phone
            if (secs < 0) secs = 2 * bytes * 8 / 50_000_000L; // nothing measured yet: 50 Mbit/s both ways
            secs += n * 3L / 2; // about 1.5 s of requests per file
            LinearLayout w = u.notice(l, u.warnSoft);
            LinearLayout head = u.hbox();
            ImageView ic = new ImageView(this);
            ic.setImageDrawable(new Ui.Icon(Ui.ALERT, u.warn));
            head.addView(ic, new LinearLayout.LayoutParams(u.dp(22), u.dp(22)));
            u.label(head, s(R.string.cost_t), 16, u.text, true).setPadding(u.dp(10), 0, 0, 0);
            w.addView(head);
            u.body(w, s(R.string.cost_intro) + "\n" + q(R.plurals.cost_all, n, human(bytes), duration(secs)) + "\n"
                    + s(R.string.cost_rest, cloud.trashName(), s(by(R.string.cost_trash_amazon, R.string.cost_trash_od, R.string.cost_trash_google, R.string.cost_trash_local))));
        }
        LinearLayout k = u.card(l);
        final EditText cur = u.password(k, s(R.string.hint_current), null);
        final EditText p1 = u.password(k, s(R.string.hint_new), null);
        u.strength(p1, k);
        final EditText p2 = u.password(k, s(R.string.hint_repeat_new), null);
        final CheckBox ok = u.check(k, s(R.string.confirm_new));
        final TextView err = u.note(l, "");
        final TextView go = u.button(l, s(n == 0 ? R.string.change_btn : R.string.change_btn_reenc), Ui.PRIMARY, null);
        String blocked = prefs.getBoolean("restore_pending", false) ? s(R.string.blocked_restore, cloud.name())
                : st.busyJobs > 0 || st.jobRunning ? s(R.string.blocked_busy) : null;
        if (blocked != null) { go.setEnabled(false); err.setTextColor(u.bad); err.setText(blocked); }
        go.setOnClickListener(new View.OnClickListener() { public void onClick(final View btn) {
            final String c = cur.getText().toString(), a = p1.getText().toString(), b = p2.getText().toString();
            err.setTextColor(u.bad);
            if (a.length() < 10) { err.setText(R.string.err_new_short); return; }
            if (!a.equals(b)) { err.setText(R.string.err_new_mismatch); return; }
            if (a.equals(c)) { err.setText(R.string.err_same); return; }
            if (!ok.isChecked()) { err.setText(R.string.err_confirm_new); return; }
            if (st.busyJobs > 0 || st.jobRunning) { err.setText(R.string.blocked_busy); return; }
            final byte[] current = keyCopy();
            if (current == null) return;
            final boolean hadBio = bioEnabled();
            btn.setEnabled(false);
            err.setTextColor(u.muted);
            err.setText(R.string.checking_pw);
            io.execute(new Runnable() { public void run() {
                byte[] old = null, k = null;
                try {
                    old = Vault.deriveKey(c, st.salt());
                    if (!Arrays.equals(old, current)) throw new AEADBadTagException("wrong current password");
                    final byte[] salt = Vault.random(16);
                    k = Vault.deriveKey(a, salt);
                    st.changePassword(old, k, salt, Base64.encodeToString(Vault.seal(k, VERIFY.getBytes("UTF-8")), Base64.NO_WRAP));
                    st.backupFolders(k); // the folders file in the cloud is the first thing another phone opens: new key right away
                    Backup.rekey(st, k);
                    WhatsApp.rekey(st, k);
                    Journal.add("password changed; re-encrypting the files in the cloud");
                    post(new Runnable() { public void run() { // Store has already switched the open vault to the new key
                        disableBio();
                        startJob(SyncService.REENCRYPT);
                        toast(s(st.items.isEmpty() ? R.string.pw_changed : R.string.pw_changed_bg));
                        showSettings();
                        if (hadBio && bioAvailable()) enableBio();
                    }});
                } catch (final Throwable e) {
                    post(new Runnable() { public void run() {
                        btn.setEnabled(true);
                        err.setTextColor(u.bad);
                        err.setText(e instanceof AEADBadTagException ? s(R.string.wrong_current) : explain(e));
                    }});
                } finally {
                    Arrays.fill(current, (byte) 0);
                    if (old != null) Arrays.fill(old, (byte) 0);
                    if (k != null) Arrays.fill(k, (byte) 0);
                }
            }});
        }});
        setScreen("changepw", s(R.string.changepw_screen), null, Ui.BACK, u.scroll(l));
    }

    // ================================================================ privacy policy

    /** PRIVACY.md, put into the app by the build (res/raw/privacy.txt), shown as plain text. */
    void showPrivacy() {
        String text;
        try (InputStream in = getResources().openRawResource(R.raw.privacy)) { text = new String(Cloud.readAll(in), "UTF-8"); }
        catch (Exception e) { text = e.toString(); }
        text = text.replaceAll("(?m)^#+ ", "").replace("**", "").replaceAll("(?m)^- ", "• ").replaceAll("^\\*|\\*$", "").replaceAll("(?m)^\\*(.*)\\*$", "$1");
        LinearLayout l = u.page();
        LinearLayout k = u.card(l);
        u.body(k, text).setTextIsSelectable(true);
        setScreen("privacy", s(R.string.privacy_t), null, Ui.BACK, u.scroll(l));
    }

    // ================================================================ log

    void showLog() {
        LinearLayout l = u.page();
        u.note(l, s(R.string.log_note));
        LinearLayout k = u.card(l);
        final TextView t = u.label(k, Journal.text(), 12, u.text, false);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        u.button(l, s(R.string.copy_log), Ui.TONAL, new View.OnClickListener() { public void onClick(View v) {
            ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("Cloakroll log", Journal.text()));
            toast(s(R.string.log_copied));
        }});
        setScreen("log", s(R.string.log), null, Ui.BACK, u.scroll(l));
    }
}
