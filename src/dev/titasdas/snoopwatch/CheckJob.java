package dev.titasdas.snoopwatch;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Every 15 minutes: run a check and make sure the guard service is alive. Backup for when the service is killed. */
public class CheckJob extends JobService {
    @Override public boolean onStartJob(JobParameters params) {
        if (!Guard.enabled(this)) { jobFinished(params, false); return false; }
        new Thread(() -> {
            Guard.check(this, "15 min check");
            Guard.startService(this);
            jobFinished(params, false);
        }).start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) { return true; }
}
