package org.telegram.wgplus.module;

import android.annotation.TargetApi;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings TileService modeled after tg-ws-proxy-android's ProxyQuickSettingsTileService.
 * Tapping the tile wakes the WireGuard Plus process from background/killed state and starts or
 * stops WgPlusCoreService.
 */
@TargetApi(Build.VERSION_CODES.N)
public class WgPlusQuickTileService extends TileService implements WgPlusCoreService.StateListener {

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    public static void requestTileUpdate(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }
        try {
            TileService.requestListeningState(
                    context.getApplicationContext(),
                    new ComponentName(context.getApplicationContext(), WgPlusQuickTileService.class)
            );
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        WgPlusCoreService.addListener(this);
        refreshTile(WgPlusCoreService.getState(), WgPlusCoreService.getStatusDetail());
    }

    @Override
    public void onStopListening() {
        WgPlusCoreService.removeListener(this);
        super.onStopListening();
    }

    @Override
    public void onClick() {
        super.onClick();
        WgPlusCoreService.CoreState state = WgPlusCoreService.getState();
        if (state == WgPlusCoreService.CoreState.RUNNING || state == WgPlusCoreService.CoreState.STARTING) {
            WgPlusCoreService.stop(this);
            refreshTile(WgPlusCoreService.CoreState.STOPPED, "Stopped");
        } else {
            WgPlusCoreService.start(this);
            refreshTile(WgPlusCoreService.CoreState.STARTING, "Starting...");
        }
    }

    @Override
    public void onCoreStateChanged(WgPlusCoreService.CoreState state, String detail) {
        mMainHandler.post(() -> refreshTile(state, detail));
    }

    private void refreshTile(WgPlusCoreService.CoreState state, String detail) {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        tile.setLabel(getString(R.string.quick_tile_label));
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_wgplus_tile));

        if (state == WgPlusCoreService.CoreState.RUNNING) {
            tile.setState(Tile.STATE_ACTIVE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.setSubtitle(detail != null ? detail : "Running");
            }
        } else if (state == WgPlusCoreService.CoreState.STARTING) {
            tile.setState(Tile.STATE_ACTIVE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.setSubtitle(detail != null ? detail : "Starting...");
            }
        } else {
            tile.setState(Tile.STATE_INACTIVE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.setSubtitle("Stopped");
            }
        }
        try {
            tile.updateTile();
        } catch (Throwable ignored) {
        }
    }
}
