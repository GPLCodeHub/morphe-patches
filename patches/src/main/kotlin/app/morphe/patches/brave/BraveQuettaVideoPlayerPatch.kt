/*
 * Quetta-style video player for Brave (Stable, Beta, and Nightly; version-unpinned).
 *
 * Uses the proven zero-crash Chromium v5 resource-pack injection architecture
 * (no J/N.VJOO reflection, no WebContentsImpl polling loop):
 *   1) Appends brave/video-player.js into Brave's assets/brave_resources.pak
 *      content_cosmetic script entry (supports gzip, plain UTF-8, and Zstandard
 *      single-frame raw-block append).
 *   2) Hooks VideoGestures into:
 *      - ChromeTabbedActivity.dispatchTouchEvent(MotionEvent)Z
 *      - ChromeTabbedActivity.onPause()V
 *      - WebContentsObserverProxy.didToggleFullscreenModeForTab(ZZ)V
 *      - WebContentsObserverProxy.webContentsDestroyed()V
 *      - Optional backup: TabWebContentsDelegateAndroidImpl.enter/exitFullscreenModeForTab
 */
package app.morphe.patches.brave

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.BytecodePatch
import app.morphe.patcher.patch.ResourcePatch
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal const val BRAVE_VIDEO_PLAYER_PATCH_NAME = "Quetta-style video player"
internal const val VIDEO_PLAYER_SCRIPT_RESOURCE = "brave/video-player.js"
internal const val VIDEO_PLAYER_MARKER = "brave-video-controls-v1"
internal const val BRAVE_RESOURCES_PAK_PATH = "assets/brave_resources.pak"

internal const val VIDEO_GESTURES_CLASS = "Lapp/morphe/extension/brave/VideoGestures;"
internal const val CHROME_TABBED_ACTIVITY_CLASS =
    "Lorg/chromium/chrome/browser/ChromeTabbedActivity;"
internal const val WEB_CONTENTS_OBSERVER_PROXY_CLASS =
    "Lorg/chromium/content/browser/webcontents/WebContentsObserverProxy;"
internal const val TAB_WEB_CONTENTS_DELEGATE_CLASS =
    "Lorg/chromium/chrome/browser/tab/TabWebContentsDelegateAndroidImpl;"
internal const val COMPOSITOR_VIEW_HOLDER_CLASS =
    "Lorg/chromium/chrome/browser/compositor/CompositorViewHolder;"
private const val MOTION_EVENT_CLASS = "Landroid/view/MotionEvent;"
private const val VIEW_CLASS = "Landroid/view/View;"
private const val ACTIVITY_CLASS = "Landroid/app/Activity;"

private const val KNOWN_OBSERVER_ZSTD_SHA256 =
    "b5edb89808b2a9e8aec62aae60cb9417dfcbd88bf6707e52614fb49d6681371c"
private const val KNOWN_OBSERVER_NEXT_ZSTD_SHA256 =
    "a19d80012db9739aecc0d020a5ffc996c3b29879305e6dc1753281e13dae76e6"
private const val ZSTD_MAGIC_BE = 0x28B52FFD
private const val ZSTD_MAGIC_LE = -47205080 // 0xFD2FB528 in signed 32-bit LE int
private const val ZSTD_SINGLE_SEGMENT_FLAG: Byte = 0x60

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

internal fun isZstdSingleFrame(bytes: ByteArray): Boolean =
    bytes.size > 10 &&
        ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).int == ZSTD_MAGIC_BE &&
        bytes[4] == ZSTD_SINGLE_SEGMENT_FLAG

private fun zstdFrameContentSize(bytes: ByteArray): Int =
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getShort(5).toInt() and 0xFFFF

/**
 * Appends an uncompressed raw Zstandard block (last-block bit = 1) onto a single-segment,
 * single-block Zstandard frame and updates Frame_Content_Size in place.
 */
