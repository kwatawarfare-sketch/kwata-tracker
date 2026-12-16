package com.kwata.tracker;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import java.util.concurrent.TimeUnit;

/** Backup sender: Android runs this as soon as any network is up, even if Blackhalt was closed or the phone restarted. */
public class SosSendWorker extends Worker {
    public SosSendWorker(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }

    static void enqueue(Context c) {
        try {
            OneTimeWorkRequest r = new OneTimeWorkRequest.Builder(SosSendWorker.class)
                .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.SECONDS)
                .build();
            WorkManager.getInstance(c).enqueueUniqueWork("blackhalt_sos_send", ExistingWorkPolicy.KEEP, r);
        } catch (Exception e) {}
    }

    @NonNull @Override public Result doWork() {
        Context c = getApplicationContext();
        if (SosGuardService.prefs(c).getString("queued_cid", null) == null) return Result.success();
        long id = SosNet.sendQueued(c);
        if (id > 0) { SosGuardService s = SosGuardService.inst; if (s != null) s.onSent(id); return Result.success(); }
        return getRunAttemptCount() < 40 ? Result.retry() : Result.failure();
    }

    @NonNull @Override public androidx.work.ForegroundInfo getForegroundInfo() {
        return new androidx.work.ForegroundInfo(7312, SosGuardService.simpleNote(getApplicationContext(), "Sending your SOS"));
    }
}
