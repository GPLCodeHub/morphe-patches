package app.morphe.extension.brave.video;

/**
 * Pure Java math, formatting, and state parsing helpers for the Quetta-style
 * Brave video player. Kept free of Android UI dependencies so every gesture
 * formula and state parser can be unit-tested on the JVM.
 */
public final class VideoPlayerMath {

    public static final float[] SPEED_PRESETS = {
            0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 2.5f, 3.0f
    };

    public static final String[] ASPECT_MODES = {
            "contain", "cover", "zoom", "16:9", "fill"
    };

    public static final String[] ASPECT_LABELS = {
            "Fit", "Fill", "Zoom", "16:9", "Stretch"
    };

    /** 0 = Off, positive = minutes, -1 = End of video. */
    public static final int[] SLEEP_OPTIONS = {
            0, 15, 30, 45, 60, -1
    };

    public static final float HOLD_BASE_SPEED = 2.0f;
    public static final float HOLD_MAX_SPEED = 5.0f;
    public static final double DOUBLE_TAP_SEEK_SECONDS = 10.0;
    public static final double MAX_SWIPE_SEEK_SECONDS = 180.0;
    public static final double MIN_SWIPE_SEEK_SECONDS = 60.0;

    private VideoPlayerMath() {}

    /**
     * Computes playback speed during a long-press + horizontal slide gesture.
     *
     * <ul>
     *   <li>Inside {@code [-deadzonePx, +deadzonePx]}: returns {@code +2.0f}.</li>
     *   <li>Sliding right ({@code dxPx > deadzonePx}): ramps {@code +2.0f .. +5.0f}.</li>
     *   <li>Sliding left ({@code dxPx < -deadzonePx}): ramps {@code -2.0f .. -5.0f} (reverse).</li>
     * </ul>
     *
     * Result is snapped to {@code 0.25x} steps for crisp visual feedback.
     */
    public static float computeLongPressSlideRate(float dxPx, float deadzonePx, float fullSpanPx) {
        float safeDeadzone = Math.max(0f, deadzonePx);
        float safeSpan = Math.max(1f, fullSpanPx);
        float absDx = Math.abs(dxPx);
        if (absDx <= safeDeadzone) {
            return HOLD_BASE_SPEED;
        }
        float progress = clamp((absDx - safeDeadzone) / safeSpan, 0f, 1f);
        float magnitude = HOLD_BASE_SPEED + progress * (HOLD_MAX_SPEED - HOLD_BASE_SPEED);
        float snapped = Math.round(magnitude * 4f) / 4f;
        snapped = clamp(snapped, HOLD_BASE_SPEED, HOLD_MAX_SPEED);
        return dxPx < 0f ? -snapped : snapped;
    }

    /**
     * Returns true when sliding between {@code prevRate} and {@code nextRate} crosses
     * a whole-integer speed milestone or flips between forward and reverse.
     */
    public static boolean shouldTriggerSpeedHaptic(float prevRate, float nextRate) {
        if ((prevRate < 0f) != (nextRate < 0f)) {
            return true;
        }
        return (int) Math.floor(Math.abs(prevRate)) != (int) Math.floor(Math.abs(nextRate));
    }

    /**
     * Vertical drag delta to normalized [0..1] ratio (brightness/volume).
     * Dragging UP (negative {@code dyPx}) increases the ratio.
     */
    public static float computeVerticalRatio(float startRatio, float dyPx, float trackHeightPx) {
        float safeTrack = Math.max(1f, trackHeightPx);
        float delta = -dyPx / safeTrack;
        return clamp(startRatio + delta, 0f, 1f);
    }

    /**
     * Horizontal drag delta to seek target timestamp in seconds.
     * Full swipe width spans between 60s and 180s scaled gently to video duration.
     */
    public static double computeSeekTarget(double startSec, double durationSec, float dxPx, float widthPx) {
        double safeStart = Math.max(0.0, startSec);
        if (durationSec <= 0.0 || !Double.isFinite(durationSec)) {
            return safeStart;
        }
        double safeWidth = Math.max(1.0, widthPx);
        double span = clampDouble(durationSec * 0.4, MIN_SWIPE_SEEK_SECONDS, MAX_SWIPE_SEEK_SECONDS);
        double delta = (dxPx / safeWidth) * span;
        return clampDouble(safeStart + delta, 0.0, durationSec);
    }