internal fun appendZstdRawBlock(frame: ByteArray, playerBytes: ByteArray): ByteArray {
    val buf = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
    check(buf.int == ZSTD_MAGIC_LE && buf.get() == ZSTD_SINGLE_SEGMENT_FLAG) {
        "Expected single-segment Zstandard frame"
    }
    val contentSize = buf.short.toInt() and 0xFFFF
    val blockHeader = buf.int and 0xFFFFFF
    check(blockHeader == ((frame.size - 10) shl 3) + 5 && playerBytes.isNotEmpty()) {
        "Unexpected Zstandard block layout"
    }
    check(playerBytes.size <= 0xFFFF - contentSize) {
        "Video controls (${playerBytes.size} B) exceed Zstandard frame limit (contentSize=$contentSize)"
    }
    val out = ByteBuffer.allocate(frame.size + 3 + playerBytes.size).order(ByteOrder.LITTLE_ENDIAN)
    out.put(frame)
    out.putShort(5, (contentSize + playerBytes.size).toShort())
    // Clear last-block bit on previous final block header.
    out.put(7, (blockHeader and 0xFE).toByte())
    val nextHeader = (playerBytes.size shl 3) or 1
    out.putShort(nextHeader.toShort())
    out.put((nextHeader ushr 16).toByte())
    out.put(playerBytes)
    return out.array()
}

private fun maybeRewriteObserverEntry(
    entry: ByteArray,
    playerBytes: ByteArray,
    pairedZstdFallback: Boolean,
): ByteArray? {
    // Gzip-compressed cosmetic observer script
    if (entry.size >= 2 && entry[0] == 0x1F.toByte() && entry[1] == 0x8B.toByte()) {
        val raw = runCatching {
            GZIPInputStream(ByteArrayInputStream(entry)).use { it.readBytes() }
        }.getOrNull() ?: return null
        val text = raw.toString(Charsets.UTF_8)
        if (!text.contains("content_cosmetic") ||
            !text.contains("cf_worker.hiddenClassIdSelectors") ||
            !text.contains("cf_worker.injectStylesheet")
        ) {
            return null
        }
        check(!text.contains(VIDEO_PLAYER_MARKER)) { "Video controls already installed" }
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gz ->
            gz.write(raw)
            gz.write(playerBytes)
        }
        return baos.toByteArray()
    }

    // Plain UTF-8 cosmetic observer script
    if (entry.size <= 131_072 && !isZstdSingleFrame(entry)) {
        val text = entry.toString(Charsets.UTF_8)
        if (text.contains("content_cosmetic") &&
            text.contains("cf_worker.hiddenClassIdSelectors") &&
            text.contains("cf_worker.injectStylesheet")
        ) {
            check(!text.contains(VIDEO_PLAYER_MARKER)) { "Video controls already installed" }
            return entry + playerBytes
        }
        return null
    }

    // Zstandard single-frame cosmetic observer script
    if (!isZstdSingleFrame(entry)) return null
    val knownHashMatch = entry.size == 4498 && sha256Hex(entry) == KNOWN_OBSERVER_ZSTD_SHA256
    if (!knownHashMatch && !pairedZstdFallback) return null
    return appendZstdRawBlock(entry, playerBytes)
}

/**
 * Installs [script] into Chromium v5 resource pack [pakBytes] by locating Brave's
 * content_cosmetic script entry (gzip, plain UTF-8, or Zstandard frame).
 */
