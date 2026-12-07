package com.intuition.updates;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * The update window: what's new in the newer version, then Update, Skip this version or Later. Built from
 * framework widgets on a dialog theme so it looks at home in any app that uses it.
 */
public class UpdateActivity extends Activity implements Updater.Listener {
    /** Set by the notification's Update: start downloading at once (unless on mobile data). */
    public static final String EXTRA_DOWNLOAD = "download";
    /** Set by the "ready to install" notification: bring up Android's confirmation at once. */
    public static final String EXTRA_INSTALL = "install";

    private TextView title, current, highlights, status, permission;
    private ProgressBar bar;
    private LinearLayout buttons;
    private boolean autoStart, justCreated = true;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        int p = dp(22);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(p, p, p, dp(8));

        title = new TextView(this);
        title.setTextSize(20);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        col.addView(title);
        current = small();
        col.addView(current);

        highlights = new TextView(this);
        highlights.setTextSize(15);
        highlights.setLineSpacing(dp(3), 1f);
        ScrollView notes = new ScrollView(this);
        notes.addView(highlights);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        np.topMargin = dp(14);
        col.addView(notes, np);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = dp(14);
        col.addView(bar, bp);
        status = small();
        col.addView(status);
        permission = small();
        permission.setText("Android needs your OK before " + Updater.appName(this) + " can install its own updates. "
                + "Tap Allow, turn on \"Allow from this source\", then come back here.");
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pp.topMargin = dp(10);
        col.addView(permission, pp);

        buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.END);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.topMargin = dp(12);
        col.addView(buttons, rp);
        setContentView(col);
        getWindow().setLayout(Math.min(getResources().getDisplayMetrics().widthPixels * 9 / 10, dp(460)),
                ViewGroup.LayoutParams.WRAP_CONTENT);

        // The notification's Update: start at once (on mobile data the button shows the size first).
        autoStart = b == null && getIntent().getBooleanExtra(EXTRA_DOWNLOAD, false);
        Updater.setListener(this);
        Updater.onAppStart(this);
        // Opening the window always asks again, unless an update is already on its way or downloaded.
        Updater.reconcile(this);
        if (!(b == null && installFrom(getIntent())) && !Updater.busy() && Updater.status != Updater.Status.READY)
            Updater.check(this);
        onUpdateState();
    }

    /** The window was still open behind the notification the person tapped. */
    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        installFrom(i);
    }

    /** From the "ready to install" notification: go on to Android's confirmation. */
    private boolean installFrom(Intent i) {
        if (!i.getBooleanExtra(EXTRA_INSTALL, false)) return false;
        i.removeExtra(EXTRA_INSTALL);
        if (Updater.status != Updater.Status.READY && Updater.status != Updater.Status.INSTALLING) return false;
        Updater.request(this);
        return true;
    }

    @Override protected void onResume() {
        super.onResume();
        Updater.setListener(this);
        Updater.reconcile(this);
        // Back on a window left open: the earlier answer may no longer be true, so ask again.
        if (!justCreated && !Updater.busy() && Updater.status != Updater.Status.READY) Updater.check(this);
        justCreated = false;
        // Back from the "install unknown apps" setting, or the window rebuilt: carry on with what was asked.
        if (Updater.status == Updater.Status.READY && Updater.requested() && Updater.canInstall(this))
            Updater.install(this);
        onUpdateState();
    }

    @Override protected void onPause() {
        Updater.clearListener(this);
        super.onPause();
    }

    /** The person asked for the update: the updater takes it as far as it can go without another tap. */
    private void proceed() {
        Updater.request(this);
    }

    @Override public void onUpdateState() {
        Updater.Status s = Updater.status;
        Updater.Release r = Updater.offer;
        String app = Updater.appName(this);
        String mine = Updater.installedVersion(this);

        if (r != null) {
            title.setText(app + " " + r.version);
            current.setText("You have " + mine + ".");
            String h = r.highlights();
            highlights.setText(h.isEmpty() ? "This version has no notes." : h);
            highlights.setVisibility(View.VISIBLE);
        } else {
            title.setText(app + " " + mine);
            current.setText("");
            highlights.setVisibility(View.GONE);
        }
        current.setVisibility(current.getText().length() == 0 ? View.GONE : View.VISIBLE);

        boolean showStatus = s != Updater.Status.AVAILABLE && s != Updater.Status.IDLE;
        status.setText(Updater.message);
        status.setVisibility(showStatus ? View.VISIBLE : View.GONE);
        bar.setVisibility(s == Updater.Status.DOWNLOADING ? View.VISIBLE : View.GONE);
        bar.setProgress(Updater.progress);
        boolean needsOk = s == Updater.Status.READY && !Updater.canInstall(this);
        permission.setVisibility(needsOk ? View.VISIBLE : View.GONE);

        if (s == Updater.Status.AVAILABLE && autoStart && !Updater.metered(this)) {
            autoStart = false;
            proceed();
            return;
        }

        buttons.removeAllViews();
        switch (s) {
            case AVAILABLE: {
                String label = "Update";
                if (Updater.metered(this) && r != null && r.size > 0)
                    label = String.format(java.util.Locale.ROOT, "Update (%.1f MB)", r.size / 1e6);
                button("Skip this version", v -> { Updater.skip(this, r.version); finish(); });
                button("Later", v -> finish());
                button(label, v -> proceed());
                break;
            }
            case INSTALLING:
                button("Close", v -> finish());
                button("Install", v -> Updater.showConfirm(this));
                break;
            case DOWNLOADING:
            case CHECKING:
                button("Close", v -> finish());
                break;
            case READY:
                button("Later", v -> finish());
                if (needsOk) button("Allow", v -> {
                    Updater.request(this); // remembered: coming back with the setting on goes straight on
                    startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + getPackageName())));
                });
                else button("Install", v -> proceed());
                break;
            case ERROR:
                button("Close", v -> finish());
                button("Try again", v -> { if (r != null) proceed(); else Updater.check(this); });
                break;
            default:
                button("Close", v -> finish());
                button("Check again", v -> Updater.check(this));
                break;
        }
    }

    private void button(String text, View.OnClickListener l) {
        Button b = new Button(this, null, android.R.attr.buttonBarButtonStyle);
        b.setText(text);
        b.setOnClickListener(l);
        buttons.addView(b);
    }

    private TextView small() {
        TextView t = new TextView(this);
        t.setTextSize(13);
        t.setAlpha(0.7f);
        t.setPadding(0, dp(4), 0, 0);
        return t;
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
