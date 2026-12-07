package com.intuition.updates;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** "Skip this version" from the notification, and Android's installer reporting back. */
public class UpdateReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        Updater.onAppStart(c); // also the first thing a freshly installed version runs: keeps the daily check
        if (Updater.ACTION_SKIP.equals(i.getAction())) {
            String v = i.getStringExtra(Updater.EXTRA_VERSION);
            if (v != null) Updater.skip(c, v);
        } else if (Updater.ACTION_STATUS.equals(i.getAction())) {
            Updater.installResult(c, i);
        }
    }
}
