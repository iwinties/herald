package co.tbrkr.herald;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

/** Restarts the receiving service if it has died. PLAN-20261201-keep-receiving T03. */
public class Watchdog extends JobService {
    static final int JOB_ID = 7979;

    static void schedule(Context c) {
        try {
            JobScheduler js = c.getSystemService(JobScheduler.class);
            if (js.getPendingJob(JOB_ID) != null) return;
            // Periodic jobs run at Android's discretion: at most every 15 minutes, often later.
            int result = js.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(c, Watchdog.class))
                    .setPeriodic(15 * 60 * 1000L).setPersisted(true).build());
            if (result != JobScheduler.RESULT_SUCCESS) Log.w("Herald", "watchdog not scheduled");
        } catch (RuntimeException e) {
            Log.w("Herald", "watchdog not scheduled", e);
        }
    }

    static void cancel(Context c) {
        try {
            c.getSystemService(JobScheduler.class).cancel(JOB_ID);
        } catch (RuntimeException e) {
            Log.w("Herald", "watchdog not cancelled", e);
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        if (HeraldService.receiving(this) && HeraldService.instance() == null && !HeraldService.startPending)
            HeraldService.tryStart(this, "watchdog");
        return false;
    }

    @Override public boolean onStopJob(JobParameters params) { return false; }
}
