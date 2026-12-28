/*
 * Quetta-style video player for Brave (Stable, Beta, and Nightly; version-unpinned).
 *
 * Adds both:
 *   1) Compact Shadow-DOM inline Video Toolbar for HTML5 <video> elements on web pages
 *      (play/pause, -10s/+10s, speed 0.25x-3x, aspect/zoom, loop, mute, sleep timer, fullscreen).
 *   2) Native Android fullscreen gesture player overlay with:
 *      - left/right vertical swipe for hardware brightness & media volume
 *      - horizontal swipe seek preview
 *      - double-tap -10s / play-pause / +10s
 *      - long-press 2x boost + horizontal slide speed ramp (2x..5x forward, -2x..-5x reverse)
 *      - speed picker (0.25x-3x), screen lock, rotate/orientation toggle, aspect/zoom,
 *        loop, and sleep timer (15/30/45/60 min or end of video).
 *
 * Universal compatibility strategy (verified statically against Brave Nightly v1.104.31 / Chromium 160):
 *   - Discovers launcher activity from AndroidManifest.xml (fallback ChromeTabbedActivity)
 *     and hooks super.onResume()/super.onStart() with invoke-static/range {p0 .. p0}.
 *   - Resolves JS evaluation on WebContentsImpl via two tiers:
 *       Tier 1: direct evaluateJavaScript(String, JavaScriptCallback)V (exact or renamed)
 *       Tier 2: R8-shrunk (Ljava/lang/String;)V calling isDestroyed()Z + iget-wide nativePtr
 *               + const jniId + J/N.VJOO(IJOO)V (callback=null). Extracts exact jniClass,
 *               jniMethod, jniId, and nativePtrField structurally at patch time!
 *   - Hooks WebContentsImpl.onEvaluateJavaScriptResult(String, JavaScriptCallback)V so the
 *     full JSON result String reaches Java even when R8 shrunk JavaScriptCallback.a()V to 0 args.
 *   - Captures live WebContentsImpl instances via <init> (after super.<init>), createAndGetPeerId
 *     (after LongSparseArray.put), onShow (if present), and clears them in destroy().
 *   - Optionally hooks enterFullscreenModeForTab / exitFullscreenModeForTab when present;
 *     JS fullscreenchange detection works independently even if R8 renames them.
 */
package app.morphe.patches.brave

import app.morphe.patcher.PackageMetadata
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.removeInstructions
import app.morphe.patcher.patch.BytecodePatch
import app.morphe.patcher.patch.ResourcePatch
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import org.w3c.dom.Document
import org.w3c.dom.Element

internal const val BRAVE_VIDEO_PLAYER_PATCH_NAME = "Quetta-style video player"
internal const val WEB_CONTENTS_IMPL_CLASS =
    "Lorg/chromium/content/browser/webcontents/WebContentsImpl;"
internal const val JS_CALLBACK_CLASS =
    "Lorg/chromium/content_public/browser/JavaScriptCallback;"
internal const val CHROME_TABBED_ACTIVITY_CLASS =
    "Lorg/chromium/chrome/browser/ChromeTabbedActivity;"
internal const val VIDEO_INSTALLER_CLASS =
    "Lapp/morphe/extension/brave/video/BraveVideoPlayerInstaller;"
internal const val WEB_CONTENTS_BRIDGE_CLASS =
    "Lapp/morphe/extension/brave/video/BraveWebContentsBridge;"

private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
private const val STRING_TYPE = "Ljava/lang/String;"
private const val LONG_SPARSE_ARRAY_CLASS = "Landroid/util/LongSparseArray;"

internal data class VideoJniEvalSpec(
    val jniClassDescriptor: String,
    val jniMethodName: String,
    val jniId: Int,
    val nativePtrFieldName: String,
)

internal data class VideoFactoryHookSpec(
    val insertIndex: Int,
    val instanceRegister: Int,
)

internal data class VideoMethodInfo(
    val owner: String,
    val name: String,
    val params: List<String>,
    val returnType: String,
    val isStatic: Boolean,
    val isAbstract: Boolean,
    val isConstructor: Boolean,
    val strings: Set<String> = emptySet(),
    val superInvokeIndex: Int? = null,
    val superInitIndex: Int? = null,
    val jniEvalSpec: VideoJniEvalSpec? = null,
    val factoryHookSpec: VideoFactoryHookSpec? = null,
) {
    val descriptor: String
        get() = "$owner->$name(${params.joinToString("")})$returnType"
}

