package org.telegram.wgplus.module;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import wgbridge.Wgbridge;

/**
 * Persistent foreground core service for WireGuard Plus, modeled after tg-ws-proxy-android's
 * ProxyService keepalive pattern. Keeps the module process, wgbridge-go tunnel, and continuity
 * bindings alive in the background and supports instant wake/toggle from Quick Settings.
 */
public class WgPlusCoreService extends Service {

    private static final String TAG = "WGPlusCoreService";

    public static final String ACTION_START = "org.telegram.wgplus.module.ACTION_CORE_START";
    public static final String ACTION_STOP = "org.telegram.wgplus.module.ACTION_CORE_STOP";
    public static final String ACTION_ENSURE = "org.telegram.wgplus.module.ACTION_CORE_ENSURE";

    private static final String PREFS_NAME = "wgplus_core_prefs";
    private static final String KEY_CORE_ENABLED = "core_service_enabled";

    private static final String CHANNEL_ID = "wgplus_core_status_v1";
    private static final int NOTIFICATION_ID = 49210;
    private static final long HEALTH_INTERVAL_SEC = 15L;
    private static final long RESTART_DELAY_MS = 1000L;

    public enum CoreState {
        STOPPED,
        STARTING,
        RUNNING
    }

    public interface StateListener {
        void onCoreStateChanged(CoreState state, String detail);
    }

    private static final CopyOnWriteArraySet<StateListener> LISTENERS = new CopyOnWriteArraySet<>();
    private static volatile CoreState sState = CoreState.STOPPED;
    private static volatile String sStatusDetail = "Stopped";

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean mStarted = new AtomicBoolean(false);
    private ScheduledExecutorService mScheduler;
    private PowerManager.WakeLock mWakeLock;
    private WifiManager.WifiLock mWifiLock;
    private ConnectivityManager.NetworkCallback mNetworkCallback;
    private volatile String mLastNotifText = "";
    private final WgTunnelStateMachine.Listener mTunnelListener = snap -> {
        if (mStarted.get() && isEnabled(this)) {
            boolean running = NativeBridgeLoader.isLoaded() && safeBridgeIsRunning();
            if (running) {
                try {
                    WireGuardManager.publishWorldReadableSyncBundle(getApplicationContext());
                    KeepaliveStatusProvider.notifySyncChanged(getApplicationContext());
                } catch (Throwable ignored) {
                }
            }
            String srcApk = getApplicationInfo() != null ? getApplicationInfo().sourceDir : null;
            String detail = buildDetailString(getApplicationContext(), srcApk, running);
            CoreState nextState = running ? CoreState.RUNNING : CoreState.STARTING;
            updateState(getApplicationContext(), nextState, detail);
            mMainHandler.post(() -> updateForegroundNotificationIfChanged(detail));
        }
    };

    public static CoreState getState() {
        return sState;
    }

    public static String getStatusDetail() {
        return sStatusDetail;
    }

    public static void addListener(StateListener listener) {
        if (listener != null) {
            LISTENERS.add(listener);
        }
    }

    public static void removeListener(StateListener listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    public static boolean isEnabled(Context context) {
        if (context == null) {
            return false;
        }
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_CORE_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_CORE_ENABLED, enabled)
                .apply();
    }

    public static void start(Context context) {
        sendAction(context, ACTION_START);
    }

    public static void ensureRunning(Context context) {
        sendAction(context, ACTION_ENSURE);
    }

    public static void stop(Context context) {
        if (context == null) {
            return;
        }
        setEnabled(context, false);
        if (sState == CoreState.STOPPED) {
            updateState(context, CoreState.STOPPED, "Stopped");
            return;
        }
        Intent i = new Intent(context.getApplicationContext(), WgPlusCoreService.class);
        i.setAction(ACTION_STOP);
        try {
            context.getApplicationContext().startService(i);
        } catch (Throwable t) {
            Log.w(TAG, "stop startService warning: " + t.getMessage());
        }
    }

