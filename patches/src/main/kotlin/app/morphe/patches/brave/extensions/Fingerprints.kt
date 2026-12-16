package app.morphe.patches.brave.extensions

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.resourceLiteral
import app.morphe.patcher.resource.ResourceType

internal object ExtensionToolbarInitFingerprint : Fingerprint(
    filters = listOf(
        resourceLiteral(ResourceType.ID, "extension_toolbar_container"),
    ),
)

internal object ExtensionToolbarStubInitFingerprint : Fingerprint(
    filters = listOf(
        resourceLiteral(ResourceType.ID, "extension_toolbar_container_stub"),
    ),
)