internal data class VideoActivityInfo(
    val type: String,
    val superclass: String?,
    val lifecycleMethods: List<VideoMethodInfo>,
    val isLauncher: Boolean,
)

internal data class ResolvedActivityHook(
    val ownerType: String,
    val methodName: String,
    val descriptor: String,
    val superInvokeIndex: Int,
)

internal sealed class ResolvedEvalBridge {
    data class Direct(val method: VideoMethodInfo) : ResolvedEvalBridge()
    data class ShrunkJni(val method: VideoMethodInfo, val spec: VideoJniEvalSpec) : ResolvedEvalBridge()
}

internal data class ResolvedWebContentsHooks(
    val evalBridge: ResolvedEvalBridge,
    val onEvalResultMethod: VideoMethodInfo?,
    val isDestroyedMethod: VideoMethodInfo?,
    val onShowMethod: VideoMethodInfo?,
    val destroyMethod: VideoMethodInfo?,
    val factoryMethod: VideoMethodInfo?,
    val constructors: List<VideoMethodInfo>,
)

internal class VideoPlayerResolutionException(message: String) : RuntimeException(message)

internal fun descriptorToClassName(descriptor: String): String =
    descriptor.removePrefix("L").removeSuffix(";").replace('/', '.')

internal fun normalizeVideoManifestClassName(packageName: String, className: String): String {
    val qualified = when {
        className.startsWith(".") -> packageName + className
        '.' in className -> className
        else -> "$packageName.$className"
    }
    return "L${qualified.replace('.', '/')};"
}

internal fun resolveBraveLauncherActivities(document: Document): Set<String> {
    val manifest = document.documentElement ?: return emptySet()
    val packageName = manifest.getAttribute("package").orEmpty()
    val result = linkedSetOf<String>()
    for (tag in listOf("activity", "activity-alias")) {
        val nodes = document.getElementsByTagName(tag)
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            val filters = element.getElementsByTagName("intent-filter")
            val isLauncher = (0 until filters.length).any { filterIndex ->
                val filter = filters.item(filterIndex) as Element
                val actions = filter.getElementsByTagName("action")
                val categories = filter.getElementsByTagName("category")
                val hasMain = (0 until actions.length).any {
                    val action = actions.item(it) as Element
                    val name = action.getAttributeNS(ANDROID_NS, "name")
                        .ifEmpty { action.getAttribute("android:name") }
                    name == "android.intent.action.MAIN"
                }
                val hasLauncher = (0 until categories.length).any {
                    val category = categories.item(it) as Element
                    val name = category.getAttributeNS(ANDROID_NS, "name")
                        .ifEmpty { category.getAttribute("android:name") }
                    name == "android.intent.category.LAUNCHER"
                }
                hasMain && hasLauncher
            }
            if (!isLauncher) continue
            val attr = if (tag == "activity-alias") "targetActivity" else "name"
            val className = element.getAttributeNS(ANDROID_NS, attr)
                .ifEmpty { element.getAttribute("android:$attr") }
            if (className.isNotEmpty()) {
                result += normalizeVideoManifestClassName(packageName, className)
            }
        }
    }
    return result
}

internal fun resolveVideoActivityHook(classes: List<VideoActivityInfo>): ResolvedActivityHook {
    val byType = classes.associateBy { it.type }
    val starts = buildList {
        classes.filter { it.isLauncher }.forEach { add(it.type) }
        if (CHROME_TABBED_ACTIVITY_CLASS in byType && none { it == CHROME_TABBED_ACTIVITY_CLASS }) {
            add(CHROME_TABBED_ACTIVITY_CLASS)
        }
    }
    if (starts.isEmpty()) {
        throw VideoPlayerResolutionException(
            "Unable to locate Brave launcher activity or ChromeTabbedActivity",
        )
    }

    for (preferredMethod in listOf("onResume", "onStart")) {
        for (startType in starts) {
            val visited = mutableSetOf<String>()
            var cursor: String? = startType
            while (cursor != null && visited.add(cursor)) {
                val info = byType[cursor] ?: break
                val match = info.lifecycleMethods.firstOrNull {
                    !it.isStatic &&
                        !it.isAbstract &&
                        it.name == preferredMethod &&
                        it.params.isEmpty() &&
                        it.returnType == "V" &&
                        it.superInvokeIndex != null
                }
                if (match != null) {
                    return ResolvedActivityHook(
                        ownerType = info.type,
                        methodName = match.name,
                        descriptor = match.descriptor,
                        superInvokeIndex = match.superInvokeIndex!!,
                    )
                }
                cursor = info.superclass
            }
        }
    }

    throw VideoPlayerResolutionException(
        "No hookable onResume()/onStart() calling super was found in Brave activity hierarchy: $starts",
    )
}

