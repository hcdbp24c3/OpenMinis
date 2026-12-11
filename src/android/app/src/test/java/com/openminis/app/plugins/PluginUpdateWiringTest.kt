package com.openminis.app.plugins

import com.openminis.app.ProductionSources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-coding-m15-plugins] Source guards on the promises npm, marketplaces
 * and updates make: a package is checked before it is unpacked, checking
 * never installs, and nothing new reaches the network on its own.
 */
class PluginUpdateWiringTest {

    private val plugins = ProductionSources.read("plugins/Plugins.kt")

    /** The text of `fun <name>(` up to the next function at the same depth. */
    private fun body(name: String): String {
        val start = plugins.indexOf("    fun $name(").takeIf { it >= 0 } ?: plugins.indexOf("    private fun $name(")
        assertTrue("Plugins.$name exists", start >= 0)
        val next = Regex("\n    (private |internal )?fun ").find(plugins, start + 10)
        return plugins.substring(start, next?.range?.first ?: plugins.length)
    }

    @Test
    fun anNpmPackageIsVerifiedBeforeItIsUnpacked() {
        val npm = body("prepareFromNpm")
        val verify = npm.indexOf("PluginNpm.verify(archive, resolved.integrity, resolved.shasum)")
        val unpack = npm.indexOf("PluginTar.extractTarGz(")
        assertTrue(verify >= 0)
        assertTrue(unpack >= 0)
        assertTrue("the checksum comes first", verify < unpack)
        // The registry's download link is held to the same rule as every other link.
        assertTrue(ProductionSources.read("plugins/PluginNpm.kt").contains("PluginSources.httpsUrlError(tarball)"))
    }

    @Test
    fun aPinnedArchiveIsVerifiedBeforeItIsUnpacked() {
        val archive = body("prepareFromArchive")
        val verify = archive.indexOf("PluginArchive.sha256File(archive)")
        val unpack = archive.indexOf("unzip(staging, archive)")
        assertTrue(verify >= 0)
        assertTrue(unpack >= 0)
        assertTrue(verify < unpack)
        assertTrue(archive.contains("PluginSources.httpsUrlError(url)"))
    }

    @Test
    fun checkingNeverInstalls() {
        for (name in listOf("checkOne", "checkUpdate", "checkAll", "autoCheckIfDue", "prepareUpdate", "prepareUpdateAll", "provenCurrent", "updateTarget")) {
            val text = body(name)
            assertFalse("$name must not install", text.contains("install("))
            assertFalse("$name must not switch anything", text.contains("PluginActivator"))
            assertFalse("$name must not allow anything", text.contains("allow("))
        }
        // What a check fetched to compare is thrown away.
        assertTrue(body("checkOne").contains("discard(prepared)"))
        // The check on opening the screen is gated by the setting and the daily limit.
        assertTrue(body("autoCheckIfDue").contains("if (!PluginPrefs.autoCheckDue(settings, now)) return null"))
        assertTrue(ProductionSources.read("plugins/PluginUpdates.kt").contains("val autoCheck: Boolean = false"))
    }

    @Test
    fun theOnlyWayToInstallIsTheConfirmedDialog() {
        val screen = ProductionSources.read("ui/settings/PluginsScreen.kt")
        // Two places: the single confirmation dialog and the "Update all" confirmation.
        assertTrue(screen.split("Plugins.install(appContext,").size - 1 == 2)
        assertTrue(screen.contains("shown.surface"))
        assertTrue(screen.contains("p.surface"))
        assertTrue(screen.contains("Plugins.autoCheckIfDue(appContext)"))
        assertTrue(screen.contains("PluginUpdates.NO_SOURCE_TEXT"))
        // The installer is told what the update does to the gated parts.
        assertTrue(plugins.contains("PluginUpdates.surfaceChanges("))
    }

    @Test
    fun thereIsNoBuiltInMarketplaceAndNoNewWayOut() {
        val files = ProductionSources.allKotlinFiles().filter { it.parentFile?.name == "plugins" }
        assertTrue(files.size >= 12)
        // Every request of the plugin code is one of the two helpers in Plugins.kt.
        for (f in files) {
            val count = f.readText().split("NetworkUrlRequest.open(").size - 1
            assertTrue("${f.name} opens no connection of its own", if (f.name == "Plugins.kt") count == 2 else count == 0)
        }
        // A marketplace entry that wants a command run is refused, never run.
        val market = ProductionSources.read("plugins/PluginMarketplace.kt")
        assertTrue(market.contains("\"command\" -> return Resolution("))
        // No marketplace is shipped: the stored list starts empty and only addMarket fills it.
        assertTrue(plugins.split("markets.put(").size - 1 + plugins.split("marketStore(context).put(").size - 1 >= 1)
        for (f in files) {
            assertFalse("${f.name} ships no marketplace of its own", Regex("DEFAULT_MARKET|FEATURED|BUILT_IN_MARKET").containsMatchIn(f.readText()))
        }
    }
}
