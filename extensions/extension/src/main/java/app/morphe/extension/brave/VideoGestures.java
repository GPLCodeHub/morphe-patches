package app.morphe.extension.brave;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.provider.Settings;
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
 * <p>Hooked into {@code ChromeTabbedActivity.dispatchTouchEvent} / {@code onPause} and
 * {@code WebContentsObserverProxy.didToggleFullscreenModeForTab} / {@code webContentsDestroyed}
 * (plus optional {@code TabWebContentsDelegateAndroidImpl} fullscreen backups).
 *
 * <p>Fixes over the original reference {@code VideoGestures}:
 * <ul>
 *   <li>Does not drop events carrying {@code FLAG_WINDOW_IS_OBSCURED} (common on One UI / Android 17).</li>
 *   <li>Does not cancel vertical swipes after 420 ms if the user pauses briefly before dragging.</li>
 *   <li>Detects fullscreen via observer, delegate backup, AND window status-bar insets (API 30+).</li>
 *   <li>Treats {@code screenBrightness <= 0f} as system brightness fallback (clamped {@code [0.01, 1.0]}).</li>
 *   <li>Uses a sleek, non-touchable ProgressBar HUD cleanly bound to the active Activity DecorView.</li>
 * </ul>
 */
public final class VideoGestures {

    private static final int STREAM_MUSIC = AudioManager.STREAM_MUSIC;
    private static final long HUD_HIDE_DELAY_MS = 850L;

    private static WeakReference<Object> sFullscreenObserver = new WeakReference<>(null);
    private static WeakReference<Object> sFullscreenDelegate = new WeakReference<>(null);
    private static WeakReference<Activity> sOwner = new WeakReference<>(null);
    private static WeakReference<Activity> sHudOwner = new WeakReference<>(null);

    private static Gesture sGesture;
    private static Float sOriginalBrightness;
    private static LinearLayout sHud;
    private static TextView sHudIcon;
    private static TextView sHudLabel;
    private static ProgressBar sHudProgress;

    private static final Runnable HIDE_HUD = VideoGestures::hideHud;

    private VideoGestures() {}

