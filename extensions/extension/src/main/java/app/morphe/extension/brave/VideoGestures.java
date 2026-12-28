package app.morphe.extension.brave;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.lang.ref.WeakReference;

/**
 * Hardware brightness &amp; media volume swipe gestures for fullscreen web videos in Brave.
 *
 * <p>Uses the proven brightness/volume math, HUD placement ({@code android.R.id.content}),
 * and permissive touch handling from the working {@code BraveVideoOverlayView} build,
 * while staying attached to the zero-crash {@code assets/brave_resources.pak} video player.
 *
 * <p>Differences fixed vs {@code v1.10.0-quetta.4}:
 * <ul>
 *   <li>Removes {@code hasWindowFocus()}, {@code getToolType(0)}, {@code inSafeZone},
 *       and {@code isVolumeFixed()} early-return blockers that silently dropped swipes
 *       on Samsung One UI / Android 17.</li>
 *   <li>Accepts events from both {@code Activity.dispatchTouchEvent} and backup
 *       {@code CompositorViewHolder.dispatchTouchEvent} (deduplicated per event).</li>
 *   <li>Recovers on {@code ACTION_MOVE} even if {@code ACTION_DOWN} occurred before
 *       fullscreen flags settled.</li>
 *   <li>Tracks {@code hasEffectivelyFullscreenVideoChange(Z)} in addition to
 *       {@code didToggleFullscreenModeForTab(ZZ)}, {@code TabWebContentsDelegateAndroidImpl},
 *       {@code FLAG_FULLSCREEN}, and {@code WindowInsets.Type.statusBars()}.</li>
 *   <li>Mounts the ProgressBar HUD on {@code android.R.id.content} with high elevation
 *       and {@code bringToFront()}, matching the working v3 overlay.</li>
 * </ul>
 */
public final class VideoGestures {

    private static final String TAG = "VideoGestures";
    private static final int STREAM_MUSIC = AudioManager.STREAM_MUSIC;
    private static final long HUD_HIDE_DELAY_MS = 850L;

    private static WeakReference<Object> sFullscreenObserver = new WeakReference<>(null);
    private static WeakReference<Object> sFullscreenVideo = new WeakReference<>(null);
    private static WeakReference<Object> sFullscreenDelegate = new WeakReference<>(null);
    private static WeakReference<Activity> sOwner = new WeakReference<>(null);
    private static WeakReference<Activity> sHudOwner = new WeakReference<>(null);

    private static Gesture sGesture;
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

