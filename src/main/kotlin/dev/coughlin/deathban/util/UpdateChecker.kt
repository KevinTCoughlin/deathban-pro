package dev.coughlin.deathban.util

import org.bukkit.plugin.IllegalPluginAccessException
import org.bukkit.plugin.Plugin
import java.net.URI

class UpdateChecker(
    private val plugin: Plugin,
    private val resourceId: Int,
    private val onUpdateFound: (currentVersion: String, latestVersion: String) -> Unit,
) {
    fun checkForUpdates() {
        plugin.server.scheduler.runTaskAsynchronously(
            plugin,
            Runnable {
                try {
                    val latestVersion = fetchLatestVersion()
                    val currentVersion = plugin.pluginMeta.version.removeSuffix("-SNAPSHOT")

                    if (isNewerVersion(latestVersion, currentVersion)) {
                        if (!plugin.isEnabled) return@Runnable
                        try {
                            plugin.server.scheduler.runTask(
                                plugin,
                                Runnable {
                                    onUpdateFound(currentVersion, latestVersion)
                                },
                            )
                        } catch (e: IllegalPluginAccessException) {
                            plugin.logger.fine("Skipping update notification after disable: ${e.message}")
                        }
                    } else {
                        plugin.logger.info("Running latest version ($currentVersion)")
                    }
                } catch (e: Exception) {
                    plugin.logger.warning("Failed to check for updates: ${e.message}")
                }
            },
        )
    }

    private fun fetchLatestVersion(): String {
        val url = URI("https://api.spigotmc.org/legacy/update.php?resource=$resourceId").toURL()
        return url
            .openConnection()
            .apply {
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", "DeathBanPro/${plugin.pluginMeta.version}")
            }.getInputStream()
            .bufferedReader()
            .use { it.readText().trim() }
    }

    private fun isNewerVersion(
        latest: String,
        current: String,
    ): Boolean {
        val latestVersion = parseVersion(latest) ?: return false
        val currentVersion = parseVersion(current) ?: return false
        return compareVersions(latestVersion, currentVersion) > 0
    }

    private data class ParsedVersion(
        val core: List<Int>,
        val prerelease: List<String>,
    )

    private fun parseVersion(raw: String): ParsedVersion? {
        val withoutBuild = raw.trim().substringBefore('+')
        if (withoutBuild.isEmpty()) return null
        val coreText = withoutBuild.substringBefore('-')
        val hasPre = '-' in withoutBuild
        val core =
            coreText.split('.').map { part ->
                part.toIntOrNull()?.takeIf { it >= 0 } ?: return null
            }
        val prerelease =
            if (!hasPre) {
                emptyList()
            } else {
                val ids = withoutBuild.substringAfter('-').split('.')
                if (ids.any { it.isEmpty() }) return null
                ids
            }
        return ParsedVersion(core, prerelease)
    }

    private fun compareVersions(
        left: ParsedVersion,
        right: ParsedVersion,
    ): Int {
        for (i in 0 until maxOf(left.core.size, right.core.size)) {
            val l = left.core.getOrElse(i) { 0 }
            val r = right.core.getOrElse(i) { 0 }
            if (l != r) return l.compareTo(r)
        }
        val leftPre = left.prerelease
        val rightPre = right.prerelease
        if (leftPre.isEmpty() && rightPre.isEmpty()) return 0
        if (leftPre.isEmpty()) return 1
        if (rightPre.isEmpty()) return -1
        for (i in 0 until minOf(leftPre.size, rightPre.size)) {
            val cmp = compareIdentifier(leftPre[i], rightPre[i])
            if (cmp != 0) return cmp
        }
        return leftPre.size.compareTo(rightPre.size)
    }

    private fun compareIdentifier(
        left: String,
        right: String,
    ): Int {
        val leftNumeric = left.all { it in '0'..'9' }
        val rightNumeric = right.all { it in '0'..'9' }
        return when {
            leftNumeric && rightNumeric -> compareNumericStrings(left, right)
            leftNumeric -> -1
            rightNumeric -> 1
            else -> left.compareTo(right)
        }
    }

    private fun compareNumericStrings(
        left: String,
        right: String,
    ): Int {
        val l = left.trimStart('0').ifEmpty { "0" }
        val r = right.trimStart('0').ifEmpty { "0" }
        return if (l.length != r.length) l.length.compareTo(r.length) else l.compareTo(r)
    }
}
