// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn;

import android.content.Context;
import android.net.VpnService;

import androidx.annotation.NonNull;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.tailscale.ipn.util.TSLog;

/**
 * A worker that exists to support IPNReceiver.
 */
public final class StartVPNWorker extends Worker {

    public StartVPNWorker(Context appContext, WorkerParameters workerParams) {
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
        UninitializedApp app = UninitializedApp.get();
        boolean ableToStartVPN = app.isAbleToStartVPN();
        if (ableToStartVPN) {
            if (VpnService.prepare(app) == null) {
                // We're ready and have permissions, start the VPN
                app.startVPN();
                return Result.success();
            }
        }

        // We aren't ready to start the VPN or don't have permission, open the Tailscale app.
        TSLog.e("StartVPNWorker", "Tailscale isn't ready to start the VPN, notify the user.");

        app.notifyStartFailure();

        return Result.failure();
    }
}
