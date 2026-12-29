package app.morphe.extension.brave;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.KeyboardShortcutGroup;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SearchEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.List;

/**
 * Hardware brightness &amp; media volume swipe gestures for fullscreen web videos in Brave.
 *
 * <p>Volume &amp; brightness gesture handling learned from {@code BareBrowser/bare-browser}:
 * <ul>
 *   <li>Wraps {@link Window.Callback} ({@code BareScrollThumb.Hook} pattern) so touches are
 *       always observed at the window level ahead of child views, without swallowing events.</li>
 *   <li>Uses {@link GestureDetector.SimpleOnGestureListener} ({@code BarePlayerView.Gestures}
 *       pattern) with re-anchoring on scroll start so brightness and volume ramp smoothly
 *       without jumping by the touch slop.</li>
 *   <li>Uses {@code height * 0.6f} travel for both brightness ({@code screenBrightness >= 0.01f})
 *       and media volume ({@code getStreamMinVolume}..{@code getStreamMaxVolume} on API 28+),
 *       only writing {@link AudioManager#setStreamVolume} when the step changes and guarding
 *       {@link SecurityException} (e.g. Do Not Disturb).</li>
 *   <li>Cancels active drags on multi-touch by feeding a synthetic {@code ACTION_CANCEL} to
 *       {@link GestureDetector}, and displays a top-centered rounded bubble HUD with a crisp
 *       progress bar that hides 400ms after touch release.</li>
 * </ul>
 *
 * <p>Keeps {@code qu3.dispatchTouchEvent} and {@code CompositorViewHolder.dispatchTouchEvent}
 * as deduplicated backups while preserving the zero-crash {@code assets/brave_resources.pak}
 * video player untouched.
 */
public final class VideoGestures {

    private static final String TAG = "VideoGestures";
    private static final int STREAM_MUSIC = AudioManager.STREAM_MUSIC;
    private static final float MIN_BRIGHTNESS = 0.01f;
    private static final float VERTICAL_TRAVEL_FRACTION = 0.6f;
    private static final long HUD_DRAG_HIDE_DELAY_MS = 950L;
    private static final long HUD_RELEASE_HIDE_DELAY_MS = 400L;

    private static final int DRAG_NONE = 0;
    private static final int DRAG_IGNORED_HORIZONTAL = 1;
    private static final int DRAG_BRIGHTNESS = 2;
    private static final int DRAG_VOLUME = 3;

    private static WeakReference<Object> sFullscreenObserver = new WeakReference<>(null);
    private static WeakReference<Object> sFullscreenVideo = new WeakReference<>(null);
    private static WeakReference<Object> sFullscreenDelegate = new WeakReference<>(null);
    private static WeakReference<Activity> sOwner = new WeakReference<>(null);
    private static WeakReference<Activity> sHudOwner = new WeakReference<>(null);
    private static WeakReference<Activity> sDetectorOwner = new WeakReference<>(null);

    private static GestureDetector sDetector;
    private static int sDrag = DRAG_NONE;
    private static boolean sHasDown;
    private static boolean sIgnoreUntilUp;
    private static float sDownX;
    private static float sDownY;
    private static float sStartLevel;
    private static int sLastPercent = -1;
    private static int sLastVolumeIndex = -1;
    private static float sLastBrightness = -1f;
    private static float sTouchSlop = 16f;
    private static Float sOriginalBrightness;

    private static LinearLayout sHud;
    private static TextView sHudIcon;
    private static TextView sHudLabel;
    private static ProgressBar sHudProgress;

    private static long sLastDownTime = -1L;
    private static long sLastEventTime = -1L;
    private static int sLastAction = -1;

    private static final Runnable HIDE_HUD = VideoGestures::hideHud;

    private VideoGestures() {}

    public static void resume(Activity activity) {
        if (activity == null) return;
        try {
            installWindowCallback(activity);
        } catch (Throwable t) {
            Log.w(TAG, "resume failed", t);
        }
    }

