package com.intuition.updates;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Updates the app from its GitHub releases, with no account: the newest release whose tag is above the installed
 * version and that carries an APK and a SHA256SUMS.txt. The APK is checked against its checksum and against the
 * installed app (same package, version at least as high, same signing certificate) before Android's installer,
 * which asks the person to confirm, ever sees it.
 *
 * The repository comes from the manifest: {@code <meta-data android:name="com.intuition.updates.repo"
 * android:value="owner/name"/>}. A file {@code update-api.txt} in the app's external files folder may point the
 * check at a local test server (http://127.0.0.1 or http://10.0.2.2 only); a release it offers still has to pass
 * every check above.
 */
public final class Updater {
    public enum Status { IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, READY, INSTALLING, ERROR }

    public static final class Release {
        public String version, apkUrl, apkName, sumsUrl, notes;
        public long size;

        /**
         * The short summary at the top of the release notes: the lines above a standalone "---", markdown bullets
         * shown as "•". Notes without that line are shown whole, cut to a readable length.
         */
        public String highlights() {
            String body = notes == null ? "" : notes.replace("\r", "");
            String[] parts = body.split("(?m)^\\s*---\\s*$", 2);
            StringBuilder out = new StringBuilder();
            for (String line : parts[0].trim().split("\n")) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                t = t.replaceFirst("^[-*+]\\s+", "• ").replace("**", "").replace("`", "");
                if (out.length() > 0) out.append('\n');
                out.append(t);
            }
            if (out.length() > 500) {
                int cut = out.lastIndexOf("\n", 500);
                out.setLength(cut > 0 ? cut : 500);
                out.append("\n…");
            }
            return out.toString();
        }
    }

    public interface Listener { void onUpdateState(); }

    static final String TAG = "Updates";
    static final String ACTION_SKIP = "com.intuition.updates.SKIP";
    static final String ACTION_STATUS = "com.intuition.updates.STATUS";
    static final String EXTRA_VERSION = "version";
    static final int NOTIFICATION_ID = 7301;
    private static final int JOB_ID = 7301;
    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final long MINUTE = 60 * 1000;

    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final Handler main = new Handler(Looper.getMainLooper());

    public static volatile Status status = Status.IDLE;
    public static volatile String message = "";
    public static volatile Release offer;
    public static volatile int progress; // 0..100 while downloading
    private static volatile File downloaded;
    private static volatile long since; // when the status last changed or a download last moved
    private static volatile String requested; // the version the person tapped Update for
    private static volatile Intent confirm;   // Android's "Do you want to update this app?", while it waits
    private static final java.util.Set<Listener> listeners = new java.util.concurrent.CopyOnWriteArraySet<>();

    private Updater() {}

    /** Tells {@code l} about every change until {@link #clearListener}; any number of screens can listen at once. */
    public static void setListener(Listener l) { if (l != null) listeners.add(l); }

    public static void clearListener(Listener l) { listeners.remove(l); }

    /** true when one of the app's screens is in front, so Android lets it open the installer's confirmation. */
    static boolean onScreen() {
        android.app.ActivityManager.RunningAppProcessInfo i = new android.app.ActivityManager.RunningAppProcessInfo();
        android.app.ActivityManager.getMyMemoryState(i);
        return i.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
    }

    private static void set(Status s, String m) {
        since = SystemClock.elapsedRealtime();
        status = s;
        message = m;
        main.post(() -> { for (Listener l : listeners) l.onUpdateState(); });
    }

    /**
     * Puts the state back in line with the facts. Every entry point calls it first, so no state can outlive what it
     * describes: an offer for the version already installed is dropped, a download that went missing is offered
     * again, and a check, download or install that stopped answering is let go.
     */
    public static synchronized void reconcile(Context context) {
        Context c = context.getApplicationContext();
        Release r = offer;
        if (r != null && compareVersions(r.version, installedVersion(c)) <= 0) {
            forget(c);
            return;
        }
        long age = SystemClock.elapsedRealtime() - since;
        File f = downloaded;
        boolean haveFile = f != null && f.exists();
        switch (status) {
            case CHECKING:
                if (age > 2 * MINUTE) set(Status.ERROR, "The check stopped. Try again.");
                break;
            case DOWNLOADING:
                if (age > 2 * MINUTE) set(Status.ERROR, "The download stopped. Try again.");
                break;
            case INSTALLING:
                // Android's confirmation went away without an answer.
                if (age > 2 * MINUTE) {
                    confirm = null;
                    if (haveFile && r != null) set(Status.READY, "Version " + r.version + " is ready to install.");
                    else if (r != null) set(Status.AVAILABLE, "Version " + r.version + " is available.");
                    else forget(c);
                }
                break;
            case READY:
                if (!haveFile) {
                    if (r != null) set(Status.AVAILABLE, "Version " + r.version + " is available.");
                    else forget(c);
                }
                break;
            case AVAILABLE:
                if (r == null) forget(c);
                break;
            default:
                break;
        }
    }

    /** Back to nothing known: no offer, no download. */
    private static void forget(Context c) {
        offer = null;
        downloaded = null;
        requested = null;
        confirm = null;
        progress = 0;
        new File(c.getCacheDir(), "update.apk").delete();
        set(Status.IDLE, "");
    }

    /** true while a check, download or install is under way; a window opened now shows it rather than starting over. */
    public static boolean busy() {
        return status == Status.CHECKING || status == Status.DOWNLOADING || status == Status.INSTALLING;
    }

    /**
     * The person tapped Update: from here the update goes as far as it can with no other tap, whether or not the
     * window stays open: download, check, then Android's confirmation (or a notification offering it).
     */
    public static void request(Context context) {
        Context c = context.getApplicationContext();
        reconcile(c);
        Release r = offer;
        if (r == null) return;
        requested = r.version;
        switch (status) {
            case AVAILABLE:
            case ERROR:
            case IDLE:
            case UP_TO_DATE:
                download(c);
                break;
            case READY:
                install(c);
                break;
            case INSTALLING:
                showConfirm(c);
                break;
            default:
                break; // checking or downloading: it continues by itself
        }
    }

    /** true when the person asked for the offered version and hasn't turned it down since. */
    public static boolean requested() {
        Release r = offer;
        return r != null && r.version.equals(requested);
    }

    /** Puts Android's confirmation back in front of the person, or starts the install again if it's gone. */
    public static void showConfirm(Context context) {
        Context c = context.getApplicationContext();
        Intent i = confirm;
        if (i == null) { install(c); return; }
        try {
            c.startActivity(new Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            Log.w(TAG, "confirmation", e);
            install(c);
        }
    }

    // ---- facts about this app ----

    static String repo(Context c) {
        try {
            ApplicationInfo ai = c.getPackageManager().getApplicationInfo(c.getPackageName(), PackageManager.GET_META_DATA);
            return ai.metaData.getString("com.intuition.updates.repo");
        } catch (Exception e) {
            return null;
        }
    }

    static String appName(Context c) { return c.getApplicationInfo().loadLabel(c.getPackageManager()).toString(); }

    public static String installedVersion(Context c) {
        try {
            String v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            return v == null ? "0" : v;
        } catch (PackageManager.NameNotFoundException e) {
            return "0";
        }
    }

    private static long installedVersionCode(Context c) throws PackageManager.NameNotFoundException {
        return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode();
    }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("updates", Context.MODE_PRIVATE); }

    public static String skipped(Context c) { return prefs(c).getString("skipped", ""); }

    public static void skip(Context c, String version) {
        prefs(c).edit().putString("skipped", version).apply();
        c.getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
    }

    private static String apiRoot(Context c) {
        File dir = c.getExternalFilesDir(null);
        File f = dir == null ? null : new File(dir, "update-api.txt");
        if (f != null && f.exists()) {
            try (InputStream in = new FileInputStream(f)) {
                String root = new String(readAll(in), "UTF-8").trim();
                if (root.matches("http://(127\\.0\\.0\\.1|10\\.0\\.2\\.2|localhost)(:\\d+)?")) return root;
            } catch (IOException ignored) {}
        }
        return "https://api.github.com";
    }

    /** -1, 0 or 1. "v0.10" is above "v0.9"; anything after the numbers ("-debug") is ignored. */
    static int compareVersions(String a, String b) {
        String[] x = numbers(a), y = numbers(b);
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? parse(x[i]) : 0, q = i < y.length ? parse(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    private static String[] numbers(String v) {
        String s = v.replaceFirst("^[^0-9]*", "");
        int end = 0;
        while (end < s.length() && (Character.isDigit(s.charAt(end)) || s.charAt(end) == '.')) end++;
        s = s.substring(0, end);
        return s.isEmpty() ? new String[0] : s.split("\\.");
    }

    private static int parse(String s) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return 0; }
    }

    // ---- network ----

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(15000);
        h.setReadTimeout(30000);
        h.setRequestProperty("User-Agent", "SZ-app-updater");
        h.setInstanceFollowRedirects(true);
        return h;
    }

    private static String text(String url, String accept) throws IOException {
        HttpURLConnection h = open(url);
        h.setRequestProperty("Accept", accept);
        int code = h.getResponseCode();
        if (code != 200) throw new IOException("HTTP " + code);
        try (InputStream in = h.getInputStream()) { return new String(readAll(in), "UTF-8"); }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        return out.toByteArray();
    }

    /** The newest release above the installed version that can be installed, or null. Network: not on the main thread. */
    static Release newest(Context c) throws Exception {
        String repo = repo(c);
        if (repo == null) throw new IOException("no repository");
        JSONArray all = new JSONArray(text(apiRoot(c) + "/repos/" + repo + "/releases?per_page=20",
                "application/vnd.github+json"));
        String installed = installedVersion(c);
        Release best = null;
        for (int i = 0; i < all.length(); i++) {
            JSONObject r = all.getJSONObject(i);
            if (r.optBoolean("draft")) continue;
            String version = r.optString("tag_name").replaceFirst("^[^0-9]*", "");
            if (version.isEmpty() || compareVersions(version, installed) <= 0) continue;
            if (best != null && compareVersions(version, best.version) <= 0) continue;
            Release k = new Release();
            k.version = version;
            k.notes = r.optString("body", "");
            JSONArray assets = r.optJSONArray("assets");
            for (int j = 0; assets != null && j < assets.length(); j++) {
                JSONObject a = assets.getJSONObject(j);
                String name = a.optString("name");
                if (name.endsWith(".apk") && k.apkUrl == null) {
                    k.apkUrl = a.optString("browser_download_url");
                    k.apkName = name;
                    k.size = a.optLong("size");
                } else if (name.equals("SHA256SUMS.txt")) {
                    k.sumsUrl = a.optString("browser_download_url");
                }
            }
            if (k.apkUrl != null && k.sumsUrl != null) best = k;
        }
        return best;
    }

    // ---- the steps ----

    /** Looks for a newer release; the result is in {@link #status} and {@link #offer}. */
    public static void check(Context context) {
        Context c = context.getApplicationContext();
        reconcile(c);
        if (status == Status.DOWNLOADING || status == Status.INSTALLING) return;
        set(Status.CHECKING, "Checking for updates…");
        worker.execute(() -> {
            try {
                Release r = newest(c);
                prefs(c).edit().putLong("last_check", System.currentTimeMillis()).apply();
                offer = r;
                if (r == null) set(Status.UP_TO_DATE, "You have the newest version.");
                else set(Status.AVAILABLE, "Version " + r.version + " is available.");
            } catch (Exception e) {
                Log.w(TAG, "check failed", e);
                set(Status.ERROR, "Couldn't reach the update server. Check your connection and try again.");
            }
        });
    }

    /** Downloads the offered release and checks it; ends in READY or ERROR. */
    public static void download(Context context) {
        Context c = context.getApplicationContext();
        Release r = offer;
        if (r == null || status == Status.DOWNLOADING) return;
        progress = 0;
        set(Status.DOWNLOADING, "Downloading " + r.version + "…");
        worker.execute(() -> {
            File f = new File(c.getCacheDir(), "update.apk");
            try {
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                HttpURLConnection h = open(r.apkUrl);
                if (h.getResponseCode() != 200) throw new IOException("HTTP " + h.getResponseCode());
                long total = h.getContentLengthLong() > 0 ? h.getContentLengthLong() : r.size;
                try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(f)) {
                    byte[] buf = new byte[65536];
                    long done = 0;
                    int last = -1;
                    for (int n; (n = in.read(buf)) > 0; ) {
                        out.write(buf, 0, n);
                        sha.update(buf, 0, n);
                        done += n;
                        since = SystemClock.elapsedRealtime();
                        int p = total > 0 ? (int) (done * 100 / total) : 0;
                        if (p != last) { last = p; progress = p; set(Status.DOWNLOADING, "Downloading " + r.version + "…"); }
                    }
                }
                String got = hex(sha.digest());
                String expected = null;
                for (String line : text(r.sumsUrl, "text/plain, application/octet-stream").split("\n")) {
                    String[] parts = line.trim().split("\\s+\\*?");
                    if (parts.length >= 2 && parts[parts.length - 1].equals(r.apkName)) expected = parts[0].toLowerCase();
                }
                if (expected == null || !expected.equals(got)) {
                    f.delete();
                    set(Status.ERROR, "The download didn't match the published checksum, so it wasn't installed.");
                    return;
                }
                String wrong = checkPackage(c, f);
                if (wrong != null) {
                    f.delete();
                    set(Status.ERROR, wrong);
                    return;
                }
                downloaded = f;
                set(Status.READY, "Version " + r.version + " is ready to install.");
                if (r.version.equals(requested)) install(c);
            } catch (Exception e) {
                Log.w(TAG, "download failed", e);
                f.delete();
                set(Status.ERROR, "The download stopped. Check your connection and try again.");
            }
        });
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    /** null when the APK can replace this app; otherwise why not, in the person's words. */
    private static String checkPackage(Context c, File f) throws Exception {
        PackageManager pm = c.getPackageManager();
        PackageInfo p = pm.getPackageArchiveInfo(f.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
        PackageInfo me = pm.getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (p == null) return "The download isn't a valid app.";
        if (!c.getPackageName().equals(p.packageName)) return "The download is a different app, so it wasn't installed.";
        if (p.getLongVersionCode() < installedVersionCode(c)) return "The download is older than this version.";
        if (!signers(p).equals(signers(me)) || signers(me).isEmpty())
            return "The download isn't signed like this app, so Android couldn't install it over this one.";
        return null;
    }

    private static Set<String> signers(PackageInfo p) {
        Set<String> out = new HashSet<>();
        if (p.signingInfo == null) return out;
        Signature[] s = p.signingInfo.hasMultipleSigners() ? p.signingInfo.getApkContentsSigners()
                : p.signingInfo.getSigningCertificateHistory();
        if (s != null) for (Signature x : s) out.add(x.toCharsString());
        return out;
    }

    public static boolean canInstall(Context c) { return c.getPackageManager().canRequestPackageInstalls(); }

    /** Hands the checked APK to Android's installer, which asks the person to confirm. */
    public static void install(Context context) {
        Context a = context.getApplicationContext();
        File f = downloaded;
        Release r = offer;
        if (f == null || !f.exists()) { set(Status.ERROR, "The download is gone. Download the update again."); return; }
        if (!canInstall(a)) {
            // The window explains and opens the setting; if it isn't open, the notification brings it back.
            set(Status.READY, "Version " + (r == null ? "" : r.version) + " is ready to install.");
            if (!onScreen() && r != null) showReadyNotification(a, r);
            return;
        }
        set(Status.INSTALLING, "Waiting for you to confirm the update…");
        worker.execute(() -> {
            try {
                PackageInstaller pi = a.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(a.getPackageName());
                if (Build.VERSION.SDK_INT >= 31)
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
                int id = pi.createSession(params);
                try (PackageInstaller.Session s = pi.openSession(id)) {
                    try (InputStream in = new FileInputStream(f); OutputStream out = s.openWrite("app.apk", 0, f.length())) {
                        byte[] buf = new byte[65536];
                        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                        s.fsync(out);
                    }
                    Intent done = new Intent(a, UpdateReceiver.class).setAction(ACTION_STATUS);
                    PendingIntent pending = PendingIntent.getBroadcast(a, id, done,
                            PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0));
                    s.commit(pending.getIntentSender());
                }
            } catch (Exception e) {
                Log.w(TAG, "install failed", e);
                set(Status.ERROR, "Android couldn't start the update. Try again.");
            }
        });
    }

    static void installResult(Context c, Intent i) {
        int code = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        Release r = offer;
        if (code == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            set(Status.INSTALLING, "Waiting for you to confirm the update…");
            Intent ask = i.getParcelableExtra(Intent.EXTRA_INTENT);
            confirm = ask;
            if (ask != null) {
                // In front when the app is on screen; otherwise Android may hold it back, so a notification offers it.
                if (onScreen()) showConfirm(c);
                else if (r != null) showReadyNotification(c, r);
            }
        } else if (code == PackageInstaller.STATUS_SUCCESS) {
            // This runs in the freshly installed app: the update is done, nothing is pending any more.
            c.getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
            forget(c);
        } else if (code == PackageInstaller.STATUS_FAILURE_ABORTED) {
            // The person said no at Android's confirmation: wait for them to tap Install.
            requested = null;
            confirm = null;
            c.getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
            set(Status.READY, "The update wasn't installed. Tap Install when you're ready.");
        } else {
            confirm = null;
            Log.w(TAG, "installer: " + code + " " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
            set(Status.ERROR, "Android didn't install the update. Try again.");
        }
    }

    // ---- daily check and notification ----

    /** Call when the app starts: schedules the daily check, and checks now if the last one is a day old. */
    public static void onAppStart(Context context) {
        Context c = context.getApplicationContext();
        reconcile(c);
        // Updated since the last notification: it no longer applies.
        String notified = prefs(c).getString("notified", "");
        if (!notified.isEmpty() && compareVersions(notified, installedVersion(c)) <= 0) {
            c.getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
            prefs(c).edit().remove("notified").apply();
        }
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js.getPendingJob(JOB_ID) == null) {
            js.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(c, UpdateJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(DAY)
                    .setPersisted(true)
                    .build());
        }
        if (System.currentTimeMillis() - prefs(c).getLong("last_check", 0) > DAY - 60 * 60 * 1000) {
            worker.execute(() -> notifyIfNewer(c));
        }
    }

    /** Background check: a notification when a release newer than this one exists and wasn't skipped. */
    static void notifyIfNewer(Context c) {
        reconcile(c);
        try {
            Release r = newest(c);
            prefs(c).edit().putLong("last_check", System.currentTimeMillis()).apply();
            if (r == null || r.version.equals(skipped(c))) return;
            if (status == Status.IDLE || status == Status.UP_TO_DATE || status == Status.ERROR
                    || status == Status.AVAILABLE) {
                offer = r;
                set(Status.AVAILABLE, "Version " + r.version + " is available.");
            }
            showNotification(c, r);
        } catch (Exception e) {
            Log.w(TAG, "daily check failed", e);
        }
    }

    private static void showNotification(Context c, Release r) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("updates", "Updates", NotificationManager.IMPORTANCE_DEFAULT));
        PendingIntent open = PendingIntent.getActivity(c, 1,
                new Intent(c, UpdateActivity.class).putExtra(UpdateActivity.EXTRA_DOWNLOAD, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent skip = PendingIntent.getBroadcast(c, 2,
                new Intent(c, UpdateReceiver.class).setAction(ACTION_SKIP).putExtra(EXTRA_VERSION, r.version),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String highlights = r.highlights();
        String summary = highlights.isEmpty() ? "Tap to update. You have " + installedVersion(c) + "."
                : highlights;
        Notification n = new Notification.Builder(c, "updates").setGroup("updates")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(appName(c) + " " + r.version + " is available")
                .setContentText(summary.replace('\n', ' '))
                .setStyle(new Notification.BigTextStyle().bigText(summary))
                .setContentIntent(open)
                .setAutoCancel(true)
                .addAction(new Notification.Action.Builder(null, "Update", open).build())
                .addAction(new Notification.Action.Builder(null, "Skip this version", skip).build())
                .build();
        nm.notify(NOTIFICATION_ID, n);
        prefs(c).edit().putString("notified", r.version).apply();
    }

    /** "<App> <version> is ready to install": opens Android's confirmation, or the window when it needs the person. */
    /** The app isn't on screen when the update is ready: a tap opens the update window, which goes on with it. */
    private static void showReadyNotification(Context c, Release r) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("updates", "Updates", NotificationManager.IMPORTANCE_DEFAULT));
        PendingIntent open = PendingIntent.getActivity(c, 5, new Intent(c, UpdateActivity.class)
                        .putExtra(UpdateActivity.EXTRA_INSTALL, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(NOTIFICATION_ID, new Notification.Builder(c, "updates").setGroup("updates")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(appName(c) + " " + r.version + " is ready to install")
                .setContentText("Tap to install.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build());
    }

    static boolean metered(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        return cm != null && cm.isActiveNetworkMetered();
    }
}