    public static void fullscreen(Object observer, boolean entered) {
        try {
            if (entered) {
                Object current = sFullscreenObserver.get();
                if (current != observer) {
                    reset();
                }
                sFullscreenObserver = new WeakReference<>(observer);
            } else if (sFullscreenObserver.get() == observer) {
                sFullscreenObserver.clear();
                reset();
            }
        } catch (Throwable ignored) {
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
            } else if (sFullscreenDelegate.get() == delegate) {
                sFullscreenDelegate.clear();
                if (sFullscreenObserver.get() == null) {
                    reset();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static void destroy(Object observer) {
        try {
            if (sFullscreenObserver.get() == observer) {
                sFullscreenObserver.clear();
                reset();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void pause(Activity activity) {
        try {
            if (sOwner.get() == activity) {
                reset();
            } else if (sHudOwner.get() == activity) {
                hideHud();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void onTouch(Activity activity, MotionEvent event) {
        if (activity == null || event == null) return;
        try {
            if (!isFullscreenActive(activity)) {
                if (sGesture != null) {
                    sGesture = null;
                }
                return;
            }
            if (event.getPointerCount() != 1 ||
                    event.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER ||
                    !activity.hasWindowFocus() ||
                    activity.isInPictureInPictureMode()) {
                sGesture = null;
                return;
            }

            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (sOwner.get() != activity) {
                    reset();
                }
                sOwner = new WeakReference<>(activity);
                View decor = activity.getWindow().getDecorView();
                float density = decor.getResources().getDisplayMetrics().density;
                float x = event.getX();
                float y = event.getY();
                int width = decor.getWidth();
                int height = decor.getHeight();

                // Small edge exclusions so Android system gesture bars still work cleanly.
                boolean inSafeZone = width > 0 && height > 0
                        && y > 18f * density && y < height - 24f * density
                        && x > 12f * density && x < width - 12f * density;
                if (inSafeZone) {
                    int touchSlop = Math.max(Math.round(8f * density),
                            ViewConfiguration.get(activity).getScaledTouchSlop());
                    sGesture = new Gesture(x, y, width, height, touchSlop);
                } else {
                    sGesture = null;
                }
            } else if (action == MotionEvent.ACTION_MOVE) {
                Gesture g = sGesture;
                if (g != null && sOwner.get() == activity) {
                    g.move(activity, event);
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                sGesture = null;
            }
        } catch (Throwable ignored) {
            sGesture = null;
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean isFullscreenActive(Activity activity) {
        if (sFullscreenObserver.get() != null || sFullscreenDelegate.get() != null) {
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
                    || (vis & View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void reset() {
        sGesture = null;
        hideHud();
        Activity activity = sOwner.get();
        sOwner.clear();
        Float prev = sOriginalBrightness;
        sOriginalBrightness = null;
        if (prev != null && activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
            setWindowBrightness(activity, prev);
        }
    }

    private static float readCurrentBrightness(Activity activity) {
        try {
            WindowManager.LayoutParams attrs = activity.getWindow().getAttributes();
            if (attrs.screenBrightness > 0f && attrs.screenBrightness <= 1f) {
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
        } catch (Throwable ignored) {
        }
    }

    private static void showHud(Activity activity, String icon, String text, int percent) {
        try {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
            if (sHud == null || sHudOwner.get() != activity || sHud.getParent() != decor) {
                hideHud();
                float density = activity.getResources().getDisplayMetrics().density;
                int dp8 = Math.round(8f * density);
                int dp12 = Math.round(12f * density);
                int dp16 = Math.round(16f * density);

                LinearLayout pill = new LinearLayout(activity);
                pill.setOrientation(LinearLayout.VERTICAL);
                pill.setGravity(Gravity.CENTER_HORIZONTAL);
                pill.setClickable(false);
                pill.setFocusable(false);
                pill.setPadding(dp16, dp12, dp16, dp12);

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
                labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                labelView.setTypeface(Typeface.DEFAULT_BOLD);
                labelView.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams lpLabel = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                lpLabel.topMargin = Math.round(3f * density);
                pill.addView(labelView, lpLabel);

                ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
                bar.setMax(100);
                LinearLayout.LayoutParams lpBar = new LinearLayout.LayoutParams(
                        Math.round(126f * density),
                        dp8
                );
                lpBar.topMargin = dp8;
                pill.addView(bar, lpBar);

                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER
                );
                decor.addView(pill, params);

                sHud = pill;
                sHudIcon = iconView;
                sHudLabel = labelView;
                sHudProgress = bar;
                sHudOwner = new WeakReference<>(activity);
            }

            sHudIcon.setText(icon);
            sHudLabel.setText(text);
            sHudProgress.setProgress(Math.max(0, Math.min(100, percent)));
            sHud.removeCallbacks(HIDE_HUD);
            sHud.postDelayed(HIDE_HUD, HUD_HIDE_DELAY_MS);
        } catch (Throwable ignored) {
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
        final float swipeRange;
        final float slop;
        final boolean isBrightness;

        boolean active;
        float startRatio;
        int lastPercent = -1;

        Gesture(float downX, float downY, int width, int height, int touchSlop) {
            this.downX = downX;
            this.downY = downY;
            this.swipeRange = Math.max(120f, Math.min(width, height) * 0.6f);
            this.slop = Math.max(8f, touchSlop);
            this.isBrightness = downX < width * 0.5f;
        }

        void move(Activity activity, MotionEvent event) {
            float dx = Math.abs(event.getX() - downX);
            float dy = downY - event.getY(); // dragging UP increases brightness/volume

            if (!active) {
                if (Math.max(dx, Math.abs(dy)) < slop) {
                    return;
                }
                if (dx > Math.abs(dy) * 0.85f) {
                    // Horizontal drag belongs to seek; stop tracking vertical gesture.
                    sGesture = null;
                    return;
                }
                if (isBrightness) {
                    if (sOriginalBrightness == null) {
                        sOriginalBrightness = activity.getWindow().getAttributes().screenBrightness;
                    }
                    startRatio = readCurrentBrightness(activity);
                } else {
                    AudioManager am = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
                    if (am == null || am.isVolumeFixed()) {
                        sGesture = null;
                        showHud(activity, "\uD83D\uDD0A", "Fixed volume", 100);
                        return;
                    }
                    int max = Math.max(1, am.getStreamMaxVolume(STREAM_MUSIC));
                    int cur = am.getStreamVolume(STREAM_MUSIC);
                    startRatio = clamp(cur / (float) max, 0f, 1f);
                }
                active = true;
            }

            float next = clamp(startRatio + (dy / swipeRange), 0f, 1f);
            if (isBrightness) {
                int percent = Math.max(1, Math.round(next * 100f));
                if (percent == lastPercent) return;
                lastPercent = percent;
                setWindowBrightness(activity, clamp(percent / 100f, 0.01f, 1f));
                showHud(activity, "\u2600", percent + "%", percent);
            } else {
                AudioManager am = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return;
                int max = Math.max(1, am.getStreamMaxVolume(STREAM_MUSIC));
                int target = Math.round(next * max);
                if (target == lastPercent) return;
                lastPercent = target;
                try {
                    am.setStreamVolume(STREAM_MUSIC, target, 0);
                } catch (SecurityException | IllegalArgumentException ignored) {
                    sGesture = null;
                    showHud(activity, "\uD83D\uDD0A", "Volume unavailable", 0);
                    return;
                }
                int actual = am.getStreamVolume(STREAM_MUSIC);
                int percent = Math.round((actual * 100f) / max);
                showHud(activity, actual == 0 ? "\uD83D\uDD07" : "\uD83D\uDD0A", percent + "%", percent);
            }
        }
    }
}