    public static void fullscreen(Object observer, boolean entered) {
        try {
            if (entered) {
                Object current = sFullscreenObserver.get();
                if (current != observer) {
                    resetDragState();
                }
                sFullscreenObserver = new WeakReference<>(observer);
                Activity owner = sOwner.get();
                if (owner != null) {
                    installWindowCallback(owner);
                }
                Log.i(TAG, "observer fullscreen=true");
            } else if (sFullscreenObserver.get() == observer) {
                sFullscreenObserver.clear();
                Log.i(TAG, "observer fullscreen=false");
                if (!hasAnyFullscreenRef()) {
                    reset();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "fullscreen failed", t);
        }
    }

    public static void videoFullscreen(Object observer, boolean active) {
        try {
            if (active) {
                sFullscreenVideo = new WeakReference<>(observer);
                Activity owner = sOwner.get();
                if (owner != null) {
                    installWindowCallback(owner);
                }
                Log.i(TAG, "videoFullscreen=true");
            } else if (sFullscreenVideo.get() == observer) {
                sFullscreenVideo.clear();
                Log.i(TAG, "videoFullscreen=false");
                if (!hasAnyFullscreenRef()) {
                    reset();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "videoFullscreen failed", t);
        }
    }

    public static void delegateEnterFullscreen(Object delegate) {
        delegateFullscreen(delegate, true);
    }

    public static void delegateExitFullscreen(Object delegate) {
        delegateFullscreen(delegate, false);
    }

    public static void delegateFullscreen(Object delegate, boolean entered) {
        try {
            if (entered) {
                Object current = sFullscreenDelegate.get();
                if (current != delegate) {
                    resetDragState();
                }
                sFullscreenDelegate = new WeakReference<>(delegate);
                Activity owner = sOwner.get();
                if (owner != null) {
                    installWindowCallback(owner);
                }
                Log.i(TAG, "delegate fullscreen=true");
            } else if (sFullscreenDelegate.get() == delegate) {
                sFullscreenDelegate.clear();
                Log.i(TAG, "delegate fullscreen=false");
                if (!hasAnyFullscreenRef()) {
                    reset();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "delegateFullscreen failed", t);
        }
    }

    public static void destroy(Object observer) {
        try {
            boolean changed = false;
            if (sFullscreenObserver.get() == observer) {
                sFullscreenObserver.clear();
                changed = true;
            }
            if (sFullscreenVideo.get() == observer) {
                sFullscreenVideo.clear();
                changed = true;
            }
            if (changed && !hasAnyFullscreenRef()) {
                reset();
            }
        } catch (Throwable t) {
            Log.w(TAG, "destroy failed", t);
        }
    }

    public static void pause(Activity activity) {
        try {
            if (sOwner.get() == activity) {
                resetDragState();
                sIgnoreUntilUp = false;
                hideHud();
                restoreBrightness(activity);
            } else if (sHudOwner.get() == activity) {
                hideHud();
            }
            if (sDetectorOwner.get() == activity) {
                sDetector = null;
                sDetectorOwner.clear();
            }
        } catch (Throwable t) {
            Log.w(TAG, "pause failed", t);
        }
    }

    /** Primary hook from {@link Window.Callback} / {@code Activity.dispatchTouchEvent(MotionEvent)Z}. */
    public static void onTouch(Activity activity, MotionEvent event) {
        handleTouch(activity, event);
    }

    /** Backup hook from {@code CompositorViewHolder.dispatchTouchEvent(MotionEvent)Z}. */
    public static void onViewTouch(View view, MotionEvent event) {
        if (view == null || event == null) return;
        try {
            Activity activity = unwrapActivity(view.getContext());
            if (activity != null) {
                handleTouch(activity, event);
            }
        } catch (Throwable t) {
            Log.w(TAG, "onViewTouch failed", t);
        }
    }

    private static void installWindowCallback(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Window window = activity.getWindow();
        if (window == null) return;
        Window.Callback current = window.getCallback();
        if (current == null || current instanceof GestureWindowCallback) return;
        window.setCallback(new GestureWindowCallback(activity, current));
        Log.i(TAG, "Installed Window.Callback gesture hook");
    }

    private static GestureDetector ensureDetector(Activity activity) {
        if (sDetector == null || sDetectorOwner.get() != activity) {
            sTouchSlop = Math.max(8f, ViewConfiguration.get(activity).getScaledTouchSlop());
            sDetector = new GestureDetector(activity, new SwipeListener(activity));
            sDetector.setIsLongpressEnabled(false);
            sDetectorOwner = new WeakReference<>(activity);
        }
        return sDetector;
    }

    private static void handleTouch(Activity activity, MotionEvent event) {
        if (activity == null || event == null) return;
        try {
            installWindowCallback(activity);

            int action = event.getActionMasked();
            long downTime = event.getDownTime();
            long eventTime = event.getEventTime();
            if (eventTime > 0L
                    && downTime == sLastDownTime
                    && eventTime == sLastEventTime
                    && action == sLastAction) {
                return;
            }
            sLastDownTime = downTime;
            sLastEventTime = eventTime;
            sLastAction = action;

            if (activity.isInPictureInPictureMode()) {
                resetDragState();
                return;
            }
            if (!isFullscreenActive(activity)) {
                resetDragState();
                return;
            }

            if (sOwner.get() != activity) {
                resetDragState();
                hideHud();
                sOwner = new WeakReference<>(activity);
            }

            GestureDetector detector = ensureDetector(activity);

            // Multi-touch (e.g. pinch zoom): cancel the active single-finger swipe and ignore
            // remaining events until all fingers lift, matching BarePlayerView.
            if (sIgnoreUntilUp) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    sIgnoreUntilUp = false;
                    resetDragState();
                }
                return;
            }
            if (event.getPointerCount() > 1) {
                sIgnoreUntilUp = true;
                resetDragState();
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                detector.onTouchEvent(cancel);
                cancel.recycle();
                return;
            }

            // Recover seamlessly if ACTION_DOWN arrived before fullscreen flags settled.
            if (action == MotionEvent.ACTION_MOVE && !sHasDown) {
                MotionEvent syntheticDown = MotionEvent.obtain(
                        downTime,
                        eventTime,
                        MotionEvent.ACTION_DOWN,
                        event.getRawX(),
                        event.getRawY(),
                        0
                );
                detector.onTouchEvent(syntheticDown);
                syntheticDown.recycle();
                sDownX = event.getRawX();
                sDownY = event.getRawY();
                sHasDown = true;
                sDrag = DRAG_NONE;
            }

            detector.onTouchEvent(event);

            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (sDrag == DRAG_BRIGHTNESS || sDrag == DRAG_VOLUME) {
                    scheduleHideHud(HUD_RELEASE_HIDE_DELAY_MS);
                }
                resetDragState();
            }
        } catch (Throwable t) {
            Log.w(TAG, "handleTouch failed", t);
            resetDragState();
        }
    }