    private static void sendAction(Context context, String action) {
        if (context == null) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        setEnabled(appCtx, true);
        Intent i = new Intent(appCtx, WgPlusCoreService.class);
        i.setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(i);
            } else {
                appCtx.startService(i);
            }
        } catch (Throwable t) {
            Log.w(TAG, "sendAction(" + action + ") warning: " + t.getMessage());
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_ENSURE;
        if (ACTION_STOP.equals(action)) {
            shutdownCore(true);
            return START_NOT_STICKY;
        }

        if (ACTION_START.equals(action)) {
            WireGuardManager.sUserManuallyStopped = false;
            WireGuardManager.setAppConnectedDesired(this, true);
        }
        setEnabled(this, true);
        ensureNotificationChannel();
        promoteForeground("Starting WireGuard Plus core...");

        if (mStarted.compareAndSet(false, true)) {
            updateState(this, CoreState.STARTING, "Starting...");
            String srcApk = getApplicationInfo() != null ? getApplicationInfo().sourceDir : null;
            WgTunnelStateMachine.addListener(mTunnelListener, getApplicationContext(), srcApk);
            acquirePowerLocks();
            registerNetworkCallback();
            startHealthScheduler();
        } else {
            triggerImmediateHealthTick();
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        if (isEnabled(this)) {
            scheduleSelfRestart();
        }
    }

    @Override
    public void onDestroy() {
        boolean shouldRestart = isEnabled(this);
        shutdownCore(false);
        if (shouldRestart) {
            scheduleSelfRestart();
        }
        super.onDestroy();
    }

    private void shutdownCore(boolean stopTunnel) {
        mStarted.set(false);
        WgTunnelStateMachine.removeListener(mTunnelListener);
        if (mScheduler != null) {
            mScheduler.shutdownNow();
            mScheduler = null;
        }
        unregisterNetworkCallback();
        releasePowerLocks();
        if (stopTunnel) {
            try {
                String srcApk = getApplicationInfo() != null ? getApplicationInfo().sourceDir : null;
                WgTunnelStateMachine.disconnect(getApplicationContext(), srcApk, null);
            } catch (Throwable t) {
                Log.w(TAG, "disconnect warning: " + t.getMessage());
            }
        }
        updateState(this, CoreState.STOPPED, "Stopped");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    private void scheduleSelfRestart() {
        try {
            Context appCtx = getApplicationContext();
            Intent restartIntent = new Intent(appCtx, WgPlusCoreService.class);
            restartIntent.setAction(ACTION_ENSURE);
            int flags = PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getService(appCtx, 49211, restartIntent, flags);
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + RESTART_DELAY_MS, pi);
            }
        } catch (Throwable t) {
            Log.w(TAG, "scheduleSelfRestart warning: " + t.getMessage());
        }
    }

    private void startHealthScheduler() {
        if (mScheduler != null) {
            mScheduler.shutdownNow();
        }
        mScheduler = Executors.newSingleThreadScheduledExecutor();
        mScheduler.scheduleWithFixedDelay(this::runHealthTickSafe, 0L, HEALTH_INTERVAL_SEC, TimeUnit.SECONDS);
    }

    private void triggerImmediateHealthTick() {
        if (mScheduler != null && !mScheduler.isShutdown()) {
            mScheduler.execute(this::runHealthTickSafe);
        } else {
            startHealthScheduler();
        }
    }

    private void runHealthTickSafe() {
        if (!mStarted.get() || !isEnabled(this)) {
            return;
        }
        try {
            Context appCtx = getApplicationContext();
            String srcApk = getApplicationInfo() != null ? getApplicationInfo().sourceDir : null;
            NativeBridgeLoader.ensureLoaded(appCtx, srcApk);

            if (KeepaliveBridgeListenerService.isConnected()) {
                KeepaliveBridgeListenerService.syncBindings();
            }

            boolean bridgeRunning = NativeBridgeLoader.isLoaded() && safeBridgeIsRunning();
            if (!bridgeRunning && !WgTunnelStateMachine.isBusy()) {
                WireGuardManager.sUserManuallyStopped = false;
                WireGuardManager.setAppConnectedDesired(appCtx, true);
                WireGuardManager.TunnelConfig target = WireGuardManager.getConnectedProfile(appCtx, srcApk);
                if (target == null || !target.hasPeerConfigured()) {
                    target = WireGuardManager.loadConfig(appCtx);
                }
                if (target != null && target.hasPeerConfigured()) {
                    updateState(appCtx, CoreState.STARTING, "Connecting " + safeName(target.name) + "...");
                    WgTunnelStateMachine.startConnect(appCtx, srcApk, null, target, false, false);
                } else {
                    updateState(appCtx, CoreState.STARTING, "Provisioning WARP...");
                    WgTunnelStateMachine.startQuickWarp(appCtx, srcApk, null, false);
                }
                bridgeRunning = NativeBridgeLoader.isLoaded() && safeBridgeIsRunning();
            }
            if (bridgeRunning) {
                try {
                    WireGuardManager.publishWorldReadableSyncBundle(appCtx);
                    KeepaliveStatusProvider.notifySyncChanged(appCtx);
                } catch (Throwable ignored) {
                }
            }

            String detail = buildDetailString(appCtx, srcApk, bridgeRunning);
            CoreState nextState = bridgeRunning ? CoreState.RUNNING : CoreState.STARTING;
            updateState(appCtx, nextState, detail);
            mMainHandler.post(() -> updateForegroundNotificationIfChanged(detail));
        } catch (Throwable t) {
            Log.w(TAG, "health tick warning: " + t.getMessage());
        }
    }

    private String buildDetailString(Context appCtx, String srcApk, boolean bridgeRunning) {
        if (bridgeRunning) {
            long port = safeBridgePort();
            WireGuardManager.TunnelConfig cfg = WireGuardManager.getConnectedProfile(appCtx, srcApk);
            String name = cfg != null ? safeName(cfg.name) : "WARP";
            if (port > 0) {
                return name + " active (:" + port + ")";
            }
            return name + " active";
        }
        WgTunnelStateMachine.Snapshot snap = WgTunnelStateMachine.getSnapshot();
        if (snap != null && snap.phase != null) {
            return "Core standby (" + snap.phase.name().toLowerCase() + ")";
        }
        return "Core standby";
    }

    private static boolean safeBridgeIsRunning() {
        try {
            return Wgbridge.isRunning();
        } catch (Throwable t) {
            return false;
        }
    }

    private static long safeBridgePort() {
        try {
            return Wgbridge.getActivePort();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static String safeName(String name) {
        return (name != null && !name.trim().isEmpty()) ? name.trim() : "Tunnel";
    }

    private void acquirePowerLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && (mWakeLock == null || !mWakeLock.isHeld())) {
                mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wgplus:core_service");
                mWakeLock.setReferenceCounted(false);
                mWakeLock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "WakeLock acquire warning: " + t.getMessage());
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && (mWifiLock == null || !mWifiLock.isHeld())) {
                int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                mWifiLock = wm.createWifiLock(mode, "wgplus:core_wifi");
                mWifiLock.setReferenceCounted(false);
                mWifiLock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "WifiLock acquire warning: " + t.getMessage());
        }
    }

    private void releasePowerLocks() {
        try {
            if (mWakeLock != null && mWakeLock.isHeld()) {
                mWakeLock.release();
            }
        } catch (Throwable ignored) {
        }
        mWakeLock = null;
        try {
            if (mWifiLock != null && mWifiLock.isHeld()) {
                mWifiLock.release();
            }
        } catch (Throwable ignored) {
        }
        mWifiLock = null;
    }

    private void registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null || mNetworkCallback != null) {
                return;
            }
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            mNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    triggerImmediateHealthTick();
                }

                @Override
                public void onLost(Network network) {
                    triggerImmediateHealthTick();
                }
            };
            cm.registerNetworkCallback(req, mNetworkCallback);
        } catch (Throwable t) {
            Log.w(TAG, "NetworkCallback register warning: " + t.getMessage());
        }
    }

    private void unregisterNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || mNetworkCallback == null) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                cm.unregisterNetworkCallback(mNetworkCallback);
            }
        } catch (Throwable ignored) {
        }
        mNetworkCallback = null;
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "WireGuard Plus Core Service",
                NotificationManager.IMPORTANCE_LOW
        );
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        nm.createNotificationChannel(ch);
    }

    private void promoteForeground(String text) {
        Notification notification = buildStatusNotification(text);
        mLastNotifText = text;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateForegroundNotificationIfChanged(String text) {
        if (!mStarted.get() || text == null || text.equals(mLastNotifText)) {
            return;
        }
        mLastNotifText = text;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildStatusNotification(text));
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification buildStatusNotification(String text) {
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        Intent openIntent = new Intent(this, ModuleLauncherActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(this, 49212, openIntent, piFlags);

        Intent stopIntent = new Intent(this, WgPlusCoreService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 49213, stopIntent, piFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        builder.setSmallIcon(R.drawable.ic_wgplus_tile)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(contentPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(
                        R.drawable.ic_wgplus_tile,
                        "Stop",
                        stopPi
                ).build());

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return builder.build();
    }

    private static void updateState(Context context, CoreState state, String detail) {
        sState = state;
        sStatusDetail = detail != null ? detail : state.name();
        for (StateListener listener : LISTENERS) {
            try {
                listener.onCoreStateChanged(state, sStatusDetail);
            } catch (Throwable ignored) {
            }
        }
        WgPlusQuickTileService.requestTileUpdate(context);
    }
}
