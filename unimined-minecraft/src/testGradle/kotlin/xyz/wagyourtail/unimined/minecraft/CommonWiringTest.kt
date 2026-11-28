package xyz.wagyourtail.unimined.minecraft

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import xyz.wagyourtail.unimined.api.environment.CompositionEdgeKind
import xyz.wagyourtail.unimined.api.environment.EnvironmentReference
import java.nio.file.Path

/**
 * Common-block structural wiring — the mod-unit declaration: member
 * creation and parenting, membership edge typing, multi-member units,
 * and the structural record packaging/validation will read.
 */
class CommonWiringTest {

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

    @Test
    fun `common members parent to the unit root`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common("main") { common ->
            common.minecraft("fabric") { it.version.set("1.0") }
            common.minecraft("forge") { it.version.set("1.0") }
        }
        assertEquals("main", ext.environments.getByName("fabric").parentEnvId)
        assertEquals("main", ext.environments.getByName("forge").parentEnvId)
    }

    @Test
    fun `members record MEMBERSHIP edges to the root`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common("main") { common ->
            common.minecraft("fabric") { it.version.set("1.0") }
        }
        evaluate(project)
        val fabric = ext.environments.getByName("fabric")
        val edge = fabric.inheritance.edges[EnvironmentReference(project.path, "main")]
        assertNotNull(edge, "member composes the root")
        assertEquals(CompositionEdgeKind.MEMBERSHIP, edge!!.kind)
        assertTrue(edge.compile)
        assertTrue(edge.runtime)
    }

    @Test
    fun `non-main roots chain membership to their own root`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        // a shared non-main root env with its own member group
        ext.common("shared") { common ->
            common.minecraft("alpha") { it.version.set("1.0") }
        }
        ext.sourceSet("shared") { it.version.set("1.0") }
        assertEquals("shared", ext.environments.getByName("alpha").parentEnvId)
    }

    @Test
    fun `commons structural record preserves declaration order`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common("main") { common ->
            common.minecraft("fabric") { it.version.set("1.0") }
            common.minecraft("forge") { it.version.set("1.0") }
        }
        assertEquals(1, ext.commons.size)
        assertEquals("main", ext.commons[0].sourceSet)
        assertEquals(listOf("fabric", "forge"), ext.commons[0].members)
    }

    @Test
    fun `membership multi-version is structurally valid`() {
        val project = project()
        val ext = minecraft(project)
        ext.main.version.set("1.0")
        ext.common("main") { common ->
            // union members pin their own era versions — no conflict
            common.minecraft("fabric") { it.version.set("1.1") }
        }
        evaluate(project)
        // must not throw — neither the combination mismatch checks
        // nor the bind-time version-conflict check
        ext.environments.getByName("fabric").validateCombinations()
        ext.environments.getByName("fabric").checkVersionConflicts()
    }

    @Test
    fun `compose multi-version still rejects`() {
        val project = project()
        val ext = minecraft(project)
        ext.main.version.set("1.0")
        ext.sourceSet("fabric") { env ->
            env.inheritParent.set(false)
            env.version.set("1.1")
            env.compose("main")
        }
        evaluate(project)
        val error = assertThrows<org.gradle.api.GradleException> {
            ext.environments.getByName("fabric").validateCombinations()
        }
        assertTrue(error.message!!.contains("Minecraft versions differ"))
    }

    @Test
    fun `default common root is main`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common(action = { common ->
            common.minecraft("fabric") { it.version.set("1.0") }
        })
        assertEquals("main", ext.commons[0].sourceSet)
    }

    private fun groupNames(env: MinecraftEnvironment): List<String> =
        env.effectiveModGroups().map { it.name }

    @Test
    fun `unit-declared mod groups reach member effective groups`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common("main") { common ->
            common.mods { container ->
                container.maybeCreate("omnilook")
            }
            common.minecraft("fabric") { it.version.set("1.0") }
        }
        evaluate(project)
        val fabric = ext.environments.getByName("fabric")
        assertTrue("omnilook" in groupNames(fabric),
            "unit-declared group is visible to the member: ${groupNames(fabric)}")
    }

    @Test
    fun `unit declaration replaces derivation for members`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common("main") { common ->
            common.mods { container ->
                container.maybeCreate("omnilook")
            }
            common.minecraft("fabric") { it.version.set("1.0") }
        }
        evaluate(project)
        val fabric = ext.environments.getByName("fabric")
        assertFalse(project.name in groupNames(fabric),
            "no derived project-name group when the unit declares: ${groupNames(fabric)}")
    }

    @Test
    fun `derivation still applies when the unit declares nothing`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common("main") { common ->
            common.minecraft("fabric") { it.version.set("1.0") }
        }
        evaluate(project)
        val fabric = ext.environments.getByName("fabric")
        assertTrue(project.name in groupNames(fabric),
            "fallback derivation fills undeclared units: ${groupNames(fabric)}")
    }

    @Test
    fun `member re-declaration shadows the unit group`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        lateinit var unitGroup: ModGroupSpec
        ext.common("main") { common ->
            common.mods { container ->
                unitGroup = container.maybeCreate("omnilook")
            }
            common.minecraft("fabric") { it.version.set("1.0") }
        }
        val fabric = ext.environments.getByName("fabric")
        fabric.mods.maybeCreate("omnilook")
        evaluate(project)
        val effective = fabric.effectiveModGroups().first { it.name == "omnilook" }
        assertNotSame(unitGroup, effective,
            "member's own declaration shadows the unit's group object")
    }

    @Test
    fun `membership compile false records compile-independent edge`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common("main") { common ->
            common.minecraft("fabric") { env ->
                env.version.set("1.0")
                env.membership { spec ->
                    spec.compile = false
                }
            }
        }
        evaluate(project)
        val fabric = ext.environments.getByName("fabric")
        val edge = fabric.inheritance.edges[EnvironmentReference(project.path, "main")]
        assertNotNull(edge, "membership edge recorded")
        assertEquals(false, edge!!.compile, "compile independence honored")
        assertEquals(true, edge.runtime, "runtime union retained")
    }

    @Test
    fun `membership flags default to legacy parity`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.common("main") { common ->
            common.minecraft("fabric") { it.version.set("1.0") }
        }
        evaluate(project)
        val fabric = ext.environments.getByName("fabric")
        val edge = fabric.inheritance.edges[EnvironmentReference(project.path, "main")]
        assertNotNull(edge, "membership edge recorded")
        assertEquals(true, edge!!.compile, "compile sharing is the membership default")
        assertEquals(true, edge.runtime, "runtime composition is the membership default")
    }
}
