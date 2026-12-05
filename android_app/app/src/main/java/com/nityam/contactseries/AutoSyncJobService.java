package com.nityam.contactseries;

import android.Manifest;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

import androidx.core.content.ContextCompat;

import java.util.List;
import java.util.concurrent.Executors;

public class AutoSyncJobService extends JobService {
    private static final int JOB_ID = 7001;

    public static void schedule(Context context) {
        JobScheduler js = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        for (JobInfo j : js.getAllPendingJobs()) {
            if (j.getId() == JOB_ID) return;
        }
        try {
            ComponentName cn = new ComponentName(context, AutoSyncJobService.class);
            JobInfo info = new JobInfo.Builder(JOB_ID, cn)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setPeriodic(15 * 60 * 1000L) // Every 15 minutes even when app is closed
                    .build();
            js.schedule(info);
        } catch (Exception ignored) {
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        boolean readOk = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED;
        boolean writeOk = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED;
        if (!readOk || !writeOk) {
            jobFinished(params, false);
            return false;
        }

        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                ContactRepository repo = new ContactRepository(getApplicationContext());
                List<ContactItem> contacts = repo.loadAllContacts();
                repo.cleanAllDuplicates(contacts, null);
                repo.autoFourPhoneSync(contacts, null);
                repo.syncPendingBackupsIfNeeded(contacts);
            } catch (Exception ignored) {
            } finally {
                jobFinished(params, false);
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true; // Reschedule if interrupted
    }
}