internal fun resolveEvalBridge(methods: List<VideoMethodInfo>): ResolvedEvalBridge {
    // Tier 1: direct 2-arg evaluateJavaScript(String, JavaScriptCallback)V
    val directMatches = methods.filter {
        !it.isStatic &&
            !it.isAbstract &&
            !it.isConstructor &&
            it.returnType == "V" &&
            it.params == listOf(STRING_TYPE, JS_CALLBACK_CLASS)
    }
    if (directMatches.isNotEmpty()) {
        directMatches.singleOrNull { it.name == "evaluateJavaScript" }?.let {
            return ResolvedEvalBridge.Direct(it)
        }
        val nonTest = directMatches.filter {
            !it.name.contains("ForTests", ignoreCase = true) &&
                !it.name.contains("Isolated", ignoreCase = true)
        }
        if (nonTest.size == 1) return ResolvedEvalBridge.Direct(nonTest.single())
        val anchored = nonTest.filter { candidate ->
            candidate.strings.any { it.contains("evaluateJavaScript", ignoreCase = true) }
        }
        if (anchored.size == 1) return ResolvedEvalBridge.Direct(anchored.single())
        throw VideoPlayerResolutionException(
            "Ambiguous evaluateJavaScript candidates on WebContentsImpl: ${directMatches.map { it.descriptor }}",
        )
    }

    // Tier 2: R8-shrunk 1-arg (Ljava/lang/String;)V calling isDestroyed() + J/N.VJOO(IJOO)V
    val jniMatches = methods.filter {
        !it.isStatic &&
            !it.isAbstract &&
            !it.isConstructor &&
            it.returnType == "V" &&
            it.params == listOf(STRING_TYPE) &&
            it.jniEvalSpec != null
    }
    if (jniMatches.size == 1) {
        val m = jniMatches.single()
        return ResolvedEvalBridge.ShrunkJni(m, m.jniEvalSpec!!)
    }
    if (jniMatches.size > 1) {
        throw VideoPlayerResolutionException(
            "Ambiguous R8-shrunk evaluateJavaScript JNI candidates on WebContentsImpl: ${jniMatches.map { it.descriptor }}",
        )
    }

    throw VideoPlayerResolutionException(
        "WebContentsImpl evaluateJavaScript (direct or R8-shrunk J/N.VJOO) not found",
    )
}

internal fun resolveEvaluateJavaScriptMethod(methods: List<VideoMethodInfo>): VideoMethodInfo =
    when (val bridge = resolveEvalBridge(methods)) {
        is ResolvedEvalBridge.Direct -> bridge.method
        is ResolvedEvalBridge.ShrunkJni -> bridge.method
    }

internal fun resolveIsDestroyedMethod(methods: List<VideoMethodInfo>): VideoMethodInfo? {
    val candidates = methods.filter {
        !it.isStatic &&
            !it.isAbstract &&
            !it.isConstructor &&
            it.returnType == "Z" &&
            it.params.isEmpty()
    }
    return candidates.singleOrNull { it.name == "isDestroyed" }
}

internal fun resolveWebContentsLifecycleHooks(methods: List<VideoMethodInfo>): ResolvedWebContentsHooks {
    val evalBridge = resolveEvalBridge(methods)
    val onEvalResult = methods.singleOrNull {
        it.isStatic &&
            !it.isAbstract &&
            it.name == "onEvaluateJavaScriptResult" &&
            it.params == listOf(STRING_TYPE, JS_CALLBACK_CLASS) &&
            it.returnType == "V"
    }
    val isDestroyed = resolveIsDestroyedMethod(methods)
    val onShow = methods.singleOrNull {
        !it.isStatic &&
            !it.isAbstract &&
            !it.isConstructor &&
            it.name == "onShow" &&
            it.params.isEmpty() &&
            it.returnType == "V"
    }
    val destroy = methods.singleOrNull {
        !it.isStatic &&
            !it.isAbstract &&
            !it.isConstructor &&
            it.name == "destroy" &&
            it.params.isEmpty() &&
            it.returnType == "V"
    }
    val factory = methods.singleOrNull {
        it.isStatic &&
            !it.isAbstract &&
            it.factoryHookSpec != null
    }
    val ctors = methods.filter {
        it.isConstructor &&
            it.name == "<init>" &&
            !it.isAbstract &&
            it.superInitIndex != null
    }
    return ResolvedWebContentsHooks(
        evalBridge = evalBridge,
        onEvalResultMethod = onEvalResult,
        isDestroyedMethod = isDestroyed,
        onShowMethod = onShow,
        destroyMethod = destroy,
        factoryMethod = factory,
        constructors = ctors,
    )
}

