package xyz.wagyourtail.unimined.minecraft

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * Structure-derived mod groups — runtime-composed content joins the
 * env's mod unit automatically: membership edges derive the root,
 * compose edges derive per their runtime flag, manual declarations
 * merge without duplication.
 */
class ModGroupDerivationTest {

    @TempDir
    lateinit var dir: Path

    private fun project() = ProjectBuilder.builder()
        .withProjectDir(dir.toFile())
        .build()
        .also {
            it.plugins.apply("java")
            it.plugins.apply(GradlePlugin::class.java)
        }

    private fun evaluate(project: org.gradle.api.Project) =
        (project as org.gradle.api.internal.project.ProjectInternal).evaluate()

    private fun minecraft(project: org.gradle.api.Project) =
        project.extensions.getByType(MinecraftExtension::class.java)

    private fun groupSourcesets(project: org.gradle.api.Project, envId: String): List<String> {
        val env = minecraft(project).environments.getByName(envId)
        val group = env.mods.findByName(project.name) ?: return emptyList()
        return group.sourceSets.map { it.name }
    }

    @Test
    fun `membership derives the root into the member mod group`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common("main") { common ->
            common.minecraft("fabric") { it.version.set("1.0") }
        }
        evaluate(project)
        assertEquals(listOf("main"), groupSourcesets(project, "fabric"),
            "member's mod group derives the root sourceset")
    }

    @Test
    fun `manual declaration merges without duplication`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.sourceSet("fabric") { env ->
            env.version.set("1.0")
            // user already declared what derivation would add
            env.mods.maybeCreate(project.name).sourceSet("main")
        }
        evaluate(project)
        assertEquals(listOf("main"), groupSourcesets(project, "fabric"),
            "no duplicate sourceset entries")
    }

    @Test
    fun `compose runtime true derives, false does not`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        val sourceSets = project.extensions.getByType(
            org.gradle.api.tasks.SourceSetContainer::class.java)
        sourceSets.create("slice")
        sourceSets.create("compileonly")
        ext.sourceSet("fabric") { env ->
            env.inheritParent.set(false)
            env.version.set("1.0")
            env.compose("slice")
            env.compose("compileonly") { spec ->
                spec.compile = true
                spec.runtime = false
            }
        }
        evaluate(project)
        assertEquals(listOf("slice"), groupSourcesets(project, "fabric"),
            "runtime-composed content derives, compile-only does not")
    }

    @Test
    fun `root env itself gets no derived group`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common("main") { common ->
            common.minecraft("fabric") { it.version.set("1.0") }
        }
        evaluate(project)
        assertTrue(groupSourcesets(project, "main").isEmpty(),
            "the root composes nothing — no derivation")
    }
}