    public static String formatSpeedLabel(float rate) {
        boolean reverse = rate < 0f;
        float abs = Math.abs(rate);
        String num;
        if (Math.abs(abs - Math.round(abs)) < 0.01f) {
            num = String.valueOf(Math.round(abs));
        } else if (Math.abs(abs * 10f - Math.round(abs * 10f)) < 0.05f) {
            num = String.format(java.util.Locale.US, "%.1f", abs);
        } else {
            num = String.format(java.util.Locale.US, "%.2f", abs);
        }
        if (reverse) {
            return "\u25C0\u25C0 -" + num + "x";
        }
        if (abs > 1.01f) {
            return num + "x";
        }
        return num + "x";
    }

    public static String formatHoldBadge(float rate) {
        if (rate < 0f) {
            return "\u25C0\u25C0 Reverse " + formatPlainSpeed(Math.abs(rate)) + "x";
        }
        return "\u25B6\u25B6 " + formatPlainSpeed(rate) + "x";
    }

    public static String formatPlainSpeed(float absRate) {
        float abs = Math.abs(absRate);
        if (Math.abs(abs - Math.round(abs)) < 0.01f) {
            return String.valueOf(Math.round(abs));
        }
        if (Math.abs(abs * 10f - Math.round(abs * 10f)) < 0.05f) {
            return String.format(java.util.Locale.US, "%.1f", abs);
        }
        return String.format(java.util.Locale.US, "%.2f", abs);
    }

