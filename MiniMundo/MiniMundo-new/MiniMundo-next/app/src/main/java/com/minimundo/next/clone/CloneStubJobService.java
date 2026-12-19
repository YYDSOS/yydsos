package com.minimundo.next.clone;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** 清单占坑 JobService，回调转发给 {@link JobDispatcher}。 */
public class CloneStubJobService extends JobService {

    @Override
    public boolean onStartJob(JobParameters params) {
        return JobDispatcher.onStart(this, params);
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return JobDispatcher.onStop(this, params);
    }

    @Override
    public void onDestroy() {
        JobDispatcher.onStubDestroyed(this);
        super.onDestroy();
    }

    public static class Stub1 extends CloneStubJobService {
    }

    public static class Stub2 extends CloneStubJobService {
    }

    public static class Stub3 extends CloneStubJobService {
    }

    public static class Stub4 extends CloneStubJobService {
    }

    public static class Stub5 extends CloneStubJobService {
    }

    public static class Stub6 extends CloneStubJobService {
    }

    public static class Stub7 extends CloneStubJobService {
    }
}
