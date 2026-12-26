// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/**
 * A worker that exists to support IPNReceiver.
 */
public final class StopVPNWorker extends Worker {

    public StopVPNWorker(
            Context appContext,
            WorkerParameters workerParams) {
        super(appContext, workerParams);
    }

    @NonNull
    @Override
    public ForegroundInfo getForegroundInfo() {
        return WorkerForegroundInfoKt.workerForegroundInfo();
    }

    @NonNull
    @Override
    public Result doWork() {
        if (!getInputData().getBoolean(IPNReceiver.LOCAL_ACTION, false)
                && !ExternalAutomation.allowed(getApplicationContext())) {
            return Result.failure();
        }
        if (com.tailscale.ipn.mdm.MDMSettings.INSTANCE.getForceEnabled().getFlow().getValue().getValue()) {
            return Result.failure();
        }
        return UninitializedApp.get().stopVPN() ? Result.success() : Result.failure();
    }
}
