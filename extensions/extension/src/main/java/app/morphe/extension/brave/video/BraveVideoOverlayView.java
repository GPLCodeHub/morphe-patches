package app.morphe.extension.brave.video;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * Native Quetta-style fullscreen video player overlay.
 *
 * <p>Built purely with Android framework views (zero XML resource IDs) so it
 * installs identically across Brave Stable, Beta, and Nightly APK/APKM builds.
 *
 * <p>Supported gestures (when unlocked):
 * <ul>
 *   <li>Left vertical swipe: hardware screen brightness.</li>
 *   <li>Right vertical swipe: hardware media volume.</li>
 *   <li>Horizontal swipe: scrub seek preview, committed on release.</li>
 *   <li>Double-tap left / right / center: -10s / +10s / play-pause.</li>
 *   <li>Long-press (280 ms): 2x forward boost; sliding right ramps 2x → 5x,
 *       sliding left switches to reverse playback -2x → -5x.</li>
 *   <li>Single-tap: show / hide top &amp; bottom player controls.</li>
 * </ul>
 */
public final class BraveVideoOverlayView extends FrameLayout {

    public interface Listener {
        void onTogglePlay();
        void onSeekBy(double seconds);
        void onSeekTo(double seconds);
        void onSetSpeed(float rate);
        void onStartHoldSpeed();
        void onUpdateHoldSpeed(float rate);
        void onEndHoldSpeed();
        void onToggleLoop();
        void onCycleAspect();
        void onSelectSleepOption(int minutes);
        void onExitFullscreen();
    }

    private static final int ACCENT_COLOR = 0xFFFF5722;
    private static final int BAR_BG_COLOR = 0xB8101218;
    private static final int CHIP_BG_COLOR = 0x26FFFFFF;
    private static final int STROKE_COLOR = 0x29FFFFFF;

    private static final long AUTO_HIDE_MS = 3500L;
    private static final long HUD_HIDE_MS = 750L;
    private static final long UNLOCK_HIDE_MS = 2500L;
    private static final long LONG_PRESS_MS = 280L;
    private static final long DOUBLE_TAP_WINDOW_MS = 260L;

    private static final int GESTURE_NONE = 0;
    private static final int GESTURE_BRIGHTNESS = 1;
    private static final int GESTURE_VOLUME = 2;
    private static final int GESTURE_SEEK = 3;
    private static final int GESTURE_HOLD_SPEED = 4;

    private final Activity activity;
    private final Listener listener;
    private final AudioManager audioManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final int touchSlop;
    private final float density;

    private VideoPlayerMath.VideoState lastState = VideoPlayerMath.VideoState.empty();
    private boolean locked;
    private boolean controlsVisible = true;
    private boolean userScrubbing;
    private int orientationMode; // 0 = auto, 1 = landscape, 2 = portrait
    private int originalOrientation;
    private float originalBrightness;
    private int activeSleepOption;
    private long sleepRemainingMs;

    // UI elements
    private final LinearLayout topBar;
    private final LinearLayout bottomBar;
    private final TextView titleView;
    private final TextView rotateBtn;
    private final TextView sleepBtn;
    private final TextView lockBtn;
    private final TextView unlockPill;
    private final TextView elapsedView;
    private final TextView durationView;
    private final SeekBar seekBar;
    private final TextView playPauseBtn;
    private final TextView speedBtn;
    private final TextView loopBtn;
    private final TextView aspectBtn;
    private final LinearLayout pickerPanel;

    // Feedback HUDs
    private final LinearLayout centerHud;
    private final TextView centerHudIcon;
    private final TextView centerHudText;
    private final ProgressBar centerHudProgress;

    private final LinearLayout holdSpeedPill;
    private final TextView holdSpeedLabel;
    private final TextView holdSpeedHint;

    private final TextView leftDoubleTapPill;
    private final TextView rightDoubleTapPill;

    // Gesture state
    private float downX;
    private float downY;
    private int gestureMode = GESTURE_NONE;
    private float gestureStartRatio;
    private double gestureStartSec;
    private double pendingSeekSec;
    private float holdAnchorX;
    private float lastHoldRate = VideoPlayerMath.HOLD_BASE_SPEED;
    private long lastTapTimeMs;
    private float lastTapX;
    private boolean waitingForSecondTap;
    private boolean longPressTriggered;

