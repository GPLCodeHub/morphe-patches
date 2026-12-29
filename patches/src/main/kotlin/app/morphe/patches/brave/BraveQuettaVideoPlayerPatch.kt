/*
 * Fullscreen brightness & volume swipe gestures for Brave (Stable, Beta, and Nightly).
 *
 * Uses the proven v1.10.0-quetta.3 native FrameLayout overlay attached to android.R.id.content
 * during fullscreen, keeping ONLY brightness (left vertical swipe) and volume (right vertical
 * swipe) gestures. Zero JS injection, zero assets/brave_resources.pak modification, zero
 * J/N.VJOO bridge, zero polling, and zero extra player UI (no speed, long-press, seek, lock,
 * rotate, sleep timer, playlist, floating bar, or custom buttons).
 */
package app.morphe.patches.brave

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.BytecodePatch
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

internal const val BRAVE_VIDEO_PLAYER_PATCH_NAME = "Quetta-style video player"
internal const val VIDEO_GESTURES_CLASS = "Lapp/morphe/extension/brave/VideoGestures;"
internal const val CHROME_TABBED_ACTIVITY_CLASS =
    "Lorg/chromium/chrome/browser/ChromeTabbedActivity;"
internal const val WEB_CONTENTS_OBSERVER_PROXY_CLASS =
    "Lorg/chromium/content/browser/webcontents/WebContentsObserverProxy;"
private const val ACTIVITY_CLASS = "Landroid/app/Activity;"

