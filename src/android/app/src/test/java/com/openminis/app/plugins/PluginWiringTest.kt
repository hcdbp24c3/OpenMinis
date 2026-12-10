package com.openminis.app.plugins

import com.openminis.app.ProductionSources
import com.openminis.app.agent.CustomCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-coding-m14-plugins] How plugins meet the rest of the app: command
 * precedence, and source guards on the few lines other files carry.
 */
class PluginWiringTest {

    private fun command(name: String, source: CustomCommands.Source, origin: String = ""): CustomCommands.Command {
        val parsed = CustomCommands.parse("$name.md", "Do $name for \$ARGUMENTS.", source)!!
        return if (origin.isEmpty()) parsed else parsed.copy(origin = origin)
    }

    @Test
    fun theUsersOwnCommandsWinOverAPlugins() {
        val project = listOf(command("deploy", CustomCommands.Source.PROJECT))
        val shared = listOf(command("notes", CustomCommands.Source.SHARED))
        val plugin = listOf(
            command("deploy", CustomCommands.Source.PLUGIN, "Release Tools"),
            command("notes", CustomCommands.Source.PLUGIN, "Release Tools"),
            command("changelog", CustomCommands.Source.PLUGIN, "Release Tools"),
            command("plan", CustomCommands.Source.PLUGIN, "Release Tools"),
        )
        val merged = CustomCommands.merge(project, shared, setOf("plan"), plugin)
        assertEquals(listOf("deploy", "notes", "changelog"), merged.map { it.name })
        assertEquals(CustomCommands.Source.PROJECT, merged[0].source)
        assertEquals(CustomCommands.Source.SHARED, merged[1].source)
        assertEquals(CustomCommands.Source.PLUGIN, merged[2].source)
        // The old three-argument call still means "no plugin commands".
        assertEquals(listOf("deploy", "notes"), CustomCommands.merge(project, shared, setOf("plan")).map { it.name })
    }

    @Test
    fun aPluginCommandSaysWhereItCameFrom() {
        val c = command("changelog", CustomCommands.Source.PLUGIN, "Release Tools")
        assertTrue(CustomCommands.subtitle(c).contains("plugin: Release Tools"))
        assertFalse(CustomCommands.subtitle(command("x", CustomCommands.Source.SHARED)).contains("plugin"))
    }

    @Test
    fun pluginCodeHasNoNetworkClientOfItsOwnAndRunsNothing() {
        val files = ProductionSources.allKotlinFiles().filter { it.parentFile?.name == "plugins" }
        assertTrue(files.size >= 8)
        for (f in files) {
            val text = f.readText()
            for (banned in listOf("OkHttpClient", ".openConnection(", ".openStream()", "ProcessBuilder", "Runtime.getRuntime", "TerminalSession", "executeCommand")) {
                assertFalse("${f.name} must not use $banned", text.contains(banned))
            }
        }
        val plugins = ProductionSources.read("plugins/Plugins.kt")
        assertTrue(plugins.contains("NetworkUrlRequest.open("))
    }

    @Test
    fun theOtherFilesStillCarryTheirPluginLines() {
        val skills = ProductionSources.read("data/repository/SkillRepository.kt")
        assertTrue(skills.contains("com.openminis.app.plugins.Plugins.skillOriginLabel(context, skill.id)"))
        assertTrue(skills.contains("append(\"    <origin>\")"))
        val commands = ProductionSources.read("agent/CustomCommands.kt")
        assertTrue(commands.contains("com.openminis.app.plugins.Plugins.commands(context)"))
        val nav = ProductionSources.read("ui/navigation/AppNavigation.kt")
        assertTrue(nav.contains("composable(Routes.PLUGINS)"))
        assertTrue(nav.contains("onPluginsClick = { navController.safeNavigate(Routes.PLUGINS) }"))
        val settings = ProductionSources.read("ui/settings/SettingsScreen.kt")
        assertTrue(settings.contains("onClick = onPluginsClick"))
    }

    @Test
    fun executablePartsAreOnlyAddedThroughTheFingerprintGate() {
        val activator = ProductionSources.read("plugins/PluginActivator.kt")
        assertTrue(activator.contains("record.mcpAllowed == contents.mcpFingerprint()"))
        assertTrue(activator.contains("record.hooksAllowed == contents.hooksFingerprint()"))
        assertTrue(activator.contains("record.agentsAllowed == contents.agentsFingerprint()"))
        // Only the activator writes a hooks file or adds servers and sub-agents.
        val plugins = ProductionSources.read("plugins/Plugins.kt")
        assertFalse(plugins.contains("hooksFileJson("))
        val screen = ProductionSources.read("ui/settings/PluginsScreen.kt")
        for (banned in listOf("mcpRepository", "providerRepository", "hooksFileJson(", "hooks.d")) {
            assertFalse("the screen must go through Plugins: $banned", screen.contains(banned))
        }
    }
}
