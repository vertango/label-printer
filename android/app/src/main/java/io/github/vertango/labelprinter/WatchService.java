package io.github.vertango.labelprinter;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Environment;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Watches the Downloads folder and prints new shipping label PDFs as soon as they arrive.
 * Only reads new PDFs in Downloads; nothing leaves the device except the label going to the printer.
 */
public class WatchService extends Service {
    public static final String ACTION_PAUSE = "io.github.vertango.labelprinter.PAUSE";
    public static final String ACTION_PRINT_FILE = "io.github.vertango.labelprinter.PRINT_FILE";
    public static final String EXTRA_PATH = "path";
    public static final String ACTION_PRINT_NOW = "io.github.vertango.labelprinter.PRINT_NOW";
    static final int WAIT_ROUNDS = 6;            // up to 6 minutes
    private static volatile boolean printNow;
    /** Labels held because Outlet couldn't be reached (path → times tried), and ones you chose to print without a SKU. */
    private static final java.util.Map<String, Integer> held = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<String> withoutSku = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static final int AUTO_RETRIES = 5; // every 2 minutes, about 10 minutes in all
    public static final String ACTION_PRINT_WITHOUT_SKU = "io.github.vertango.labelprinter.PRINT_WITHOUT_SKU";
    static final String CH_RUN = "watching", CH_EVENTS = "events";
    static final int NOTE_RUN = 1;
    static final Pattern LABEL_NAME = Pattern.compile(
            "(?i)(label|postage|shipping|royal.?mail|click.?(and|&|n)?.?drop|ebay|evri|hermes|parcel|dpd|yodel|amazon|shopify|despatch|dispatch)");

    static final Pattern SKU_LIST_NAME = Pattern.compile("(?i)label-printer-sku-list.*\\.json");
    private Prefs prefs;
    private HandlerThread thread;
    private Handler handler;
    private final ExecutorService printing = Executors.newSingleThreadExecutor();
    private FileObserver observer;
    private long startedAt;
    private final Map<String, Long> sizes = new HashMap<>();
    private final Set<String> handled = new HashSet<>();
    private boolean watching;
    private int nextEventId = 100;

    public static boolean canRun(Context c) {
        boolean bt = Build.VERSION.SDK_INT < 31 || ContextCompat.checkSelfPermission(c, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        return bt && canReadDownloads(c);
    }
    /** Enough to print a file someone shares with the app (no Downloads access needed). */
    public static boolean canPrint(Context c) {
        return Build.VERSION.SDK_INT < 31 || ContextCompat.checkSelfPermission(c, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }
    public static boolean canReadDownloads(Context c) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return ContextCompat.checkSelfPermission(c, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }
    public static void start(Context c) {
        ContextCompat.startForegroundService(c, new Intent(c, WatchService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CH_RUN, "Watching Downloads", NotificationManager.IMPORTANCE_LOW));
            nm.createNotificationChannel(new NotificationChannel(CH_EVENTS, "Skipped files and problems", NotificationManager.IMPORTANCE_DEFAULT));
        }
        thread = new HandlerThread("downloads-watch");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        try {
            ServiceCompat.startForeground(this, NOTE_RUN, running("Watching Downloads for labels"),
                    Build.VERSION.SDK_INT >= 29 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE : 0);
        } catch (Exception e) {
            prefs.log("Couldn't start: " + e.getMessage());
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_PRINT_NOW.equals(action)) { printNow = true; return START_STICKY; }
        if (ACTION_PAUSE.equals(action)) {
            prefs.enabled(false);
            prefs.log("Auto-print paused");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_PRINT_FILE.equals(action) ? !canPrint(this) : !canRun(this)) {
            prefs.log("Auto-print needs Nearby devices and file access — open Label Auto-print");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_PRINT_WITHOUT_SKU.equals(action)) {
            String p = intent.getStringExtra(EXTRA_PATH);
            if (p != null) { withoutSku.add(p); held.remove(p); }
            action = ACTION_PRINT_FILE;
        }
        if (ACTION_PRINT_FILE.equals(action)) {
            String path = intent.getStringExtra(EXTRA_PATH);
            if (path != null) printing.execute(() -> {
                process(new File(path), true, 0);
                if (!prefs.enabled()) stopSelf();
            });
        }
        if (!watching && prefs.enabled()) startWatching();
        else if (!prefs.enabled() && !ACTION_PRINT_FILE.equals(action)) stopSelf();
        return START_STICKY;
    }

    private File downloads() { return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS); }