    private static void resetDragState() {
        sDrag = DRAG_NONE;
        sHasDown = false;
        sLastPercent = -1;
        sLastVolumeIndex = -1;
        sLastBrightness = -1f;
    }

    private static int windowWidth(Activity activity) {
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        Window window = activity.getWindow();
        View decor = window != null ? window.getDecorView() : null;
        return (decor != null && decor.getWidth() > 0) ? decor.getWidth() : Math.max(1, dm.widthPixels);
    }

    private static int windowHeight(Activity activity) {
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        Window window = activity.getWindow();
        View decor = window != null ? window.getDecorView() : null;
        return (decor != null && decor.getHeight() > 0) ? decor.getHeight() : Math.max(1, dm.heightPixels);
    }

    private static boolean hasAnyFullscreenRef() {
        return sFullscreenObserver.get() != null
                || sFullscreenVideo.get() != null
                || sFullscreenDelegate.get() != null;
    }

    @SuppressWarnings("deprecation")
    private static boolean isFullscreenActive(Activity activity) {
        if (hasAnyFullscreenRef()) {
            return true;
        }
        try {
            Window window = activity.getWindow();
            if (window == null) return false;
            if ((window.getAttributes().flags & WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0) {
                return true;
            }
            View decor = window.getDecorView();
            if (decor == null) return false;
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsets insets = decor.getRootWindowInsets();
                if (insets != null && !insets.isVisible(WindowInsets.Type.statusBars())) {
                    return true;
                }
            }
            int vis = decor.getSystemUiVisibility();
            return (vis & View.SYSTEM_UI_FLAG_FULLSCREEN) != 0
                    || (vis & View.SYSTEM_UI_FLAG_IMMERSIVE) != 0
                    || (vis & View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Activity unwrapActivity(Context context) {
        Context cursor = context;
        int depth = 0;
        while (cursor instanceof ContextWrapper && depth++ < 12) {
            if (cursor instanceof Activity) {
                return (Activity) cursor;
            }
            Context next = ((ContextWrapper) cursor).getBaseContext();
            if (next == cursor) break;
            cursor = next;
        }
        return cursor instanceof Activity ? (Activity) cursor : null;
    }

    private static void reset() {
        resetDragState();
        sIgnoreUntilUp = false;
        hideHud();
        Activity activity = sOwner.get();
        sOwner.clear();
        restoreBrightness(activity);
    }

    private static void restoreBrightness(Activity activity) {
        Float prev = sOriginalBrightness;
        sOriginalBrightness = null;
        if (prev != null && activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
            Window window = activity.getWindow();
            if (window != null) {
                WindowManager.LayoutParams lp = window.getAttributes();
                if (lp.screenBrightness != prev) {
                    setWindowBrightness(activity, prev);
                }
            }
        }
    }

    private static float readCurrentBrightness(Activity activity) {
        try {
            Window window = activity.getWindow();
            if (window != null) {
                float own = window.getAttributes().screenBrightness;
                if (own >= 0f && own <= 1f) {
                    return own;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            int system = Settings.System.getInt(
                    activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS);
            return clamp(system / 255f, MIN_BRIGHTNESS, 1f);
        } catch (Throwable ignored) {
            return 0.5f;
        }
    }

    private static void setWindowBrightness(Activity activity, float value) {
        try {
            Window window = activity.getWindow();
            if (window == null) return;
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.screenBrightness = value;
            window.setAttributes(attrs);
        } catch (Throwable t) {
            Log.w(TAG, "setWindowBrightness failed", t);
        }
    }

    private static int getMinMusicVolume(AudioManager am) {
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                return am.getStreamMinVolume(STREAM_MUSIC);
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    private static float readCurrentVolume(Activity activity) {
        AudioManager am = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return 0f;
        int min = getMinMusicVolume(am);
        int max = am.getStreamMaxVolume(STREAM_MUSIC);
        if (max <= min) return 0f;
        int cur = am.getStreamVolume(STREAM_MUSIC);
        return clamp01((cur - min) / (float) (max - min));
    }

    private static void scheduleHideHud(long delayMs) {
        LinearLayout pill = sHud;
        if (pill != null) {
            pill.removeCallbacks(HIDE_HUD);
            pill.postDelayed(HIDE_HUD, delayMs);
        }
    }

    private static void showHud(Activity activity, String icon, String text, int percent, long hideDelayMs) {
        try {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            View content = activity.findViewById(android.R.id.content);
            ViewGroup host = content instanceof ViewGroup
                    ? (ViewGroup) content
                    : (ViewGroup) activity.getWindow().getDecorView();
            if (host == null) return;

            if (sHud == null || sHudOwner.get() != activity || sHud.getParent() != host) {
                hideHud();
                float density = activity.getResources().getDisplayMetrics().density;
                int dp8 = Math.round(8f * density);
                int dp10 = Math.round(10f * density);
                int dp18 = Math.round(18f * density);

                LinearLayout pill = new LinearLayout(activity);
                pill.setOrientation(LinearLayout.VERTICAL);
                pill.setGravity(Gravity.CENTER_HORIZONTAL);
                pill.setClickable(false);
                pill.setFocusable(false);
                pill.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                pill.setElevation(32f * density);
                pill.setTranslationZ(32f * density);
                pill.setPadding(dp18, dp10, dp18, dp10);

                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xCC000000);
                bg.setCornerRadius(22f * density);
                bg.setStroke(Math.max(1, Math.round(density)), 0x2EFFFFFF);
                pill.setBackground(bg);

                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);

                TextView iconView = new TextView(activity);
                iconView.setTextColor(Color.WHITE);
                iconView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
                iconView.setGravity(Gravity.CENTER);
                row.addView(iconView);

                TextView labelView = new TextView(activity);
                labelView.setTextColor(Color.WHITE);
                labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                labelView.setTypeface(Typeface.DEFAULT_BOLD);
                labelView.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams lpLabel = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                lpLabel.leftMargin = dp8;
                row.addView(labelView, lpLabel);

                pill.addView(row);

                ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
                bar.setMax(100);
                bar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
                bar.setProgressBackgroundTintList(ColorStateList.valueOf(0x44FFFFFF));
                LinearLayout.LayoutParams lpBar = new LinearLayout.LayoutParams(
                        Math.round(140f * density),
                        Math.round(5f * density)
                );
                lpBar.topMargin = dp8;
                pill.addView(bar, lpBar);

                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER_HORIZONTAL | Gravity.TOP
                );
                params.topMargin = Math.round(72f * density);
                host.addView(pill, params);

                sHud = pill;
                sHudIcon = iconView;
                sHudLabel = labelView;
                sHudProgress = bar;
                sHudOwner = new WeakReference<>(activity);
            }

            sHudIcon.setText(icon);
            sHudLabel.setText(text);
            sHudProgress.setProgress(Math.max(0, Math.min(100, percent)));
            sHud.setVisibility(View.VISIBLE);
            sHud.bringToFront();
            scheduleHideHud(hideDelayMs);
        } catch (Throwable t) {
            Log.w(TAG, "showHud failed", t);
        }
    }

    private static void hideHud() {
        try {
            LinearLayout pill = sHud;
            sHud = null;
            sHudIcon = null;
            sHudLabel = null;
            sHudProgress = null;
            sHudOwner.clear();
            if (pill != null) {
                pill.removeCallbacks(HIDE_HUD);
                if (pill.getParent() instanceof ViewGroup) {
                    ((ViewGroup) pill.getParent()).removeView(pill);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private static final class SwipeListener extends GestureDetector.SimpleOnGestureListener {
        private final WeakReference<Activity> mActivityRef;

        SwipeListener(Activity activity) {
            mActivityRef = new WeakReference<>(activity);
        }

        @Override
        public boolean onDown(MotionEvent e) {
            sDownX = e.getRawX();
            sDownY = e.getRawY();
            sHasDown = true;
            sDrag = DRAG_NONE;
            sLastPercent = -1;
            sLastVolumeIndex = -1;
            sLastBrightness = -1f;
            return true;
        }

        @Override
        public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
            Activity activity = mActivityRef.get();
            if (activity == null || e2 == null) return false;
            if (!sHasDown) {
                sDownX = e1 != null ? e1.getRawX() : e2.getRawX();
                sDownY = e1 != null ? e1.getRawY() : e2.getRawY();
                sHasDown = true;
            }
            float rawX = e2.getRawX();
            float rawY = e2.getRawY();
            float dx = rawX - sDownX;
            float dy = rawY - sDownY;

            if (sDrag == DRAG_NONE) {
                if (Math.hypot(dx, dy) < sTouchSlop * 1.25f) return false;
                if (Math.abs(dx) > Math.abs(dy)) {
                    sDrag = DRAG_IGNORED_HORIZONTAL;
                    return false;
                }
                int width = windowWidth(activity);
                if (sDownX < width * 0.5f) {
                    sDrag = DRAG_BRIGHTNESS;
                    if (sOriginalBrightness == null && activity.getWindow() != null) {
                        sOriginalBrightness = activity.getWindow().getAttributes().screenBrightness;
                    }
                    sStartLevel = readCurrentBrightness(activity);
                } else {
                    AudioManager am = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
                    if (am == null) {
                        sDrag = DRAG_IGNORED_HORIZONTAL;
                        return false;
                    }
                    sDrag = DRAG_VOLUME;
                    sStartLevel = readCurrentVolume(activity);
                }
                // Re-anchor so the change starts from here, not from the slop (BarePlayerView).
                sDownX = rawX;
                sDownY = rawY;
                dx = 0f;
                dy = 0f;
            }

            if (sDrag == DRAG_IGNORED_HORIZONTAL) return false;

            float travel = Math.max(1f, windowHeight(activity) * VERTICAL_TRAVEL_FRACTION);
            float level = clamp01(sStartLevel - dy / travel);

            if (sDrag == DRAG_BRIGHTNESS) {
                float applied = Math.max(MIN_BRIGHTNESS, level);
                int percent = Math.max(1, Math.round(level * 100f));
                if (percent == sLastPercent && Math.abs(applied - sLastBrightness) < 0.005f) {
                    return true;
                }
                sLastPercent = percent;
                sLastBrightness = applied;
                setWindowBrightness(activity, applied);
                showHud(activity, "\u2600", "Brightness  " + percent + "%", percent, HUD_DRAG_HIDE_DELAY_MS);
                return true;
            }

            if (sDrag == DRAG_VOLUME) {
                AudioManager am = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return false;
                int min = getMinMusicVolume(am);
                int max = am.getStreamMaxVolume(STREAM_MUSIC);
                if (max <= min) return false;
                int index = min + Math.round(level * (max - min));
                if (index != sLastVolumeIndex) {
                    sLastVolumeIndex = index;
                    try {
                        if (index != am.getStreamVolume(STREAM_MUSIC)) {
                            am.setStreamVolume(STREAM_MUSIC, index, 0);
                        }
                    } catch (SecurityException | IllegalArgumentException t) {
                        Log.w(TAG, "setStreamVolume failed", t);
                        sDrag = DRAG_IGNORED_HORIZONTAL;
                        showHud(activity, "\uD83D\uDD0A", "Volume unavailable", 0, HUD_DRAG_HIDE_DELAY_MS);
                        return false;
                    }
                }
                int percent = Math.round(100f * (index - min) / Math.max(1, max - min));
                if (percent == sLastPercent) return true;
                sLastPercent = percent;
                showHud(
                        activity,
                        percent == 0 ? "\uD83D\uDD07" : "\uD83D\uDD0A",
                        "Volume  " + percent + "%",
                        percent,
                        HUD_DRAG_HIDE_DELAY_MS
                );
                return true;
            }
            return false;
        }
    }

    /**
     * Forwards every callback to the original {@link Window.Callback} while offering touches
     * to {@link VideoGestures} ahead of all views (pattern from Bare Browser's
     * {@code BareScrollThumb.Hook}).
     */
    private static final class GestureWindowCallback implements Window.Callback {
        private final WeakReference<Activity> mActivityRef;
        private final Window.Callback mBase;

        GestureWindowCallback(Activity activity, Window.Callback base) {
            mActivityRef = new WeakReference<>(activity);
            mBase = base;
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            Activity activity = mActivityRef.get();
            if (activity != null) {
                VideoGestures.onTouch(activity, event);
            }
            return mBase.dispatchTouchEvent(event);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            return mBase.dispatchKeyEvent(event);
        }

        @Override
        public boolean dispatchKeyShortcutEvent(KeyEvent event) {
            return mBase.dispatchKeyShortcutEvent(event);
        }

        @Override
        public boolean dispatchTrackballEvent(MotionEvent event) {
            return mBase.dispatchTrackballEvent(event);
        }

        @Override
        public boolean dispatchGenericMotionEvent(MotionEvent event) {
            return mBase.dispatchGenericMotionEvent(event);
        }

        @Override
        public boolean dispatchPopulateAccessibilityEvent(AccessibilityEvent event) {
            return mBase.dispatchPopulateAccessibilityEvent(event);
        }

        @Override
        public View onCreatePanelView(int featureId) {
            return mBase.onCreatePanelView(featureId);
        }

        @Override
        public boolean onCreatePanelMenu(int featureId, Menu menu) {
            return mBase.onCreatePanelMenu(featureId, menu);
        }

        @Override
        public boolean onPreparePanel(int featureId, View view, Menu menu) {
            return mBase.onPreparePanel(featureId, view, menu);
        }

        @Override
        public boolean onMenuOpened(int featureId, Menu menu) {
            return mBase.onMenuOpened(featureId, menu);
        }

        @Override
        public boolean onMenuItemSelected(int featureId, MenuItem item) {
            return mBase.onMenuItemSelected(featureId, item);
        }

        @Override
        public void onWindowAttributesChanged(WindowManager.LayoutParams attrs) {
            mBase.onWindowAttributesChanged(attrs);
        }

        @Override
        public void onContentChanged() {
            mBase.onContentChanged();
        }

        @Override
        public void onWindowFocusChanged(boolean hasFocus) {
            mBase.onWindowFocusChanged(hasFocus);
        }

        @Override
        public void onAttachedToWindow() {
            mBase.onAttachedToWindow();
        }

        @Override
        public void onDetachedFromWindow() {
            mBase.onDetachedFromWindow();
        }

        @Override
        public void onPanelClosed(int featureId, Menu menu) {
            mBase.onPanelClosed(featureId, menu);
        }

        @Override
        public boolean onSearchRequested() {
            return mBase.onSearchRequested();
        }

        @Override
        public boolean onSearchRequested(SearchEvent searchEvent) {
            return mBase.onSearchRequested(searchEvent);
        }

        @Override
        public ActionMode onWindowStartingActionMode(ActionMode.Callback callback) {
            return mBase.onWindowStartingActionMode(callback);
        }

        @Override
        public ActionMode onWindowStartingActionMode(ActionMode.Callback callback, int type) {
            return mBase.onWindowStartingActionMode(callback, type);
        }

        @Override
        public void onActionModeStarted(ActionMode mode) {
            mBase.onActionModeStarted(mode);
        }

        @Override
        public void onActionModeFinished(ActionMode mode) {
            mBase.onActionModeFinished(mode);
        }

        @Override
        public void onProvideKeyboardShortcuts(List<KeyboardShortcutGroup> data, Menu menu, int deviceId) {
            mBase.onProvideKeyboardShortcuts(data, menu, deviceId);
        }

        @Override
        public void onPointerCaptureChanged(boolean hasCapture) {
            mBase.onPointerCaptureChanged(hasCapture);
        }
    }
}