internal fun escapeSmaliString(value: String): String =
    value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")

internal fun onActivityResumedSmali(): String =
    "invoke-static/range {p0 .. p0}, $VIDEO_INSTALLER_CLASS->onActivityResumed(Landroid/app/Activity;)V"

internal fun onNativeEvalResultSmali(): String =
    "invoke-static/range {p0 .. p1}, $WEB_CONTENTS_BRIDGE_CLASS->onNativeEvalResult(Ljava/lang/String;Ljava/lang/Object;)V"

internal fun webContentsHookSmali(methodName: String): String =
    "invoke-static/range {p0 .. p0}, $WEB_CONTENTS_BRIDGE_CLASS->$methodName(Ljava/lang/Object;)V"

internal fun webContentsRegisterHookSmali(methodName: String, register: Int): String =
    "invoke-static/range {v$register .. v$register}, $WEB_CONTENTS_BRIDGE_CLASS->$methodName(Ljava/lang/Object;)V"

internal fun fullscreenSignalSmali(methodName: String): String =
    "invoke-static {}, $VIDEO_INSTALLER_CLASS->$methodName()V"

internal fun bootstrapBridgeSmali(
    webContentsClassName: String,
    evalMethodName: String,
    callbackClassName: String,
    isDestroyedMethodName: String,
): String = """
    const-string v0, "${escapeSmaliString(webContentsClassName)}"
    const-string v1, "${escapeSmaliString(evalMethodName)}"
    const-string v2, "${escapeSmaliString(callbackClassName)}"
    const-string v3, "${escapeSmaliString(isDestroyedMethodName)}"
    invoke-static {v0, v1, v2, v3}, $VIDEO_INSTALLER_CLASS->configureBridge(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V
    return-void
""".trimIndent()

internal fun bootstrapJniBridgeSmali(
    webContentsClassName: String,
    callbackClassName: String,
    isDestroyedMethodName: String,
    jniClassName: String,
    jniMethodName: String,
    jniId: Int,
    nativePtrFieldName: String,
): String = """
    const-string v0, "${escapeSmaliString(webContentsClassName)}"
    const-string v1, "${escapeSmaliString(callbackClassName)}"
    const-string v2, "${escapeSmaliString(isDestroyedMethodName)}"
    const-string v3, "${escapeSmaliString(jniClassName)}"
    const-string v4, "${escapeSmaliString(jniMethodName)}"
    const/16 v5, $jniId
    const-string v6, "${escapeSmaliString(nativePtrFieldName)}"
    invoke-static/range {v0 .. v6}, $VIDEO_INSTALLER_CLASS->configureJniBridge(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;)V
    return-void
""".trimIndent()

internal fun findSuperLifecycleInvokeIndex(
    instructions: List<Instruction>,
    methodName: String,
): Int? {
    for ((index, instruction) in instructions.withIndex()) {
        if (instruction.opcode != Opcode.INVOKE_SUPER &&
            instruction.opcode != Opcode.INVOKE_SUPER_RANGE
        ) {
            continue
        }
        val ref = (instruction as? ReferenceInstruction)?.reference as? MethodReference ?: continue
        if (ref.name == methodName && ref.parameterTypes.isEmpty() && ref.returnType == "V") {
            return index
        }
    }
    return null
}

internal fun findSuperInitInvokeIndex(instructions: List<Instruction>): Int? {
    for ((index, instruction) in instructions.withIndex()) {
        if (instruction.opcode != Opcode.INVOKE_DIRECT &&
            instruction.opcode != Opcode.INVOKE_DIRECT_RANGE
        ) {
            continue
        }
        val ref = (instruction as? ReferenceInstruction)?.reference as? MethodReference ?: continue
        if (ref.name == "<init>") {
            return index
        }
    }
    return null
}

