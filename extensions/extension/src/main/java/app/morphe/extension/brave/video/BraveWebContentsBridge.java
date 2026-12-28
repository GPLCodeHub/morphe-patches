package app.morphe.extension.brave.video;

import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Version-resilient bridge to Brave's active {@code WebContentsImpl}.
 *
 * <p>Supports both:
 * <ul>
 *   <li><b>Direct mode</b>: calls {@code WebContentsImpl.evaluateJavaScript(String, JavaScriptCallback)V}
 *       on builds where R8 kept the 2-arg method.</li>
 *   <li><b>R8-shrunk JNI mode</b> (verified on Brave Nightly v1.104.31 / Chromium 160):
 *       when R8 folds {@code callback=null} and shrinks {@code JavaScriptCallback.a()V}
 *       to 0 args, invokes {@code J/N.VJOO(jniId, nativePtr, script, proxyCallback)}
 *       and captures the real JSON {@code String} result from the {@code @CalledByNative}
 *       hook on {@code WebContentsImpl.onEvaluateJavaScriptResult(String, JavaScriptCallback)V}.</li>
 * </ul>
 */
public final class BraveWebContentsBridge {

    private static final String TAG = "BraveVideoBridge";
    private static final int MAX_TRACKED_WEB_CONTENTS = 16;
    private static final int MAX_PENDING_CALLBACKS = 64;
    private static final long CALLBACK_TIMEOUT_MS = 15_000L;

    public interface JsResultCallback {
        void onResult(String jsonResult);
    }

    private static final class PendingCallback {
        final JsResultCallback callback;
        final long createdMs;

        PendingCallback(JsResultCallback callback, long createdMs) {
            this.callback = callback;
            this.createdMs = createdMs;
        }
    }

    private static volatile String sWebContentsClassName =
            "org.chromium.content.browser.webcontents.WebContentsImpl";
    private static volatile String sEvalMethodName = "evaluateJavaScript";
    private static volatile String sCallbackClassName =
            "org.chromium.content_public.browser.JavaScriptCallback";
    private static volatile String sIsDestroyedMethodName = "isDestroyed";

    // Optional R8-shrunk JNI fallback (resolved at patch time; never hardcoded).
    private static volatile boolean sUseJniMode;
    private static volatile String sJniClassName = "";
    private static volatile String sJniMethodName = "";
    private static volatile int sJniId = -1;
    private static volatile String sNativePtrFieldName = "";

    private static volatile Method sCachedEvalMethod;
    private static volatile Method sCachedJniMethod;
    private static volatile Field sCachedNativePtrField;
    private static volatile Class<?> sCachedCallbackClass;
    private static volatile Method sCachedIsDestroyedMethod;
    private static volatile boolean sResolveAttempted;

    private static volatile WeakReference<Object> sActiveWebContents = new WeakReference<>(null);
    private static final CopyOnWriteArrayList<WeakReference<Object>> sRecentWebContents =
            new CopyOnWriteArrayList<>();

    private static final Object CALLBACK_LOCK = new Object();
    private static final IdentityHashMap<Object, PendingCallback> sPendingCallbacks =
            new IdentityHashMap<>();

    private BraveWebContentsBridge() {}

    /** Configures direct {@code evaluateJavaScript(String, JavaScriptCallback)V} mode. */
    public static synchronized void configure(
            String webContentsClassName,
            String evalMethodName,
            String callbackClassName,
            String isDestroyedMethodName
    ) {
        if (webContentsClassName != null && !webContentsClassName.isEmpty()) {
            sWebContentsClassName = webContentsClassName;
        }
        if (evalMethodName != null && !evalMethodName.isEmpty()) {
            sEvalMethodName = evalMethodName;
        }
        if (callbackClassName != null && !callbackClassName.isEmpty()) {
            sCallbackClassName = callbackClassName;
        }
        sIsDestroyedMethodName = isDestroyedMethodName == null ? "" : isDestroyedMethodName;
        sUseJniMode = false;
        resetCaches();
    }

