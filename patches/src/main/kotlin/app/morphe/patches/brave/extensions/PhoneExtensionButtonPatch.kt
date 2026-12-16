package app.morphe.patches.brave.extensions

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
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
        if (!resDir.exists()) throw PatchException("res/ folder nahi mila.")

        val skipPrefixes = setOf(
            "values", "drawable", "mipmap", "raw", "font",
            "anim", "animator", "interpolator", "color", "xml", "menu", "navigation"
        )

        val tabletCandidates = mutableListOf<String>()
        val phoneCandidates = mutableListOf<String>()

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

                if (isTabletLayout) tabletCandidates.add(relPath)

                val isPhoneLayout = !isTabletLayout &&
                    (text.contains("ToolbarPhone") || text.contains("BraveToolbarLayout")) &&
                    (text.contains("toolbar_buttons") || text.contains("tab_switcher_button") || text.contains("location_bar"))

                if (isPhoneLayout) phoneCandidates.add(relPath)
            }

        val tabletPaths = tabletCandidates.distinct()
        val phonePaths = phoneCandidates.distinct()
        if (tabletPaths.isEmpty() || phonePaths.isEmpty()) {
            throw PatchException("Layout match fail. tablet=$tabletPaths, phone=$phonePaths")
        }

        // 1. Tablet layout se extension ViewStub/include extract karo (sirf safe attributes)
        val safeAttributes = linkedMapOf<String, String>()
        var stubTagName = "ViewStub"

        for (tabletPath in tabletPaths) {
            document(tabletPath).use { tabletDoc ->
                val allNodes = tabletDoc.getElementsByTagName("*")
                var matchedEl: Element? = null

                for (i in 0 until allNodes.length) {
                    val el = allNodes.item(i) as? Element ?: continue
                    val idAttr = el.attrAny(ANDROID_NS, "android", "id")
                    val inflatedAttr = el.attrAny(ANDROID_NS, "android", "inflatedId")
                    val layoutAttr = el.attrAny(ANDROID_NS, "android", "layout")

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
                    stubTagName = matchedEl.tagName
                    val attrs = matchedEl.attributes
                    for (j in 0 until attrs.length) {
                        val attr = attrs.item(j)
                        val name = attr.nodeName
                        val isUnsafeParentParam = name.contains("layout_to") ||
                            name.contains("layout_align") ||
                            name.contains("layout_above") ||
                            name.contains("layout_below") ||
                            name.contains("layout_center") ||
                            name.contains("layout_constraint") ||
                            name.contains("layout_weight") ||
                            name == "style"

                        if (!isUnsafeParentParam) {
                            safeAttributes[name] = attr.nodeValue
                        }
                    }
                }
            }
            if (safeAttributes.isNotEmpty()) break
        }

        if (safeAttributes.isEmpty()) {
            throw PatchException("Tablet layout ($tabletPaths) me extension node nahi mila.")
        }

        val targetId = safeAttributes["android:id"].orEmpty()
        val targetInflatedId = safeAttributes["android:inflatedId"].orEmpty()
        val needsAppNs = safeAttributes.keys.any { it.startsWith("app:") }

        // 2. Phone toolbar me END me append karo taaki existing child indices (getChildAt) shift na hon
        var injectedCount = 0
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
                var fallbackParent: Element? = null

                for (i in 0 until existing.length) {
                    val el = existing.item(i) as? Element ?: continue
                    val idAttr = el.attrAny(ANDROID_NS, "android", "id")
                    if (idAttr.endsWith("toolbar_buttons")) {
                        targetParent = el
                        break
                    }
                    if (idAttr.endsWith("tab_switcher_button") && fallbackParent == null) {
                        fallbackParent = el.parentNode as? Element
                    }
                }

                val parent = targetParent ?: fallbackParent ?: return@use
                if (needsAppNs && !phoneDoc.documentElement.hasAttribute("xmlns:app")) {
                    phoneDoc.documentElement.setAttribute("xmlns:app", APP_NS)
                }

                val newStub = phoneDoc.createElement(stubTagName)
                for ((name, value) in safeAttributes) {
                    newStub.setAttribute(name, value)
                }

                newStub.setAttribute("android:layout_width", "wrap_content")
                newStub.setAttribute("android:layout_height", "match_parent")
                newStub.setAttribute("android:layout_gravity", "center_vertical")

                parent.appendChild(newStub)
                injectedCount++
            }
        }

        if (injectedCount == 0) {
            throw PatchException("Phone layouts $phonePaths me target container nahi mila.")
        }
    }
}

@Suppress("unused")
val enablePhoneExtensionButtonPatch = bytecodePatch(
    name = "Show extension button on phone toolbar",
    description = "Safely injects extension toolbar stub into phone toolbar without switching Brave to tablet layout.",
) {
    compatibleWith("com.brave.browser")
    compatibleWith("com.brave.browser_beta")
    compatibleWith("com.brave.browser_nightly")

    dependsOn(injectExtensionButtonResourcePatch)

    execute {
        // Blind if-eqz nop hataya gaya hai taaki launch par NPE/flag-guard crash na aaye.
    }
}
