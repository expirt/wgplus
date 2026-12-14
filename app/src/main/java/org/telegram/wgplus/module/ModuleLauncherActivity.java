package org.telegram.wgplus.module;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Clean, icon-free standalone companion screen for WireGuard Plus.
 */
public class ModuleLauncherActivity extends Activity {

    private static final int REQ_POST_NOTIFICATIONS = 7102;
    private static final long STALLED_HANDSHAKE_THRESHOLD_MS = 10_000L;
    private static final long STALE_HANDSHAKE_THRESHOLD_SEC = WireGuardManager.HANDSHAKE_HEALTHY_WINDOW_SEC;

    private static volatile boolean sAutoContinuityAttemptedThisSession = false;

    private final Handler mUiHandler = new Handler(Looper.getMainLooper());
    private volatile boolean mResumedActivationInFlight;
    private volatile boolean mDestroyed;
    private volatile boolean mQuickWarpBusy;
    private volatile boolean mCleaningCache;
    private boolean mPendingPairingAfterNotifPermission;
    private enum Page {
        HOME,
        SETTINGS_HUB,
        SETTINGS_CONNECTION,
        SETTINGS_CONTINUITY,
        SETTINGS_APP
    }

    private boolean mContinuityExpanded = false;
    private Page mCurrentPage = Page.HOME;
    private boolean mGuideUserToggled = false;
    private boolean mGuideExpanded = true;
    private long mObservedActiveNoHsAtMs = 0L;
    private long mLastHandledNoticeEpoch = 0L;
    private long mLastHandledErrorEpoch = 0L;
    private Runnable mLiveRefreshTicker;
    private ScrollView mScrollView;
    private android.database.ContentObserver mSyncObserver;
    private final WgPlusCoreService.StateListener mCoreListener = (state, detail) ->
            mUiHandler.post(() -> {
                if (!mDestroyed) {
                    renderScreen();
                }
            });
    private final WgTunnelStateMachine.Listener mStateListener = snap -> {
        if (mDestroyed) {
            return;
        }
        mQuickWarpBusy = snap != null && snap.isBusy();
        mObservedActiveNoHsAtMs = snap != null ? snap.observedActiveNoHsAtMs : 0L;
        boolean isArNow = WireGuardManager.isArabic(this);
        boolean dialogOpen = WireGuardDialog.hasActiveDialog();
        if (snap != null
                && snap.noticeKind != WgTunnelStateMachine.NoticeKind.NONE
                && snap.noticeEpoch > mLastHandledNoticeEpoch) {
            mLastHandledNoticeEpoch = snap.noticeEpoch;
            if (!dialogOpen) {
                String msg = null;
                switch (snap.noticeKind) {
                    case CONNECTED:
                        msg = WgStrings.toastConnected(isArNow, snap.noticePort);
                        break;
                    case SWITCHED:
                        msg = WgStrings.toastSwitchedProfile(isArNow, snap.noticeName, snap.noticePort);
                        break;
                    case QUICK_WARP:
                        msg = WgStrings.toastQuickWarpConnected(isArNow, snap.noticeCreatedNew, snap.noticePort);
                        WireGuardManager.maybeInviteToOfficialChannel(this, isArNow);
                        break;
                    case AWG_RECOVERED:
                        msg = WgStrings.toastAwgRecovered(isArNow, snap.noticePort);
                        WireGuardManager.maybeInviteToOfficialChannel(this, isArNow);
                        break;
                    case DISCONNECTED:
                        msg = WgStrings.toastDisconnected(isArNow);
                        break;
                    case CANCELLED:
                        msg = WgStrings.toastConnectCancelled(isArNow);
                        break;
                    case NONE:
                    default:
                        break;
                }
                if (msg != null && !msg.isEmpty()) {
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                }
            }
        }
        if (snap != null
                && snap.phase == WgTunnelStateMachine.Phase.ERROR
                && snap.lastErrorEpoch > mLastHandledErrorEpoch) {
            mLastHandledErrorEpoch = snap.lastErrorEpoch;
            if (!dialogOpen) {
                if (snap.lastError != null) {
                    Toast.makeText(this, WgStrings.localizeError(snap.lastError, isArNow), Toast.LENGTH_LONG).show();
                }
                WgTunnelStateMachine.acknowledgeError(snap.lastErrorEpoch);
            }
        }
        renderScreen();
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WgDiagnosticsLog.installCrashRecorder(
                this,
                getApplicationInfo() != null ? getApplicationInfo().sourceDir : null
        );
        ensureLauncherComponentVisible();
        mLiveRefreshTicker = new Runnable() {
            @Override
            public void run() {
                if (mDestroyed) {
                    return;
                }
                if (mObservedActiveNoHsAtMs > 0L) {
                    renderScreen();
                    if (mObservedActiveNoHsAtMs > 0L) {
                        mUiHandler.postDelayed(this, 2500L);
                    }
                }
            }
        };
        renderScreen();
        UpdateGate.check(this);
    }

    @Override
    protected void onStart() {
        super.onStart();
        WgPlusCoreService.addListener(mCoreListener);
        mSyncObserver = WgDialogWidgets.registerDebouncedSyncObserver(this, mUiHandler, () -> {
            if (!mDestroyed) {
                renderScreen();
            }
        });
        TelemetryConsentDialog.maybeShowFirstRun(
                this,
                getApplicationInfo() != null ? getApplicationInfo().sourceDir : null,
                this::renderScreen
        );
    }

