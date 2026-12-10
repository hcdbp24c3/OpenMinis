package com.openminis.app.tools

import com.openminis.app.ProductionSources
import com.openminis.app.agent.LearnedSkillStore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** [T-coding-m13-learn] */
class SkillManageToolTest {

    private lateinit var root: File
    private lateinit var store: LearnedSkillStore
    private val on = SkillManageTool.Env(enabled = true, isSubAgent = false, planMode = false)

    private class FakeRegistry : SkillManageTool.Registry {
        val written = ArrayList<String>()
        val disabled = HashSet<String>()
        override fun onSkillWritten(id: String) {
            written.add(id)
        }
        override fun disable(id: String): Boolean {
            disabled.add(id)
            return true
        }
        override fun isEnabled(id: String): Boolean? = !disabled.contains(id)
    }

    private val description = "Sign a release APK with apksigner; use when a build must be installable."
    private val body = "## When to use\nA release build.\n\n## Procedure\n1. Build.\n2. Sign with apksigner.\n\n## Pitfalls\nNone yet.\n\n## Verification\napksigner verify."

    @Before
    fun setUp() {
        root = Files.createTempDirectory("om13-tool").toFile()
        val skills = File(root, "skills")
        skills.mkdirs()
        store = LearnedSkillStore(skills, File(root, "learned-skills"))
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun args(vararg pairs: Pair<String, Any>): String {
        val o = JSONObject()
        o.put("tool_title", "t")
        for (p in pairs) o.put(p.first, p.second)
        return o.toString()
    }

    private fun create(name: String = "apk-signing", registry: SkillManageTool.Registry? = null): SkillManageTool.Result =
        SkillManageTool.run(
            args("action" to "create", "name" to name, "description" to description, "content" to body),
            store, on, registry,
        )

    @Test
    fun theSchemaListsEveryActionAndOrdersItsProperties() {
        val def = SkillManageTool.definition()
        assertEquals("skill_manage", def.name)
        assertEquals(SkillManageTool.ACTIONS, def.parameters["action"]?.enumValues)
        assertEquals(def.parameters.keys.toList().sorted(), (def.propertyOrdering ?: emptyList()).sorted())
        assertEquals(listOf("tool_title", "action"), def.required)
        assertTrue(def.description.contains("user_approved_overwrite"))
        assertFalse("no delete action is offered", SkillManageTool.ACTIONS.contains("delete"))
    }

    @Test
    fun aSubAgentAndASwitchedOffFeatureAreRefused() {
        val sub = SkillManageTool.run(args("action" to "list"), store, on.copy(isSubAgent = true), null)
        assertFalse(sub.success)
        assertTrue(sub.text.contains("sub agent"))
        val off = SkillManageTool.run(
            args("action" to "create", "name" to "apk-signing", "description" to description, "content" to body),
            store, on.copy(enabled = false), null,
        )
        assertFalse(off.success)
        assertFalse(store.exists("apk-signing"))
    }

    @Test
    fun planModeBlocksWritesButNotReading() {
        val plan = on.copy(planMode = true)
        val refused = SkillManageTool.run(
            args("action" to "create", "name" to "apk-signing", "description" to description, "content" to body),
            store, plan, null,
        )
        assertFalse(refused.success)
        assertFalse(store.exists("apk-signing"))
        assertTrue(SkillManageTool.run(args("action" to "list"), store, plan, null).success)
    }

    @Test
    fun createThenViewThenPatchThenList() {
        val registry = FakeRegistry()
        val created = create(registry = registry)
        assertTrue(created.text, created.success)
        assertTrue(created.wrote)
        assertEquals(listOf("apk-signing"), registry.written)

        val viewed = SkillManageTool.run(args("action" to "view", "name" to "apk-signing"), store, on, registry)
        assertTrue(viewed.success)
        assertFalse(viewed.wrote)
        assertTrue(viewed.text.contains("written by you"))
        assertTrue(viewed.text.contains("apksigner verify"))
        assertEquals(1, store.meta("apk-signing")?.useCount)

        val patched = SkillManageTool.run(
            args("action" to "patch", "name" to "apk-signing", "old_string" to "None yet.", "new_string" to "zipalign first."),
            store, on, registry,
        )
        assertTrue(patched.text, patched.success)
        assertTrue(patched.wrote)
        assertEquals(2, registry.written.size)

        val listed = SkillManageTool.run(args("action" to "list"), store, on, registry)
        assertTrue(listed.success)
        assertTrue(listed.text.contains("- apk-signing [yours"))
        assertTrue(listed.text.contains("used 1x"))
    }

    @Test
    fun theApprovalFlagIsReadAsABooleanOrTheStringTrueOnly() {
        val dir = File(root, "skills/user-made")
        dir.mkdirs()
        val userText = "---\nname: user-made\ndescription: a user skill\n---\n\nUser body that is long enough to pass the size floor of a skill body, plus a few more words.\n"
        File(dir, "SKILL.md").writeText(userText)
        fun patch(flag: Any?): SkillManageTool.Result {
            val o = JSONObject()
            o.put("action", "patch")
            o.put("name", "user-made")
            o.put("old_string", "User body")
            o.put("new_string", "Agent body")
            if (flag != null) o.put("user_approved_overwrite", flag)
            return SkillManageTool.run(o.toString(), store, on, null)
        }
        assertFalse(patch(null).success)
        assertFalse(patch(false).success)
        assertFalse(patch("yes").success)
        assertFalse(patch(1).success)
        assertEquals(userText, File(dir, "SKILL.md").readText())
        assertTrue(patch("true").success)
        assertTrue(File(dir, "SKILL.md").readText().contains("Agent body"))
    }

    @Test
    fun disableIsOnlyForTheAgentsOwnSkillsAndDeleteDoesNotExist() {
        val registry = FakeRegistry()
        assertTrue(create(registry = registry).success)
        val dir = File(root, "skills/user-made")
        dir.mkdirs()
        File(dir, "SKILL.md").writeText("---\nname: user-made\ndescription: a user skill\n---\n\nbody\n")

        assertFalse(SkillManageTool.run(args("action" to "disable", "name" to "user-made"), store, on, registry).success)
        assertFalse(registry.disabled.contains("user-made"))
        assertTrue(SkillManageTool.run(args("action" to "disable", "name" to "apk-signing"), store, on, registry).success)
        assertTrue(registry.disabled.contains("apk-signing"))

        val deleted = SkillManageTool.run(args("action" to "delete", "name" to "apk-signing"), store, on, registry)
        assertFalse(deleted.success)
        assertTrue(store.exists("apk-signing"))
    }

    @Test
    fun badInputGivesAnErrorNotAnException() {
        assertFalse(SkillManageTool.run("not json", store, on, null).success)
        assertFalse(SkillManageTool.run(args("action" to "explode"), store, on, null).success)
        assertFalse(SkillManageTool.run(args("action" to "view", "name" to "../../etc/passwd"), store, on, null).success)
        assertFalse(SkillManageTool.run(args("action" to "view", "name" to "missing"), store, on, null).success)
        assertFalse(SkillManageTool.run(args("action" to "create", "name" to "../x", "description" to description, "content" to body), store, on, null).success)
        assertFalse(SkillManageTool.run(args("action" to "patch"), store, on, null).success)
        assertEquals("There are no skills yet.", SkillManageTool.run(args("action" to "list"), store, on, null).text)
    }

    // ------------------------------------------------------------- wiring

    private val vm: String = ProductionSources.read("ui/chat/ChatViewModel.kt")
    private val tools: String = ProductionSources.read("tools/AgentTools.kt")

    @Test
    fun theToolIsOfferedOnlyWhenSwitchedOnAndNeverToASubAgent() {
        assertTrue(tools.contains("skillManageEnabled: Boolean = false"))
        assertTrue(tools.contains("if (skillManageEnabled && !isHelper) add(SkillManageTool.definition())"))
        assertTrue(vm.contains("skillManageEnabled = com.openminis.app.agent.SelfLearning.isEnabled(context)"))
        assertTrue(vm.contains("com.openminis.app.tools.SkillManageTool.NAME ->"))
        val names = AgentTools.makeAgentTools().map { it.name }
        assertFalse("off by default at the schema builder, the caller opts in", names.contains(SkillManageTool.NAME))
        assertTrue(AgentTools.makeAgentTools(skillManageEnabled = true).map { it.name }.contains(SkillManageTool.NAME))
        assertFalse(AgentTools.makeAgentTools(skillManageEnabled = true, isHelper = true).map { it.name }.contains(SkillManageTool.NAME))
    }

    @Test
    fun theStaticSectionSitsInTheCachedHeadAndTheReminderInTheRuntimeTail() {
        val section = vm.indexOf("\${selfLearningSection}")
        val runtime = vm.indexOf("append(\"\\n\\nRuntime context:\\n\")")
        val nudge = vm.indexOf("com.openminis.app.agent.SelfLearning.promptFragmentFor(context, activeSessionId, isHelper)")
        assertTrue(section > 0)
        assertTrue(runtime > 0)
        assertTrue("static text before the per-session tail", section < runtime)
        assertTrue("the reminder after it", nudge > runtime)
    }
}
