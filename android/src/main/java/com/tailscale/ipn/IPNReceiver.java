// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkManager;

import java.util.Objects;

/**
 * IPNReceiver allows external applications to start the VPN.
 */
public class IPNReceiver extends BroadcastReceiver {

    public static final String INTENT_CONNECT_VPN = BuildConfig.APPLICATION_ID + ".CONNECT_VPN";
    public static final String INTENT_DISCONNECT_VPN = BuildConfig.APPLICATION_ID + ".DISCONNECT_VPN";
    private static final String INTENT_USE_EXIT_NODE = BuildConfig.APPLICATION_ID + ".USE_EXIT_NODE";

    // Unique work names prevent connect/disconnect flapping from enqueuing a long backlog.
    static final String LOCAL_ACTION = "waymesh.localAction";
    private static final String WORK_CONNECT = "ipn-connect-vpn";
    private static final String WORK_DISCONNECT = "ipn-disconnect-vpn";
    private static final String WORK_USE_EXIT_NODE = "ipn-use-exit-node";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;

        final String action = intent.getAction();
        final boolean local = this instanceof NotificationActionReceiver;
        if (!local && !ExternalAutomation.allowed(context)) return;
        final Data origin = new Data.Builder().putBoolean(LOCAL_ACTION, local).build();
        final WorkManager workManager = WorkManager.getInstance(context);

        if (Objects.equals(action, INTENT_CONNECT_VPN)) {
            OneTimeWorkRequest req =
                    new OneTimeWorkRequest.Builder(StartVPNWorker.class)
                            .setInputData(origin)
                            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                            .addTag(WORK_CONNECT)
                            .build();

            workManager.enqueueUniqueWork(WORK_CONNECT, ExistingWorkPolicy.REPLACE, req);

        } else if (Objects.equals(action, INTENT_DISCONNECT_VPN)) {
            OneTimeWorkRequest req =
                    new OneTimeWorkRequest.Builder(StopVPNWorker.class)
                            .setInputData(origin)
                            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                            .addTag(WORK_DISCONNECT)
                            .build();

            workManager.enqueueUniqueWork(WORK_DISCONNECT, ExistingWorkPolicy.REPLACE, req);

        } else if (Objects.equals(action, INTENT_USE_EXIT_NODE)) {
            String exitNode = intent.getStringExtra("exitNode");
            if (exitNode != null && exitNode.length() > 255) return;
            boolean allowLanAccess = intent.getBooleanExtra("allowLanAccess", false);

            Data input =
                    new Data.Builder()
                            .putString(UseExitNodeWorker.EXIT_NODE_NAME, exitNode)
                            .putBoolean(UseExitNodeWorker.ALLOW_LAN_ACCESS, allowLanAccess)
                            .build();

            OneTimeWorkRequest req =
                    new OneTimeWorkRequest.Builder(UseExitNodeWorker.class)
                            .setInputData(input)
                            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                            .addTag(WORK_USE_EXIT_NODE)
                            .build();

            workManager.enqueueUniqueWork(WORK_USE_EXIT_NODE, ExistingWorkPolicy.REPLACE, req);
        }
    }
}