internal fun installVideoPlayerIntoPak(pakBytes: ByteArray, script: String): ByteArray {
    check(script.contains(VIDEO_PLAYER_MARKER)) { "Invalid video player payload" }
    val inBuf = ByteBuffer.wrap(pakBytes).order(ByteOrder.LITTLE_ENDIAN)
    check(pakBytes.size >= 12 && inBuf.int == 5) { "Expected a Chromium v5 resource pack" }

    val resourceCount = inBuf.getShort(8).toInt() and 0xFFFF
    val aliasCount = inBuf.getShort(10).toInt() and 0xFFFF
    val dataStart = 12 + (resourceCount + 1) * 6 + aliasCount * 4
    check(resourceCount > 0 && dataStart <= pakBytes.size) { "Invalid Chromium resource pack table" }

    val offsets = IntArray(resourceCount + 1) { i -> inBuf.getInt(14 + i * 6) }
    check(
        offsets.first() == dataStart &&
            offsets.last() == pakBytes.size &&
            (0 until resourceCount).all { offsets[it] <= offsets[it + 1] },
    ) {
        "Invalid Chromium resource offsets"
    }

    fun entryId(idx: Int): Int = inBuf.getShort(12 + idx * 6).toInt() and 0xFFFF
    fun entryBytes(idx: Int): ByteArray = pakBytes.copyOfRange(offsets[idx], offsets[idx + 1])

    fun isPairedZstdObserver(idx: Int): Boolean {
        if (idx + 1 >= resourceCount) return false
        val id = entryId(idx)
        if (entryId(idx + 1) != id + 1) return false
        if (idx > 0 && entryId(idx - 1) == id - 1) return false
        if (idx + 2 < resourceCount && entryId(idx + 2) == id + 2) return false
        val next = entryBytes(idx + 1)
        if (!isZstdSingleFrame(next)) return false
        if (sha256Hex(next) == KNOWN_OBSERVER_NEXT_ZSTD_SHA256) return true
        if (idx + 3 >= resourceCount) return false
        if (entryId(idx + 2) != id + 30 || entryId(idx + 3) != id + 31) return false
        val e2 = entryBytes(idx + 2)
        val e3 = entryBytes(idx + 3)
        if (!isZstdSingleFrame(e2) || !isZstdSingleFrame(e3)) return false
        val s0 = zstdFrameContentSize(entryBytes(idx))
        val s1 = zstdFrameContentSize(next)
        val s2 = zstdFrameContentSize(e2)
        val s3 = zstdFrameContentSize(e3)
        return s0 in 8_000..22_000 &&
            s1 in 24_000..48_000 &&
            s2 in 4_500..9_500 &&
            s3 in 4_500..9_500
    }

    val payloadBytes = "\n$script\n".toByteArray(Charsets.UTF_8)
    val candidates = mutableListOf<Pair<Int, ByteArray>>()
    for (idx in 0 until resourceCount) {
        val rawEntry = entryBytes(idx)
        val rewritten = maybeRewriteObserverEntry(
            entry = rawEntry,
            playerBytes = payloadBytes,
            pairedZstdFallback = isPairedZstdObserver(idx),
        )
        if (rewritten != null) {
            candidates += idx to rewritten
        }
    }
    check(candidates.size == 1) {
        "Expected one supported Brave page script in $BRAVE_RESOURCES_PAK_PATH, found ${candidates.size}"
    }

    val (targetIdx, replacement) = candidates.single()
    val delta = replacement.size - (offsets[targetIdx + 1] - offsets[targetIdx])
    val outBytes = ByteArray(pakBytes.size + delta)
    // Copy header + table
    System.arraycopy(pakBytes, 0, outBytes, 0, dataStart)
    val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
    for (i in (targetIdx + 1)..resourceCount) {
        outBuf.putInt(14 + i * 6, offsets[i] + delta)
    }
    // Copy data before target
    val targetStart = offsets[targetIdx]
    System.arraycopy(pakBytes, dataStart, outBytes, dataStart, targetStart - dataStart)
    // Write rewritten target entry
    System.arraycopy(replacement, 0, outBytes, targetStart, replacement.size)
    // Copy data after target
    val tailStart = offsets[targetIdx + 1]
    System.arraycopy(pakBytes, tailStart, outBytes, targetStart + replacement.size, pakBytes.size - tailStart)
    return outBytes
}

private fun loadVideoPlayerScript(): String {
    val stream = object {}.javaClass.classLoader?.getResourceAsStream(VIDEO_PLAYER_SCRIPT_RESOURCE)
        ?: error("Missing $VIDEO_PLAYER_SCRIPT_RESOURCE in patch bundle")
    return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
}

private val braveQuettaVideoPlayerResourcesPatch: ResourcePatch = resourcePatch(
    name = "Quetta-style video player resources",
    description = "Injects brave/video-player.js into Brave's assets/brave_resources.pak.",
    default = false,
) {
    compatibleWith(*braveCompatibilities(stableExperimental = true).toTypedArray())
    execute {
        val pakFile = get(BRAVE_RESOURCES_PAK_PATH)
        check(pakFile.exists()) { "Missing $BRAVE_RESOURCES_PAK_PATH in target APK" }
        val script = loadVideoPlayerScript()
        val updated = installVideoPlayerIntoPak(pakFile.readBytes(), script)
        pakFile.writeBytes(updated)
        println("[Quetta Video Player] Installed video-player.js into $BRAVE_RESOURCES_PAK_PATH (${updated.size} B)")
    }
}

