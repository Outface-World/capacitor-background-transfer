package io.github.sandman92.backgroundtransfer;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import java.io.File;
import java.util.List;

/**
 * Starts the host for a direction: on Android 14+ two user-initiated jobs, one on any network for the
 * transfers that may use any connection and one that waits for an unmetered network for the
 * {@code wifiOnly} ones; the worker below.
 */
final class Scheduler {

    static final int UPLOAD_JOB = 0x0B7A0001;
    static final int DOWNLOAD_JOB = 0x0B7A0002;
    static final int UPLOAD_UNMETERED_JOB = 0x0B7A0003;
    static final int DOWNLOAD_UNMETERED_JOB = 0x0B7A0004;

    /** How each job names itself to {@link Runner#begin(String, String)}. */
    static final String ANY = "job";
    static final String UNMETERED = "unmetered-job";

    private Scheduler() {}

    static boolean usesJob() {
        return Build.VERSION.SDK_INT >= 34;
    }

    /**
     * Below Android 14 the worker runs as WorkManager's foreground service with the {@code dataSync}
     * type, which the app's manifest must declare (the plugin doesn't, so it can't clash with an
     * app that declares other types too). Returns what is wrong, or null.
     */
    static String foregroundServiceProblem(Context context) {
        if (usesJob() || Build.VERSION.SDK_INT < 29) return null;
        try {
            android.content.pm.ServiceInfo info = context
                .getPackageManager()
                .getServiceInfo(new ComponentName(context, "androidx.work.impl.foreground.SystemForegroundService"), 0);
            if ((info.getForegroundServiceType() & android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) == 0) {
                return (
                    "androidx.work.impl.foreground.SystemForegroundService is not declared with foregroundServiceType dataSync: " +
                    "transfers stop when the app leaves the screen"
                );
            }
            return null;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return "androidx.work.impl.foreground.SystemForegroundService is not in the manifest";
        }
    }

    static TransferStore store(Context context) {
        return TransferStore.in(storeDir(context));
    }

    /**
     * The plugin's own directory: under the no-backup files, so the records (with their headers and
     * tokens) are never in Auto Backup. A store an earlier version kept under {@code filesDir} is
     * moved here the first time, so transfers in flight across the upgrade are kept.
     */
    static File storeDir(Context context) {
        Context app = context.getApplicationContext();
        File dir = new File(app.getNoBackupFilesDir(), "background-transfer");
        File old = new File(app.getFilesDir(), "background-transfer");
        if (!dir.exists() && old.isDirectory() && !old.renameTo(dir)) {
            android.util.Log.w("BackgroundTransfer", "could not move the transfer store out of the backed-up files");
        }
        return dir;
    }

    static int jobIdFor(String direction, boolean unmetered) {
        if (TransferRecord.UPLOAD.equals(direction)) return unmetered ? UPLOAD_UNMETERED_JOB : UPLOAD_JOB;
        return unmetered ? DOWNLOAD_UNMETERED_JOB : DOWNLOAD_JOB;
    }

    static String directionOfJob(int jobId) {
        if (jobId == UPLOAD_JOB || jobId == UPLOAD_UNMETERED_JOB) return TransferRecord.UPLOAD;
        if (jobId == DOWNLOAD_JOB || jobId == DOWNLOAD_UNMETERED_JOB) return TransferRecord.DOWNLOAD;
        return null;
    }

    static boolean isUnmetered(int jobId) {
        return jobId == UPLOAD_UNMETERED_JOB || jobId == DOWNLOAD_UNMETERED_JOB;
    }

    private static String workName(String direction) {
        return "background-transfer-" + direction;
    }

    /** Whether the system still holds a host for {@code direction} (a pending or running job, or unfinished work). */
    static boolean hostScheduled(Context context, String direction) {
        if (usesJob()) {
            JobScheduler js = context.getSystemService(JobScheduler.class);
            return (
                js != null && (js.getPendingJob(jobIdFor(direction, false)) != null || js.getPendingJob(jobIdFor(direction, true)) != null)
            );
        }
        try {
            List<WorkInfo> infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(workName(direction)).get();
            for (WorkInfo info : infos) if (!info.getState().isFinished()) return true;
        } catch (Exception ignored) {
            // Unknown: say no, and the caller schedules one, which is harmless.
        }
        return false;
    }

    /**
     * Schedules the hosts {@code direction}'s queued transfers need, leaving alone one already working
     * through the queue in this process. On Android 14+ this must happen while the app is visible,
     * which is when the plugin's methods and its load run: each job is scheduled afresh, replacing one
     * the system holds back (after a quota or other system stop it can wait minutes), the job on any
     * network while a transfer without {@code wifiOnly} is queued and the unmetered job while a
     * {@code wifiOnly} one is. Throws when the system refuses.
     */
    static void schedule(Context context, String direction) {
        List<TransferRecord> queued = store(context).queued(direction);
        if (queued.isEmpty()) return;
        if (usesJob()) {
            String holder = Runner.holder(direction);
            boolean any = false;
            boolean unmetered = false;
            for (TransferRecord r : queued) {
                if (r.wifiOnly) unmetered = true;
                else any = true;
            }
            if (any && !ANY.equals(holder)) scheduleJob(context, direction, false, queued);
            if (unmetered && !UNMETERED.equals(holder)) scheduleJob(context, direction, true, queued);
            return;
        }
        if (Runner.isActive(direction)) return;
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(TransferWorker.class)
            .setInputData(new Data.Builder().putString(TransferWorker.KEY_DIRECTION, direction).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag("background-transfer")
            .build();
        // Appended: a worker already draining finishes, then this one finds the queue empty or carries on.
        WorkManager.getInstance(context).enqueueUniqueWork(workName(direction), ExistingWorkPolicy.APPEND_OR_REPLACE, request);
    }

    private static void scheduleJob(Context context, String direction, boolean unmetered, List<TransferRecord> queued) {
        if (Build.VERSION.SDK_INT < 34) return;
        long bytes = 0;
        for (TransferRecord r : queued) {
            if (r.wifiOnly != unmetered) continue;
            if (TransferRecord.UPLOAD.equals(direction)) {
                long size = new File(r.path).length();
                bytes += Math.max(0, size - Math.max(0, r.bytes));
            } else if (r.total > 0) {
                bytes += Math.max(0, r.total - r.bytes);
            }
        }
        long estimate = bytes > 0 ? bytes : JobInfo.NETWORK_BYTES_UNKNOWN;
        boolean upload = TransferRecord.UPLOAD.equals(direction);
        JobInfo job = new JobInfo.Builder(jobIdFor(direction, unmetered), new ComponentName(context, TransferJobService.class))
            .setUserInitiated(true)
            .setRequiredNetworkType(unmetered ? JobInfo.NETWORK_TYPE_UNMETERED : JobInfo.NETWORK_TYPE_ANY)
            .setEstimatedNetworkBytes(upload ? JobInfo.NETWORK_BYTES_UNKNOWN : estimate, upload ? estimate : JobInfo.NETWORK_BYTES_UNKNOWN)
            .setPersisted(true)
            .build();
        JobScheduler js = context.getSystemService(JobScheduler.class);
        if (js == null || js.schedule(job) != JobScheduler.RESULT_SUCCESS) {
            throw new IllegalStateException("the system refused to schedule the transfer job");
        }
    }
}
