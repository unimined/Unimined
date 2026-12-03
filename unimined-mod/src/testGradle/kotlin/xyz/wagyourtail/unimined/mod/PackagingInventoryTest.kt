package xyz.wagyourtail.unimined.mod

import org.gradle.api.Action
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.wagyourtail.unimined.api.spi.PackagingSpi
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension
import java.nio.file.Path

/**
 * The packaging SPI is the complete inventory of shippable artifacts:
 * every real environment's production jar auto-registers (kind
 * `env-jar`, keyed by env id), assemblies register at declaration —
 * one uniform surface for publishing to enumerate.
 */
class PackagingInventoryTest {

    @TempDir
    lateinit var dir: Path

    private var counter = 0

    private fun project(): org.gradle.api.Project {
        val project = ProjectBuilder.builder()
            .withProjectDir(dir.resolve("p${counter++}").toFile().apply { mkdirs() })
            .build()
        project.plugins.apply("java")
        project.plugins.apply("xyz.wagyourtail.unimined.remap")
        project.plugins.apply("xyz.wagyourtail.unimined.minecraft")
        project.plugins.apply("xyz.wagyourtail.unimined.transform")
        project.plugins.apply("xyz.wagyourtail.unimined.mod")
        return project
    }

    private fun evaluate(project: org.gradle.api.Project) =
        (project as org.gradle.api.internal.project.ProjectInternal).evaluate()

    @Test
    fun `environment production jars auto-register in the inventory`() {
        val project = project()
        val ext = project.extensions.getByType(MinecraftExtension::class.java)
        ext.sourceSet("main") { it.version.set("1.20.1") }
        project.extensions.getByType(
            org.gradle.api.tasks.SourceSetContainer::class.java
        ).maybeCreate("client")
        ext.sourceSet("client") { it.version.set("1.20.1") }
        evaluate(project)
        val spi = project.extensions.getByType(PackagingExtension::class.java)
        val envOutputs = spi.outputs.values.filter {
            it.kind == PackagingSpi.KIND_ENV_JAR
        }
        assertTrue(envOutputs.any { it.name == "main" && it.env == "main" },
            "the main env's prod jar must auto-register: ${spi.outputs.keys}")
        assertTrue(envOutputs.any { it.name == "client" && it.env == "client" },
            "the client env's prod jar must auto-register: ${spi.outputs.keys}")
        // registration must not resolve the artifact provider — the
        // identity-collapse remap-vs-plain selection stays lazy
    }

    @Test
    fun `auxiliary environments stay out of the inventory`() {
        val project = project()
        val ext = project.extensions.getByType(MinecraftExtension::class.java)
        ext.sourceSet("main") {
            it.version.set("1.20.1")
            it.isAuxEnv.set(true)
        }
        evaluate(project)
        val spi = project.extensions.getByType(PackagingExtension::class.java)
        assertNull(spi.outputs["main"],
            "aux envs are not shippable artifacts: ${spi.outputs.keys}")
    }

    @Test
    fun `declared assemblies join the inventory alongside env outputs`() {
        val project = project()
        val ext = project.extensions.getByType(MinecraftExtension::class.java)
        ext.sourceSet("main") { it.version.set("1.20.1") }
        val packaging = project.extensions.getByType(PackagingExtension::class.java)
        packaging.chimeraJar(Action {})
        evaluate(project)
        val chimera = packaging.outputs["chimeraJar"]
        assertNotNull(chimera, "the declared assembly must register")
        assertEquals(PackagingSpi.KIND_CHIMERA, chimera!!.kind)
        assertNull(chimera.env, "assemblies are project-level — no env linkage")
        assertTrue(packaging.outputs.containsKey("main"),
            "env outputs coexist with assemblies in one inventory")
    }
}
