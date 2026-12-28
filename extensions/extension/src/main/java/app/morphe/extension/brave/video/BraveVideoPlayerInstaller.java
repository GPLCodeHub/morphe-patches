package app.morphe.extension.brave.video;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.lang.ref.WeakReference;

/**
 * Process-wide lifecycle coordinator for the Quetta-style Brave video player.
 *
 * <p>Hooked from the browser launcher activity's {@code onResume()} (or {@code onStart()})
 * via a single-register static call. All timers pause immediately when the activity
 * leaves the foreground to keep background CPU and battery overhead at zero.
 */
public final class BraveVideoPlayerInstaller {

    private static final String TAG = "BraveVideoPlayer";
    private static final long ACTIVE_POLL_MS = 450L;
    private static final long IDLE_POLL_MS = 1400L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean sCallbacksRegistered;
    private static volatile boolean sBridgeBootstrapped;
    private static volatile boolean sBootstrapUseJni;
    private static volatile boolean sNativeFullscreen;
    private static volatile boolean sPolling;
    private static volatile boolean sHasRecentVideo;

    private static volatile WeakReference<Activity> sCurrentActivity = new WeakReference<>(null);
    private static volatile BraveVideoOverlayView sOverlay;
    private static volatile WeakReference<Activity> sOverlayOwner = new WeakReference<>(null);

    // Sleep timer state (0 = off, >0 = minutes, -1 = end of video)
    private static volatile int sSleepOption;
    private static volatile long sSleepDeadlineMs;

