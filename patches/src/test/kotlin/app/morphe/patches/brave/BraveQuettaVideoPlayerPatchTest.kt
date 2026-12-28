package app.morphe.patches.brave

import org.w3c.dom.Document
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BraveQuettaVideoPlayerPatchTest {

    private fun parseXml(xml: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun `patch metadata stays default off and version-unpinned across all Brave channels`() {
        assertEquals(BRAVE_VIDEO_PLAYER_PATCH_NAME, braveQuettaVideoPlayerPatch.name)
        assertFalse(braveQuettaVideoPlayerPatch.default)
        assertTrue(braveQuettaVideoPlayerPatch.dependencies.isNotEmpty())
        val packages = braveQuettaVideoPlayerPatch.compatibility.orEmpty().mapNotNull { it.packageName }.toSet()
        assertEquals(
            setOf("com.brave.browser", "com.brave.browser_beta", "com.brave.browser_nightly"),
            packages,
        )
    }

    @Test
    fun `resolveBraveLauncherActivities handles activity alias and relative names`() {
        val doc = parseXml(
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.brave.browser_nightly">
              <application>
                <activity android:name=".MainActivity">
                  <intent-filter>
                    <action android:name="android.intent.action.VIEW" />
                  </intent-filter>
                </activity>
                <activity-alias
                  android:name="com.google.android.apps.chrome.Main"
                  android:targetActivity="org.chromium.chrome.browser.ChromeTabbedActivity">
                  <intent-filter>
                    <action android:name="android.intent.action.MAIN" />
                    <category android:name="android.intent.category.LAUNCHER" />
                  </intent-filter>
                </activity-alias>
                <activity android:name=".BraveLaunchActivity">
                  <intent-filter>
                    <action android:name="android.intent.action.MAIN" />
                    <category android:name="android.intent.category.LAUNCHER" />
                  </intent-filter>
                </activity>
              </application>
            </manifest>
            """.trimIndent(),
        )
        assertEquals(
            setOf(
                "Lcom/brave/browser_nightly/BraveLaunchActivity;",
                "Lorg/chromium/chrome/browser/ChromeTabbedActivity;",
            ),
            resolveBraveLauncherActivities(doc),
        )
    }

    @Test
    fun `resolveVideoActivityHook prefers onResume walking superclass chain`() {
        val hook = resolveVideoActivityHook(
            listOf(
                VideoActivityInfo(
                    type = "Lcom/brave/browser/BraveTabbedActivity;",
                    superclass = CHROME_TABBED_ACTIVITY_CLASS,
                    lifecycleMethods = emptyList(),
                    isLauncher = true,
                ),
                VideoActivityInfo(
                    type = CHROME_TABBED_ACTIVITY_CLASS,
                    superclass = "Lorg/chromium/chrome/browser/app/ChromeActivity;",
                    lifecycleMethods = listOf(
                        VideoMethodInfo(
                            owner = CHROME_TABBED_ACTIVITY_CLASS,
                            name = "onStart",
                            params = emptyList(),
                            returnType = "V",
                            isStatic = false,
                            isAbstract = false,
                            isConstructor = false,
                            superInvokeIndex = 2,
                        ),
                    ),
                    isLauncher = false,
                ),
                VideoActivityInfo(
                    type = "Lorg/chromium/chrome/browser/app/ChromeActivity;",
                    superclass = "Landroidx/appcompat/app/AppCompatActivity;",
                    lifecycleMethods = listOf(
                        VideoMethodInfo(
                            owner = "Lorg/chromium/chrome/browser/app/ChromeActivity;",
                            name = "onResume",
                            params = emptyList(),
                            returnType = "V",
                            isStatic = false,
                            isAbstract = false,
                            isConstructor = false,
                            superInvokeIndex = 1,
                        ),
                    ),
                    isLauncher = false,
                ),
            ),
        )
        assertEquals("Lorg/chromium/chrome/browser/app/ChromeActivity;", hook.ownerType)
        assertEquals("onResume", hook.methodName)
        assertEquals(1, hook.superInvokeIndex)
    }

    @Test
    fun `resolveVideoActivityHook falls back to onStart when onResume missing`() {
        val hook = resolveVideoActivityHook(
            listOf(
                VideoActivityInfo(
                    type = CHROME_TABBED_ACTIVITY_CLASS,
                    superclass = null,
                    lifecycleMethods = listOf(
                        VideoMethodInfo(
                            owner = CHROME_TABBED_ACTIVITY_CLASS,
                            name = "onStart",
                            params = emptyList(),
                            returnType = "V",
                            isStatic = false,
                            isAbstract = false,
                            isConstructor = false,
                            superInvokeIndex = 0,
                        ),
                    ),
                    isLauncher = false,
                ),
            ),
        )
        assertEquals("onStart", hook.methodName)
        assertEquals(0, hook.superInvokeIndex)
    }

    @Test
    fun `resolveVideoActivityHook fails closed when no launcher activity exists`() {
        assertFailsWith<VideoPlayerResolutionException> {
            resolveVideoActivityHook(emptyList())
        }
    }

    @Test
    fun `resolveEvaluateJavaScriptMethod handles exact and R8-renamed signatures`() {
        val exact = VideoMethodInfo(
            owner = WEB_CONTENTS_IMPL_CLASS,
            name = "evaluateJavaScript",
            params = listOf("Ljava/lang/String;", JS_CALLBACK_CLASS),
            returnType = "V",
            isStatic = false,
            isAbstract = false,
            isConstructor = false,
        )
        val testOnly = exact.copy(name = "evaluateJavaScriptForTests")
        assertEquals(exact, resolveEvaluateJavaScriptMethod(listOf(testOnly, exact)))

        val renamed = exact.copy(name = "k9")
        assertEquals(renamed, resolveEvaluateJavaScriptMethod(listOf(testOnly, renamed)))
    }

    @Test
    fun `resolveEvaluateJavaScriptMethod fails closed on ambiguity`() {
        val a = VideoMethodInfo(
            owner = WEB_CONTENTS_IMPL_CLASS,
            name = "a1",
            params = listOf("Ljava/lang/String;", JS_CALLBACK_CLASS),
            returnType = "V",
            isStatic = false,
            isAbstract = false,
            isConstructor = false,
        )
        val b = a.copy(name = "b2")
        assertFailsWith<VideoPlayerResolutionException> {
            resolveEvaluateJavaScriptMethod(listOf(a, b))
        }
    }

    @Test
    fun `resolveWebContentsLifecycleHooks captures optional lifecycle hooks and ctors`() {
        val eval = VideoMethodInfo(
            owner = WEB_CONTENTS_IMPL_CLASS,
            name = "e0",
            params = listOf("Ljava/lang/String;", JS_CALLBACK_CLASS),
            returnType = "V",
            isStatic = false,
            isAbstract = false,
            isConstructor = false,
        )
        val onShow = VideoMethodInfo(
            owner = WEB_CONTENTS_IMPL_CLASS,
            name = "onShow",
            params = emptyList(),
            returnType = "V",
            isStatic = false,
            isAbstract = false,
            isConstructor = false,
        )
        val destroyed = VideoMethodInfo(
            owner = WEB_CONTENTS_IMPL_CLASS,
            name = "isDestroyed",
            params = emptyList(),
            returnType = "Z",
            isStatic = false,
            isAbstract = false,
            isConstructor = false,
        )
        val ctor = VideoMethodInfo(
            owner = WEB_CONTENTS_IMPL_CLASS,
            name = "<init>",
            params = listOf("J"),
            returnType = "V",
            isStatic = false,
            isAbstract = false,
            isConstructor = true,
            superInitIndex = 2,
        )
        val resolved = resolveWebContentsLifecycleHooks(listOf(eval, onShow, destroyed, ctor))
        assertTrue(resolved.evalBridge is ResolvedEvalBridge.Direct)
        assertEquals("e0", (resolved.evalBridge as ResolvedEvalBridge.Direct).method.name)
        assertNotNull(resolved.onShowMethod)
        assertNotNull(resolved.isDestroyedMethod)
        assertNull(resolved.destroyMethod)
        assertEquals(listOf(ctor), resolved.constructors)
    }

    @Test
    fun `resolveWebContentsLifecycleHooks supports Brave Nightly R8-shrunk VJOO and factory shape`() {
        val jniSpec = VideoJniEvalSpec(
            jniClassDescriptor = "LJ/N;",
            jniMethodName = "VJOO",
            jniId = 86,
            nativePtrFieldName = "u",
        )
        val shrunkEval = VideoMethodInfo(
            owner = WEB_CONTENTS_IMPL_CLASS,
            name = "Z2",
            params = listOf("Ljava/lang/String;"),
            returnType = "V",
            isStatic = false,
            isAbstract = false,
            isConstructor = false,
            jniEvalSpec = jniSpec,
        )
        val onEvalResult = VideoMethodInfo(
            owner = WEB_CONTENTS_IMPL_CLASS,
            name = "onEvaluateJavaScriptResult",
            params = listOf("Ljava/lang/String;", JS_CALLBACK_CLASS),
            returnType = "V",
            isStatic = true,
            isAbstract = false,
            isConstructor = false,
        )
        val factory = VideoMethodInfo(
            owner = WEB_CONTENTS_IMPL_CLASS,
            name = "createAndGetPeerId",
            params = listOf("J", "Lorg/chromium/content_public/browser/NavigationController;"),
            returnType = "J",
            isStatic = true,
            isAbstract = false,
            isConstructor = false,
            factoryHookSpec = VideoFactoryHookSpec(insertIndex = 20, instanceRegister = 0),
        )
        val resolved = resolveWebContentsLifecycleHooks(listOf(shrunkEval, onEvalResult, factory))
        assertTrue(resolved.evalBridge is ResolvedEvalBridge.ShrunkJni)
        val jniBridge = resolved.evalBridge as ResolvedEvalBridge.ShrunkJni
        assertEquals("Z2", jniBridge.method.name)
        assertEquals(86, jniBridge.spec.jniId)
        assertEquals("u", jniBridge.spec.nativePtrFieldName)
        assertNotNull(resolved.onEvalResultMethod)
        assertNotNull(resolved.factoryMethod)
        assertEquals(20, resolved.factoryMethod!!.factoryHookSpec!!.insertIndex)
    }

    @Test
    fun `smali emitters use range invokes and escape strings`() {
        assertTrue(onActivityResumedSmali().contains("invoke-static/range {p0 .. p0}"))
        assertTrue(onNativeEvalResultSmali().contains("invoke-static/range {p0 .. p1}"))
        assertTrue(webContentsHookSmali("setActiveWebContents").contains("invoke-static/range {p0 .. p0}"))
        assertTrue(webContentsRegisterHookSmali("noteWebContentsCreated", 0).contains("invoke-static/range {v0 .. v0}"))
        assertEquals("invoke-static {}, $VIDEO_INSTALLER_CLASS->onEnterFullscreen()V", fullscreenSignalSmali("onEnterFullscreen"))
        val bootstrap = bootstrapBridgeSmali(
            webContentsClassName = "org.chromium.content.browser.webcontents.WebContentsImpl",
            evalMethodName = "a\"b\\c",
            callbackClassName = "org.chromium.content_public.browser.JavaScriptCallback",
            isDestroyedMethodName = "isDestroyed",
        )
        assertTrue(bootstrap.contains("""const-string v1, "a\"b\\c""""))
        assertTrue(bootstrap.contains("invoke-static {v0, v1, v2, v3}"))
        val jniBootstrap = bootstrapJniBridgeSmali(
            webContentsClassName = "org.chromium.content.browser.webcontents.WebContentsImpl",
            callbackClassName = "org.chromium.content_public.browser.JavaScriptCallback",
            isDestroyedMethodName = "isDestroyed",
            jniClassName = "J.N",
            jniMethodName = "VJOO",
            jniId = 86,
            nativePtrFieldName = "u",
        )
        assertTrue(jniBootstrap.contains("const/16 v5, 86"))
        assertTrue(jniBootstrap.contains("invoke-static/range {v0 .. v6}"))
    }
}