    /** Configures R8-shrunk {@code J/N.VJOO(jniId, nativePtr, script, callback)} mode. */
    public static synchronized void configureJni(
            String webContentsClassName,
            String callbackClassName,
            String isDestroyedMethodName,
            String jniClassName,
            String jniMethodName,
            int jniId,
            String nativePtrFieldName
    ) {
        if (webContentsClassName != null && !webContentsClassName.isEmpty()) {
            sWebContentsClassName = webContentsClassName;
        }
        if (callbackClassName != null && !callbackClassName.isEmpty()) {
            sCallbackClassName = callbackClassName;
        }
        sIsDestroyedMethodName = isDestroyedMethodName == null ? "" : isDestroyedMethodName;
        sJniClassName = jniClassName == null ? "" : jniClassName;
        sJniMethodName = jniMethodName == null ? "" : jniMethodName;
        sJniId = jniId;
        sNativePtrFieldName = nativePtrFieldName == null ? "" : nativePtrFieldName;
        sUseJniMode = !sJniClassName.isEmpty()
                && !sJniMethodName.isEmpty()
                && sJniId >= 0
                && !sNativePtrFieldName.isEmpty();
        resetCaches();
    }

    private static void resetCaches() {
        sCachedEvalMethod = null;
        sCachedJniMethod = null;
        sCachedNativePtrField = null;
        sCachedCallbackClass = null;
        sCachedIsDestroyedMethod = null;
        sResolveAttempted = false;
    }

    /**
     * Hook invoked at entry of {@code WebContentsImpl.onEvaluateJavaScriptResult(String, JavaScriptCallback)V}.
     * Delivers the full JSON string even when R8 shrunk {@code JavaScriptCallback.a()V} to 0 parameters.
     */
    public static void onNativeEvalResult(String jsonResult, Object callbackObj) {
        if (callbackObj == null) return;
        try {
            PendingCallback pending;
            synchronized (CALLBACK_LOCK) {
                pending = sPendingCallbacks.remove(callbackObj);
            }
            if (pending != null && pending.callback != null) {
                pending.callback.onResult(jsonResult == null ? "null" : jsonResult);
            }
        } catch (Throwable t) {
            Log.w(TAG, "onNativeEvalResult failed", t);
        }
    }

    /** Marks {@code webContents} as the currently active/visible tab. */
    public static void setActiveWebContents(Object webContents) {
        if (webContents == null) return;
        try {
            sActiveWebContents = new WeakReference<>(webContents);
            trackRecent(webContents);
        } catch (Throwable t) {
            Log.w(TAG, "setActiveWebContents failed", t);
        }
    }

    /** Records a newly constructed WebContents as fallback before onShow fires. */
    public static void noteWebContentsCreated(Object webContents) {
        if (webContents == null) return;
        try {
            trackRecent(webContents);
            if (sActiveWebContents.get() == null) {
                sActiveWebContents = new WeakReference<>(webContents);
            }
        } catch (Throwable t) {
            Log.w(TAG, "noteWebContentsCreated failed", t);
        }
    }

