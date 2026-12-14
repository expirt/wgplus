package org.telegram.wgplus.module;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Silent boot & package-upgrade continuity receiver.
 * Restores Layer 1 self-privilege immediately (even when strictly on Mobile Data without Wi-Fi),
 * schedules passive Wi-Fi/TCP daemon auto-healing via Built-in Wireless ADB (zero notifications),
 * and activates Kernel Root boosts if available.
 */
public class BootContinuityReceiver extends BroadcastReceiver {

    private static final String TAG = "WGPlusBoot";
    private static final ExecutorService BOOT_EXEC = Executors.newSingleThreadExecutor();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        boolean isBootOrModuleReplace = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action);
        boolean isTargetPkgChange = Intent.ACTION_PACKAGE_ADDED.equals(action)
                || Intent.ACTION_PACKAGE_REPLACED.equals(action);
        if (!isBootOrModuleReplace && !isTargetPkgChange) {
            return;
        }
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (isTargetPkgChange) {
            String changedPkg = intent.getData() != null ? intent.getData().getSchemeSpecificPart() : "";
            if (!KeepaliveStatusProvider.isSupportedTelegramPackage(changedPkg)) {
                return;
            }
            final PendingResult pending = goAsync();
            final String targetPkg = changedPkg;
            BOOT_EXEC.execute(() -> {
                try {
                    Log.i(TAG, "Synchronizing newly installed/updated Telegram client: " + targetPkg);
                    KeepaliveStatusProvider.grantVisibilityToInstalledTargets(appCtx, true);
                    WireGuardManager.publishWorldReadableSyncBundle(appCtx);
                    KeepaliveStatusProvider.notifySyncChanged(appCtx);
                    if (PrivilegeBridge.isStandaloneDaemonAlive(appCtx)) {
                        ContinuityBridgeManager.onDeviceBootOrPackageUpdated(appCtx);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Target package sync warning: " + t.getMessage());
                } finally {
                    if (pending != null) {
                        try {
                            pending.finish();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            return;
        }
        final PendingResult pending = goAsync();
        BOOT_EXEC.execute(() -> {
            try {
                Log.i(TAG, "Restoring Sovereign continuity silently on event: " + action);
                KeepaliveStatusProvider.grantVisibilityToInstalledTargets(appCtx, true);
                WireGuardManager.publishWorldReadableSyncBundle(appCtx);
                if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                    KeepaliveStatusProvider.ensureModuleUpgradeHygiene(appCtx, true);
                } else {
                    ContinuityBridgeManager.onDeviceBootOrPackageUpdated(appCtx);
                }
                if (WgPlusCoreService.isEnabled(appCtx)) {
                    WgPlusCoreService.ensureRunning(appCtx);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Boot continuity restore warning: " + t.getMessage());
            } finally {
                if (pending != null) {
                    try {
                        pending.finish();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }
}