    private static final Runnable POLL_RUNNABLE = new Runnable() {
        @Override
        public void run() {
            if (!sPolling) return;
            Activity activity = sCurrentActivity.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                sPolling = false;
                return;
            }
            checkSleepTimer();
            pollJsState();
            long nextDelay = (sOverlay != null || sHasRecentVideo || sNativeFullscreen)
                    ? ACTIVE_POLL_MS
                    : IDLE_POLL_MS;
            MAIN.postDelayed(this, nextDelay);
        }
    };

    private BraveVideoPlayerInstaller() {}

    /**
     * Replaced at patch time with the exact resolved (possibly R8-shrunk)
     * {@code WebContentsImpl} direct or {@code J/N.VJOO} configuration.
     * The volatile branch prevents D8 from dead-code-eliminating the 7-arg call,
     * keeping at least 7 Dalvik registers available for invoke-static/range {v0..v6}.
     */
    private static void bootstrapResolvedNames() {
        String wc = "org.chromium.content.browser.webcontents.WebContentsImpl";
        String cb = "org.chromium.content_public.browser.JavaScriptCallback";
        String destroyed = "isDestroyed";
        String evalOrJniClass = "evaluateJavaScript";
        String jniMethod = "";
        int jniId = -1;
        String nativePtrField = "";
        if (sBootstrapUseJni) {
            configureJniBridge(wc, cb, destroyed, evalOrJniClass, jniMethod, jniId, nativePtrField);
        } else {
            configureBridge(wc, evalOrJniClass, cb, destroyed);
        }
    }

    /** Called by patch-injected hook right after {@code super.onResume()}/{@code super.onStart()}. */
    public static void onActivityResumed(Activity activity) {
        if (activity == null) return;
        if (!sBridgeBootstrapped) {
            sBridgeBootstrapped = true;
            bootstrapResolvedNames();
        }
        registerCallbacksOnce(activity.getApplication());
        sCurrentActivity = new WeakReference<>(activity);
        startPolling();
        // Ensure JS engine is injected quickly on activity resume.
        BraveWebContentsBridge.evaluateJavaScript(BraveVideoPlayerScript.BOOTSTRAP_JS, null);
    }

    /** Optional hook invoked when Chromium enters HTML5 fullscreen for a tab. */
    public static void onEnterFullscreen() {
        sNativeFullscreen = true;
        MAIN.post(() -> {
            if (sHasRecentVideo) {
                Activity activity = sCurrentActivity.get();
                if (activity != null) {
                    attachOverlayIfNeeded(activity);
                }
            }
            pollJsState();
        });
    }

    /** Optional hook invoked when Chromium exits HTML5 fullscreen for a tab. */
    public static void onExitFullscreen() {
        sNativeFullscreen = false;
        MAIN.post(BraveVideoPlayerInstaller::detachOverlay);
    }

    /** Static configuration hook invoked once by patch bootstrap code (direct mode). */
    public static void configureBridge(
            String webContentsClassName,
            String evalMethodName,
            String callbackClassName,
            String isDestroyedMethodName
    ) {
        BraveWebContentsBridge.configure(
                webContentsClassName,
                evalMethodName,
                callbackClassName,
                isDestroyedMethodName
        );
    }

    /** Static configuration hook invoked once by patch bootstrap code (R8-shrunk JNI mode). */
    public static void configureJniBridge(
            String webContentsClassName,
            String callbackClassName,
            String isDestroyedMethodName,
            String jniClassName,
            String jniMethodName,
            int jniId,
            String nativePtrFieldName
    ) {
        BraveWebContentsBridge.configureJni(
                webContentsClassName,
                callbackClassName,
                isDestroyedMethodName,
                jniClassName,
                jniMethodName,
                jniId,
                nativePtrFieldName
        );
    }

    private static synchronized void registerCallbacksOnce(Application app) {
        if (sCallbacksRegistered || app == null) return;
        sCallbacksRegistered = true;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity a, Bundle b) {}
            @Override public void onActivityStarted(Activity a) {}

            @Override
            public void onActivityResumed(Activity a) {
                sCurrentActivity = new WeakReference<>(a);
                startPolling();
            }

            @Override
            public void onActivityPaused(Activity a) {
                if (sCurrentActivity.get() == a) {
                    sPolling = false;
                    MAIN.removeCallbacks(POLL_RUNNABLE);
                }
            }

            @Override public void onActivityStopped(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}

            @Override
            public void onActivityDestroyed(Activity a) {
                if (sOverlayOwner.get() == a) {
                    detachOverlay();
                }
                if (sCurrentActivity.get() == a) {
                    sCurrentActivity = new WeakReference<>(null);
                    sPolling = false;
                    MAIN.removeCallbacks(POLL_RUNNABLE);
                }
            }
        });
    }

    private static void startPolling() {
        if (sPolling) return;
        sPolling = true;
        MAIN.removeCallbacks(POLL_RUNNABLE);
        MAIN.postDelayed(POLL_RUNNABLE, 250L);
    }

    private static void pollJsState() {
        BraveWebContentsBridge.probeVisibleWebContents(
                BraveVideoPlayerScript.BOOTSTRAP_JS,
                raw -> {
                    final VideoPlayerMath.VideoState state = VideoPlayerMath.parseVideoStateJson(raw);
                    MAIN.post(() -> handleStateUpdate(state));
                }
        );
    }

    private static void handleStateUpdate(VideoPlayerMath.VideoState state) {
        if (state == null) return;
        sHasRecentVideo = state.hasVideo;

        if (state.endedBySleep) {
            sSleepOption = 0;
            sSleepDeadlineMs = 0L;
            BraveWebContentsBridge.evaluateJavaScript(BraveVideoPlayerScript.cmdClearSleepFired(), null);
        }

        boolean shouldShowOverlay = state.fullscreen || (sNativeFullscreen && state.hasVideo);
        Activity activity = sCurrentActivity.get();
        if (shouldShowOverlay && activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
            attachOverlayIfNeeded(activity);
            if (sOverlay != null) {
                sOverlay.updateState(state);
                sOverlay.updateSleepState(sSleepOption, remainingSleepMs());
            }
        } else if (!state.fullscreen && !sNativeFullscreen && sOverlay != null) {
            detachOverlay();
        }
    }

    private static void attachOverlayIfNeeded(Activity activity) {
        if (sOverlay != null && sOverlayOwner.get() == activity && sOverlay.getParent() != null) {
            return;
        }
        detachOverlay();
        try {
            View content = activity.findViewById(android.R.id.content);
            ViewGroup host = content instanceof ViewGroup
                    ? (ViewGroup) content
                    : (ViewGroup) activity.getWindow().getDecorView();
            BraveVideoOverlayView overlay = new BraveVideoOverlayView(activity, OVERLAY_LISTENER);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            );
            host.addView(overlay, lp);
            sOverlay = overlay;
            sOverlayOwner = new WeakReference<>(activity);
            overlay.updateSleepState(sSleepOption, remainingSleepMs());
        } catch (Throwable t) {
            Log.w(TAG, "Unable to attach video overlay", t);
        }
    }

    private static void detachOverlay() {
        BraveVideoOverlayView overlay = sOverlay;
        sOverlay = null;
        sOverlayOwner = new WeakReference<>(null);
        if (overlay == null) return;
        try {
            overlay.releaseResourcesAndRestoreWindow();
            if (overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
        } catch (Throwable ignored) {
            // Best-effort cleanup.
        }
    }

    private static void setSleepOption(int minutes) {
        sSleepOption = minutes;
        if (minutes == -1) {
            sSleepDeadlineMs = 0L;
            BraveWebContentsBridge.evaluateJavaScript(BraveVideoPlayerScript.cmdSetSleepEnd(true), null);
        } else if (minutes > 0) {
            sSleepDeadlineMs = System.currentTimeMillis() + minutes * 60_000L;
            BraveWebContentsBridge.evaluateJavaScript(BraveVideoPlayerScript.cmdSetSleepEnd(false), null);
        } else {
            sSleepDeadlineMs = 0L;
            BraveWebContentsBridge.evaluateJavaScript(BraveVideoPlayerScript.cmdSetSleepEnd(false), null);
        }
        if (sOverlay != null) {
            sOverlay.updateSleepState(sSleepOption, remainingSleepMs());
        }
    }

    private static long remainingSleepMs() {
        if (sSleepOption <= 0 || sSleepDeadlineMs <= 0L) return 0L;
        return Math.max(0L, sSleepDeadlineMs - System.currentTimeMillis());
    }

    private static void checkSleepTimer() {
        if (sSleepOption <= 0 || sSleepDeadlineMs <= 0L) return;
        long remaining = sSleepDeadlineMs - System.currentTimeMillis();
        if (remaining <= 0L) {
            sSleepOption = 0;
            sSleepDeadlineMs = 0L;
            BraveWebContentsBridge.evaluateJavaScript(BraveVideoPlayerScript.cmdPause(), null);
            if (sOverlay != null) {
                sOverlay.updateSleepState(0, 0L);
            }
        } else if (sOverlay != null) {
            sOverlay.updateSleepState(sSleepOption, remaining);
        }
    }

    private static void dispatch(String js) {
        BraveWebContentsBridge.evaluateJavaScript(js, null);
    }

    private static final BraveVideoOverlayView.Listener OVERLAY_LISTENER =
            new BraveVideoOverlayView.Listener() {
                @Override public void onTogglePlay() { dispatch(BraveVideoPlayerScript.cmdTogglePlay()); }
                @Override public void onSeekBy(double seconds) { dispatch(BraveVideoPlayerScript.cmdSeekBy(seconds)); }
                @Override public void onSeekTo(double seconds) { dispatch(BraveVideoPlayerScript.cmdSeekTo(seconds)); }
                @Override public void onSetSpeed(float rate) { dispatch(BraveVideoPlayerScript.cmdSetRate(rate)); }
                @Override public void onStartHoldSpeed() { dispatch(BraveVideoPlayerScript.cmdStartHoldSpeed()); }
                @Override public void onUpdateHoldSpeed(float rate) { dispatch(BraveVideoPlayerScript.cmdUpdateHoldSpeed(rate)); }
                @Override public void onEndHoldSpeed() { dispatch(BraveVideoPlayerScript.cmdEndHoldSpeed()); }
                @Override public void onToggleLoop() { dispatch(BraveVideoPlayerScript.cmdToggleLoop()); }
                @Override public void onCycleAspect() { dispatch(BraveVideoPlayerScript.cmdCycleAspect()); }
                @Override public void onSelectSleepOption(int minutes) { setSleepOption(minutes); }

                @Override
                public void onExitFullscreen() {
                    sNativeFullscreen = false;
                    dispatch(BraveVideoPlayerScript.cmdExitFullscreen());
                    detachOverlay();
                }
            };
}