@Suppress("unused")
val braveQuettaVideoPlayerPatch: BytecodePatch = bytecodePatch(
    name = BRAVE_VIDEO_PLAYER_PATCH_NAME,
    description = "Experimental version-unpinned patch for Brave Stable, Beta, and Nightly " +
        "(APK & APKM): adds the stable floating Player bar and fullscreen controls " +
        "(speed 0.25x-4x + slider, seek, double-tap ±10s, long-press speed, lock, rotate, " +
        "size/fit/crop/stretch, audio mode, PiP, playlist, subtitles, quality, repeat, " +
        "sleep timer, cast, download) with fixed hardware brightness & volume swipe gestures.",
    default = false,
) {
    dependsOn(braveQuettaVideoPlayerResourcesPatch)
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
        ): Pair<ClassDef, String>? {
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
                if (match != null) return cls to match.name
                cursor = cls.superclass
            }
            return null
        }

        // 1. Hook or synthesize ChromeTabbedActivity.dispatchTouchEvent(MotionEvent)Z
        val touchTarget = findInHierarchy(
            CHROME_TABBED_ACTIVITY_CLASS,
            "dispatchTouchEvent",
            listOf(MOTION_EVENT_CLASS),
            "Z",
        )
        if (touchTarget != null) {
            val mutable = mutableClassDefBy(touchTarget.first)
            mutable.methods.first {
                it.name == "dispatchTouchEvent" &&
                    it.parameterTypes.map { p -> p.toString() } == listOf(MOTION_EVENT_CLASS) &&
                    it.returnType == "Z"
            }.addInstructions(
                0,
                "invoke-static/range {p0 .. p1}, $VIDEO_GESTURES_CLASS->onTouch($ACTIVITY_CLASS$MOTION_EVENT_CLASS)V",
            )
        } else {
            val activityClass = classesByType[CHROME_TABBED_ACTIVITY_CLASS]
                ?: error("Missing $CHROME_TABBED_ACTIVITY_CLASS")
            val mutableActivity = mutableClassDefBy(activityClass)
            val superClass = mutableActivity.superclass
                ?: error("$CHROME_TABBED_ACTIVITY_CLASS has no superclass")
            val method = MutableMethod(
                ImmutableMethod(
                    CHROME_TABBED_ACTIVITY_CLASS,
                    "dispatchTouchEvent",
                    listOf(ImmutableMethodParameter(MOTION_EVENT_CLASS, emptySet(), null)),
                    "Z",
                    AccessFlags.PUBLIC.value,
                    emptySet(),
                    emptySet(),
                    ImmutableMethodImplementation(3, emptyList(), emptyList(), emptyList()),
                ),
            )
            method.addInstructions(
                0,
                """
                    invoke-static {p0, p1}, $VIDEO_GESTURES_CLASS->onTouch($ACTIVITY_CLASS$MOTION_EVENT_CLASS)V
                    invoke-super {p0, p1}, $superClass->dispatchTouchEvent($MOTION_EVENT_CLASS)Z
                    move-result v0
                    return v0
                """.trimIndent(),
            )
            mutableActivity.methods.add(method)
        }

        // 2. Hook ChromeTabbedActivity.onResume()V (fail-soft) to install Window.Callback wrapper early
        val resumeTarget = findInHierarchy(CHROME_TABBED_ACTIVITY_CLASS, "onResume", emptyList(), "V")
        val resumeHooked = if (resumeTarget != null) {
            mutableClassDefBy(resumeTarget.first).methods.first {
                it.name == "onResume" && it.parameterTypes.isEmpty() && it.returnType == "V"
            }.addInstructions(
                0,
                "invoke-static/range {p0 .. p0}, $VIDEO_GESTURES_CLASS->resume($ACTIVITY_CLASS)V",
            )
            true
        } else {
            false
        }

        // 3. Hook ChromeTabbedActivity.onPause()V
        val pauseTarget = findInHierarchy(CHROME_TABBED_ACTIVITY_CLASS, "onPause", emptyList(), "V")
            ?: error("Unable to locate onPause()V in $CHROME_TABBED_ACTIVITY_CLASS hierarchy")
        mutableClassDefBy(pauseTarget.first).methods.first {
            it.name == "onPause" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }.addInstructions(
            0,
            "invoke-static/range {p0 .. p0}, $VIDEO_GESTURES_CLASS->pause($ACTIVITY_CLASS)V",
        )

        // 3. Hook WebContentsObserverProxy.didToggleFullscreenModeForTab(ZZ)V & webContentsDestroyed()V
        val observerClass = classesByType[WEB_CONTENTS_OBSERVER_PROXY_CLASS]
            ?: error("Missing $WEB_CONTENTS_OBSERVER_PROXY_CLASS")
        val mutableObserver = mutableClassDefBy(observerClass)
        mutableObserver.methods.firstOrNull {
            it.name == "didToggleFullscreenModeForTab" &&
                it.parameterTypes.map { p -> p.toString() } == listOf("Z", "Z") &&
                it.returnType == "V" &&
                it.implementation != null
        }?.addInstructions(
            0,
            "invoke-static/range {p0 .. p1}, $VIDEO_GESTURES_CLASS->fullscreen(Ljava/lang/Object;Z)V",
        ) ?: error("Missing didToggleFullscreenModeForTab(ZZ)V on $WEB_CONTENTS_OBSERVER_PROXY_CLASS")

        val hasVideoFullscreenHook = mutableObserver.methods.firstOrNull {
            it.name == "hasEffectivelyFullscreenVideoChange" &&
                it.parameterTypes.map { p -> p.toString() } == listOf("Z") &&
                it.returnType == "V" &&
                it.implementation != null
        }?.let { m ->
            m.addInstructions(
                0,
                "invoke-static/range {p0 .. p1}, $VIDEO_GESTURES_CLASS->videoFullscreen(Ljava/lang/Object;Z)V",
            )
            true
        } ?: false

        mutableObserver.methods.firstOrNull {
            it.name == "webContentsDestroyed" &&
                it.parameterTypes.isEmpty() &&
                it.returnType == "V" &&
                it.implementation != null
        }?.addInstructions(
            0,
            "invoke-static/range {p0 .. p0}, $VIDEO_GESTURES_CLASS->destroy(Ljava/lang/Object;)V",
        ) ?: error("Missing webContentsDestroyed()V on $WEB_CONTENTS_OBSERVER_PROXY_CLASS")

        // 4. Optional fail-soft fullscreen backup on TabWebContentsDelegateAndroidImpl
        var delegateHooks = 0
        classesByType[TAB_WEB_CONTENTS_DELEGATE_CLASS]?.let { delegateDef ->
            val mutableDelegate = mutableClassDefBy(delegateDef)
            mutableDelegate.methods.firstOrNull {
                it.name == "enterFullscreenModeForTab" && it.implementation != null
            }?.let { m ->
                m.addInstructions(0, "invoke-static/range {p0 .. p0}, $VIDEO_GESTURES_CLASS->delegateEnterFullscreen(Ljava/lang/Object;)V")
                delegateHooks++
            }
            mutableDelegate.methods.firstOrNull {
                it.name == "exitFullscreenModeForTab" && it.implementation != null
            }?.let { m ->
                m.addInstructions(0, "invoke-static/range {p0 .. p0}, $VIDEO_GESTURES_CLASS->delegateExitFullscreen(Ljava/lang/Object;)V")
                delegateHooks++
            }
        }

        // 5. Optional fail-soft backup touch hook on CompositorViewHolder.dispatchTouchEvent
        val compositorTouchHook = classesByType[COMPOSITOR_VIEW_HOLDER_CLASS]?.let { compositorDef ->
            mutableClassDefBy(compositorDef).methods.firstOrNull {
                it.name == "dispatchTouchEvent" &&
                    it.parameterTypes.map { p -> p.toString() } == listOf(MOTION_EVENT_CLASS) &&
                    it.returnType == "Z" &&
                    it.implementation != null
            }?.let { m ->
                m.addInstructions(
                    0,
                    "invoke-static/range {p0 .. p1}, $VIDEO_GESTURES_CLASS->onViewTouch($VIEW_CLASS$MOTION_EVENT_CLASS)V",
                )
                true
            }
        } ?: false

        println(
            "[Quetta Video Player] Hooked touch=${touchTarget?.first?.type ?: "synthesized"}, " +
                "compositorBackup=$compositorTouchHook, " +
                "resume=${if (resumeHooked) resumeTarget?.first?.type else "skipped"}, " +
                "pause=${pauseTarget.first.type}, observer=$WEB_CONTENTS_OBSERVER_PROXY_CLASS, " +
                "videoFullscreen=$hasVideoFullscreenHook, delegateBackups=$delegateHooks",
        )
    }
}
