package dev.coughlin.deathban.util

import io.mockk.mockk
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdateCheckerTest {
    private val checker = UpdateChecker(mockk<Plugin>(relaxed = true), 1) { _, _ -> }
    private val isNewerMethod =
        UpdateChecker::class.java
            .getDeclaredMethod("isNewerVersion", String::class.java, String::class.java)
            .apply { isAccessible = true }

    private fun isNewer(
        latest: String,
        current: String,
    ): Boolean = isNewerMethod.invoke(checker, latest, current) as Boolean

    @Test
    fun `final release is newer than prerelease of same core version`() {
        assertTrue(isNewer("2.1.0", "2.1.0-alpha.6"))
        assertTrue(isNewer("2.1.0", "2.1.0-beta.1"))
        assertTrue(isNewer("2.1.0", "2.1.0-rc.1"))
        assertFalse(isNewer("2.1.0-alpha.1", "2.1.0"))
        assertFalse(isNewer("2.1.0-beta.1", "2.1.0"))
    }

    @Test
    fun `prerelease identifiers follow semver precedence`() {
        assertTrue(isNewer("2.1.0-beta.1", "2.1.0-alpha.6"))
        assertTrue(isNewer("2.1.0-alpha.10", "2.1.0-alpha.2"))
        assertTrue(isNewer("2.1.0-alpha.1", "2.1.0-alpha"))
        assertTrue(isNewer("2.1.0-alpha", "2.1.0-1"))
        assertFalse(isNewer("2.1.0-alpha.6", "2.1.0-alpha.6"))
        assertFalse(isNewer("2.1.0-alpha.2", "2.1.0-alpha.10"))
    }

    @Test
    fun `build metadata is ignored and core versions compare numerically`() {
        assertFalse(isNewer("2.1.0+build.2", "2.1.0"))
        assertFalse(isNewer("2.1.0+build.2", "2.1.0+build.1"))
        assertTrue(isNewer("2.10.0", "2.2.9"))
        assertTrue(isNewer("2.1.1", "2.1"))
        assertFalse(isNewer("2.1.0", "2.1"))
    }

    @Test
    fun `malformed versions never report an update`() {
        assertFalse(isNewer("<!DOCTYPE html>", "2.1.0"))
        assertFalse(isNewer("2.1.0-", "2.1.0-alpha.1"))
        assertFalse(isNewer("2.1.0-alpha.", "2.1.0-alpha"))
        assertFalse(isNewer("2.1.1-alpha.", "2.1.0"))
        assertFalse(isNewer("", "2.1.0"))
    }
}
