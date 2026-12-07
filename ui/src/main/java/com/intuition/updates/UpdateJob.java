package com.intuition.updates;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** The daily check: notifies when a newer release exists that the person hasn't skipped. */
public class UpdateJob extends JobService {
    @Override public boolean onStartJob(JobParameters p) {
        new Thread(() -> {
            Updater.reconcile(getApplicationContext());
            Updater.notifyIfNewer(getApplicationContext());
            jobFinished(p, false);
        }, "update-check").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters p) { return true; }
}