/**
 * Extracts {@code VideoJniEvalSpec} from an R8-shrunk {@code WebContentsImpl} method
 * matching Chromium 160's pattern:
 * <pre>
 *   invoke-virtual {this}, WebContentsImpl->isDestroyed()Z
 *   iget-wide ptrLo, this, WebContentsImpl-><field>:J
 *   const/16 idReg, <jniId>
 *   const/4 nullReg, 0
 *   invoke-static {idReg, ptrLo, ptrHi, scriptReg, nullReg}, LJ/N;->VJOO(IJOO)V
 * </pre>
 */
internal fun extractShrunkJniEvalSpec(instructions: List<Instruction>): VideoJniEvalSpec? {
    var callsIsDestroyed = false
    for ((index, insn) in instructions.withIndex()) {
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: continue
        if (ref.definingClass == WEB_CONTENTS_IMPL_CLASS && ref.name == "isDestroyed" && ref.returnType == "Z") {
            callsIsDestroyed = true
        }
        if (insn.opcode != Opcode.INVOKE_STATIC && insn.opcode != Opcode.INVOKE_STATIC_RANGE) continue
        if (ref.definingClass != "LJ/N;" ||
            ref.returnType != "V" ||
            ref.parameterTypes.map { it.toString() } != listOf("I", "J", "Ljava/lang/Object;", "Ljava/lang/Object;")
        ) {
            continue
        }
        if (!callsIsDestroyed) continue

        val idReg: Int
        val ptrReg: Int
        when (insn) {
            is FiveRegisterInstruction -> {
                idReg = insn.registerC
                ptrReg = insn.registerD
            }
            is RegisterRangeInstruction -> {
                idReg = insn.startRegister
                ptrReg = insn.startRegister + 1
            }
            else -> continue
        }

        var jniId: Int? = null
        var ptrFieldName: String? = null
        for (back in index - 1 downTo 0) {
            val prev = instructions[back]
            if (jniId == null &&
                prev is NarrowLiteralInstruction &&
                prev is OneRegisterInstruction &&
                prev.registerA == idReg
            ) {
                jniId = prev.narrowLiteral
            }
            if (ptrFieldName == null &&
                prev.opcode == Opcode.IGET_WIDE &&
                prev is TwoRegisterInstruction &&
                prev is ReferenceInstruction &&
                prev.registerA == ptrReg
            ) {
                val fieldRef = prev.reference as? FieldReference
                if (fieldRef != null && fieldRef.definingClass == WEB_CONTENTS_IMPL_CLASS && fieldRef.type == "J") {
                    ptrFieldName = fieldRef.name
                }
            }
            if (jniId != null && ptrFieldName != null) break
        }
        if (jniId != null && jniId >= 0 && ptrFieldName != null) {
            return VideoJniEvalSpec(
                jniClassDescriptor = ref.definingClass,
                jniMethodName = ref.name,
                jniId = jniId,
                nativePtrFieldName = ptrFieldName,
            )
        }
    }
    return null
}

/**
 * Extracts {@code createAndGetPeerId} style factory hook right after
 * {@code LongSparseArray.put(J, WebContentsImpl)} so R8-inlined {@code <init>}
 * constructors are still captured reliably.
 */
internal fun extractFactoryHookSpec(instructions: List<Instruction>): VideoFactoryHookSpec? {
    var createsWebContents = false
    for ((index, insn) in instructions.withIndex()) {
        if (insn.opcode == Opcode.NEW_INSTANCE) {
            val ref = (insn as? ReferenceInstruction)?.reference?.toString()
            if (ref == WEB_CONTENTS_IMPL_CLASS) {
                createsWebContents = true
            }
            continue
        }
        if (!createsWebContents) continue
        if (insn.opcode != Opcode.INVOKE_VIRTUAL && insn.opcode != Opcode.INVOKE_VIRTUAL_RANGE) continue
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: continue
        if (ref.definingClass == LONG_SPARSE_ARRAY_CLASS &&
            ref.name == "put" &&
            ref.parameterTypes.map { it.toString() } == listOf("J", "Ljava/lang/Object;") &&
            ref.returnType == "V"
        ) {
            val objReg = when (insn) {
                is FiveRegisterInstruction -> insn.registerF
                is RegisterRangeInstruction -> insn.startRegister + 3
                else -> continue
            }
            return VideoFactoryHookSpec(insertIndex = index + 1, instanceRegister = objReg)
        }
    }
    return null
}

