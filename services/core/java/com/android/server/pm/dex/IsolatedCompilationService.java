/*
 * Copyright 2021 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.pm.dex;

import static java.util.Objects.requireNonNull;

import android.annotation.SuppressLint;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.provider.DeviceConfig;
import android.util.Log;

import com.android.server.compos.CompilationCallback;
import com.android.server.compos.CompilationTask;
import com.android.server.compos.IsolatedCompilation;

import java.io.File;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A service responsible for performing Isolated Compilation (compiling boot & system server
 * classpath JARs in a protected VM) when appropriate.
 */
public class IsolatedCompilationService extends JobService {
    private static final String TAG = IsolatedCompilationService.class.getName();

    private static final int JOB_ID = 5132250;
    private static final long JOB_PERIOD_MILLIS = TimeUnit.DAYS.toMillis(1);

    private final AtomicReference<CompilationJob> mCurrentJob = new AtomicReference<>();

    /**
     * Schedule our job with the {@link JobScheduler}, if isolated compilation is enabled.
     */
    public static void schedule(Context context) {
        if (!isIsolatedCompilationSupported()) {
            Log.i(TAG, "Isolated compilation not supported, not scheduling job");
            return;
        }

        ComponentName serviceName = new ComponentName(
                "android", IsolatedCompilationService.class.getName());

        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) {
            Log.e(TAG, "No scheduler");
            return;
        }
        int result = scheduler.schedule(new JobInfo.Builder(JOB_ID, serviceName)
                .setRequiresDeviceIdle(true)
                .setRequiresCharging(true)
                .setPeriodic(JOB_PERIOD_MILLIS)
                .build());
        if (result != JobScheduler.RESULT_SUCCESS) {
            Log.e(TAG, "Failed to schedule job");
        }
    }

    @SuppressLint("PrivateApi")  // API is not private from us, we're just checking its presence
    private static boolean isIsolatedCompilationSupported() {
        try {
            // This class is hosted in the optional com.android.compos APEX, so it may not be
            // present on the classpath. If it isn't, isolated compilation is not supported.
            if (Class.forName("com.android.server.compos.IsolatedCompilation", false,
                    IsolatedCompilationService.class.getClassLoader()) == null) {
                return false;
            }
        } catch (ClassNotFoundException e) {
            return false;
        }

        // Check that the relevant experiment is enabled on this device
        // TODO - Remove this once we are ready for wider use.
        if (!DeviceConfig.getBoolean(
                DeviceConfig.NAMESPACE_VIRTUALIZATION_FRAMEWORK_NATIVE,
                "isolated_compilation_enabled", false)) {
            return false;
        }

        // Check that KVM is enabled on the device
        if (!new File("/dev/kvm").exists()) {
            return false;
        }

        return true;
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        Log.i(TAG, "starting job");
        CompilationJob oldJob = mCurrentJob.getAndSet(null);
        if (oldJob != null) {
            // This should probably never happen, but just in case
            oldJob.stop();
        }

        // This function (and onStopJob) are only ever called on the main thread, so we don't have
        // to worry about two starts at once, or start and stop happening at once. But onCompletion
        // can be called on any thread, so we need to be careful with that.

        CompilationJob newJob = new CompilationJob(new CompilationCallback() {
            @Override
            public void onSuccess() {
                onCompletion(params, true);
            }

            @Override
            public void onFailure() {
                onCompletion(params, false);
            }
        });
        mCurrentJob.set(newJob);

        try {
            // This can take some time - we need to start up a VM - so we do it on a separate
            // thread. This thread exits as soon as the CompilationTask has been started (or there's
            // a failure), and then compilation continues in composd and the VM.
            new Thread("IsolatedCompilationService_starter") {
                @Override
                public void run() {
                    newJob.start();
                }
            }.start();
        } catch (RuntimeException e) {
            Log.e(TAG, "Starting CompilationJob failed", e);
            return false;  // We're finished
        }
        return true;  // Job is running in the background
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        CompilationJob job = mCurrentJob.getAndSet(null);
        if (job == null) {
            return false; // No need to reschedule, we'd finished
        } else {
            job.stop();
            return true;  // We didn't get to finish, please re-schedule
        }
    }

    void onCompletion(JobParameters params, boolean succeeded) {
        Log.i(TAG, "onCompletion, succeeded=" + succeeded);

        CompilationJob job = mCurrentJob.getAndSet(null);
        if (job == null) {
            // No need to call jobFinished if we've been told to stop.
            return;
        }
        // On success we don't need to reschedule.
        // On failure we could reschedule, but that could just use a lot of resources and still
        // fail; instead we just let odsign do compilation on reboot if necessary.
        jobFinished(params, /*wantReschedule=*/ false);
    }

    static class CompilationJob {
        private final AtomicReference<CompilationTask> mTask = new AtomicReference<>();
        private final CompilationCallback mCallback;
        private volatile boolean mStopRequested = false;

        CompilationJob(CompilationCallback callback) {
            mCallback = requireNonNull(callback);
        }

        void start() {
            mTask.set(new IsolatedCompilation().startStagedApexCompile(mCallback));
            if (mStopRequested) {
                // We were asked to stop while we were starting the task. We need to
                // cancel it now, since we couldn't before.
                cancelTask();
            }
        }

        void stop() {
            mStopRequested = true;
            cancelTask();
        }

        private void cancelTask() {
            CompilationTask task = mTask.getAndSet(null);
            if (task != null) {
                Log.i(TAG, "Cancelling task");
                try {
                    task.cancel();
                } catch (RuntimeException e) {
                    // If canceling failed we'll assume it means that the task has already failed;
                    // there's nothing else we can do anyway.
                    Log.w(TAG, "Failed to cancel CompilationTask", e);
                }
            }
        }
    }
}
