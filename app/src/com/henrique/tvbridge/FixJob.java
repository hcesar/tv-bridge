package com.henrique.tvbridge;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Retries the unblock with backoff, and keeps the ADB pairing from expiring. */
public class FixJob extends JobService {
    @Override public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            if (params.getJobId() == AdbFix.KEEPALIVE_JOB) {
                AdbFix.keepAlive(this);
                jobFinished(params, false);
            } else {
                jobFinished(params, !AdbFix.attempt(this));
            }
        }, "tvbridge-fixjob").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        return params.getJobId() == AdbFix.RETRY_JOB;
    }
}