    @SuppressWarnings("deprecation")
    private void startWatching() {
        watching = true;
        startedAt = System.currentTimeMillis();
        File dir = downloads();
        File[] now = dir.listFiles();
        if (now != null) for (File f : now) handled.add(key(f)); // don't print what's already there
        prefs.log("Watching " + dir.getName() + " for labels");
        observer = new FileObserver(dir.getPath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO | FileObserver.CREATE) {
            @Override public void onEvent(int event, String path) { handler.postDelayed(WatchService.this::scan, 300); }
        };
        observer.startWatching();
        handler.post(this::poll);
    }

    private void poll() {
        if (!watching) return;
        // Check often while the screen is on (when downloads happen); hardly at all while it's off,
        // to save battery. New files also wake it straight away when Android reports them.
        android.os.PowerManager pm = getSystemService(android.os.PowerManager.class);
        boolean awake = pm == null || pm.isInteractive();
        if (awake) scan();
        handler.postDelayed(this::poll, awake ? 1500 : 30000);
    }

    private static String key(File f) { return f.getAbsolutePath() + "|" + f.length() + "|" + f.lastModified(); }

    /** New PDFs, once their size has stopped changing (the download has finished). */
    private void scan() {
        File[] files = downloads().listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            String low = name.toLowerCase();
            if (!f.isFile() || name.startsWith(".") || low.endsWith(".crdownload") || low.endsWith(".tmp")) continue;
            String k = key(f);
            if (handled.contains(k)) continue;
            if (f.lastModified() < startedAt - 5000) { handled.add(k); continue; }
            if (SKU_LIST_NAME.matcher(name).matches()) {
                Long seen = sizes.get(k);
                if (seen == null || seen != f.length()) { sizes.put(k, f.length()); continue; }
                handled.add(k); sizes.remove(k);
                int n = SkuList.importFrom(this, f);
                prefs.log(n >= 0 ? "SKU list updated: " + n + " listings" : "Couldn't read " + name);
                if (n >= 0) update("SKU list updated: " + n + " listings");
                continue;
            }
            // eBay's downloads can be named like "5ce967e7-…" with no ".pdf", so look inside the file.
            if (!low.endsWith(".pdf") && f.length() > 0 && !isPdf(f) && !(low.endsWith(".zpl") || LabelBuilder.isZpl(f))) { handled.add(k); continue; }
            long len = f.length();
            Long before = sizes.get(k);
            if (len > 0 && before != null && before == len) {
                handled.add(k);
                sizes.remove(k);
                printing.execute(() -> process(f, false, 0));
            } else {
                sizes.put(k, len);
            }
        }
    }

    private LabelBuilder.Result buildPdf(File f, boolean force) throws Exception {
        try (PdfPages pdf = new PdfPages(f)) {
            String rule = prefs.rule();
            boolean named = LABEL_NAME.matcher(f.getName()).find();
            return LabelBuilder.build(this, f, pdf, prefs, (n, labelSized) ->
                    force || Prefs.RULE_ALL.equals(rule) || labelSized || (Prefs.RULE_NAMED.equals(rule) && named));
        }
    }

    static final int NOTE_WAIT = 2;
    private void waiting(String name, int missing, long until) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        String by = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.UK).format(new java.util.Date(until));
        Intent now = new Intent(this, WatchService.class).setAction(ACTION_PRINT_NOW);
        nm.notify(NOTE_WAIT, new NotificationCompat.Builder(this, CH_EVENTS)
                .setSmallIcon(R.drawable.ic_stat_print)
                .setContentTitle("Waiting for SKUs from Outlet")
                .setContentText(missing + " label" + (missing == 1 ? "" : "s") + " in " + name + " — prints by " + by)
                .setOngoing(true).setOnlyAlertOnce(true)
                .addAction(0, "Print now", serviceIntent(3, now))
                .build());
    }
    private void cancelWaiting() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTE_WAIT);
    }

    private static boolean isPdf(File f) {
        byte[] head = new byte[5];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            return in.read(head) == 5 && head[0] == '%' && head[1] == 'P' && head[2] == 'D' && head[3] == 'F' && head[4] == '-';
        } catch (Exception e) { return false; }
    }

    private void process(File f, boolean force, int attempt) {
        String name = f.getName();
        if (attempt == 0) prefs.log("New download: " + name);
        List<byte[]> jobs;
        LabelBuilder.Result built;
        if (!isPdf(f) && LabelBuilder.isZpl(f)) { // ZPL label file (e.g. Evri): always labels
            try { built = LabelBuilder.buildZpl(f, prefs); jobs = built.jobs; }
            catch (Exception e) {
                prefs.log("Couldn't read " + name + " (ZPL)");
                event("Couldn't read " + name, "The label file couldn't be read.", null);
                return;
            }
        } else if (!isPdf(f)) { // a picture (PNG / JPG)
            try { built = LabelBuilder.buildImage(f, prefs); jobs = built.jobs; }
            catch (Exception e) {
                prefs.log("Couldn't open " + name);
                event("Couldn't open " + name, "It isn't a PDF or a picture the app can read.", null);
                return;
            }
        } else try {
            built = buildPdf(f, force);
            // A label bought a moment ago: ask Outlet to read the newest orders now, then look again.
            // If Outlet can't be reached, try again for about a minute, then hold the label (it is
            // never printed without its SKU unless you choose "Print without SKU").
            String path = f.getAbsolutePath();
            boolean noHold = withoutSku.remove(path);
            if (built.missingWorth > 0 && prefs.skuStamp() && OrderList.canAsk(this) && !noHold) {
                int before = built.missingWorth;
                printNow = false;
                prefs.log("Asked Outlet for new orders: " + before + " SKU" + (before == 1 ? "" : "s") + " not there yet (" + name + ")");
                waiting(name, before, System.currentTimeMillis() + 120_000L);
                boolean ok = false;
                int[] pauses = {0, 15, 30};
                for (int p : pauses) {
                    for (int s2 = 0; s2 < p && !printNow; s2++) Thread.sleep(1000);
                    if (printNow) break;
                    if (OrderList.askOutlet(this)) { ok = true; break; }
                    prefs.log("Outlet didn't answer — trying again");
                }
                if (ok) for (int tries = 0; tries < 3 && !printNow; tries++) {
                    if (tries > 0) Thread.sleep(5000);
                    OrderList.refresh(this);
                    built = buildPdf(f, force);
                    if (built.missingWorth == 0) break;
                }
                cancelWaiting();
                if (ok) {
                    held.remove(path);
                    prefs.log("Outlet checked: " + (before - built.missingWorth) + " of " + before + " SKUs found");
                } else if (!printNow) {
                    int times = held.merge(path, 1, Integer::sum);
                    prefs.log("Held " + name + ": Outlet couldn't be reached" + (times <= AUTO_RETRIES ? " — trying again in 2 minutes" : ""));
                    held(name, f, times <= AUTO_RETRIES);
                    if (times <= AUTO_RETRIES) handler.postDelayed(() -> printing.execute(() -> process(f, true, 0)), 120_000L);
                    else held.remove(path);
                    return;
                }
            }
            held.remove(path);
            cancelHeld(path);
            // Optional extra wait (Auto-print settings), off by default.
            if (built.missingWorth > 0 && prefs.waitForSku() && prefs.skuStamp()) {
                printNow = false;
                long until = System.currentTimeMillis() + WAIT_ROUNDS * 60_000L;
                prefs.log("Waiting for Outlet: " + built.missingWorth + " SKU" + (built.missingWorth == 1 ? "" : "s") + " not there yet (" + name + ")");
                for (int round = 1; round <= WAIT_ROUNDS && built.missingWorth > 0 && !printNow; round++) {
                    waiting(name, built.missingWorth, until);
                    for (int s = 0; s < 60 && !printNow; s++) Thread.sleep(1000);
                    if (printNow) break;
                    OrderList.refresh(this);
                    built = buildPdf(f, force);
                }
                cancelWaiting();
            }
            jobs = built.jobs;
        } catch (Exception e) {
            if (attempt < 3) { // maybe still being written
                handler.postDelayed(() -> printing.execute(() -> process(f, force, attempt + 1)), 2000);
                return;
            }
            prefs.log("Couldn't open " + name);
            event("Couldn't open " + name, "It may not be a normal PDF.", null);
            return;
        }
        if (built.byTracking) prefs.lastTracking(String.join(",", built.trackingSeen));
        if (built.slipsSkipped > 0 || !built.stamps.isEmpty()) {
            StringBuilder sk = new StringBuilder();
            for (String st : built.stamps) sk.append(sk.length() > 0 ? ", " : "").append(st.isEmpty() ? "no SKU found" : st.trim().isEmpty() ? "no SKU on this order (left blank)" : st);
            prefs.log((built.slipsSkipped > 0 ? "Labels only (" + built.slipsSkipped + " packing slip" + (built.slipsSkipped == 1 ? "" : "s") + " not printed). " : "")
                    + (prefs.skuStamp() ? "SKU: " + sk + (SkuList.summary(this) == null && !OrderList.linked(this) ? " — link Outlet Analytics in Auto-print settings" : "") : "SKU printing is off")
                    + (!built.refsSeen.isEmpty() && sk.indexOf("no SKU found") >= 0
                        ? " (by order number: " + String.join(", ", built.refsSeen) + ")" : "")
                    + (built.byTracking && sk.indexOf("no SKU found") >= 0
                        ? " (by tracking number: read " + built.trackingRead + " of " + built.trackingSeen.size() + " barcodes: "
                          + String.join(", ", built.trackingSeen) + ". Outlet gets new orders within about 5 minutes; check again from Recent)" : ""));
        }
        if (jobs.isEmpty()) {
            prefs.log("Skipped " + name + " (doesn't look like a label)");
            event("Skipped " + name, "It doesn't look like a shipping label. Tap Print anyway to print it.", f);
            return;
        }
        update("Printing " + name + "…");
        try {
            PrinterLink.print(this, prefs, jobs);
            prefs.addPrinted(jobs.size());
            prefs.lastFile(f.getAbsolutePath());
            prefs.log("Printed " + jobs.size() + " label" + (jobs.size() == 1 ? "" : "s") + " from " + name);
            update("Printed " + name);
        } catch (Exception e) {
            prefs.log("Couldn't print " + name + ": " + e.getMessage());
            update("Watching Downloads for labels");
            event("Couldn't print " + name, e.getMessage(), f);
        }
    }

    private PendingIntent openSettings() {
        return PendingIntent.getActivity(this, 0, new Intent(this, AutoPrintActivity.class), PendingIntent.FLAG_IMMUTABLE);
    }
    private PendingIntent serviceIntent(int code, Intent i) {
        return Build.VERSION.SDK_INT >= 26
                ? PendingIntent.getForegroundService(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                : PendingIntent.getService(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification running(String text) {
        Intent pause = new Intent(this, WatchService.class).setAction(ACTION_PAUSE);
        int today = prefs.todayCount();
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CH_RUN)
                .setSmallIcon(R.drawable.ic_stat_print)
                .setContentTitle("Label auto-print is on · today: " + today + " label" + (today == 1 ? "" : "s"))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openSettings())
                .addAction(0, "Pause", serviceIntent(1, pause));
        String last = prefs.lastFile();
        if (last != null && new File(last).exists()) {
            Intent again = new Intent(this, WatchService.class).setAction(ACTION_PRINT_FILE).putExtra(EXTRA_PATH, last);
            b.addAction(0, "Reprint last", serviceIntent(2, again));
        }
        return b.build();
    }
    private void update(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTE_RUN, running(text));
    }
    /** One notice per held label, with "Try again" and "Print without SKU". */
    private void held(String name, File f, boolean willRetry) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        int id = 5000 + (f.getAbsolutePath().hashCode() & 0xfff);
        String text = "Outlet couldn't be reached, so the SKU isn't known yet. "
                + (willRetry ? "The app will try again every 2 minutes." : "Check the internet connection, then tap Try again.");
        Intent again = new Intent(this, WatchService.class).setAction(ACTION_PRINT_FILE).putExtra(EXTRA_PATH, f.getAbsolutePath());
        Intent plain = new Intent(this, WatchService.class).setAction(ACTION_PRINT_WITHOUT_SKU).putExtra(EXTRA_PATH, f.getAbsolutePath());
        nm.notify(id, new NotificationCompat.Builder(this, CH_EVENTS)
                .setSmallIcon(R.drawable.ic_stat_print)
                .setContentTitle("Label held: " + name)
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setOnlyAlertOnce(true)
                .setContentIntent(openSettings())
                .addAction(0, "Try again", serviceIntent(id, again))
                .addAction(0, "Print without SKU", serviceIntent(id + 0x1000, plain))
                .build());
    }
    private void cancelHeld(String path) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(5000 + (path.hashCode() & 0xfff));
    }
    private void event(String title, String text, File printAnyway) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        int id = nextEventId++;
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CH_EVENTS)
                .setSmallIcon(R.drawable.ic_stat_print)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openSettings());
        if (printAnyway != null) {
            Intent i = new Intent(this, WatchService.class).setAction(ACTION_PRINT_FILE).putExtra(EXTRA_PATH, printAnyway.getAbsolutePath());
            b.addAction(0, "Print anyway", serviceIntent(id, i));
        }
        nm.notify(id, b.build());
    }

    @Override public void onDestroy() {
        watching = false;
        if (observer != null) observer.stopWatching();
        handler.removeCallbacksAndMessages(null);
        thread.quitSafely();
        printing.shutdown();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
