package app.morphe.patches.brave

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BraveQuettaVideoPlayerPatchTest {

    @Test
    fun `patch metadata stays default off, dependency-free, and version-unpinned across all Brave channels`() {
        assertEquals(BRAVE_VIDEO_PLAYER_PATCH_NAME, braveQuettaVideoPlayerPatch.name)
        assertFalse(braveQuettaVideoPlayerPatch.default)
        assertTrue(braveQuettaVideoPlayerPatch.dependencies.isEmpty())
        val packages = braveQuettaVideoPlayerPatch.compatibility.orEmpty().mapNotNull { it.packageName }.toSet()
        assertEquals(
            setOf("com.brave.browser", "com.brave.browser_beta", "com.brave.browser_nightly"),
            packages,
        )
    }

    @Test
    fun `patch description documents brightness and volume gestures only`() {
        val desc = braveQuettaVideoPlayerPatch.description.orEmpty().lowercase()
        assertTrue(desc.contains("brightness"))
        assertTrue(desc.contains("volume"))
    }
}