    /** Drops references when a WebContents is destroyed. */
    public static void clearWebContents(Object webContents) {
        if (webContents == null) return;
        try {
            if (sActiveWebContents.get() == webContents) {
                sActiveWebContents = new WeakReference<>(null);
            }
            Iterator<WeakReference<Object>> it = sRecentWebContents.iterator();
            while (it.hasNext()) {
                WeakReference<Object> ref = it.next();
                Object obj = ref.get();
                if (obj == null || obj == webContents) {
                    sRecentWebContents.remove(ref);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "clearWebContents failed", t);
        }
    }

    public static Object getActiveWebContents() {
        Object active = sActiveWebContents.get();
        if (active != null && !isDestroyed(active)) {
            return active;
        }
        for (int i = sRecentWebContents.size() - 1; i >= 0; i--) {
            Object candidate = sRecentWebContents.get(i).get();
            if (candidate != null && !isDestroyed(candidate)) {
                sActiveWebContents = new WeakReference<>(candidate);
                return candidate;
            }
        }
        return null;
    }

    /** Evaluates JavaScript on the active WebContents. */
    public static boolean evaluateJavaScript(String script, JsResultCallback callback) {
        Object wc = getActiveWebContents();
        return wc != null && evaluateOn(wc, script, callback);
    }

    /** Evaluates JavaScript on a specific WebContents instance. */
    public static boolean evaluateOn(Object webContents, String script, final JsResultCallback callback) {
        if (webContents == null || script == null) return false;
        ensureResolved(webContents.getClass());
        if (isDestroyed(webContents)) return false;

        Object proxyCallback = null;
        if (callback != null && sCachedCallbackClass != null && sCachedCallbackClass.isInterface()) {
            proxyCallback = createCallbackProxy(sCachedCallbackClass, callback);
            if (proxyCallback != null) {
                registerPendingCallback(proxyCallback, callback);
            }
        }

        if (sUseJniMode) {
            Method jniMethod = sCachedJniMethod;
            Field ptrField = sCachedNativePtrField;
            if (jniMethod == null || ptrField == null) {
                if (proxyCallback != null) removePendingCallback(proxyCallback);
                return false;
            }
            try {
                long nativePtr = ptrField.getLong(webContents);
                if (nativePtr == 0L) {
                    if (proxyCallback != null) removePendingCallback(proxyCallback);
                    return false;
                }
                jniMethod.invoke(null, sJniId, nativePtr, script, proxyCallback);
                return true;
            } catch (Throwable t) {
                if (proxyCallback != null) removePendingCallback(proxyCallback);
                Log.w(TAG, "JNI evaluateJavaScript failed", t);
                return false;
            }
        }

        Method evalMethod = sCachedEvalMethod;
        if (evalMethod == null) {
            if (proxyCallback != null) removePendingCallback(proxyCallback);
            return false;
        }
        try {
            evalMethod.invoke(webContents, script, proxyCallback);
            return true;
        } catch (Throwable t) {
            if (proxyCallback != null) removePendingCallback(proxyCallback);
            Log.w(TAG, "evaluateJavaScript failed", t);
            return false;
        }
    }

    /**
     * Probes active tab and checks other live tabs for visibility so tab switches
     * are tracked reliably even when {@code onShow()} is R8-renamed.
     */
    public static void probeVisibleWebContents(final String probeScript, final JsResultCallback callback) {
        Object active = getActiveWebContents();
        if (active != null) {
            evaluateOn(active, probeScript, callback);
        }
        int count = sRecentWebContents.size();
        if (count <= 1) return;
        for (int i = count - 1; i >= 0; i--) {
            final Object candidate = sRecentWebContents.get(i).get();
            if (candidate == null || candidate == active || isDestroyed(candidate)) continue;
            evaluateOn(
                    candidate,
                    "(function(){return document.visibilityState==='visible'?'1':'0';})()",
                    result -> {
                        if (result != null && result.contains("1")) {
                            setActiveWebContents(candidate);
                        }
                    }
            );
        }
    }

    private static synchronized void ensureResolved(Class<?> targetClass) {
        if (sResolveAttempted) return;
        sResolveAttempted = true;
        try {
            ClassLoader cl = targetClass.getClassLoader();
            Class<?> cbClass = cl != null
                    ? Class.forName(sCallbackClassName, false, cl)
                    : Class.forName(sCallbackClassName);
            sCachedCallbackClass = cbClass;

            if (!sIsDestroyedMethodName.isEmpty()) {
                try {
                    Method destroyed = targetClass.getDeclaredMethod(sIsDestroyedMethodName);
                    if (destroyed.getReturnType() == boolean.class) {
                        destroyed.setAccessible(true);
                        sCachedIsDestroyedMethod = destroyed;
                    }
                } catch (Throwable ignored) {
                    // Optional safety check.
                }
            }

            if (sUseJniMode) {
                Field ptrField = targetClass.getDeclaredField(sNativePtrFieldName);
                ptrField.setAccessible(true);
                sCachedNativePtrField = ptrField;

                Class<?> jniClass = cl != null
                        ? Class.forName(sJniClassName, false, cl)
                        : Class.forName(sJniClassName);
                Method jniMethod = jniClass.getDeclaredMethod(
                        sJniMethodName,
                        int.class,
                        long.class,
                        Object.class,
                        Object.class
                );
                jniMethod.setAccessible(true);
                sCachedJniMethod = jniMethod;
                return;
            }

            Method m = null;
            try {
                m = targetClass.getDeclaredMethod(sEvalMethodName, String.class, cbClass);
            } catch (NoSuchMethodException ignored) {
                for (Method candidate : targetClass.getDeclaredMethods()) {
                    if (candidate.getReturnType() != void.class) continue;
                    Class<?>[] params = candidate.getParameterTypes();
                    if (params.length == 2 && params[0] == String.class && params[1] == cbClass) {
                        String name = candidate.getName();
                        if (!name.contains("ForTests") && !name.contains("Isolated")) {
                            m = candidate;
                            break;
                        }
                    }
                }
            }
            if (m != null) {
                m.setAccessible(true);
                sCachedEvalMethod = m;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to resolve WebContents JS bridge on " + targetClass.getName(), t);
        }
    }

    private static Object createCallbackProxy(Class<?> callbackClass, final JsResultCallback fallbackCallback) {
        try {
            ClassLoader loader = callbackClass.getClassLoader();
            InvocationHandler handler = (proxy, method, args) -> {
                // Non-shrunk builds pass (String) directly; shrunk builds pass () and
                // WebContentsImpl.onEvaluateJavaScriptResult delivers via onNativeEvalResult.
                if (args != null && args.length == 1) {
                    PendingCallback removed;
                    synchronized (CALLBACK_LOCK) {
                        removed = sPendingCallbacks.remove(proxy);
                    }
                    JsResultCallback target = removed != null ? removed.callback : fallbackCallback;
                    if (target != null) {
                        String value = args[0] instanceof String ? (String) args[0] : "null";
                        target.onResult(value);
                    }
                }
                return null;
            };
            return Proxy.newProxyInstance(loader, new Class<?>[]{callbackClass}, handler);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to proxy JavaScriptCallback", t);
            return null;
        }
    }

    private static void registerPendingCallback(Object proxy, JsResultCallback callback) {
        long now = System.currentTimeMillis();
        synchronized (CALLBACK_LOCK) {
            if (sPendingCallbacks.size() >= MAX_PENDING_CALLBACKS) {
                Iterator<Map.Entry<Object, PendingCallback>> it = sPendingCallbacks.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<Object, PendingCallback> entry = it.next();
                    if (now - entry.getValue().createdMs > CALLBACK_TIMEOUT_MS) {
                        it.remove();
                    }
                }
                if (sPendingCallbacks.size() >= MAX_PENDING_CALLBACKS) {
                    sPendingCallbacks.clear();
                }
            }
            sPendingCallbacks.put(proxy, new PendingCallback(callback, now));
        }
    }

    private static void removePendingCallback(Object proxy) {
        synchronized (CALLBACK_LOCK) {
            sPendingCallbacks.remove(proxy);
        }
    }

    private static boolean isDestroyed(Object wc) {
        Method destroyed = sCachedIsDestroyedMethod;
        if (destroyed == null) return false;
        try {
            Object result = destroyed.invoke(wc);
            return result instanceof Boolean && (Boolean) result;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void trackRecent(Object wc) {
        for (WeakReference<Object> ref : sRecentWebContents) {
            Object existing = ref.get();
            if (existing == null) {
                sRecentWebContents.remove(ref);
            } else if (existing == wc) {
                sRecentWebContents.remove(ref);
                sRecentWebContents.add(ref);
                return;
            }
        }
        sRecentWebContents.add(new WeakReference<>(wc));
        while (sRecentWebContents.size() > MAX_TRACKED_WEB_CONTENTS) {
            sRecentWebContents.remove(0);
        }
    }
}
