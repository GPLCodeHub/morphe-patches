package app.morphe.patches.brave.extensions

import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import org.w3c.dom.Element

private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
private const val APP_NS = "http://schemas.android.com/apk/res-auto"

private fun Element.attrAny(ns: String, prefix: String, localName: String): String {
    return getAttributeNS(ns, localName)
        .ifEmpty { getAttribute("$prefix:$localName") }
        .ifEmpty { getAttribute(localName) }
}

private val injectExtensionButtonResourcePatch = resourcePatch {
    execute {
        val resDir = get("res")
        val rootDir = resDir.parentFile ?: get(".")

        if (!resDir.exists()) {
            throw PatchException("res/ folder nahi mila.")
        }

        val skipPrefixes = setOf(
            "values", "drawable", "mipmap", "raw", "font",
            "anim", "animator", "interpolator", "color", "xml", "menu", "navigation"
        )

        val tabletCandidates = mutableListOf<String>()
        val phoneCandidates = mutableListOf<String>()
        val extHitSnippets = mutableListOf<String>()
        val extRegex = Regex("[A-Za-z0-9_.]*extension[A-Za-z0-9_.]*", RegexOption.IGNORE_CASE)

        resDir.walkTopDown()
            .onEnter { dir ->
                if (dir == resDir) true
                else skipPrefixes.none { p -> dir.name == p || dir.name.startsWith("$p-") }
            }
            .forEach { file ->
                if (!file.isFile || !file.extension.equals("xml", ignoreCase = true)) return@forEach
                if (file.length() !in 1..524_288) return@forEach

                val relPath = file.relativeTo(rootDir).path.replace('\\', '/')
                val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
                if (!text.trimStart().startsWith("<")) return@forEach

                val isTabletLayout = text.contains("ToolbarTablet") || (
                    text.contains("back_button") &&
                        text.contains("forward_button") &&
                        text.contains("refresh_button") &&
                        text.contains("location_bar")
                    )

                if (isTabletLayout) {
                    tabletCandidates.add(relPath)
                }

                if (extHitSnippets.size < 10 && text.contains("extension", ignoreCase = true)) {
                    val tokens = extRegex.findAll(text).map { it.value }.distinct().take(4).joinToString(",")
                    extHitSnippets.add("$relPath[$tokens]")
                }

                val isPhoneLayout = !isTabletLayout &&
                    (text.contains("ToolbarPhone") || text.contains("BraveToolbarLayout")) &&
                    (text.contains("toolbar_buttons") || text.contains("tab_switcher_button") || text.contains("location_bar"))

                if (isPhoneLayout) {
                    phoneCandidates.add(relPath)
                }
            }

        val tabletPaths = tabletCandidates.distinct()
        val phonePaths = phoneCandidates.distinct()

        // public.xml me extension se jude resource names check karo (diagnostic ke liye)
        val publicExtIds = mutableListOf<String>()
        val publicXml = get("res/values/public.xml")
        if (publicXml.exists()) {
            runCatching {
                publicXml.useLines { lines ->
                    lines.filter { it.contains("extension", ignoreCase = true) }
                        .take(15)
                        .forEach { line -> publicExtIds.add(line.trim()) }
                }
            }
        }

        if (tabletPaths.isEmpty() || phonePaths.isEmpty()) {
            throw PatchException(
                "Layout match fail. tabletPaths=$tabletPaths, phonePaths=$phonePaths, " +
                    "extLayouts=$extHitSnippets, publicExt=$publicExtIds"
            )
        }

        // 1. Tablet layout me extension ViewStub / node dhundho
        val stubAttributes = linkedMapOf<String, String>()
        var stubTagName = "ViewStub"
        var matchedTabletPath: String? = null
        val tabletStubsDebug = mutableListOf<String>()
        val tabletAllIdsDebug = mutableListOf<String>()

        for (tabletPath in tabletPaths) {
            document(tabletPath).use { tabletDoc ->
                val allNodes = tabletDoc.getElementsByTagName("*")
                var matchedEl: Element? = null

                for (i in 0 until allNodes.length) {
                    val el = allNodes.item(i) as? Element ?: continue
                    val idAttr = el.attrAny(ANDROID_NS, "android", "id")
                    val inflatedAttr = el.attrAny(ANDROID_NS, "android", "inflatedId")
                    val layoutAttr = el.attrAny(ANDROID_NS, "android", "layout")

                    if (el.tagName.endsWith("ViewStub") || el.tagName == "include") {
                        tabletStubsDebug.add(
                            "$tabletPath:${el.tagName}(id=$idAttr, inflated=$inflatedAttr, layout=$layoutAttr)"
                        )
                    }
                    if (idAttr.isNotEmpty() && tabletAllIdsDebug.size < 30) {
                        tabletAllIdsDebug.add("${el.tagName}:$idAttr")
                    }

                    val matchesExt = idAttr.contains("extension", ignoreCase = true) ||
                        inflatedAttr.contains("extension", ignoreCase = true) ||
                        layoutAttr.contains("extension", ignoreCase = true) ||
                        el.tagName.contains("extension", ignoreCase = true)

                    if (matchesExt) {
                        matchedEl = el
                        if (el.tagName.endsWith("ViewStub") || el.tagName == "include") break
                    }
                }

                if (matchedEl != null) {
                    matchedTabletPath = tabletPath
                    stubTagName = matchedEl.tagName
                    val attrs = matchedEl.attributes
                    for (j in 0 until attrs.length) {
                        val attr = attrs.item(j)
                        stubAttributes[attr.nodeName] = attr.nodeValue
                    }
                }
            }
            if (stubAttributes.isNotEmpty()) break
        }

        if (stubAttributes.isEmpty()) {
            throw PatchException(
                "Tablet layout mila ($tabletPaths) par extension node name-match nahi hua. " +
                    "tabletStubs=$tabletStubsDebug, " +
                    "tabletIds=$tabletAllIdsDebug, " +
                    "extLayouts=$extHitSnippets, " +
                    "publicExt=$publicExtIds"
            )
        }

        val targetId = stubAttributes["android:id"].orEmpty()
        val targetInflatedId = stubAttributes["android:inflatedId"].orEmpty()

        // 2. Phone toolbar layouts me extracted node inject karo
        var injectedCount = 0
        val needsAppNs = stubAttributes.keys.any { it.startsWith("app:") }

        for (phonePath in phonePaths) {
            document(phonePath).use { phoneDoc ->
                val existing = phoneDoc.getElementsByTagName("*")
                for (i in 0 until existing.length) {
                    val el = existing.item(i) as? Element ?: continue
                    val idAttr = el.attrAny(ANDROID_NS, "android", "id")
                    val inflatedAttr = el.attrAny(ANDROID_NS, "android", "inflatedId")
                    if ((targetId.isNotEmpty() && idAttr == targetId) ||
                        (targetInflatedId.isNotEmpty() && inflatedAttr == targetInflatedId)
                    ) {
                        injectedCount++
                        return@use
                    }
                }

                var targetParent: Element? = null
                var insertBeforeNode: Element? = null

                for (i in 0 until existing.length) {
                    val el = existing.item(i) as? Element ?: continue
                    val idAttr = el.attrAny(ANDROID_NS, "android", "id")

                    if (idAttr.endsWith("toolbar_buttons")) {
                        targetParent = el
                        break
                    }
                    if (idAttr.endsWith("tab_switcher_button") && insertBeforeNode == null) {
                        insertBeforeNode = el
                    }
                }

                val parent = targetParent ?: insertBeforeNode?.parentNode as? Element ?: return@use

                if (needsAppNs && !phoneDoc.documentElement.hasAttribute("xmlns:app")) {
                    phoneDoc.documentElement.setAttribute("xmlns:app", APP_NS)
                }

                val newStub = phoneDoc.createElement(stubTagName)
                for ((name, value) in stubAttributes) {
                    newStub.setAttribute(name, value)
                }

                newStub.setAttribute("android:layout_width", "wrap_content")
                newStub.setAttribute("android:layout_height", "match_parent")
                newStub.setAttribute("android:layout_gravity", "center_vertical")

                if (targetParent != null && targetParent.firstChild != null) {
                    targetParent.insertBefore(newStub, targetParent.firstChild)
                } else if (insertBeforeNode != null) {
                    parent.insertBefore(newStub, insertBeforeNode)
                } else {
                    parent.appendChild(newStub)
                }

                injectedCount++
            }
        }

        if (injectedCount == 0) {
            throw PatchException(
                "Source=$matchedTabletPath se node mila ($targetId), par phone layouts $phonePaths me inject nahi ho paya."
            )
        }
    }
}

@Suppress("unused")
val enablePhoneExtensionButtonPatch = bytecodePatch(
    name = "Show extension button on phone toolbar",
    description = "Injects extension toolbar container into phone toolbar layout without switching Brave to tablet layout.",
) {
    compatibleWith("com.brave.browser")
    compatibleWith("com.brave.browser_beta")
    compatibleWith("com.brave.browser_nightly")

    dependsOn(injectExtensionButtonResourcePatch)

    execute {
        val match = runCatching { ExtensionToolbarInitFingerprint.matchOrNull() }.getOrNull()
            ?: runCatching { ExtensionToolbarStubInitFingerprint.matchOrNull() }.getOrNull()
            ?: return@execute

        val method = match.method
        val resLoadIndex = match.instructionMatches.first().index

        val scanStart = maxOf(0, resLoadIndex - 6)
        for (idx in (resLoadIndex - 1) downTo scanStart) {
            val insn = method.getInstruction(idx)
            if (insn.opcode == Opcode.IF_EQZ && insn is OffsetInstruction) {
                if (insn.codeOffset > 0) {
                    method.replaceInstruction(idx, "nop")
                    break
                }
            }
        }
    }
}