    private final Runnable hideControlsRunnable = () -> setControlsVisible(false);
    private final Runnable hideHudRunnable = new Runnable() {
        @Override public void run() { centerHud.setVisibility(GONE); }
    };
    private final Runnable hideUnlockRunnable = new Runnable() {
        @Override public void run() { unlockPill.setVisibility(GONE); }
    };
    private final Runnable hideDoubleTapRunnable = new Runnable() {
        @Override public void run() {
            leftDoubleTapPill.setVisibility(GONE);
            rightDoubleTapPill.setVisibility(GONE);
        }
    };
    private final Runnable singleTapRunnable = new Runnable() {
        @Override public void run() {
            waitingForSecondTap = false;
            if (locked) {
                showUnlockPill();
            } else if (pickerPanel.getVisibility() == VISIBLE) {
                pickerPanel.setVisibility(GONE);
            } else {
                setControlsVisible(!controlsVisible);
            }
        }
    };
    private final Runnable longPressRunnable = new Runnable() {
        @Override public void run() {
            if (locked || gestureMode != GESTURE_NONE) return;
            longPressTriggered = true;
            waitingForSecondTap = false;
            handler.removeCallbacks(singleTapRunnable);
            gestureMode = GESTURE_HOLD_SPEED;
            holdAnchorX = downX;
            lastHoldRate = VideoPlayerMath.HOLD_BASE_SPEED;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            listener.onStartHoldSpeed();
            showHoldSpeedPill(lastHoldRate);
        }
    };

    public BraveVideoOverlayView(Activity activity, Listener listener) {
        super(activity);
        this.activity = activity;
        this.listener = listener;
        this.audioManager = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        this.touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
        this.density = activity.getResources().getDisplayMetrics().density;
        this.originalOrientation = activity.getRequestedOrientation();
        this.originalBrightness = activity.getWindow().getAttributes().screenBrightness;

        setClickable(true);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setBackgroundColor(Color.TRANSPARENT);

        // Top Bar
        topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackground(pillBg(BAR_BG_COLOR, 0));
        topBar.setPadding(dp(12), dp(8), dp(12), dp(8));

        TextView backBtn = makeChipButton("\u2190", false);
        backBtn.setOnClickListener(v -> listener.onExitFullscreen());
        topBar.addView(backBtn);

        titleView = new TextView(activity);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMargins(dp(10), 0, dp(8), 0);
        topBar.addView(titleView, titleLp);

        rotateBtn = makeChipButton("Auto", false);
        rotateBtn.setOnClickListener(v -> cycleOrientation());
        topBar.addView(rotateBtn, gapLp(6));

        sleepBtn = makeChipButton("Sleep", false);
        sleepBtn.setOnClickListener(v -> toggleSleepPicker());
        topBar.addView(sleepBtn, gapLp(6));

        lockBtn = makeChipButton("Lock", false);
        lockBtn.setOnClickListener(v -> setLocked(true));
        topBar.addView(lockBtn, gapLp(6));

        LayoutParams topLp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP);
        addView(topBar, topLp);

        // Bottom Bar
        bottomBar = new LinearLayout(activity);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackground(pillBg(BAR_BG_COLOR, 0));
        bottomBar.setPadding(dp(14), dp(8), dp(14), dp(10));

