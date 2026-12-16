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

private val injectExtensionButtonResourcePatch = resourcePatch {
    execute {
        val tabletLayoutPath = "res/layout/toolbar_tablet.xml"
        val phoneLayoutPath = "res/layout/toolbar_phone.xml"

        if (!get(tabletLayoutPath).exists() || !get(phoneLayoutPath).exists()) {
            throw PatchException(
                "toolbar_tablet.xml ya toolbar_phone.xml APK resources me nahi mila."
            )
        }

        val stubAttributes = linkedMapOf<String, String>()
        var stubTagName = "ViewStub"

        document(tabletLayoutPath).use { tabletDoc ->
            val allNodes = tabletDoc.getElementsByTagName("*")
            for (i in 0 until allNodes.length) {
                val el = allNodes.item(i) as? Element ?: continue
                val idAttr = el.getAttributeNS(ANDROID_NS, "id")
                    .ifEmpty { el.getAttribute("android:id") }

                if (idAttr.contains("extension_toolbar_container")) {
                    stubTagName = el.tagName
                    val attrs = el.attributes
                    for (j in 0 until attrs.length) {
                        val attr = attrs.item(j)
                        stubAttributes[attr.nodeName] = attr.nodeValue
                    }
                    break
                }
            }
        }

        if (stubAttributes.isEmpty()) {
            throw PatchException(
                "toolbar_tablet.xml me extension_toolbar_container nahi mila."
            )
        }

        var injected = false
        document(phoneLayoutPath).use { phoneDoc ->
            val existing = phoneDoc.getElementsByTagName("*")
            for (i in 0 until existing.length) {
                val el = existing.item(i) as? Element ?: continue
                val idAttr = el.getAttributeNS(ANDROID_NS, "id")
                    .ifEmpty { el.getAttribute("android:id") }
                if (idAttr.contains("extension_toolbar_container")) {
                    injected = true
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

            val parent = targetParent ?: insertBeforeNode?.parentNode as? Element
                ?: throw PatchException(
                    "toolbar_phone.xml me toolbar_buttons ya tab_switcher_button container nahi mila."
                )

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

            injected = true
        }

        if (!injected) {
            throw PatchException("toolbar_phone.xml me ViewStub inject nahi ho paya.")
        }
    }
}

@Suppress("unused")
val enablePhoneExtensionButtonPatch = bytecodePatch(
    name = "Show extension button on phone toolbar",
    description = "Injects extension_toolbar_container into toolbar_phone.xml without switching Brave to tablet layout.",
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