private fun Method.toVideoMethodInfo(): VideoMethodInfo {
    val impl = implementation
    val instructions = impl?.instructions?.toList().orEmpty()
    val strings = instructions
        .mapNotNull { ((it as? ReferenceInstruction)?.reference as? StringReference)?.string }
        .toSet()
    val superLifecycle = if (name == "onResume" || name == "onStart") {
        findSuperLifecycleInvokeIndex(instructions, name)
    } else {
        null
    }
    val superInit = if (name == "<init>") {
        findSuperInitInvokeIndex(instructions)
    } else {
        null
    }
    val isStatic = AccessFlags.STATIC.isSet(accessFlags)
    val isConstructor = AccessFlags.CONSTRUCTOR.isSet(accessFlags)
    val jniEvalSpec = if (!isStatic &&
        !isConstructor &&
        definingClass == WEB_CONTENTS_IMPL_CLASS &&
        returnType == "V" &&
        parameterTypes.map { it.toString() } == listOf(STRING_TYPE)
    ) {
        extractShrunkJniEvalSpec(instructions)
    } else {
        null
    }
    val factorySpec = if (isStatic && definingClass == WEB_CONTENTS_IMPL_CLASS && returnType == "J") {
        extractFactoryHookSpec(instructions)
    } else {
        null
    }
    return VideoMethodInfo(
        owner = definingClass,
        name = name,
        params = parameterTypes.map { it.toString() },
        returnType = returnType,
        isStatic = isStatic,
        isAbstract = AccessFlags.ABSTRACT.isSet(accessFlags),
        isConstructor = isConstructor,
        strings = strings,
        superInvokeIndex = superLifecycle,
        superInitIndex = superInit,
        jniEvalSpec = jniEvalSpec,
        factoryHookSpec = factorySpec,
    )
}

/** Bridges manifest-discovered launcher activities from resourcePatch into bytecodePatch. */
private object BraveVideoLauncherRegistry {
    private val entries = mutableMapOf<String, Set<String>>()

    @Synchronized
    fun put(metadata: PackageMetadata, classes: Set<String>) {
        entries[metadata.packageName] = classes
    }

    @Synchronized
    fun take(metadata: PackageMetadata): Set<String> =
        entries.remove(metadata.packageName).orEmpty()

    @Synchronized
    fun clear(metadata: PackageMetadata) {
        entries.remove(metadata.packageName)
    }
}

private val braveQuettaVideoPlayerResourcesPatch: ResourcePatch = resourcePatch(
    name = "Quetta-style video player resources",
    description = "Discovers Brave launcher activity entries from AndroidManifest.xml.",
    default = false,
) {
    compatibleWith(*braveCompatibilities(stableExperimental = true).toTypedArray())
    execute {
        val manifestFile = get("AndroidManifest.xml")
        if (!manifestFile.exists()) {
            BraveVideoLauncherRegistry.put(packageMetadata, emptySet())
            return@execute
        }
        document(manifestFile.absolutePath).use { doc ->
            BraveVideoLauncherRegistry.put(packageMetadata, resolveBraveLauncherActivities(doc))
        }
    }
}