        LinearLayout seekRow = new LinearLayout(activity);
        seekRow.setOrientation(LinearLayout.HORIZONTAL);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);

        elapsedView = makeTimeView();
        durationView = makeTimeView();
        seekBar = new SeekBar(activity);
        seekBar.setMax(1000);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && lastState.duration > 0.0) {
                    double target = (progress / 1000.0) * lastState.duration;
                    elapsedView.setText(VideoPlayerMath.formatTime(target));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                userScrubbing = true;
                handler.removeCallbacks(hideControlsRunnable);
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                userScrubbing = false;
                if (lastState.duration > 0.0) {
                    double target = (sb.getProgress() / 1000.0) * lastState.duration;
                    listener.onSeekTo(target);
                }
                scheduleAutoHide();
            }
        });
        seekRow.addView(elapsedView);
        seekRow.addView(seekBar, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        seekRow.addView(durationView);
        bottomBar.addView(seekRow);

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        btnRow.setPadding(0, dp(6), 0, 0);

        TextView rewBtn = makeChipButton("-10s", false);
        rewBtn.setOnClickListener(v -> { listener.onSeekBy(-10); scheduleAutoHide(); });
        btnRow.addView(rewBtn);

        playPauseBtn = makeChipButton("\u275A\u275A", true);
        playPauseBtn.setPadding(dp(16), dp(7), dp(16), dp(7));
        playPauseBtn.setOnClickListener(v -> { listener.onTogglePlay(); scheduleAutoHide(); });
        btnRow.addView(playPauseBtn, gapLp(6));

        TextView fwdBtn = makeChipButton("+10s", false);
        fwdBtn.setOnClickListener(v -> { listener.onSeekBy(10); scheduleAutoHide(); });
        btnRow.addView(fwdBtn, gapLp(6));

        View spacer = new View(activity);
        btnRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        speedBtn = makeChipButton("1x", false);
        speedBtn.setOnClickListener(v -> toggleSpeedPicker());
        btnRow.addView(speedBtn, gapLp(6));

        loopBtn = makeChipButton("Loop", false);
        loopBtn.setOnClickListener(v -> { listener.onToggleLoop(); scheduleAutoHide(); });
        btnRow.addView(loopBtn, gapLp(6));

        aspectBtn = makeChipButton("Fit", false);
        aspectBtn.setOnClickListener(v -> { listener.onCycleAspect(); scheduleAutoHide(); });
        btnRow.addView(aspectBtn, gapLp(6));

        bottomBar.addView(btnRow);

        LayoutParams bottomLp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        addView(bottomBar, bottomLp);

        // Quick Picker Panel (Speed / Sleep)
        pickerPanel = new LinearLayout(activity);
        pickerPanel.setOrientation(LinearLayout.HORIZONTAL);
        pickerPanel.setGravity(Gravity.CENTER);
        pickerPanel.setBackground(pillBg(0xE8101218, 16));
        pickerPanel.setPadding(dp(10), dp(8), dp(10), dp(8));
        pickerPanel.setVisibility(GONE);
        LayoutParams pickerLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        pickerLp.bottomMargin = dp(96);
        addView(pickerPanel, pickerLp);

        // Center HUD (Brightness / Volume / Seek)
        centerHud = new LinearLayout(activity);
        centerHud.setOrientation(LinearLayout.VERTICAL);
        centerHud.setGravity(Gravity.CENTER_HORIZONTAL);
        centerHud.setBackground(pillBg(0xD8101218, 16));
        centerHud.setPadding(dp(18), dp(12), dp(18), dp(12));
        centerHud.setVisibility(GONE);

        centerHudIcon = new TextView(activity);
        centerHudIcon.setTextColor(Color.WHITE);
        centerHudIcon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        centerHudIcon.setGravity(Gravity.CENTER);
        centerHud.addView(centerHudIcon);

        centerHudText = new TextView(activity);
        centerHudText.setTextColor(Color.WHITE);
        centerHudText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        centerHudText.setTypeface(Typeface.DEFAULT_BOLD);
        centerHudText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams htLp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        htLp.topMargin = dp(4);
        centerHud.addView(centerHudText, htLp);

        centerHudProgress = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        centerHudProgress.setMax(100);
        LinearLayout.LayoutParams hpLp = new LinearLayout.LayoutParams(dp(130), dp(8));
        hpLp.topMargin = dp(8);
        centerHud.addView(centerHudProgress, hpLp);

        LayoutParams hudLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        addView(centerHud, hudLp);

        // Long-press + Slide Speed Pill
        holdSpeedPill = new LinearLayout(activity);
        holdSpeedPill.setOrientation(LinearLayout.VERTICAL);
        holdSpeedPill.setGravity(Gravity.CENTER_HORIZONTAL);
        holdSpeedPill.setBackground(pillBg(0xE6101218, 22));
        holdSpeedPill.setPadding(dp(18), dp(9), dp(18), dp(9));
        holdSpeedPill.setVisibility(GONE);

        holdSpeedLabel = new TextView(activity);
        holdSpeedLabel.setTextColor(Color.WHITE);
        holdSpeedLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        holdSpeedLabel.setTypeface(Typeface.DEFAULT_BOLD);
        holdSpeedLabel.setGravity(Gravity.CENTER);
        holdSpeedPill.addView(holdSpeedLabel);

        holdSpeedHint = new TextView(activity);
        holdSpeedHint.setText("\u2190 Reverse -5x  |  Slide \u2192 5x");
        holdSpeedHint.setTextColor(0xB3FFFFFF);
        holdSpeedHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        holdSpeedHint.setGravity(Gravity.CENTER);
        holdSpeedPill.addView(holdSpeedHint);

        LayoutParams holdLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        holdLp.topMargin = dp(24);
        addView(holdSpeedPill, holdLp);

        // Double-tap indicators
        leftDoubleTapPill = makeDoubleTapPill("\u21BA 10s");
        LayoutParams ldtLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.START | Gravity.CENTER_VERTICAL);
        ldtLp.leftMargin = dp(28);
        addView(leftDoubleTapPill, ldtLp);

        rightDoubleTapPill = makeDoubleTapPill("10s \u21BB");
        LayoutParams rdtLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.CENTER_VERTICAL);
        rdtLp.rightMargin = dp(28);
        addView(rightDoubleTapPill, rdtLp);

        // Unlock pill (shown only when locked & tapped)
        unlockPill = makeChipButton("\uD83D\uDD13 Tap to unlock", true);
        unlockPill.setPadding(dp(18), dp(10), dp(18), dp(10));
        unlockPill.setVisibility(GONE);
        unlockPill.setOnClickListener(v -> setLocked(false));
        LayoutParams unlockLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        addView(unlockPill, unlockLp);

        applySafeInsets();
        scheduleAutoHide();
    }

    public void updateState(VideoPlayerMath.VideoState state) {
        if (state == null) return;
        this.lastState = state;
        titleView.setText(state.title.isEmpty() ? "Video Player" : state.title);
        playPauseBtn.setText(state.playing ? "\u275A\u275A" : "\u25B6");
        speedBtn.setText(VideoPlayerMath.formatSpeedLabel(state.playbackRate));
        updateChipActive(speedBtn, Math.abs(state.playbackRate - 1.0f) > 0.02f || state.reverseActive);
        updateChipActive(loopBtn, state.loop);
        aspectBtn.setText(VideoPlayerMath.aspectLabel(state.aspectMode));
        updateChipActive(aspectBtn, !"contain".equals(state.aspectMode));
        if (!userScrubbing) {
            elapsedView.setText(VideoPlayerMath.formatTime(state.currentTime));
            durationView.setText(VideoPlayerMath.formatTime(state.duration));
            if (state.duration > 0.0) {
                int progress = (int) Math.round(VideoPlayerMath.clampDouble(state.currentTime / state.duration, 0.0, 1.0) * 1000.0);
                seekBar.setProgress(progress);
            } else {
                seekBar.setProgress(0);
            }
        }
    }

    public void updateSleepState(int activeOption, long remainingMs) {
        this.activeSleepOption = activeOption;
        this.sleepRemainingMs = remainingMs;
        if (activeOption == -1) {
            sleepBtn.setText("End");
            updateChipActive(sleepBtn, true);
        } else if (activeOption > 0 && remainingMs > 0L) {
            sleepBtn.setText(VideoPlayerMath.formatSleepRemaining(remainingMs));
            updateChipActive(sleepBtn, true);
        } else {
            sleepBtn.setText("Sleep");
            updateChipActive(sleepBtn, false);
        }
    }

    public void releaseResourcesAndRestoreWindow() {
        handler.removeCallbacksAndMessages(null);
        if (gestureMode == GESTURE_HOLD_SPEED) {
            gestureMode = GESTURE_NONE;
            listener.onEndHoldSpeed();
        }
        try {
            activity.setRequestedOrientation(originalOrientation);
            Window window = activity.getWindow();
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.screenBrightness = originalBrightness;
            window.setAttributes(attrs);
        } catch (Throwable ignored) {
            // Activity may already be finishing.
        }
    }

    public boolean isLocked() {
        return locked;
    }

    public void setLocked(boolean locked) {
        this.locked = locked;
        pickerPanel.setVisibility(GONE);
        if (locked) {
            setControlsVisible(false);
            showUnlockPill();
        } else {
            unlockPill.setVisibility(GONE);
            setControlsVisible(true);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        float x = event.getX();
        float y = event.getY();

        if (locked) {
            if (action == MotionEvent.ACTION_UP) {
                showUnlockPill();
            }
            return true;
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = x;
                downY = y;
                gestureMode = GESTURE_NONE;
                longPressTriggered = false;
                handler.removeCallbacks(longPressRunnable);
                handler.postDelayed(longPressRunnable, LONG_PRESS_MS);
                return true;

            case MotionEvent.ACTION_MOVE: {
                float dx = x - downX;
                float dy = y - downY;

                if (gestureMode == GESTURE_HOLD_SPEED) {
                    float slideDx = x - holdAnchorX;
                    float rate = VideoPlayerMath.computeLongPressSlideRate(slideDx, dp(16), dp(175));
                    if (Math.abs(rate - lastHoldRate) >= 0.01f) {
                        if (VideoPlayerMath.shouldTriggerSpeedHaptic(lastHoldRate, rate)) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        }
                        lastHoldRate = rate;
                        listener.onUpdateHoldSpeed(rate);
                        showHoldSpeedPill(rate);
                    }
                    return true;
                }

                if (gestureMode == GESTURE_NONE) {
                    if (Math.hypot(dx, dy) > touchSlop) {
                        handler.removeCallbacks(longPressRunnable);
                        waitingForSecondTap = false;
                        handler.removeCallbacks(singleTapRunnable);
                        if (Math.abs(dx) > Math.abs(dy) * 1.15f) {
                            gestureMode = GESTURE_SEEK;
                            gestureStartSec = lastState.currentTime;
                            pendingSeekSec = gestureStartSec;
                        } else if (downX < getWidth() * 0.35f) {
                            gestureMode = GESTURE_BRIGHTNESS;
                            gestureStartRatio = readCurrentBrightness();
                        } else if (downX > getWidth() * 0.65f) {
                            gestureMode = GESTURE_VOLUME;
                            gestureStartRatio = readCurrentVolume();
                        } else {
                            gestureMode = GESTURE_BRIGHTNESS;
                            gestureStartRatio = readCurrentBrightness();
                        }
                    }
                }

                if (gestureMode == GESTURE_BRIGHTNESS) {
                    float track = Math.max(dp(160), getHeight() * 0.55f);
                    float ratio = VideoPlayerMath.computeVerticalRatio(gestureStartRatio, dy, track);
                    applyBrightness(ratio);
                    showHud("\u2600", Math.round(ratio * 100f) + "%", Math.round(ratio * 100f));
                } else if (gestureMode == GESTURE_VOLUME) {
                    float track = Math.max(dp(160), getHeight() * 0.55f);
                    float ratio = VideoPlayerMath.computeVerticalRatio(gestureStartRatio, dy, track);
                    applyVolume(ratio);
                    showHud(ratio <= 0.01f ? "\uD83D\uDD07" : "\uD83D\uDD0A", Math.round(ratio * 100f) + "%", Math.round(ratio * 100f));
                } else if (gestureMode == GESTURE_SEEK) {
                    pendingSeekSec = VideoPlayerMath.computeSeekTarget(gestureStartSec, lastState.duration, dx, Math.max(1f, getWidth()));
                    double delta = pendingSeekSec - gestureStartSec;
                    int progress = lastState.duration > 0.0
                            ? (int) Math.round(VideoPlayerMath.clampDouble(pendingSeekSec / lastState.duration, 0.0, 1.0) * 100.0)
                            : 0;
                    showHud(delta >= 0 ? "\u23E9" : "\u23EA",
                            VideoPlayerMath.formatTime(pendingSeekSec) + " (" + VideoPlayerMath.formatSignedDelta(delta) + ")",
                            progress);
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(longPressRunnable);
                if (gestureMode == GESTURE_HOLD_SPEED) {
                    gestureMode = GESTURE_NONE;
                    holdSpeedPill.setVisibility(GONE);
                    listener.onEndHoldSpeed();
                    return true;
                }
                if (gestureMode == GESTURE_SEEK) {
                    listener.onSeekTo(pendingSeekSec);
                    gestureMode = GESTURE_NONE;
                    scheduleHideHud();
                    return true;
                }
                if (gestureMode == GESTURE_BRIGHTNESS || gestureMode == GESTURE_VOLUME) {
                    gestureMode = GESTURE_NONE;
                    scheduleHideHud();
                    return true;
                }
                if (action == MotionEvent.ACTION_UP && !longPressTriggered) {
                    handleTap(x);
                }
                return true;
        }
        return true;
    }

    private void handleTap(float x) {
        long now = System.currentTimeMillis();
        if (waitingForSecondTap && (now - lastTapTimeMs) <= DOUBLE_TAP_WINDOW_MS && Math.abs(x - lastTapX) < dp(120)) {
            waitingForSecondTap = false;
            handler.removeCallbacks(singleTapRunnable);
            float w = Math.max(1f, getWidth());
            if (x < w * 0.35f) {
                listener.onSeekBy(-VideoPlayerMath.DOUBLE_TAP_SEEK_SECONDS);
                showDoubleTapFeedback(true);
            } else if (x > w * 0.65f) {
                listener.onSeekBy(VideoPlayerMath.DOUBLE_TAP_SEEK_SECONDS);
                showDoubleTapFeedback(false);
            } else {
                listener.onTogglePlay();
                showHud(lastState.playing ? "\u275A\u275A" : "\u25B6", lastState.playing ? "Paused" : "Playing", -1);
                scheduleHideHud();
            }
            return;
        }
        waitingForSecondTap = true;
        lastTapTimeMs = now;
        lastTapX = x;
        handler.removeCallbacks(singleTapRunnable);
        handler.postDelayed(singleTapRunnable, DOUBLE_TAP_WINDOW_MS);
    }

    private void setControlsVisible(boolean visible) {
        this.controlsVisible = visible;
        int vis = visible ? VISIBLE : GONE;
        topBar.setVisibility(vis);
        bottomBar.setVisibility(vis);
        if (!visible) {
            pickerPanel.setVisibility(GONE);
        } else {
            scheduleAutoHide();
        }
    }

    private void scheduleAutoHide() {
        handler.removeCallbacks(hideControlsRunnable);
        if (controlsVisible && !userScrubbing && pickerPanel.getVisibility() != VISIBLE) {
            handler.postDelayed(hideControlsRunnable, AUTO_HIDE_MS);
        }
    }

    private void showUnlockPill() {
        unlockPill.setVisibility(VISIBLE);
        handler.removeCallbacks(hideUnlockRunnable);
        handler.postDelayed(hideUnlockRunnable, UNLOCK_HIDE_MS);
    }

    private void showHoldSpeedPill(float rate) {
        holdSpeedLabel.setText(VideoPlayerMath.formatHoldBadge(rate));
        holdSpeedPill.setBackground(pillBg(rate < 0f ? 0xE63D1218 : 0xE6101218, 22));
        holdSpeedPill.setVisibility(VISIBLE);
    }

    private void showHud(String icon, String label, int progress) {
        handler.removeCallbacks(hideHudRunnable);
        centerHudIcon.setText(icon);
        centerHudText.setText(label);
        if (progress >= 0) {
            centerHudProgress.setVisibility(VISIBLE);
            centerHudProgress.setProgress(Math.max(0, Math.min(100, progress)));
        } else {
            centerHudProgress.setVisibility(GONE);
        }
        centerHud.setVisibility(VISIBLE);
    }

    private void scheduleHideHud() {
        handler.removeCallbacks(hideHudRunnable);
        handler.postDelayed(hideHudRunnable, HUD_HIDE_MS);
    }

    private void showDoubleTapFeedback(boolean left) {
        leftDoubleTapPill.setVisibility(left ? VISIBLE : GONE);
        rightDoubleTapPill.setVisibility(left ? GONE : VISIBLE);
        handler.removeCallbacks(hideDoubleTapRunnable);
        handler.postDelayed(hideDoubleTapRunnable, HUD_HIDE_MS);
    }

    private void toggleSpeedPicker() {
        if (pickerPanel.getVisibility() == VISIBLE && "speed".equals(pickerPanel.getTag())) {
            pickerPanel.setVisibility(GONE);
            scheduleAutoHide();
            return;
        }
        pickerPanel.setTag("speed");
        pickerPanel.removeAllViews();
        for (final float preset : VideoPlayerMath.SPEED_PRESETS) {
            boolean active = !lastState.reverseActive && Math.abs(lastState.playbackRate - preset) < 0.02f;
            TextView chip = makeChipButton(VideoPlayerMath.formatPlainSpeed(preset) + "x", active);
            chip.setOnClickListener(v -> {
                listener.onSetSpeed(preset);
                pickerPanel.setVisibility(GONE);
                scheduleAutoHide();
            });
            pickerPanel.addView(chip, gapLp(4));
        }
        pickerPanel.setVisibility(VISIBLE);
        handler.removeCallbacks(hideControlsRunnable);
    }

    private void toggleSleepPicker() {
        if (pickerPanel.getVisibility() == VISIBLE && "sleep".equals(pickerPanel.getTag())) {
            pickerPanel.setVisibility(GONE);
            scheduleAutoHide();
            return;
        }
        pickerPanel.setTag("sleep");
        pickerPanel.removeAllViews();
        for (final int option : VideoPlayerMath.SLEEP_OPTIONS) {
            boolean active = option == activeSleepOption;
            TextView chip = makeChipButton(VideoPlayerMath.formatSleepOptionLabel(option), active);
            chip.setOnClickListener(v -> {
                listener.onSelectSleepOption(option);
                pickerPanel.setVisibility(GONE);
                scheduleAutoHide();
            });
            pickerPanel.addView(chip, gapLp(4));
        }
        pickerPanel.setVisibility(VISIBLE);
        handler.removeCallbacks(hideControlsRunnable);
    }

    private void cycleOrientation() {
        orientationMode = (orientationMode + 1) % 3;
        switch (orientationMode) {
            case 1:
                activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                rotateBtn.setText("Land");
                updateChipActive(rotateBtn, true);
                break;
            case 2:
                activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
                rotateBtn.setText("Port");
                updateChipActive(rotateBtn, true);
                break;
            default:
                activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                rotateBtn.setText("Auto");
                updateChipActive(rotateBtn, false);
                break;
        }
        scheduleAutoHide();
    }

    private float readCurrentBrightness() {
        WindowManager.LayoutParams attrs = activity.getWindow().getAttributes();
        if (attrs.screenBrightness >= 0f && attrs.screenBrightness <= 1f) {
            return attrs.screenBrightness;
        }
        try {
            int sys = Settings.System.getInt(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS);
            return VideoPlayerMath.clamp(sys / 255f, 0.05f, 1f);
        } catch (Throwable ignored) {
            return 0.5f;
        }
    }

    private void applyBrightness(float ratio) {
        Window window = activity.getWindow();
        WindowManager.LayoutParams attrs = window.getAttributes();
        attrs.screenBrightness = VideoPlayerMath.clamp(ratio, 0.01f, 1f);
        window.setAttributes(attrs);
    }

    private float readCurrentVolume() {
        if (audioManager == null) return 0.5f;
        int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        return VideoPlayerMath.clamp(cur / (float) max, 0f, 1f);
    }

    private void applyVolume(float ratio) {
        if (audioManager == null) return;
        int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int target = Math.round(VideoPlayerMath.clamp(ratio, 0f, 1f) * max);
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
    }

    private void applySafeInsets() {
        setOnApplyWindowInsetsListener((v, insets) -> {
            int left = dp(10);
            int right = dp(10);
            int top = dp(10);
            int bottom = dp(12);
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                left = Math.max(left, cutout.getSafeInsetLeft() + dp(6));
                right = Math.max(right, cutout.getSafeInsetRight() + dp(6));
                top = Math.max(top, cutout.getSafeInsetTop() + dp(4));
                bottom = Math.max(bottom, cutout.getSafeInsetBottom() + dp(6));
            }
            LayoutParams tlp = (LayoutParams) topBar.getLayoutParams();
            tlp.setMargins(left, top, right, 0);
            topBar.setLayoutParams(tlp);

            LayoutParams blp = (LayoutParams) bottomBar.getLayoutParams();
            blp.setMargins(left, 0, right, bottom);
            bottomBar.setLayoutParams(blp);
            return insets;
        });
    }

    private TextView makeChipButton(String text, boolean active) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), dp(6), dp(10), dp(6));
        tv.setTextColor(Color.WHITE);
        tv.setBackground(pillBg(active ? ACCENT_COLOR : CHIP_BG_COLOR, 999));
        return tv;
    }

    private void updateChipActive(TextView tv, boolean active) {
        tv.setBackground(pillBg(active ? ACCENT_COLOR : CHIP_BG_COLOR, 999));
    }

    private TextView makeTimeView() {
        TextView tv = new TextView(activity);
        tv.setText("0:00");
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setPadding(dp(4), 0, dp(4), 0);
        return tv;
    }

    private TextView makeDoubleTapPill(String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(16), dp(10), dp(16), dp(10));
        tv.setBackground(pillBg(0xC8101218, 999));
        tv.setVisibility(GONE);
        return tv;
    }

    private GradientDrawable pillBg(int color, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(radiusDp == 0 ? dp(16) : dp(radiusDp));
        gd.setStroke(dp(1), STROKE_COLOR);
        return gd;
    }

    private LinearLayout.LayoutParams gapLp(int startMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(startMarginDp));
        return lp;
    }

    private int dp(int value) {
        return Math.round(value * density);
    }
}
