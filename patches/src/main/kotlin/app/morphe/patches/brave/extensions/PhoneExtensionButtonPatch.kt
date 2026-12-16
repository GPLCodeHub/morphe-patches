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

private val injectExtensionButtonResourcePatch = resourcePatch {
    execute {
        val resDir = get("res")
        val rootDir = resDir.parentFile ?: get(".")

        if (!resDir.exists()) {
            val rootItems = rootDir.listFiles()?.map { it.name }?.take(15)?.joinToString(", ") ?: "none"
            throw PatchException("res/ folder nahi mila. Root contents: [$rootItems]")
        }

        val skipPrefixes = setOf(
            "values", "drawable", "mipmap", "raw", "font",
            "anim", "animator", "interpolator", "color", "xml", "menu", "navigation"
        )

        val tabletCandidates = mutableListOf<String>()
        val tabletNameFallbacks = mutableListOf<String>()
        val phoneCandidates = mutableListOf<String>()
        val phoneNameFallbacks = mutableListOf<String>()

        // Diagnostics (agar match fail ho to exact APK structure dikhane ke liye)
        val extContainerFiles = mutableListOf<String>()
        val toolbarNamedFiles = mutableListOf<String>()
        val toolbarButtonsFiles = mutableListOf<String>()
        var textXmlCount = 0
        var binaryXmlCount = 0

        resDir.walkTopDown()
            .onEnter { dir ->
                if (dir == resDir) true
                else skipPrefixes.none { p -> dir.name == p || dir.name.startsWith("$p-") }
            }
            .forEach { file ->
                if (!file.isFile || !file.extension.equals("xml", ignoreCase = true)) return@forEach
                if (file.length() !in 1..524_288) return@forEach

                val relPath = file.relativeTo(rootDir).path.replace('\\', '/')
                val name = file.name

                if (name.contains("toolbar", ignoreCase = true) || name.contains("extension", ignoreCase = true)) {
                    if (toolbarNamedFiles.size < 15) toolbarNamedFiles.add(relPath)
                }
                if (name == "toolbar_tablet.xml") {
                    tabletNameFallbacks.add(relPath)
                }
                if (name == "toolbar_phone.xml" || name == "brave_toolbar.xml") {
                    phoneNameFallbacks.add(relPath)
                }

                val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
                if (!text.trimStart().startsWith("<")) {
                    binaryXmlCount++
                    return@forEach
                }
                textXmlCount++

                val isTabletLayout = name.contains("tablet", ignoreCase = true) || text.contains("ToolbarTablet")

                if (text.contains("extension_toolbar_container")) {
                    if (extContainerFiles.size < 10) extContainerFiles.add(relPath)
                    val isHostLayout = text.contains("ViewStub") ||
                        text.contains("ToolbarTablet") ||
                        text.contains("location_bar") ||
                        text.contains("toolbar_buttons") ||
                        text.contains("extension_toolbar_container_stub")
                    if (isHostLayout) {
                        tabletCandidates.add(relPath)
                    }
                }

                if (text.contains("toolbar_buttons") && !isTabletLayout) {
                    if (toolbarButtonsFiles.size < 10) toolbarButtonsFiles.add(relPath)
                }

                val isPhoneByName = name == "toolbar_phone.xml" || name == "brave_toolbar.xml"
                val isPhoneByContent = !isTabletLayout &&
                    (text.contains("ToolbarPhone") || text.contains("BraveToolbarLayout")) &&
                    (text.contains("toolbar_buttons") || text.contains("tab_switcher_button") || text.contains("location_bar"))

                if (isPhoneByName || isPhoneByContent) {
                    phoneCandidates.add(relPath)
                }
            }

        val tabletPath = tabletCandidates.firstOrNull() ?: tabletNameFallbacks.firstOrNull()
        val phonePaths = (phoneCandidates + phoneNameFallbacks).distinct()

        if (tabletPath == null || phonePaths.isEmpty()) {
            val resDirs = resDir.listFiles()
                ?.filter { it.isDirectory }
                ?.map { it.name }
                ?.sorted()
                ?.take(15)
                ?.joinToString(", ") ?: "none"

            throw PatchException(
                "Toolbar layout match nahi mila. " +
                    "tablet=$tabletPath, phones=$phonePaths, " +
                    "textXml=$textXmlCount, binaryXml=$binaryXmlCount, " +
                    "extFiles=$extContainerFiles, " +
                    "toolbarButtons=$toolbarButtonsFiles, " +
                    "toolbarNamed=$toolbarNamedFiles, " +
                    "resDirs=[$resDirs]"
            )
        }

        // 1. Tablet layout se exact extension ViewStub / include extract karo
        val stubAttributes = linkedMapOf<String, String>()
        var stubTagName = "ViewStub"

        document(tabletPath).use { tabletDoc ->
            val allNodes = tabletDoc.getElementsByTagName("*")
            var matchedEl: Element? = null

            for (i in 0 until allNodes.length) {
                val el = allNodes.item(i) as? Element ?: continue
                val idAttr = el.getAttributeNS(ANDROID_NS, "id")
                    .ifEmpty { el.getAttribute("android:id") }
                val layoutAttr = el.getAttribute("layout")
                    .ifEmpty { el.getAttributeNS(ANDROID_NS, "layout") }
                    .ifEmpty { el.getAttribute("android:layout") }

                if (idAttr.contains("extension_toolbar_container") ||
                    layoutAttr.contains("extension_toolbar_container")
                ) {
                    matchedEl = el
                    if (el.tagName == "ViewStub") break
                }
            }

            if (matchedEl != null) {
                stubTagName = matchedEl.tagName
                val attrs = matchedEl.attributes
                for (j in 0 until attrs.length) {
                    val attr = attrs.item(j)
                    stubAttributes[attr.nodeName] = attr.nodeValue
                }
            }
        }

        if (stubAttributes.isEmpty()) {
            throw PatchException(
                "Tablet layout ($tabletPath) me extension_toolbar_container node nahi mila."
            )
        }

        // 2. Sabhi matched phone toolbar layouts me ViewStub inject karo
        var injectedCount = 0
        val needsAppNs = stubAttributes.keys.any { it.startsWith("app:") }

        for (phonePath in phonePaths) {
            document(phonePath).use { phoneDoc ->
                val existing = phoneDoc.getElementsByTagName("*")
                for (i in 0 until existing.length) {
                    val el = existing.item(i) as? Element ?: continue
                    val idAttr = el.getAttributeNS(ANDROID_NS, "id")
                        .ifEmpty { el.getAttribute("android:id") }
                    val layoutAttr = el.getAttribute("layout")
                        .ifEmpty { el.getAttribute("android:layout") }
                    if (idAttr.contains("extension_toolbar_container") ||
                        layoutAttr.contains("extension_toolbar_container")
                    ) {
                        injectedCount++
                        return@use
                    }
                }

                var targetParent: Element? = null
                var insertBeforeNode: Element? = null

                for (i in 0 until existing.length) {
                    val el = existing.item(i) as? Element ?: continue
                    val idAttr = el.getAttributeNS(ANDROID_NS, "id")
                        .ifEmpty { el.getAttribute("android:id") }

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
                "Phone layouts $phonePaths me toolbar_buttons/tab_switcher_button container nahi mila."
            )
        }
    }
}

@Suppress("unused")
val enablePhoneExtensionButtonPatch = bytecodePatch(
    name = "Show extension button on phone toolbar",
    description = "Injects extension_toolbar_container into phone toolbar layout without switching Brave to tablet layout.",
) {
    compatibleWith("com.brave.browser")
    compatibleWith("com.brave.browser_beta")
    compatibleWith("com.brave.browser_nightly")

    dependsOn(injectExtensionButtonResourcePatch)

    execute {
        val match = ExtensionToolbarInitFingerprint.matchOrNull()
            ?: ExtensionToolbarStubInitFingerprint.matchOrNull()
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