@Suppress("unused")
val braveQuettaVideoPlayerPatch: BytecodePatch = bytecodePatch(
    name = BRAVE_VIDEO_PLAYER_PATCH_NAME,
    description = "Experimental version-unpinned patch for Brave Stable, Beta, and Nightly " +
        "(APK & APKM): adds a Quetta-style video player experience with both a compact " +
        "inline video toolbar (play/pause, -10s/+10s, speed 0.25x-3x, aspect/zoom, loop, " +
        "mute, sleep timer, fullscreen) and a native fullscreen gesture player (brightness, " +
        "volume, seek swipe, double-tap ±10s, long-press 2x boost with horizontal slide " +
        "speed ramp 2x-5x and reverse -2x to -5x, screen lock, rotate, aspect/zoom, loop, " +
        "and sleep timer). Verified statically against Brave Nightly v1.104.31. Default off.",
    default = false,
) {
    dependsOn(braveQuettaVideoPlayerResourcesPatch)
    extendWith("extensions/extension.mpe")
    compatibleWith(*braveCompatibilities(stableExperimental = true).toTypedArray())

    execute {
        try {
            val launcherActivities = BraveVideoLauncherRegistry.take(packageMetadata)

            // 1. Resolve WebContentsImpl JS bridge structurally (direct or R8-shrunk J/N.VJOO).
            val webContentsClass = mutableClassDefBy(WEB_CONTENTS_IMPL_CLASS)
            val webContentsMethods = webContentsClass.methods.filter { it.implementation != null }
            val resolvedWc = resolveWebContentsLifecycleHooks(
                webContentsMethods.map { it.toVideoMethodInfo() },
            )

            // 2. Bake resolved names/JNI metadata into BraveVideoPlayerInstaller.bootstrapResolvedNames().
            var installerClassDef: ClassDef? = null
            classDefForEach { classDef ->
                if (classDef.type == VIDEO_INSTALLER_CLASS) {
                    installerClassDef = classDef
                }
            }
            val wcClassName = descriptorToClassName(WEB_CONTENTS_IMPL_CLASS)
            val cbClassName = descriptorToClassName(JS_CALLBACK_CLASS)
            val destroyedName = resolvedWc.isDestroyedMethod?.name.orEmpty()
            val installerTarget = installerClassDef
            if (installerTarget != null) {
                val bootstrapMethod = mutableClassDefBy(installerTarget).methods.firstOrNull {
                    it.name == "bootstrapResolvedNames" && it.parameterTypes.isEmpty() && it.returnType == "V"
                } ?: throw VideoPlayerResolutionException(
                    "Extension stub BraveVideoPlayerInstaller.bootstrapResolvedNames()V not found",
                )
                val bootstrapImpl = bootstrapMethod.implementation
                    ?: throw VideoPlayerResolutionException("bootstrapResolvedNames()V has no implementation")
                val requiredRegs = when (resolvedWc.evalBridge) {
                    is ResolvedEvalBridge.Direct -> 4
                    is ResolvedEvalBridge.ShrunkJni -> 7
                }
                if (bootstrapImpl.registerCount < requiredRegs) {
                    throw VideoPlayerResolutionException(
                        "bootstrapResolvedNames()V requires >= $requiredRegs registers, found ${bootstrapImpl.registerCount}",
                    )
                }
                val smali = when (val bridge = resolvedWc.evalBridge) {
                    is ResolvedEvalBridge.Direct -> bootstrapBridgeSmali(
                        webContentsClassName = wcClassName,
                        evalMethodName = bridge.method.name,
                        callbackClassName = cbClassName,
                        isDestroyedMethodName = destroyedName,
                    )
                    is ResolvedEvalBridge.ShrunkJni -> bootstrapJniBridgeSmali(
                        webContentsClassName = wcClassName,
                        callbackClassName = cbClassName,
                        isDestroyedMethodName = destroyedName,
                        jniClassName = descriptorToClassName(bridge.spec.jniClassDescriptor),
                        jniMethodName = bridge.spec.jniMethodName,
                        jniId = bridge.spec.jniId,
                        nativePtrFieldName = bridge.spec.nativePtrFieldName,
                    )
                }
                bootstrapMethod.apply {
                    removeInstructions(0, bootstrapImpl.instructions.count())
                    addInstructions(0, smali)
                }
            } else {
                val needsBootstrap = when (val bridge = resolvedWc.evalBridge) {
                    is ResolvedEvalBridge.Direct -> bridge.method.name != "evaluateJavaScript"
                    is ResolvedEvalBridge.ShrunkJni -> true
                }
                if (needsBootstrap) {
                    throw VideoPlayerResolutionException(
                        "Extension class $VIDEO_INSTALLER_CLASS not merged yet; cannot propagate resolved WebContents bridge",
                    )
                }
            }

            // 3. Hook WebContentsImpl.onEvaluateJavaScriptResult so JSON strings reach Java
            //    even when R8 shrunk JavaScriptCallback.a()V to 0 parameters.
            resolvedWc.onEvalResultMethod?.let { info ->
                webContentsMethods.single { it.toVideoMethodInfo().descriptor == info.descriptor }
                    .addInstructions(0, onNativeEvalResultSmali())
            }

            // 4. Hook WebContentsImpl lifecycle to track active/live tabs safely.
            resolvedWc.onShowMethod?.let { info ->
                webContentsMethods.single { it.toVideoMethodInfo().descriptor == info.descriptor }
                    .addInstructions(0, webContentsHookSmali("setActiveWebContents"))
            }
            resolvedWc.destroyMethod?.let { info ->
                webContentsMethods.single { it.toVideoMethodInfo().descriptor == info.descriptor }
                    .addInstructions(0, webContentsHookSmali("clearWebContents"))
            }
            resolvedWc.factoryMethod?.let { info ->
                val spec = info.factoryHookSpec!!
                webContentsMethods.single { it.toVideoMethodInfo().descriptor == info.descriptor }
                    .addInstructions(
                        spec.insertIndex,
                        webContentsRegisterHookSmali("noteWebContentsCreated", spec.instanceRegister),
                    )
            }
            for (ctorInfo in resolvedWc.constructors) {
                val ctor = webContentsMethods.single { it.toVideoMethodInfo().descriptor == ctorInfo.descriptor }
                val insertAt = (ctorInfo.superInitIndex ?: continue) + 1
                ctor.addInstructions(insertAt, webContentsHookSmali("noteWebContentsCreated"))
            }

            // 5. Resolve & hook launcher activity onResume()/onStart().
            val classDefsByType = mutableMapOf<String, ClassDef>()
            val activityInfos = mutableListOf<VideoActivityInfo>()
            classDefForEach { classDef ->
                classDefsByType[classDef.type] = classDef
                val lifecycle = classDef.methods.filter {
                    (it.name == "onResume" || it.name == "onStart") &&
                        it.returnType == "V" &&
                        it.parameterTypes.isEmpty() &&
                        it.implementation != null
                }
                if (lifecycle.isNotEmpty() || classDef.type in launcherActivities || classDef.type == CHROME_TABBED_ACTIVITY_CLASS) {
                    activityInfos += VideoActivityInfo(
                        type = classDef.type,
                        superclass = classDef.superclass,
                        lifecycleMethods = lifecycle.map { it.toVideoMethodInfo() },
                        isLauncher = classDef.type in launcherActivities,
                    )
                }
            }
            val activityHook = resolveVideoActivityHook(activityInfos)
            val activityClassDef = classDefsByType[activityHook.ownerType]
                ?: throw VideoPlayerResolutionException("Activity class missing: ${activityHook.ownerType}")
            val activityMethod = mutableClassDefBy(activityClassDef).methods.single {
                it.toVideoMethodInfo().descriptor == activityHook.descriptor
            }
            activityMethod.addInstructions(activityHook.superInvokeIndex + 1, onActivityResumedSmali())

            // 6. Optional fail-soft fullscreen signal hooks (JS fullscreenchange works independently).
            var fullscreenHooks = 0
            val fullscreenTargets = mutableListOf<Pair<ClassDef, VideoMethodInfo>>()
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
                        fullscreenTargets += classDef to method.toVideoMethodInfo()
                    }
                }
            }
            for ((targetClass, targetInfo) in fullscreenTargets) {
                val targetMethod = mutableClassDefBy(targetClass).methods.firstOrNull {
                    it.toVideoMethodInfo().descriptor == targetInfo.descriptor
                } ?: continue
                val signal = if (targetInfo.name == "enterFullscreenModeForTab") {
                    "onEnterFullscreen"
                } else {
                    "onExitFullscreen"
                }
                targetMethod.addInstructions(0, fullscreenSignalSmali(signal))
                fullscreenHooks++
            }

            val evalLabel = when (val bridge = resolvedWc.evalBridge) {
                is ResolvedEvalBridge.Direct -> "direct:${bridge.method.name}"
                is ResolvedEvalBridge.ShrunkJni -> "jni:${bridge.method.name}->${bridge.spec.jniMethodName}(${bridge.spec.jniId},${bridge.spec.nativePtrFieldName})"
            }
            println(
                "[Quetta Video Player] Hooked eval=$evalLabel, " +
                    "onEvalResult=${resolvedWc.onEvalResultMethod != null}, " +
                    "onShow=${resolvedWc.onShowMethod != null}, " +
                    "factory=${resolvedWc.factoryMethod?.name}, " +
                    "ctors=${resolvedWc.constructors.size}, " +
                    "activity=${activityHook.descriptor}, " +
                    "fullscreenSignals=$fullscreenHooks",
            )
        } catch (e: VideoPlayerResolutionException) {
            BraveVideoLauncherRegistry.clear(packageMetadata)
            throw e
        }
    }
}
