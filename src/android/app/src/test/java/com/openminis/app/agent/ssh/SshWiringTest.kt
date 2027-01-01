package com.openminis.app.agent.ssh

import com.openminis.app.ProductionSources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m15-ssh] The few places the SSH environment is hooked into shared files. */
class SshWiringTest {

    @Test
    fun `shell_execute asks the ssh layer before the local project and approval`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val body = vm.substringAfter("private suspend fun executeShellCommand(")
        val prepare = body.indexOf("com.openminis.app.agent.ssh.SshShell.prepare(")
        val resolve = body.indexOf("SessionProject.resolveForShell(")
        val launcher = body.indexOf("m15Ssh?.let { command = it.localCommand }")
        val detect = body.indexOf("BashismDetector.detect(command)")
        val finish = body.indexOf("com.openminis.app.agent.ssh.SshShell.finish(")
        assertTrue(prepare >= 0)
        assertTrue(prepare < resolve)
        assertTrue(body.indexOf("m15Ssh?.refusal?.let { return") in prepare until resolve)
        assertTrue(launcher in resolve until detect)
        assertTrue(finish > detect)
        // Audit 49182 TB-1: every exit after prepare purges the run
        // directory - the finally abandons what finish did not.
        assertTrue(body.contains("com.openminis.app.agent.ssh.SshShell.abandon(m15Ssh)"))
        assertTrue(body.indexOf("SshShell.abandon(m15Ssh)") > finish)
        // The local approval is skipped only because the ssh layer asked with its own grant key.
        assertTrue(body.contains("if (m15Ssh == null) com.openminis.app.agent.ShellApproval.check("))
        val shell = ProductionSources.read("agent/ssh/SshShell.kt")
        assertTrue(shell.contains("grantDir = SshEnvironment.grantKey(profile.id, cwd.dir)"))
        assertTrue(shell.contains("isSubAgent = isSubAgent"))
    }

    @Test
    fun `tools are intercepted after plan mode and hooks and before the local dispatch`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val plan = vm.indexOf("PlanMode.refusal(context, fsSessionId, name, argsJson)")
        val hooks = vm.indexOf("HarnessM14.preTool(context, activeSessionId, fsSessionId, toolId, name, argsJson")
        val ssh = vm.indexOf("com.openminis.app.agent.ssh.SshTools.intercept(context, activeSessionId, fsSessionId, name, argsJson, isSubAgent = helperConfig != null)")
        val dispatch = vm.indexOf("FileReadTool.NAME -> {")
        assertTrue(plan >= 0 && hooks >= 0 && ssh >= 0 && dispatch >= 0)
        assertTrue(plan < ssh)
        assertTrue(hooks < ssh)
        assertTrue(ssh < dispatch)
    }

    @Test
    fun `the tool list the prompt and a draft's choice go through the ssh environment`() {
        assertTrue(ProductionSources.read("agent/PlanMode.kt").contains("SshTools.adjustTools(context, sessionId, filter(tools, isOn(context, sessionId)))"))
        assertTrue(ProductionSources.read("agent/SessionProject.kt").contains("SshEnvironment.promptFragmentFor(context, sessionId)?.let { return it }"))
        assertTrue(ProductionSources.read("ui/chat/ChatViewModel.kt").contains("SshEnvironment.adopt(context, sessionId, session.id)"))
    }

    @Test
    fun `the environment chip and the settings entry are wired`() {
        val bar = ProductionSources.read("ui/chat/CodingBarUi.kt")
        assertTrue(bar.contains("rememberSshEnvState(id)"))
        assertTrue(bar.contains("SshEnvChip(sessionId = id, state = sshEnv)"))
        // SSH is a top-level Settings page now; Agent Tools only shortcuts to it.
        assertTrue(ProductionSources.read("ui/settings/SettingsScreen.kt").contains("onSshClick"))
        assertTrue(ProductionSources.read("ui/navigation/AppNavigation.kt").contains("Routes.SSH_HOSTS"))
        assertTrue(ProductionSources.read("ui/settings/AgentToolsSettingsScreen.kt").contains("Moved to Settings › SSH"))
    }

    @Test
    fun `ssh agent tools are offered gated and dispatched`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("sshEnabled = com.openminis.app.tools.AgentToolSwitch.SSH.isEnabled(context)"))
        assertTrue(vm.contains("com.openminis.app.agent.ssh.SshHostStore.profiles(context).isNotEmpty()"))
        assertTrue(vm.contains("in com.openminis.app.agent.ssh.SshAgentTools.NAMES ->"))
        assertTrue(vm.contains("com.openminis.app.agent.ssh.SshAgentTools.execute("))
        val tools = ProductionSources.read("tools/AgentTools.kt")
        assertTrue(tools.contains("if (sshEnabled && !isHelper) addAll(com.openminis.app.agent.ssh.SshAgentTools.definitions())"))
        // The tools refuse an unpinned host instead of prompting or accepting.
        val agentTools = ProductionSources.read("agent/ssh/SshAgentTools.kt")
        assertTrue(agentTools.contains("never accept a first key silently"))
        assertTrue(agentTools.contains("ShellApproval.check("))
        assertTrue(agentTools.contains("SshEnvironment.grantKey(profile.id"))
    }

    @Test
    fun `host key checking is never switched off anywhere in the ssh code`() {
        for (f in listOf("SshCommand.kt", "SshRunner.kt", "SshShell.kt", "SshTools.kt", "SshKnownHosts.kt", "SshEnvironment.kt", "SshHostStore.kt", "SshAgentTools.kt", "SshJobs.kt", "SshHostResolver.kt", "SshConfigImport.kt")) {
            val src = ProductionSources.read("agent/ssh/$f")
            assertFalse(f, src.contains("StrictHostKeyChecking=no\""))
            assertFalse(f, src.contains("StrictHostKeyChecking=off"))
            assertFalse(f, src.contains("sshpass"))
        }
        // accept-new exists once, for the probe into a throwaway file.
        val command = ProductionSources.read("agent/ssh/SshCommand.kt")
        assertTrue(command.split("\"accept-new\"").size == 2)
    }

    @Test
    fun `key material is bound in per invocation and never written to the rootfs`() {
        // Audit S-T10: the private directory is outside the rootfs and the
        // bind rides with the execution; the rootfs only holds an empty
        // placeholder, so a local shell cannot read the key.
        assertTrue(SshCommand.PRIVATE_DIR.startsWith("/root/"))
        assertTrue(SshCommand.KNOWN_HOSTS_FILE.startsWith(SshCommand.PRIVATE_DIR + "/"))
        assertTrue(SshCommand.ASKPASS_FILE.startsWith(SshCommand.PRIVATE_DIR + "/"))
        val runner = ProductionSources.read("agent/ssh/SshRunner.kt")
        assertTrue(runner.contains("minis-ssh-private"))
        assertTrue(runner.contains("mapOf(SshCommand.PRIVATE_DIR to run.absolutePath)"))
        assertTrue(runner.contains("prepared.runDir.deleteRecursively()"))
        assertFalse(runner.contains("\"key_\" + profile.id"))
        // ProxyJump integration: the generated config, manifest, per-hop
        // secrets and keys are written into the same private run directory
        // and addressed under PRIVATE_DIR, never in the rootfs; legacy
        // chain configs are swept on sight and no persistent known_hosts
        // projection is refreshed back into the guest.
        // Config is always generated (direct hosts too, audit 49182
        // TB-2) under a fixed name inside the private directory.
        assertTrue(runner.contains("configFile = privateGuest(\"c.conf\")"))
        assertTrue(runner.contains("writePrivate(File(run, \"c.conf\"), SshCommand.configText(launch))"))
        assertTrue(runner.contains("manifestGuest = privateGuest(\"manifest\")"))
        assertTrue(runner.contains("file = privateGuest(secretName)"))
        assertTrue(runner.contains("keyGuest = privateGuest(name)"))
        assertTrue(runner.contains("knownHostsGuest = privateGuest(name)"))
        assertFalse(runner.contains("guest(\"c_\""))
        assertFalse(runner.contains("guest(\"s_\""))
        assertFalse(runner.contains("\"key_\" + hop.id"))
        assertFalse(runner.contains("refreshKnownHostsProjection"))
        assertTrue(runner.contains("n.startsWith(\"c_\")"))
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("extraBindMounts = m15Ssh?.bindMounts ?: emptyMap()"))
        val coordinator = ProductionSources.read("sandbox/ExecutionCoordinator.kt")
        assertTrue(coordinator.contains("extraBindMounts.isNotEmpty()"))
        val ui = ProductionSources.read("ui/settings/SshHostsUi.kt")
        assertTrue(ui.contains("SshRunner.purgeAllPrivate(context)"))
    }

    @Test
    fun `remote undo relies on the journal's backup naming and states`() {
        val journal = ProductionSources.read("tools/FileJournal.kt")
        assertTrue(journal.contains("File(root, \"\$seq.bak\")"))
        assertTrue(journal.contains("STATE_CREATED = \"0\""))
        assertTrue(journal.contains("STATE_SAVED = \"1\""))
        assertTrue(ProductionSources.read("agent/ssh/SshTools.kt").contains("File(root, entry.seq.toString() + \".bak\")"))
    }
}