    public static String formatTime(double seconds) {
        if (!Double.isFinite(seconds) || seconds < 0.0) {
            return "0:00";
        }
        long total = (long) Math.floor(seconds);
        long hours = total / 3600L;
        long mins = (total % 3600L) / 60L;
        long secs = total % 60L;
        if (hours > 0L) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d", hours, mins, secs);
        }
        return String.format(java.util.Locale.US, "%d:%02d", mins, secs);
    }

    public static String formatSignedDelta(double deltaSeconds) {
        long rounded = Math.round(deltaSeconds);
        if (rounded == 0L) {
            return "0s";
        }
        return (rounded > 0L ? "+" : "") + rounded + "s";
    }

    public static String formatSleepOptionLabel(int minutes) {
        if (minutes == 0) return "Off";
        if (minutes == -1) return "End of video";
        return minutes + " min";
    }

    public static String formatSleepRemaining(long remainingMs) {
        if (remainingMs <= 0L) return "";
        long totalSec = (remainingMs + 999L) / 1000L;
        long mins = totalSec / 60L;
        long secs = totalSec % 60L;
        if (mins >= 60L) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d", mins / 60L, mins % 60L, secs);
        }
        return String.format(java.util.Locale.US, "%d:%02d", mins, secs);
    }

    public static int aspectModeIndex(String mode) {
        if (mode == null) return 0;
        for (int i = 0; i < ASPECT_MODES.length; i++) {
            if (ASPECT_MODES[i].equals(mode)) return i;
        }
        return 0;
    }

    public static String nextAspectMode(String currentMode) {
        int next = (aspectModeIndex(currentMode) + 1) % ASPECT_MODES.length;
        return ASPECT_MODES[next];
    }

    public static String aspectLabel(String mode) {
        return ASPECT_LABELS[aspectModeIndex(mode)];
    }

    public static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    public static double clampDouble(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    /** Snapshot returned by the injected JS engine. */
    public static final class VideoState {
        public final boolean hasVideo;
        public final boolean fullscreen;
        public final boolean playing;
        public final double currentTime;
        public final double duration;
        public final float playbackRate;
        public final boolean reverseActive;
        public final boolean loop;
        public final boolean muted;
        public final String aspectMode;
        public final boolean sleepEndOfVideo;
        public final boolean endedBySleep;
        public final String title;

        public VideoState(
                boolean hasVideo,
                boolean fullscreen,
                boolean playing,
                double currentTime,
                double duration,
                float playbackRate,
                boolean reverseActive,
                boolean loop,
                boolean muted,
                String aspectMode,
                boolean sleepEndOfVideo,
                boolean endedBySleep,
                String title
        ) {
            this.hasVideo = hasVideo;
            this.fullscreen = fullscreen;
            this.playing = playing;
            this.currentTime = currentTime;
            this.duration = duration;
            this.playbackRate = playbackRate;
            this.reverseActive = reverseActive;
            this.loop = loop;
            this.muted = muted;
            this.aspectMode = aspectMode == null ? "contain" : aspectMode;
            this.sleepEndOfVideo = sleepEndOfVideo;
            this.endedBySleep = endedBySleep;
            this.title = title == null ? "" : title;
        }

        public static VideoState empty() {
            return new VideoState(false, false, false, 0.0, 0.0, 1.0f, false, false, false, "contain", false, false, "");
        }
    }

    /**
     * Parses the JSON string returned by {@code WebContents.evaluateJavaScript(...)}.
     * Chromium wraps returned JS strings in double quotes with JSON escapes.
     */
    public static VideoState parseVideoStateJson(String raw) {
        if (raw == null || raw.isEmpty() || "null".equals(raw)) {
            return VideoState.empty();
        }
        String json = raw.trim();
        if (json.length() >= 2 && json.charAt(0) == '"' && json.charAt(json.length() - 1) == '"') {
            json = unescapeJsonString(json.substring(1, json.length() - 1));
        }
        if (json.isEmpty() || json.charAt(0) != '{') {
            return VideoState.empty();
        }
        boolean hasVideo = readBoolean(json, "hasVideo", false);
        boolean fs = readBoolean(json, "fs", false);
        boolean playing = readBoolean(json, "playing", false);
        double t = readDouble(json, "t", 0.0);
        double d = readDouble(json, "d", 0.0);
        float rate = (float) readDouble(json, "rate", 1.0);
        boolean rev = readBoolean(json, "rev", false);
        boolean loop = readBoolean(json, "loop", false);
        boolean muted = readBoolean(json, "muted", false);
        String fit = readString(json, "fit", "contain");
        boolean sleepEnd = readBoolean(json, "sleepEnd", false);
        boolean sleepFired = readBoolean(json, "sleepFired", false);
        String title = readString(json, "title", "");
        return new VideoState(hasVideo, fs, playing, t, d, rate, rev, loop, muted, fit, sleepEnd, sleepFired, title);
    }

    private static boolean readBoolean(String json, String key, boolean fallback) {
        String token = "\"" + key + "\":";
        int idx = json.indexOf(token);
        if (idx < 0) return fallback;
        int start = skipWhitespace(json, idx + token.length());
        if (json.startsWith("true", start)) return true;
        if (json.startsWith("false", start)) return false;
        return fallback;
    }

    private static double readDouble(String json, String key, double fallback) {
        String token = "\"" + key + "\":";
        int idx = json.indexOf(token);
        if (idx < 0) return fallback;
        int start = skipWhitespace(json, idx + token.length());
        int end = start;
        while (end < json.length()) {
            char c = json.charAt(end);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                end++;
            } else {
                break;
            }
        }
        if (end == start) return fallback;
        try {
            double val = Double.parseDouble(json.substring(start, end));
            return Double.isFinite(val) ? val : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String readString(String json, String key, String fallback) {
        String token = "\"" + key + "\":";
        int idx = json.indexOf(token);
        if (idx < 0) return fallback;
        int start = skipWhitespace(json, idx + token.length());
        if (start >= json.length() || json.charAt(start) != '"') return fallback;
        StringBuilder sb = new StringBuilder();
        for (int i = start + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char n = json.charAt(++i);
                switch (n) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 < json.length()) {
                            String hex = json.substring(i + 1, i + 5);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                sb.append('?');
                            }
                        }
                        break;
                    default: sb.append(n); break;
                }
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return fallback;
    }

    private static String unescapeJsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 < s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                sb.append('?');
                            }
                        }
                        break;
                    default: sb.append(n); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static int skipWhitespace(String s, int index) {
        int i = index;
        while (i < s.length() && s.charAt(i) <= ' ') {
            i++;
        }
        return i;
    }
}