@Suppress("unused")
val braveQuettaVideoPlayerPatch: BytecodePatch = bytecodePatch(
    name = BRAVE_VIDEO_PLAYER_PATCH_NAME,
    description = "Version-unpinned patch for Brave Stable, Beta, and Nightly (APK & APKM): " +
        "adds only fullscreen left-side brightness and right-side volume swipe gestures with " +
        "HUD (using the proven v3 native overlay; no speed, long-press, JS bridge, or extra UI).",
    default = false,
) {
    extendWith("extensions/extension.mpe")
    compatibleWith(*braveCompatibilities(stableExperimental = true).toTypedArray())

    execute {
        val classesByType = mutableMapOf<String, ClassDef>()
        classDefForEach { classesByType[it.type] = it }

        fun findInHierarchy(
            startType: String,
            name: String,
            params: List<String>,
            returnType: String,
        ): ClassDef? {
            val visited = mutableSetOf<String>()
            var cursor: String? = startType
            while (cursor != null && !cursor.startsWith("Landroid/") && visited.add(cursor)) {
                val cls = classesByType[cursor] ?: break
                val match = cls.methods.firstOrNull {
                    it.name == name &&
                        it.parameterTypes.map { p -> p.toString() } == params &&
                        it.returnType == returnType &&
                        it.implementation != null
                }
                if (match != null) return cls
                cursor = cls.superclass
            }
            return null
        }

        // 1. Hook ChromeTabbedActivity.onResume()V right after super.onResume() (exact v3 pattern).
        val resumeOwner = findInHierarchy(CHROME_TABBED_ACTIVITY_CLASS, "onResume", emptyList(), "V")
            ?: error("Unable to locate onResume()V in $CHROME_TABBED_ACTIVITY_CLASS hierarchy")
        val resumeMethod = mutableClassDefBy(resumeOwner).methods.first {
            it.name == "onResume" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }
        val superOnResumeIndex = resumeMethod.implementation?.instructions?.toList().orEmpty().indexOfFirst { inst ->
            (inst.opcode == Opcode.INVOKE_SUPER || inst.opcode == Opcode.INVOKE_SUPER_RANGE) &&
                ((inst as? ReferenceInstruction)?.reference as? MethodReference)?.name == "onResume"
        }
        val resumeInsertAt = if (superOnResumeIndex >= 0) superOnResumeIndex + 1 else 0
        resumeMethod.addInstructions(
            resumeInsertAt,
            "invoke-static/range {p0 .. p0}, $VIDEO_GESTURES_CLASS->onActivityResumed($ACTIVITY_CLASS)V",
        )

        // 2. Hook ChromeTabbedActivity.onPause()V to detach overlay & restore brightness safely.
        val pauseOwner = findInHierarchy(CHROME_TABBED_ACTIVITY_CLASS, "onPause", emptyList(), "V")
            ?: error("Unable to locate onPause()V in $CHROME_TABBED_ACTIVITY_CLASS hierarchy")
        mutableClassDefBy(pauseOwner).methods.first {
            it.name == "onPause" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }.addInstructions(
            0,
            "invoke-static/range {p0 .. p0}, $VIDEO_GESTURES_CLASS->onActivityPaused($ACTIVITY_CLASS)V",
        )

        // 3. Hook enterFullscreenModeForTab / exitFullscreenModeForTab on all matching delegates
        //    (exact v3 matcher: *WebContentsDelegateAndroid* and *FullscreenHtmlApiHandler*).
        var delegateHooks = 0
        val fullscreenTargets = mutableListOf<Pair<ClassDef, String>>()
        classDefForEach { classDef ->
            val type = classDef.type
            if (!type.contains("WebContentsDelegateAndroid") && !type.contains("FullscreenHtmlApiHandler")) {
                return@classDefForEach
            }
            classDef.methods.forEach { method ->
                if (method.implementation == null || AccessFlags.ABSTRACT.isSet(method.accessFlags)) {
                    return@forEach
                }
                if (method.name == "enterFullscreenModeForTab" || method.name == "exitFullscreenModeForTab") {
                    fullscreenTargets += classDef to "${method.name}${method.parameterTypes.joinToString("")}${method.returnType}"
                }
            }
        }
        for ((targetClass, key) in fullscreenTargets) {
            val targetMethod = mutableClassDefBy(targetClass).methods.firstOrNull {
                "${it.name}${it.parameterTypes.joinToString("")}${it.returnType}" == key
            } ?: continue
            val signal = if (targetMethod.name == "enterFullscreenModeForTab") {
                "onEnterFullscreen"
            } else {
                "onExitFullscreen"
            }
            targetMethod.addInstructions(0, "invoke-static {}, $VIDEO_GESTURES_CLASS->$signal()V")
            delegateHooks++
        }

        // 4. Optional fail-soft backup hooks on WebContentsObserverProxy.
        var observerHooks = 0
        classesByType[WEB_CONTENTS_OBSERVER_PROXY_CLASS]?.let { observerClass ->
            val mutableObserver = mutableClassDefBy(observerClass)
            mutableObserver.methods.firstOrNull {
                it.name == "didToggleFullscreenModeForTab" &&
                    it.parameterTypes.map { p -> p.toString() } == listOf("Z", "Z") &&
                    it.returnType == "V" &&
                    it.implementation != null
            }?.let { m ->
                m.addInstructions(
                    0,
                    "invoke-static/range {p0 .. p1}, $VIDEO_GESTURES_CLASS->observerFullscreen(Ljava/lang/Object;Z)V",
                )
                observerHooks++
            }
            mutableObserver.methods.firstOrNull {
                it.name == "hasEffectivelyFullscreenVideoChange" &&
                    it.parameterTypes.map { p -> p.toString() } == listOf("Z") &&
                    it.returnType == "V" &&
                    it.implementation != null
            }?.let { m ->
                m.addInstructions(
                    0,
                    "invoke-static/range {p0 .. p1}, $VIDEO_GESTURES_CLASS->videoFullscreen(Ljava/lang/Object;Z)V",
                )
                observerHooks++
            }
            mutableObserver.methods.firstOrNull {
                it.name == "webContentsDestroyed" &&
                    it.parameterTypes.isEmpty() &&
                    it.returnType == "V" &&
                    it.implementation != null
            }?.let { m ->
                m.addInstructions(
                    0,
                    "invoke-static/range {p0 .. p0}, $VIDEO_GESTURES_CLASS->observerDestroy(Ljava/lang/Object;)V",
                )
                observerHooks++
            }
        }

        check(delegateHooks > 0 || observerHooks > 0) {
            "Unable to locate any fullscreen enter/exit hooks in target Brave APK"
        }

        println(
            "[Quetta Volume/Brightness] Hooked resume=${resumeOwner.type}@$resumeInsertAt, " +
                "pause=${pauseOwner.type}, delegateFullscreen=$delegateHooks, observerBackups=$observerHooks",
        )
    }
}