    public static void fullscreen(Object observer, boolean entered) {
        try {
            if (entered) {
                Object current = sFullscreenObserver.get();
                if (current != observer) {
                    sGesture = null;
                }
                sFullscreenObserver = new WeakReference<>(observer);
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
                    sGesture = null;
                }
                sFullscreenDelegate = new WeakReference<>(delegate);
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
                sGesture = null;
                hideHud();
                restoreBrightness(activity);
            } else if (sHudOwner.get() == activity) {
                hideHud();
            }
        } catch (Throwable t) {
            Log.w(TAG, "pause failed", t);
        }
    }

    /** Primary hook from {@code Activity.dispatchTouchEvent(MotionEvent)Z}. */
    public static void onTouch(Activity activity, MotionEvent event) {
        handleTouch(activity, event, false);
    }

    /** Backup hook from {@code CompositorViewHolder.dispatchTouchEvent(MotionEvent)Z}. */
    public static void onViewTouch(View view, MotionEvent event) {
        if (view == null || event == null) return;
        try {
            Activity activity = unwrapActivity(view.getContext());
            if (activity != null) {
                handleTouch(activity, event, true);
            }
        } catch (Throwable t) {
            Log.w(TAG, "onViewTouch failed", t);
        }
    }

    private static void handleTouch(Activity activity, MotionEvent event, boolean useRawCoords) {
        if (activity == null || event == null) return;
        try {
            int action = event.getActionMasked();
            long downTime = event.getDownTime();
            long eventTime = event.getEventTime();
            if (downTime == sLastDownTime && eventTime == sLastEventTime && action == sLastAction) {
                return;
            }
            sLastDownTime = downTime;
            sLastEventTime = eventTime;
            sLastAction = action;

            if (activity.isInPictureInPictureMode()) {
                sGesture = null;
                return;
            }
            if (!isFullscreenActive(activity)) {
                sGesture = null;
                return;
            }

            float x = useRawCoords ? event.getRawX() : event.getX();
            float y = useRawCoords ? event.getRawY() : event.getY();

            if (action == MotionEvent.ACTION_DOWN) {
                if (sOwner.get() != activity) {
                    sGesture = null;
                    hideHud();
                }
                sOwner = new WeakReference<>(activity);
                sGesture = createGesture(activity, x, y, event.getPointerId(0));
                return;
            }

            if (action == MotionEvent.ACTION_POINTER_DOWN) {
                // Multi-touch (e.g. pinch zoom): cancel active single-finger brightness/volume swipe.
                sGesture = null;
                return;
            }

            if (action == MotionEvent.ACTION_MOVE) {
                Gesture g = sGesture;
                if (g == null || sOwner.get() != activity) {
                    // Recover seamlessly if ACTION_DOWN fired before fullscreen state settled.
                    sOwner = new WeakReference<>(activity);
                    int pointerId = event.getPointerCount() > 0 ? event.getPointerId(0) : -1;
                    sGesture = createGesture(activity, x, y, pointerId);
                    return;
                }
                if (g.ignoredHorizontal) {
                    return;
                }
                int idx = g.pointerId >= 0 ? event.findPointerIndex(g.pointerId) : 0;
                if (idx < 0) {
                    if (event.getPointerCount() > 0) {
                        idx = 0;
                    } else {
                        return;
                    }
                }
                float moveX = useRawCoords ? event.getRawX() : event.getX(idx);
                float moveY = useRawCoords ? event.getRawY() : event.getY(idx);
                g.move(activity, moveX, moveY);
                return;
            }

            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                sGesture = null;
            }
        } catch (Throwable t) {
            Log.w(TAG, "handleTouch failed", t);
            sGesture = null;
        }
    }

    private static Gesture createGesture(Activity activity, float x, float y, int pointerId) {
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
        int width = (decor != null && decor.getWidth() > 0) ? decor.getWidth() : dm.widthPixels;
        int height = (decor != null && decor.getHeight() > 0) ? decor.getHeight() : dm.heightPixels;
        if (width <= 0 || height <= 0) {
            return null;
        }
        int touchSlop = Math.max(8, ViewConfiguration.get(activity).getScaledTouchSlop());
        return new Gesture(x, y, width, height, dm.density, touchSlop, pointerId);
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
        sGesture = null;
        hideHud();
        Activity activity = sOwner.get();
        sOwner.clear();
        restoreBrightness(activity);
    }

    private static void restoreBrightness(Activity activity) {
        Float prev = sOriginalBrightness;
        sOriginalBrightness = null;
        if (prev != null && activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
            setWindowBrightness(activity, prev);
        }
    }

    private static float readCurrentBrightness(Activity activity) {
        try {
            WindowManager.LayoutParams attrs = activity.getWindow().getAttributes();
            if (attrs.screenBrightness >= 0f && attrs.screenBrightness <= 1f) {
                return attrs.screenBrightness;
            }
        } catch (Throwable ignored) {
        }
        try {
            int sys = Settings.System.getInt(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS);
            return clamp(sys / 255f, 0.05f, 1f);
        } catch (Throwable ignored) {
            return 0.5f;
        }
    }

    private static void setWindowBrightness(Activity activity, float value) {
        try {
            Window window = activity.getWindow();
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.screenBrightness = value;
            window.setAttributes(attrs);
        } catch (Throwable t) {
            Log.w(TAG, "setWindowBrightness failed", t);
        }
    }

    private static void showHud(Activity activity, String icon, String text, int percent) {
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
                int dp12 = Math.round(12f * density);
                int dp18 = Math.round(18f * density);

                LinearLayout pill = new LinearLayout(activity);
                pill.setOrientation(LinearLayout.VERTICAL);
                pill.setGravity(Gravity.CENTER_HORIZONTAL);
                pill.setClickable(false);
                pill.setFocusable(false);
                pill.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                pill.setElevation(24f * density);
                pill.setPadding(dp18, dp12, dp18, dp12);

                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xDA101218);
                bg.setCornerRadius(16f * density);
                bg.setStroke(Math.max(1, Math.round(density)), 0x2EFFFFFF);
                pill.setBackground(bg);

                TextView iconView = new TextView(activity);
                iconView.setTextColor(Color.WHITE);
                iconView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
                iconView.setGravity(Gravity.CENTER);
                pill.addView(iconView);

                TextView labelView = new TextView(activity);
                labelView.setTextColor(Color.WHITE);
                labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                labelView.setTypeface(Typeface.DEFAULT_BOLD);
                labelView.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams lpLabel = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                lpLabel.topMargin = Math.round(4f * density);
                pill.addView(labelView, lpLabel);

                ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
                bar.setMax(100);
                LinearLayout.LayoutParams lpBar = new LinearLayout.LayoutParams(
                        Math.round(130f * density),
                        dp8
                );
                lpBar.topMargin = dp8;
                pill.addView(bar, lpBar);

                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER
                );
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
            sHud.removeCallbacks(HIDE_HUD);
            sHud.postDelayed(HIDE_HUD, HUD_HIDE_DELAY_MS);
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

    private static final class Gesture {
        final float downX;
        final float downY;
        final float trackPx;
        final float slopPx;
        final boolean isBrightness;
        final int pointerId;

        boolean active;
        boolean ignoredHorizontal;
        float startRatio;
        int lastPercent = -1;
        int lastVolumeStep = -1;

        Gesture(float downX, float downY, int width, int height, float density, int touchSlop, int pointerId) {
            this.downX = downX;
            this.downY = downY;
            this.trackPx = Math.max(160f * density, height * 0.55f);
            this.slopPx = Math.max(8f, touchSlop);
            this.isBrightness = downX < width * 0.5f;
            this.pointerId = pointerId;
        }

        void move(Activity activity, float x, float y) {
            float dx = x - downX;
            float dy = y - downY;

            if (!active) {
                if (Math.hypot(dx, dy) <= slopPx) {
                    return;
                }
                if (Math.abs(dx) > Math.abs(dy) * 1.15f) {
                    ignoredHorizontal = true;
                    return;
                }
                if (isBrightness) {
                    if (sOriginalBrightness == null && activity.getWindow() != null) {
                        sOriginalBrightness = activity.getWindow().getAttributes().screenBrightness;
                    }
                    startRatio = readCurrentBrightness(activity);
                } else {
                    AudioManager am = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
                    if (am == null) {
                        ignoredHorizontal = true;
                        return;
                    }
                    int max = Math.max(1, am.getStreamMaxVolume(STREAM_MUSIC));
                    int cur = am.getStreamVolume(STREAM_MUSIC);
                    startRatio = clamp(cur / (float) max, 0f, 1f);
                }
                active = true;
            }

            float ratio = clamp(startRatio + (-dy / trackPx), 0f, 1f);
            if (isBrightness) {
                int percent = Math.max(1, Math.round(ratio * 100f));
                if (percent == lastPercent) return;
                lastPercent = percent;
                setWindowBrightness(activity, clamp(ratio, 0.01f, 1f));
                showHud(activity, "\u2600", percent + "%", percent);
            } else {
                AudioManager am = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return;
                int max = Math.max(1, am.getStreamMaxVolume(STREAM_MUSIC));
                int target = Math.round(ratio * max);
                if (target != lastVolumeStep) {
                    lastVolumeStep = target;
                    try {
                        am.setStreamVolume(STREAM_MUSIC, target, 0);
                    } catch (SecurityException | IllegalArgumentException t) {
                        Log.w(TAG, "setStreamVolume failed", t);
                        ignoredHorizontal = true;
                        showHud(activity, "\uD83D\uDD0A", "Volume unavailable", 0);
                        return;
                    }
                }
                int percent = Math.round(ratio * 100f);
                if (percent == lastPercent) return;
                lastPercent = percent;
                showHud(activity, ratio <= 0.01f ? "\uD83D\uDD07" : "\uD83D\uDD0A", percent + "%", percent);
            }
        }
    }
}