    @Override
    protected void onStop() {
        WgPlusCoreService.removeListener(mCoreListener);
        WgDialogWidgets.unregisterSyncObserver(this, mSyncObserver);
        mSyncObserver = null;
        super.onStop();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (mCurrentPage == Page.SETTINGS_CONNECTION
                || mCurrentPage == Page.SETTINGS_CONTINUITY
                || mCurrentPage == Page.SETTINGS_APP) {
            mCurrentPage = Page.SETTINGS_HUB;
            renderScreen();
            return;
        }
        if (mCurrentPage == Page.SETTINGS_HUB) {
            mCurrentPage = Page.HOME;
            renderScreen();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        WgTunnelStateMachine.removeListener(mStateListener);
        TelemetryConsentDialog.dismissActiveIfShowing();
        mUiHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        super.onPause();
        WgTunnelStateMachine.removeListener(mStateListener);
        mUiHandler.removeCallbacksAndMessages(null);
    }

    private void ensureLauncherComponentVisible() {
        try {
            PackageManager pm = getPackageManager();
            ComponentName cn = new ComponentName(this, ModuleLauncherActivity.class);
            if (pm != null && pm.getComponentEnabledSetting(cn) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                pm.setComponentEnabledSetting(
                        cn,
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP
                );
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ContinuityBridgeManager.registerPassiveWifiRecovery(this);
        String srcApk = getApplicationInfo() != null ? getApplicationInfo().sourceDir : null;
        WgTunnelStateMachine.addListener(mStateListener, this, srcApk);
        renderScreen();
        if (mLiveRefreshTicker != null) {
            mUiHandler.removeCallbacks(mLiveRefreshTicker);
            mUiHandler.postDelayed(mLiveRefreshTicker, 2500L);
        }
        // Only perform automatic continuity activation once per process session and NEVER re-spawn su per resume
        if (!sAutoContinuityAttemptedThisSession
                && !mResumedActivationInFlight) {
            final boolean shouldActivateContinuity = ContinuityBridgeManager.isStealthHybridEnabled(this);
            sAutoContinuityAttemptedThisSession = true;
            mResumedActivationInFlight = true;
            new Thread(() -> {
                try {
                    KeepaliveStatusProvider.grantVisibilityToInstalledTargets(this, false);
                    if (shouldActivateContinuity) {
                        boolean daemonAlive = PrivilegeBridge.isStandaloneDaemonAlive(this);
                        ContinuityBridgeManager.StealthSnapshot snap = ContinuityBridgeManager.captureStatusSnapshot(this);
                        boolean sovereignReady = daemonAlive || ContinuityBridgeManager.hasAnyPrivilegeBackend(this);
                        if (sovereignReady && (!daemonAlive || !snap.forcedImportant || !snap.listenerConnected)) {
                            ContinuityBridgeManager.activateHybridOneTap(this);
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    runOnUiThread(() -> {
                        mResumedActivationInFlight = false;
                        if (!mDestroyed) {
                            renderScreen();
                        }
                    });
                }
            }, "wgplus-resume-continuity").start();
        } else {
            new Thread(() -> KeepaliveStatusProvider.grantVisibilityToInstalledTargets(this, false), "wgplus-vis-grant").start();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == WireGuardDialog.REQ_IMPORT_CONF_FILE
                || requestCode == WireGuardDialog.REQ_IMPORT_QR_IMAGE) {
            WireGuardDialog.onPickerActivityResult(this, requestCode, resultCode, data);
        }
    }

    private void renderScreen() {
        final boolean isAr = WireGuardManager.isArabic(this);
        final boolean isDark = WireGuardManager.isDarkTheme(this);
        final WgTheme theme = WgTheme.of(isDark);
        final String sourceApk = getApplicationInfo() != null ? getApplicationInfo().sourceDir : null;

        String localizedTitle = WgStrings.appTitle(isAr);
        setTitle(localizedTitle);
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                setTaskDescription(new ActivityManager.TaskDescription.Builder()
                        .setLabel(localizedTitle)
                        .setIcon(R.mipmap.ic_launcher)
                        .build());
            } catch (Throwable ignored) {
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                setTaskDescription(new ActivityManager.TaskDescription(localizedTitle, R.mipmap.ic_launcher));
            } catch (Throwable ignored) {
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                setTaskDescription(new ActivityManager.TaskDescription(localizedTitle));
            } catch (Throwable ignored) {
            }
        }

        applySystemBars(theme);

        LinearLayout screenRoot = new LinearLayout(this);
        screenRoot.setOrientation(LinearLayout.VERTICAL);
        screenRoot.setBackgroundColor(theme.surfaceBase);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            screenRoot.setLayoutDirection(isAr ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        }

        int padH = WgTheme.dp(this, 20);

        // tgws-style Top Bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(padH, WgTheme.dp(this, 16), padH, WgTheme.dp(this, 14));

        if (mCurrentPage != Page.HOME) {
            Button backBtn = createHeaderChip(isAr ? "→ رجوع" : "← Back", theme);
            backBtn.setContentDescription("wgplus_btn_back");
            LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            setMarginEnd(backLp, WgTheme.dp(this, 10), isAr);
            backBtn.setOnClickListener(v -> {
                if (mCurrentPage == Page.SETTINGS_HUB) {
                    mCurrentPage = Page.HOME;
                } else {
                    mCurrentPage = Page.SETTINGS_HUB;
                }
                renderScreen();
            });
            topBar.addView(backBtn, backLp);
        }

        String pageTitle;
        switch (mCurrentPage) {
            case SETTINGS_HUB:
                pageTitle = isAr ? "الإعدادات" : "Settings";
                break;
            case SETTINGS_CONNECTION:
                pageTitle = isAr ? "النفق والملفات" : "Tunnel & Profiles";
                break;
            case SETTINGS_CONTINUITY:
                pageTitle = isAr ? "الخدمة والاستمرارية" : "Background & Continuity";
                break;
            case SETTINGS_APP:
                pageTitle = isAr ? "التطبيق والمظهر" : "App & Preferences";
                break;
            case HOME:
            default:
                pageTitle = localizedTitle;
                break;
        }

        TextView h1 = new TextView(this);
        styleText(h1, isAr, theme.textPrimary, 19f, true);
        h1.setText(pageTitle);
        topBar.addView(h1, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (mCurrentPage == Page.HOME) {
            Button settingsBtn = createHeaderChip(isAr ? "⚙ الإعدادات" : "⚙ Settings", theme);
            settingsBtn.setContentDescription("wgplus_btn_settings");
            LinearLayout.LayoutParams setLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            setMarginStart(setLp, WgTheme.dp(this, 6), isAr);
            settingsBtn.setOnClickListener(v -> {
                mCurrentPage = Page.SETTINGS_HUB;
                renderScreen();
            });
            topBar.addView(settingsBtn, setLp);
        }

        screenRoot.addView(topBar);

        View topRule = new View(this);
        topRule.setBackgroundColor(theme.borderSubtle);
        screenRoot.addView(topRule, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Math.max(1, WgTheme.dp(this, 1))
        ));

        final int prevScrollY = mScrollView != null ? mScrollView.getScrollY() : 0;
        final ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        mScrollView = scrollView;

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(padH, WgTheme.dp(this, 20), padH, WgTheme.dp(this, 28));
        scrollView.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        screenRoot.addView(scrollView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
        ));

        // 1. Focal Status + Direct Launch Card
        LinearLayout statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setBackground(WgTheme.cardBackground(this, theme.surfaceCard, theme.borderSubtle, 12f));
        int cardPad = WgTheme.dp(this, 16);
        statusCard.setPadding(cardPad, cardPad, cardPad, cardPad);

        TextView statusHeading = new TextView(this);
        styleText(statusHeading, isAr, theme.textSecondary, 12.5f, true);
        statusHeading.setText(WgStrings.launcherStatusHeading(isAr));
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        shLp.bottomMargin = WgTheme.dp(this, 8);
        statusCard.addView(statusHeading, shLp);

        final WgTunnelStateMachine.Snapshot smSnap = WgTunnelStateMachine.getSnapshot();
        final boolean busyOp = smSnap.isBusy() || mQuickWarpBusy;

        boolean active = smSnap.phase == WgTunnelStateMachine.Phase.CONNECTED && smSnap.activePort > 0;
        boolean sharedObserved = active && smSnap.sharedObserved;
        boolean guarded = !active && (smSnap.phase == WgTunnelStateMachine.Phase.KILL_SWITCH_GUARDED || smSnap.killSwitchGuarded);
        boolean hasProfile = WireGuardManager.hasAnyConfiguredProfile(this);
        int port = active ? smSnap.activePort : 0;
        WireGuardManager.TunnelConfig shownProfile = WireGuardManager.loadConfig(this);
        String rawProfileName = active && !smSnap.connectedProfileName.isEmpty()
                ? smSnap.connectedProfileName
                : (shownProfile != null && shownProfile.name != null ? shownProfile.name : "");
        String profileName = !rawProfileName.isEmpty()
                ? WgStrings.localizeProfileName(rawProfileName, isAr)
                : "";

        WireGuardManager.TunnelStats stats = new WireGuardManager.TunnelStats();
        stats.rxBytes = smSnap.rxBytes;
        stats.txBytes = smSnap.txBytes;
        stats.lastHandshakeSec = smSnap.handshakeSec;
        int handshakeStateCode = 0; // 0=idle, 1=handshaking, 2=verified, 3=stalled
        if (active && port > 0) {
            if (smSnap.handshakeHealthy) {
                mObservedActiveNoHsAtMs = 0L;
                handshakeStateCode = 2;
            } else {
                if (smSnap.observedActiveNoHsAtMs > 0L) {
                    mObservedActiveNoHsAtMs = smSnap.observedActiveNoHsAtMs;
                } else if (mObservedActiveNoHsAtMs <= 0L) {
                    mObservedActiveNoHsAtMs = SystemClock.elapsedRealtime();
                }
                long elapsedNoHs = Math.max(0L, SystemClock.elapsedRealtime() - mObservedActiveNoHsAtMs);
                handshakeStateCode = elapsedNoHs >= STALLED_HANDSHAKE_THRESHOLD_MS ? 3 : 1;
                if (mLiveRefreshTicker != null) {
                    mUiHandler.removeCallbacks(mLiveRefreshTicker);
                    mUiHandler.postDelayed(mLiveRefreshTicker, 2000L);
                }
            }
        } else {
            mObservedActiveNoHsAtMs = 0L;
        }

        LinearLayout stateRow = new LinearLayout(this);
        stateRow.setOrientation(LinearLayout.HORIZONTAL);
        stateRow.setGravity(Gravity.CENTER_VERTICAL);

        View dot = new View(this);
        dot.setContentDescription("wgplus_status_dot");
        int dotPx = WgTheme.dp(this, 8);
        int dotCol = busyOp
                ? theme.pendingDot
                : (handshakeStateCode == 2
                ? theme.activeDot
                : ((handshakeStateCode == 1 || handshakeStateCode == 3 || guarded) ? theme.pendingDot : theme.stoppedDot));
        dot.setBackground(WgTheme.statusDot(this, dotCol));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dotPx, dotPx);
        setMarginEnd(dotLp, WgTheme.dp(this, 9), isAr);
        stateRow.addView(dot, dotLp);

        TextView stateLabel = new TextView(this);
        stateLabel.setContentDescription("wgplus_status_headline");
        int labelCol = busyOp
                ? theme.pendingText
                : (handshakeStateCode == 2
                ? theme.activeText
                : ((handshakeStateCode == 1 || handshakeStateCode == 3 || guarded) ? theme.pendingText : theme.stoppedText));
        styleText(stateLabel, isAr, labelCol, 15f, true);
        if (busyOp) {
            if (smSnap.phase == WgTunnelStateMachine.Phase.CANCELLING) {
                stateLabel.setText(WgStrings.statusCancelling(isAr));
            } else if (smSnap.phase == WgTunnelStateMachine.Phase.PROVISIONING) {
                stateLabel.setText(WgStrings.statusGeneratingWarp(isAr));
            } else if (smSnap.phase == WgTunnelStateMachine.Phase.SWITCHING && !smSnap.targetProfileName.isEmpty()) {
                stateLabel.setText(WgStrings.statusSwitchingTo(isAr, smSnap.targetProfileName));
            } else {
                stateLabel.setText(WgStrings.statusConnecting(isAr));
            }
        } else if (handshakeStateCode == 2) {
            stateLabel.setText(WgStrings.statusActiveWithProfile(isAr, profileName, port));
        } else if (handshakeStateCode == 1) {
            stateLabel.setText(WgStrings.statusAwaitingHandshakeWithProfile(isAr, profileName));
        } else if (handshakeStateCode == 3) {
            stateLabel.setText(WgStrings.statusStalledWithProfile(isAr, profileName));
        } else if (guarded) {
            stateLabel.setText(WgStrings.statusKillSwitchGuarded(isAr, profileName));
        } else {
            stateLabel.setText(WgStrings.statusStoppedWithProfile(isAr, profileName));
        }
        stateRow.addView(stateLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statusCard.addView(stateRow);

        TextView helper = new TextView(this);
        styleText(helper, isAr, theme.textSecondary, 13f, false);
        if (busyOp) {
            helper.setText(WgStrings.verifyLoadingBody(isAr));
        } else if (sharedObserved) {
            helper.setText(WgStrings.sharedTunnelActiveSubline(isAr, port));
        } else if (handshakeStateCode == 2 || handshakeStateCode == 1) {
            helper.setText(WgStrings.liveStatsLine(isAr, stats.rxBytes, stats.txBytes, stats.lastHandshakeSec));
        } else if (handshakeStateCode == 3) {
            helper.setText(WgStrings.statusStalledHint(isAr));
        } else if (guarded) {
            helper.setText(WgStrings.statusKillSwitchSubline(isAr));
        } else {
            helper.setText(WgStrings.statusEmptyHint(isAr));
        }
        LinearLayout.LayoutParams helpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        helpLp.topMargin = WgTheme.dp(this, 6);
        statusCard.addView(helper, helpLp);

        if (smSnap.isBusy()) {
            Button cancelBusyBtn = createActionButton(
                    smSnap.phase == WgTunnelStateMachine.Phase.CANCELLING
                            ? WgStrings.cancellingBtn(isAr)
                            : WgStrings.cancelConnectBtn(isAr),
                    theme,
                    false
            );
            cancelBusyBtn.setContentDescription("wgplus_btn_cancel_connecting");
            cancelBusyBtn.setEnabled(smSnap.isCancellableOp());
            cancelBusyBtn.setOnClickListener(v ->
                    WgTunnelStateMachine.cancelOperation(this, sourceApk, null)
            );
            LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            cancelLp.topMargin = WgTheme.dp(this, 10);
            statusCard.addView(cancelBusyBtn, cancelLp);
        }

        if (!busyOp && handshakeStateCode == 3) {
            LinearLayout recoveryBox = new LinearLayout(this);
            recoveryBox.setOrientation(LinearLayout.VERTICAL);
            recoveryBox.setBackground(WgTheme.cardBackground(this, theme.pendingBg, theme.pendingBorder, 8f));
            int recPad = WgTheme.dp(this, 10);
            recoveryBox.setPadding(recPad, recPad, recPad, recPad);
            LinearLayout.LayoutParams recLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            recLp.topMargin = WgTheme.dp(this, 10);

            Button recAwgBtn = createActionButton(WgStrings.recoverAwgBtn(isAr), theme, true);
            recAwgBtn.setContentDescription("wgplus_btn_recover_awg");
            recAwgBtn.setEnabled(!busyOp);
            recAwgBtn.setOnClickListener(v -> {
                if (WgTunnelStateMachine.isBusy()) {
                    return;
                }
                WgTunnelStateMachine.startRecoverAwg(this, sourceApk, null);
            });
            recoveryBox.addView(recAwgBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            Button recWarpBtn = createActionButton(WgStrings.recoverWarpBtn(isAr), theme, true);
            recWarpBtn.setContentDescription("wgplus_btn_recover_warp");
            recWarpBtn.setEnabled(!busyOp);
            recWarpBtn.setOnClickListener(v -> launchQuickWarpFlow(isAr, sourceApk));
            LinearLayout.LayoutParams rwLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            rwLp.topMargin = WgTheme.dp(this, 6);
            recoveryBox.addView(recWarpBtn, rwLp);

            statusCard.addView(recoveryBox, recLp);
        }

        final WgPlusCoreService.CoreState coreStateNow = WgPlusCoreService.getState();
        final boolean coreActiveNow = coreStateNow != WgPlusCoreService.CoreState.STOPPED;
        final String displayProfile = !profileName.isEmpty() ? profileName : (isAr ? "تلقائي (WARP)" : "Auto (WARP)");
        final String displayProxy = (active && port > 0) ? ("127.0.0.1:" + port) : (coreActiveNow ? WgPlusCoreService.getStatusDetail() : (isAr ? "متوقف" : "Stopped"));

        if (mCurrentPage == Page.HOME) {
            // tgws Home: Clean Hero Status Card + Start/Stop + Live Summary Card
            statusCard.setBackground(WgTheme.cardBackground(this, theme.surfaceCard, theme.borderSubtle, 16f));
            boolean heroRunning = active || coreActiveNow;
            String heroLabel = (busyOp || coreStateNow == WgPlusCoreService.CoreState.STARTING)
                    ? (isAr ? "جاري التشغيل..." : "Starting...")
                    : (heroRunning ? (isAr ? "متصل ويعمل في الخلفية" : "Running") : (isAr ? "متوقف" : "Stopped"));
            stateLabel.setText(heroLabel);

            String subText;
            if (active && port > 0) {
                subText = displayProfile + " · 127.0.0.1:" + port;
            } else if (coreActiveNow) {
                subText = WgPlusCoreService.getStatusDetail();
            } else {
                subText = isAr
                        ? "اضغط تشغيل أو استخدم أيقونة الإعدادات السريعة"
                        : "Tap Start or use the Quick Settings tile";
            }
            helper.setText(subText);

            Button primaryToggleBtn = createActionButton(
                    heroRunning ? (isAr ? "إيقاف" : "Stop") : (isAr ? "تشغيل" : "Start"),
                    theme,
                    heroRunning
            );
            primaryToggleBtn.setContentDescription("wgplus_btn_primary_toggle");
            primaryToggleBtn.setOnClickListener(v -> {
                if (heroRunning) {
                    WgPlusCoreService.stop(this);
                    if (active || busyOp) {
                        WgTunnelStateMachine.disconnect(this, sourceApk, null);
                    }
                } else {
                    WgPlusCoreService.start(this);
                }
                mUiHandler.postDelayed(() -> {
                    if (!mDestroyed) {
                        renderScreen();
                    }
                }, 250L);
            });
            LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            toggleLp.topMargin = WgTheme.dp(this, 16);
            statusCard.addView(primaryToggleBtn, toggleLp);

            LinearLayout.LayoutParams statusCardLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            statusCardLp.bottomMargin = WgTheme.dp(this, 12);
            content.addView(statusCard, statusCardLp);

            // Compact tgws-style Metrics Card
            LinearLayout metricsCard = buildSummaryCard(
                    isAr, theme, cardPad,
                    isAr ? "الحالة المباشرة" : "Live Status",
                    displayProfile,
                    displayProxy,
                    active ? ("↓ " + WgStrings.formatBytes(isAr, stats.rxBytes) + "  ↑ " + WgStrings.formatBytes(isAr, stats.txBytes))
                            : (coreActiveNow ? (isAr ? "الخدمة نشطة" : "Core Active") : (isAr ? "في وضع الاستعداد" : "Standby"))
            );
            content.addView(metricsCard, createCardParamsWithBottom(12));

            java.util.List<KeepaliveStatusProvider.PendingClientApproval> pendingClients =
                    KeepaliveStatusProvider.getPendingClientApprovals(this);
            for (final KeepaliveStatusProvider.PendingClientApproval req : pendingClients) {
                content.addView(buildPendingClientApprovalCard(isAr, theme, cardPad, req), createCardParamsWithBottom(12));
            }
        } else if (mCurrentPage == Page.SETTINGS_HUB) {
            // tgws Settings Hub: Current Configuration Summary Card + 4 Category Cards
            content.addView(
                    buildSummaryCard(
                            isAr, theme, cardPad,
                            isAr ? "الإعدادات الحالية" : "Current Configuration",
                            displayProfile,
                            displayProxy,
                            coreActiveNow ? (isAr ? "خدمة الخلفية نشطة" : "Background Core Active") : (isAr ? "خدمة الخلفية متوقفة" : "Background Core Stopped")
                    ),
                    createCardParamsWithBottom(14)
            );

            content.addView(
                    buildCategoryCard(
                            isAr, theme, cardPad,
                            isAr ? "النفق والملفات" : "Tunnel & Profiles",
                            isAr ? "Cloudflare Smart (MASQUE + WARP)، الملفات، AWG 1.5، والمكالمات"
                                    : "Cloudflare Smart (MASQUE + WARP), Saved Profiles, AWG 1.5, VoIP Calls & Verify",
                            () -> {
                                mCurrentPage = Page.SETTINGS_CONNECTION;
                                renderScreen();
                            }
                    ),
                    createCardParamsWithBottom(10)
            );

            content.addView(
                    buildCategoryCard(
                            isAr, theme, cardPad,
                            isAr ? "الخدمة والاستمرارية" : "Background & Continuity",
                            isAr ? "خدمة الخلفية، أيقونة الإعدادات السريعة، قائمة الجاهزية، وتنظيف الكاش"
                                    : "Foreground Core Service, Quick Tile, Readiness Checklist, Stealth Guard & Cache",
                            () -> {
                                mCurrentPage = Page.SETTINGS_CONTINUITY;
                                renderScreen();
                            }
                    ),
                    createCardParamsWithBottom(10)
            );

            content.addView(
                    buildCategoryCard(
                            isAr, theme, cardPad,
                            isAr ? "التشخيص والسجلات" : "Diagnostics & Logs",
                            isAr ? "فحص سجلات النفق وحالة الإضافة وتصدير التقارير"
                                    : "Inspect tunnel logs, Xposed hook health, and export diagnostics",
                            () -> WireGuardDialog.showDiagnosticsModal(this, sourceApk, isAr, theme)
                    ),
                    createCardParamsWithBottom(10)
            );

            content.addView(
                    buildCategoryCard(
                            isAr, theme, cardPad,
                            isAr ? "التطبيق والمظهر" : "App & Preferences",
                            isAr ? "المظهر (داكن/فاتح)، اللغة (العربية/English)، والقناة الرسمية"
                                    : "Theme (Dark / Light), Language (EN / AR), Official Channel & Version",
                            () -> {
                                mCurrentPage = Page.SETTINGS_APP;
                                renderScreen();
                            }
                    ),
                    createCardParamsWithBottom(12)
            );
        } else if (mCurrentPage == Page.SETTINGS_CONNECTION) {
            // Tunnel & Profiles sub-page
            statusCard.setBackground(WgTheme.cardBackground(this, theme.surfaceCard, theme.borderSubtle, 16f));

            Button openConfigBtn = createActionButton(
                    isAr ? "فتح إعدادات WireGuard و Cloudflare الكاملة" : "Open Full WireGuard & Cloudflare Config",
                    theme, false
            );
            openConfigBtn.setContentDescription("wgplus_btn_manage");
            openConfigBtn.setOnClickListener(v ->
                    WireGuardDialog.show(this, null, sourceApk, this::renderScreen)
            );
            LinearLayout.LayoutParams cfgLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            cfgLp.topMargin = WgTheme.dp(this, 14);
            statusCard.addView(openConfigBtn, cfgLp);

            Button quickWarpBtn = createActionButton(WgStrings.quickWarpBtn(isAr, busyOp), theme, true);
            quickWarpBtn.setContentDescription("wgplus_btn_quick_warp");
            quickWarpBtn.setEnabled(!busyOp);
            quickWarpBtn.setOnClickListener(v -> launchQuickWarpFlow(isAr, sourceApk));
            LinearLayout.LayoutParams qwLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            qwLp.topMargin = WgTheme.dp(this, 10);
            statusCard.addView(quickWarpBtn, qwLp);

            content.addView(statusCard, createCardParamsWithBottom(12));
        } else if (mCurrentPage == Page.SETTINGS_CONTINUITY) {
            // Background & Continuity sub-page
            String coreBtnLabel = coreActiveNow
                    ? (isAr ? "إيقاف خدمة الخلفية (" + WgPlusCoreService.getStatusDetail() + ")" : "Stop Background Core (" + WgPlusCoreService.getStatusDetail() + ")")
                    : (isAr ? "تشغيل خدمة الخلفية المستمرة" : "Start Background Core Service");
            Button coreServiceBtn = createActionButton(coreBtnLabel, theme, !coreActiveNow);
            coreServiceBtn.setContentDescription("wgplus_btn_core_service");
            coreServiceBtn.setOnClickListener(v -> {
                if (WgPlusCoreService.getState() != WgPlusCoreService.CoreState.STOPPED) {
                    WgPlusCoreService.stop(this);
                } else {
                    WgPlusCoreService.start(this);
                }
                mUiHandler.postDelayed(() -> {
                    if (!mDestroyed) {
                        renderScreen();
                    }
                }, 250L);
            });
            LinearLayout.LayoutParams coreLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            coreLp.bottomMargin = WgTheme.dp(this, 12);
            content.addView(coreServiceBtn, coreLp);

            java.util.List<KeepaliveStatusProvider.PendingClientApproval> pendingClients =
                    KeepaliveStatusProvider.getPendingClientApprovals(this);
            for (final KeepaliveStatusProvider.PendingClientApproval req : pendingClients) {
                content.addView(buildPendingClientApprovalCard(isAr, theme, cardPad, req), createCardParamsWithBottom(12));
            }

            content.addView(
                    buildReadinessChecklistCard(isAr, theme, cardPad, hasProfile, handshakeStateCode, active, port),
                    createCardParamsWithBottom(12)
            );

            content.addView(buildHybridContinuityCard(isAr, theme, cardPad), createCardParamsWithBottom(12));
        } else if (mCurrentPage == Page.SETTINGS_APP) {
            // App & Preferences sub-page
            Button themeToggle = createActionButton(
                    (isAr ? "المظهر: " : "Theme: ") + WgStrings.themeToggleLabel(isAr, isDark),
                    theme, true
            );
            themeToggle.setContentDescription("wgplus_btn_theme");
            themeToggle.setOnClickListener(v -> {
                WireGuardManager.setDarkTheme(this, !isDark);
                renderScreen();
            });
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            tLp.bottomMargin = WgTheme.dp(this, 10);
            content.addView(themeToggle, tLp);

            Button langToggle = createActionButton(
                    (isAr ? "اللغة: " : "Language: ") + WgStrings.langToggleLabel(isAr),
                    theme, true
            );
            langToggle.setContentDescription("wgplus_btn_lang");
            langToggle.setOnClickListener(v -> {
                WireGuardManager.setArabic(this, !isAr);
                renderScreen();
            });
            LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            lLp.bottomMargin = WgTheme.dp(this, 10);
            content.addView(langToggle, lLp);

            Button channelEntryBtn = createActionButton(WgStrings.officialChannelBtn(isAr), theme, false);
            channelEntryBtn.setContentDescription("wgplus_btn_channel");
            channelEntryBtn.setOnClickListener(v ->
                    WireGuardManager.openOfficialChannel(this, null)
            );
            content.addView(channelEntryBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));
        }

        String verName = WgStrings.VERSION_LABEL;
        try {
            verName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        TextView versionFooter = new TextView(this);
        versionFooter.setText("WireGuard Plus \u00B7 v" + verName);
        versionFooter.setTextColor(theme.textSecondary);
        versionFooter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        versionFooter.setTypeface(Typeface.MONOSPACE);
        versionFooter.setAlpha(0.65f);
        versionFooter.setGravity(Gravity.CENTER);
        versionFooter.setPadding(0, WgTheme.dp(this, 16), 0, WgTheme.dp(this, 6));
        content.addView(versionFooter, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        setContentView(screenRoot);
        if (prevScrollY > 0) {
            scrollView.post(() -> scrollView.scrollTo(0, prevScrollY));
        }
    }

    private void launchQuickWarpFlow(final boolean isAr, final String sourceApk) {
        if (WgTunnelStateMachine.isBusy() || mQuickWarpBusy) {
            return;
        }
        WgPlusCoreService.ensureRunning(this);
        WgTunnelStateMachine.startQuickWarp(this, sourceApk, null, false);
    }

    private LinearLayout buildPendingClientApprovalCard(
            final boolean isAr,
            WgTheme theme,
            int cardPad,
            final KeepaliveStatusProvider.PendingClientApproval req
    ) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(WgTheme.cardBackground(this, theme.pendingBg, theme.pendingBorder, 12f));
        card.setPadding(cardPad, cardPad, cardPad, cardPad);

        TextView title = new TextView(this);
        styleText(title, isAr, theme.pendingText, 14.5f, true);
        title.setText(WgStrings.pendingClientApprovalTitle(isAr, req.certChanged));
        card.addView(title);

        String certPrefix = req.certSha256 != null && req.certSha256.length() >= 12
                ? req.certSha256.substring(0, 12)
                : String.valueOf(req.certSha256);
        TextView desc = new TextView(this);
        styleText(desc, isAr, theme.textSecondary, 12.5f, false);
        desc.setText(WgStrings.pendingClientApprovalDesc(isAr, req.pkg, certPrefix, req.certChanged));
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        dLp.topMargin = WgTheme.dp(this, 6);
        dLp.bottomMargin = WgTheme.dp(this, 10);
        card.addView(desc, dLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        Button approveBtn = createActionButton(WgStrings.approveClientBtn(isAr), theme, false);
        approveBtn.setContentDescription("wgplus_btn_approve_client_" + req.pkg);
        approveBtn.setOnClickListener(v -> {
            KeepaliveStatusProvider.approveClientCertificate(this, req.pkg, req.certSha256);
            Toast.makeText(this, WgStrings.clientApprovedToast(isAr, req.pkg), Toast.LENGTH_SHORT).show();
            renderScreen();
        });
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        setMarginEnd(aLp, WgTheme.dp(this, 8), isAr);
        row.addView(approveBtn, aLp);

        Button rejectBtn = createActionButton(WgStrings.rejectClientBtn(isAr), theme, true);
        rejectBtn.setContentDescription("wgplus_btn_reject_client_" + req.pkg);
        rejectBtn.setOnClickListener(v -> {
            KeepaliveStatusProvider.rejectClientCertificate(this, req.pkg, req.certSha256);
            Toast.makeText(this, WgStrings.clientRejectedToast(isAr, req.pkg), Toast.LENGTH_SHORT).show();
            renderScreen();
        });
        row.addView(rejectBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        card.addView(row);
        return card;
    }

    private LinearLayout buildReadinessChecklistCard(
            final boolean isAr,
            WgTheme theme,
            int cardPad,
            boolean hasProfile,
            int handshakeStateCode,
            final boolean tunnelActive,
            final int tunnelPort
    ) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(WgTheme.cardBackground(this, theme.surfaceCard, theme.borderSubtle, 12f));
        card.setPadding(cardPad, cardPad, cardPad, cardPad);

        TextView heading = new TextView(this);
        styleText(heading, isAr, theme.textPrimary, 15f, true);
        heading.setText(WgStrings.readinessHeading(isAr));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        hLp.bottomMargin = WgTheme.dp(this, 10);
        card.addView(heading, hLp);

        Bundle hookBundle = KeepaliveStatusProvider.readHookTelemetryBundle(this);
        String hookedPkg = hookBundle.getString(KeepaliveStatusProvider.RESULT_HOOK_PKG, "");
        String instRaw = hookBundle.getString(KeepaliveStatusProvider.RESULT_INSTANCES_JSON, "[]");
        int activeClientCount = 0;
        try {
            if (instRaw != null && instRaw.trim().startsWith("[")) {
                activeClientCount = new org.json.JSONArray(instRaw).length();
            }
        } catch (Throwable ignored) {
        }
        java.util.List<String> installedTargets = ContinuityBridgeManager.getInstalledTargetPackages(this);
        boolean hookVerified = (hookedPkg != null && !hookedPkg.trim().isEmpty()) || activeClientCount > 0;
        if (!mGuideUserToggled) {
            mGuideExpanded = !hookVerified;
        }
        String hookSummaryDisplay = hookedPkg != null ? hookedPkg.trim() : "";
        if (installedTargets.size() > 1 && activeClientCount > 0) {
            hookSummaryDisplay = activeClientCount + "/" + installedTargets.size() + " apps (" + hookSummaryDisplay + ")";
        }

        addChecklistItem(
                card, isAr, theme,
                hasProfile ? theme.activeDot : theme.stoppedDot,
                hasProfile ? theme.textPrimary : theme.textSecondary,
                WgStrings.readinessItemServer(isAr, hasProfile)
        );
        addChecklistItem(
                card, isAr, theme,
                hookVerified ? theme.activeDot : theme.pendingDot,
                hookVerified ? theme.textPrimary : theme.textSecondary,
                WgStrings.readinessItemHook(isAr, hookSummaryDisplay)
        );
        int hsDot = (handshakeStateCode == 2)
                ? theme.activeDot
                : ((handshakeStateCode == 1 || handshakeStateCode == 3) ? theme.pendingDot : theme.stoppedDot);
        addChecklistItem(
                card, isAr, theme,
                hsDot,
                handshakeStateCode == 2 ? theme.activeText : theme.textSecondary,
                WgStrings.readinessItemHandshake(isAr, handshakeStateCode)
        );

        if (tunnelActive && tunnelPort > 0 && !hookVerified && !installedTargets.isEmpty()) {
            Button bindTgBtn = createActionButton(WgStrings.standaloneBindTelegramBtn(isAr), theme, false);
            bindTgBtn.setContentDescription("wgplus_btn_bind_tg_socks");
            bindTgBtn.setOnClickListener(v -> launchStandaloneTelegramProxyBind(isAr, tunnelPort, installedTargets.get(0)));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            bLp.topMargin = WgTheme.dp(this, 6);
            card.addView(bindTgBtn, bLp);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isBatteryOptimizationIgnored()) {
            Button battBtn = createActionButton(WgStrings.allowUnrestrictedBatteryBtn(isAr), theme, true);
            battBtn.setContentDescription("wgplus_btn_unrestricted_battery");
            battBtn.setOnClickListener(v -> requestIgnoreBatteryOptimizations());
            LinearLayout.LayoutParams batLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            batLp.topMargin = WgTheme.dp(this, 6);
            card.addView(battBtn, batLp);
        }

        Button toggleGuideBtn = createActionButton(WgStrings.launcherStepsToggleBtn(isAr, mGuideExpanded), theme, true);
        toggleGuideBtn.setContentDescription("wgplus_toggle_guide");
        toggleGuideBtn.setOnClickListener(v -> {
            mGuideUserToggled = true;
            mGuideExpanded = !mGuideExpanded;
            renderScreen();
        });
        LinearLayout.LayoutParams tgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        tgLp.topMargin = WgTheme.dp(this, 6);
        card.addView(toggleGuideBtn, tgLp);

        if (mGuideExpanded) {
            LinearLayout guideBox = new LinearLayout(this);
            guideBox.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams gbLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            gbLp.topMargin = WgTheme.dp(this, 10);

            String[] steps = WgStrings.launcherSteps(isAr);
            for (int i = 0; i < steps.length; i++) {
                TextView stepView = new TextView(this);
                styleText(stepView, isAr, theme.textSecondary, 13f, false);
                stepView.setLineSpacing(WgTheme.dp(this, 3), 1.0f);
                stepView.setText(steps[i]);
                LinearLayout.LayoutParams stepLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                if (i < steps.length - 1) {
                    stepLp.bottomMargin = WgTheme.dp(this, 7);
                }
                guideBox.addView(stepView, stepLp);
            }
            card.addView(guideBox, gbLp);
        }

        Button cleanCacheBtn = createActionButton(WgStrings.cleanAllClientsCacheBtn(isAr, mCleaningCache), theme, true);
        cleanCacheBtn.setContentDescription("wgplus_btn_clean_cache");
        cleanCacheBtn.setEnabled(!mCleaningCache);
        cleanCacheBtn.setOnClickListener(v -> {
            if (mCleaningCache) {
                return;
            }
            mCleaningCache = true;
            renderScreen();
            new Thread(() -> {
                ModuleHygieneManager.EcosystemHygieneReport report =
                        ModuleHygieneManager.cleanCompanionAndAllLinkedClientsSafely(this);
                runOnUiThread(() -> {
                    mCleaningCache = false;
                    if (!mDestroyed) {
                        Toast.makeText(
                                this,
                                WgStrings.toastEcosystemCacheCleaned(
                                        isAr,
                                        report.freedBytes,
                                        report.filesDeleted,
                                        report.clientsTargeted
                                ),
                                Toast.LENGTH_SHORT
                        ).show();
                        renderScreen();
                    }
                });
            }, "wgplus-clean-cache").start();
        });
        LinearLayout.LayoutParams ccLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        ccLp.topMargin = WgTheme.dp(this, 8);
        card.addView(cleanCacheBtn, ccLp);

        return card;
    }

    private void addChecklistItem(
            LinearLayout parent,
            boolean isAr,
            WgTheme theme,
            int dotColor,
            int textColor,
            String text
    ) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        rLp.bottomMargin = WgTheme.dp(this, 7);

        View dot = new View(this);
        int dotPx = WgTheme.dp(this, 8);
        dot.setBackground(WgTheme.statusDot(this, dotColor));
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dotPx, dotPx);
        setMarginEnd(dLp, WgTheme.dp(this, 9), isAr);
        row.addView(dot, dLp);

        TextView tv = new TextView(this);
        styleText(tv, isAr, textColor, 13.5f, false);
        tv.setText(text);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        parent.addView(row, rLp);
    }

    private void launchStandaloneTelegramProxyBind(boolean isAr, int port, String preferredPkg) {
        try {
            WireGuardManager.syncForegroundKeepaliveService(this, true);
        } catch (Throwable ignored) {
        }
        String user = WgSyncAndCreds.getClientSocksUser(this);
        String pass = WgSyncAndCreds.getActiveSocksPass(this);
        String uriStr = "tg://socks?server=127.0.0.1&port=" + port
                + "&user=" + Uri.encode(user != null ? user : "")
                + "&pass=" + Uri.encode(pass != null ? pass : "");
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(uriStr));
        if (preferredPkg != null && !preferredPkg.isEmpty()) {
            i.setPackage(preferredPkg);
        }
        try {
            startActivity(i);
            Toast.makeText(this, WgStrings.standaloneBindTelegramToast(isAr), Toast.LENGTH_LONG).show();
        } catch (Throwable firstErr) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)));
                Toast.makeText(this, WgStrings.standaloneBindTelegramToast(isAr), Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean isBatteryOptimizationIgnored() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }
        try {
            Intent req = new Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())
            );
            startActivity(req);
        } catch (Throwable err) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable ignored) {
            }
        }
    }

    private LinearLayout buildHybridContinuityCard(boolean isAr, WgTheme theme, int cardPad) {
        LinearLayout hybridCard = new LinearLayout(this);
        hybridCard.setOrientation(LinearLayout.VERTICAL);
        hybridCard.setBackground(WgTheme.cardBackground(this, theme.surfaceCard, theme.borderSubtle, 12f));
        hybridCard.setPadding(cardPad, cardPad, cardPad, cardPad);

        TextView heading = new TextView(this);
        styleText(heading, isAr, theme.textSecondary, 12.5f, true);
        heading.setText(WgStrings.hybridHeading(isAr));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        hLp.bottomMargin = WgTheme.dp(this, 4);
        hybridCard.addView(heading, hLp);

        TextView optNote = new TextView(this);
        styleText(optNote, isAr, theme.textHint, 12.2f, false);
        optNote.setText(WgStrings.hybridOptionalNote(isAr));
        LinearLayout.LayoutParams optLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        optLp.bottomMargin = WgTheme.dp(this, 8);
        hybridCard.addView(optNote, optLp);

        Button collapseBtn = createActionButton(WgStrings.hybridToggleCardBtn(isAr, mContinuityExpanded), theme, true);
        collapseBtn.setContentDescription("wgplus_toggle_continuity");
        collapseBtn.setOnClickListener(v -> {
            mContinuityExpanded = !mContinuityExpanded;
            renderScreen();
        });
        hybridCard.addView(collapseBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        if (!mContinuityExpanded) {
            return hybridCard;
        }

        ContinuityBridgeManager.StealthSnapshot snap = ContinuityBridgeManager.captureStatusSnapshot(this);

        LinearLayout tierRow = new LinearLayout(this);
        tierRow.setOrientation(LinearLayout.HORIZONTAL);
        tierRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams trHeadLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        trHeadLp.topMargin = WgTheme.dp(this, 12);

        View dot = new View(this);
        int dotPx = WgTheme.dp(this, 8);
        int dotCol = snap.tier == ContinuityBridgeManager.ContinuityTier.HYBRID_FULL
                ? theme.activeDot
                : (snap.stealthProtected ? theme.pendingDot : theme.stoppedDot);
        dot.setBackground(WgTheme.statusDot(this, dotCol));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dotPx, dotPx);
        setMarginEnd(dotLp, WgTheme.dp(this, 9), isAr);
        tierRow.addView(dot, dotLp);

        TextView tierLabel = new TextView(this);
        int tierColor = snap.tier == ContinuityBridgeManager.ContinuityTier.HYBRID_FULL
                ? theme.activeText
                : (snap.stealthProtected ? theme.pendingText : theme.textPrimary);
        styleText(tierLabel, isAr, tierColor, 14.5f, true);
        tierLabel.setText(WgStrings.hybridTierLabel(isAr, snap.tier));
        tierRow.addView(tierLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hybridCard.addView(tierRow, trHeadLp);

        TextView detailView = new TextView(this);
        styleText(detailView, isAr, theme.textSecondary, 12.5f, false);
        detailView.setText(WgStrings.hybridDetailLine(isAr, snap));
        LinearLayout.LayoutParams detLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        detLp.topMargin = WgTheme.dp(this, 5);
        hybridCard.addView(detailView, detLp);

        LinearLayout toggleRow = new LinearLayout(this);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        trLp.topMargin = WgTheme.dp(this, 10);

        TextView toggleLabel = new TextView(this);
        styleText(toggleLabel, isAr, theme.textPrimary, 13.5f, false);
        toggleLabel.setText(WgStrings.hybridStealthToggleTitle(isAr));
        LinearLayout.LayoutParams tlLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        setMarginEnd(tlLp, WgTheme.dp(this, 8), isAr);
        toggleRow.addView(toggleLabel, tlLp);

        Switch stealthSwitch = new Switch(this);
        stealthSwitch.setChecked(snap.stealthHybridEnabled);
        stealthSwitch.setMinHeight(WgTheme.dp(this, 44));
        styleSwitchColors(stealthSwitch, theme);
        stealthSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
            ContinuityBridgeManager.setStealthHybridEnabled(this, isChecked);
            renderScreen();
        });
        toggleRow.addView(stealthSwitch);
        hybridCard.addView(toggleRow, trLp);

        LinearLayout tcpToggleRow = new LinearLayout(this);
        tcpToggleRow.setOrientation(LinearLayout.HORIZONTAL);
        tcpToggleRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tcpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        tcpLp.topMargin = WgTheme.dp(this, 6);

        TextView tcpLabel = new TextView(this);
        styleText(tcpLabel, isAr, theme.textPrimary, 13.0f, false);
        tcpLabel.setText(WgStrings.hybridMobileTcpToggleTitle(isAr));
        LinearLayout.LayoutParams tcpLblLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        setMarginEnd(tcpLblLp, WgTheme.dp(this, 8), isAr);
        tcpToggleRow.addView(tcpLabel, tcpLblLp);

        Switch tcpSwitch = new Switch(this);
        tcpSwitch.setChecked(BuiltinAdbKeyManager.isMobileTcpHealEnabled(this));
        tcpSwitch.setMinHeight(WgTheme.dp(this, 44));
        styleSwitchColors(tcpSwitch, theme);
        tcpSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
            BuiltinAdbKeyManager.setMobileTcpHealEnabled(this, isChecked);
            renderScreen();
        });
        tcpToggleRow.addView(tcpSwitch);
        hybridCard.addView(tcpToggleRow, tcpLp);

        final boolean sovereignReady = ContinuityBridgeManager.hasAnyPrivilegeBackend(this);
        final boolean wirelessPairingAvailable = !snap.rootActive
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && !snap.builtinAdbPaired;
        final boolean needsOneTimeSetup = !sovereignReady && wirelessPairingAvailable;
        String primaryLabel = needsOneTimeSetup
                ? WgStrings.hybridActionOneTimeSetup(isAr)
                : WgStrings.hybridActionActivateNow(isAr);
        Button primaryBtn = createActionButton(primaryLabel, theme, false);
        primaryBtn.setOnClickListener(v -> {
            if (needsOneTimeSetup) {
                startBuiltinWirelessPairingFlow(isAr);
            } else {
                triggerHybridActivation(isAr);
            }
        });
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        pLp.topMargin = WgTheme.dp(this, 10);
        hybridCard.addView(primaryBtn, pLp);

        if (sovereignReady && wirelessPairingAvailable) {
            Button pairBtn = createActionButton(
                    WgStrings.hybridActionOneTimeSetup(isAr),
                    theme,
                    true
            );
            pairBtn.setOnClickListener(v -> startBuiltinWirelessPairingFlow(isAr));
            LinearLayout.LayoutParams pairLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            pairLp.topMargin = WgTheme.dp(this, 8);
            hybridCard.addView(pairBtn, pairLp);
        }

        if (!snap.listenerEnabled && !sovereignReady) {
            Button listenerBtn = createActionButton(
                    WgStrings.hybridActionOpenListenerSettings(isAr),
                    theme,
                    true
            );
            listenerBtn.setOnClickListener(v -> {
                try {
                    startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                } catch (Throwable ignored) {
                }
            });
            LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            lLp.topMargin = WgTheme.dp(this, 8);
            hybridCard.addView(listenerBtn, lLp);
        }

        TextView noteView = new TextView(this);
        styleText(noteView, isAr, theme.textHint, 12f, false);
        noteView.setLineSpacing(WgTheme.dp(this, 2), 1.0f);
        noteView.setText(WgStrings.hybridHelperNote(isAr));
        LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        nLp.topMargin = WgTheme.dp(this, 10);
        hybridCard.addView(noteView, nLp);

        return hybridCard;
    }

    private void triggerHybridActivation(boolean isAr) {
        ContinuityBridgeManager.activateHybridAsync(this, () -> runOnUiThread(() -> {
            if (mDestroyed) {
                return;
            }
            ContinuityBridgeManager.StealthSnapshot now = ContinuityBridgeManager.captureStatusSnapshot(this);
            Toast.makeText(
                    this,
                    WgStrings.hybridAppliedToast(isAr, now.stealthProtected),
                    Toast.LENGTH_SHORT
            ).show();
            renderScreen();
        }));
    }

    private void startBuiltinWirelessPairingFlow(boolean isAr) {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            mPendingPairingAfterNotifPermission = true;
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_POST_NOTIFICATIONS);
            return;
        }
        launchPairingServiceAndDevSettings(isAr);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_POST_NOTIFICATIONS && mPendingPairingAfterNotifPermission) {
            mPendingPairingAfterNotifPermission = false;
            boolean granted = grantResults != null
                    && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                launchPairingServiceAndDevSettings(WireGuardManager.isArabic(this));
            } else {
                Toast.makeText(
                        this,
                        WgStrings.hybridPairingHintToast(WireGuardManager.isArabic(this)),
                        Toast.LENGTH_LONG
                ).show();
            }
        }
    }

    private void launchPairingServiceAndDevSettings(boolean isAr) {
        AdbPairingService.startForPairing(this);
        try {
            Intent devSettings = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            devSettings.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
            devSettings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(devSettings);
        } catch (Throwable ignored) {
        }
        Toast.makeText(this, WgStrings.hybridPairingHintToast(isAr), Toast.LENGTH_LONG).show();
    }

    private Button createActionButton(String text, WgTheme theme, boolean secondary) {
        Button btn = new Button(this);
        btn.setAllCaps(false);
        btn.setText(text);
        btn.setTextColor(secondary ? theme.textPrimary : theme.onAccent);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        btn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        btn.setLineSpacing(WgTheme.dp(this, 2), 1.06f);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            btn.setLetterSpacing(0f);
        }
        int minH = WgTheme.dp(this, 46);
        btn.setMinHeight(minH);
        btn.setMinimumHeight(minH);
        btn.setFocusable(true);
        btn.setPadding(WgTheme.dp(this, 14), WgTheme.dp(this, 10), WgTheme.dp(this, 14), WgTheme.dp(this, 10));
        btn.setBackground(WgTheme.interactiveBackground(
                this,
                secondary ? theme.surfaceSecondaryBtn : theme.accentPrimary,
                secondary ? theme.surfaceSecondaryBtnPressed : theme.accentPressed,
                secondary ? theme.borderSubtle : theme.accentPrimary,
                theme.textPrimary,
                10f
        ));
        return btn;
    }

    private LinearLayout.LayoutParams createCardParamsWithBottom(int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = WgTheme.dp(this, bottomDp);
        return lp;
    }

    private Button createHeaderChip(String text, WgTheme theme) {
        Button btn = new Button(this);
        btn.setAllCaps(false);
        btn.setText(text);
        btn.setTextColor(theme.textPrimary);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        btn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            btn.setLetterSpacing(0f);
        }
        int minSize = WgTheme.dp(this, 44);
        btn.setMinHeight(minSize);
        btn.setMinimumHeight(minSize);
        btn.setMinWidth(minSize);
        btn.setMinimumWidth(minSize);
        btn.setFocusable(true);
        btn.setPadding(WgTheme.dp(this, 12), WgTheme.dp(this, 7), WgTheme.dp(this, 12), WgTheme.dp(this, 7));
        btn.setBackground(WgTheme.interactiveBackground(
                this,
                theme.surfaceSecondaryBtn,
                theme.surfaceSecondaryBtnPressed,
                theme.borderSubtle,
                theme.accentPrimary,
                8f
        ));
        return btn;
    }

    private static void styleSwitchColors(Switch sw, WgTheme theme) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            int[][] states = new int[][]{
                    new int[]{android.R.attr.state_checked},
                    new int[]{}
            };
            int thumbOn = theme.isDark ? theme.activeDot : theme.accentPrimary;
            int thumbOff = theme.isDark ? theme.textSecondary : theme.surfaceCard;
            int trackOn = theme.isDark ? theme.activeBorder : theme.pendingBorder;
            int trackOff = theme.borderSubtle;
            sw.setThumbTintList(new ColorStateList(states, new int[]{thumbOn, thumbOff}));
            sw.setTrackTintList(new ColorStateList(states, new int[]{trackOn, trackOff}));
        }
    }

    private void applySystemBars(WgTheme theme) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Window window = getWindow();
            if (window != null) {
                window.setStatusBarColor(theme.surfaceBase);
                window.setNavigationBarColor(theme.surfaceBase);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    View decor = window.getDecorView();
                    int flags = decor.getSystemUiVisibility();
                    if (theme.isDark) {
                        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    } else {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    }
                    decor.setSystemUiVisibility(flags);
                }
            }
        }
    }

    private static void styleText(TextView tv, boolean isAr, int color, float sizeSp, boolean bold) {
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        tv.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
        tv.setGravity(isAr ? Gravity.RIGHT : Gravity.LEFT);
        tv.setLineSpacing(WgTheme.dp(tv.getContext(), isAr ? 4f : 2f), isAr ? 1.12f : 1.06f);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            tv.setLetterSpacing(0f);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            tv.setTextDirection(isAr ? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR);
        }
    }

    private static void setMarginEnd(LinearLayout.LayoutParams lp, int px, boolean isAr) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            lp.setMarginEnd(px);
        } else if (isAr) {
            lp.leftMargin = px;
        } else {
            lp.rightMargin = px;
        }
    }

    private LinearLayout buildSummaryCard(
            boolean isAr,
            WgTheme theme,
            int cardPad,
            String titleText,
            String profileValue,
            String proxyValue,
            String statusValue
    ) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(WgTheme.cardBackground(this, theme.surfaceCard, theme.borderSubtle, 16f));
        card.setPadding(cardPad, cardPad, cardPad, cardPad);

        TextView title = new TextView(this);
        styleText(title, isAr, theme.textPrimary, 15f, true);
        title.setText(titleText);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        tLp.bottomMargin = WgTheme.dp(this, 8);
        card.addView(title, tLp);

        addMetricLine(card, isAr, theme, isAr ? "الملف" : "Profile", profileValue);
        addMetricLine(card, isAr, theme, isAr ? "البروكسي" : "Proxy", proxyValue);
        addMetricLine(card, isAr, theme, isAr ? "الحالة" : "Status", statusValue);
        return card;
    }

    private void addMetricLine(LinearLayout parent, boolean isAr, WgTheme theme, String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        rLp.topMargin = WgTheme.dp(this, 4);

        TextView lbl = new TextView(this);
        styleText(lbl, isAr, theme.textSecondary, 13f, false);
        lbl.setText(label);
        row.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView val = new TextView(this);
        styleText(val, isAr, theme.textPrimary, 13f, true);
        val.setText(value);
        row.addView(val, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        parent.addView(row, rLp);
    }

    private LinearLayout buildCategoryCard(
            boolean isAr,
            WgTheme theme,
            int cardPad,
            String titleText,
            String subtitleText,
            Runnable onClick
    ) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(WgTheme.cardBackground(this, theme.surfaceCard, theme.borderSubtle, 16f));
        card.setPadding(cardPad, cardPad, cardPad, cardPad);
        card.setClickable(true);
        card.setFocusable(true);
        card.setOnClickListener(v -> {
            if (onClick != null) {
                onClick.run();
            }
        });

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        styleText(title, isAr, theme.textPrimary, 15f, true);
        title.setText(titleText);
        textCol.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        TextView sub = new TextView(this);
        styleText(sub, isAr, theme.textSecondary, 12.5f, false);
        sub.setText(subtitleText);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        subLp.topMargin = WgTheme.dp(this, 3);
        textCol.addView(sub, subLp);

        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
        );
        setMarginEnd(colLp, WgTheme.dp(this, 10), isAr);
        card.addView(textCol, colLp);

        TextView arrow = new TextView(this);
        styleText(arrow, isAr, theme.textSecondary, 16f, true);
        arrow.setText(isAr ? "←" : "→");
        card.addView(arrow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        return card;
    }

    private static void setMarginStart(LinearLayout.LayoutParams lp, int px, boolean isAr) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            lp.setMarginStart(px);
        } else if (isAr) {
            lp.rightMargin = px;
        } else {
            lp.leftMargin = px;
        }
    }
}
