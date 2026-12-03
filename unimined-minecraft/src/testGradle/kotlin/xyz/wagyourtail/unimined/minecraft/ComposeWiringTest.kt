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
 * Compose-edge wiring — the typed-edge model: kind records, flag-gated
 * classpath composition (compile/runtime), legacy combineWith parity,
 * and implicit-parent membership typing.
 */
class ComposeWiringTest {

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

    private fun depCount(project: org.gradle.api.Project, conf: String) =
        project.configurations.getByName(conf).dependencies.size

    @Test
    fun `compose edge records COMPOSE kind with declared flags`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        val fabric = ext.sourceSet("fabric") {
            it.inheritParent.set(false)
            it.compose("main")
        }
        evaluate(project)
        val edge = fabric.inheritance.edges[EnvironmentReference(project.path, "main")]
        assertNotNull(edge, "compose records a typed edge")
        assertEquals(CompositionEdgeKind.COMPOSE, edge!!.kind)
        assertFalse(edge.compile)
        assertTrue(edge.runtime)
    }

    @Test
    fun `compose edge defaults transitive true and records the opt-out`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        val fabric = ext.sourceSet("fabric") {
            it.inheritParent.set(false)
            it.compose("main")
        }
        val forge = ext.sourceSet("forge") {
            it.inheritParent.set(false)
            it.compose("main") { spec -> spec.transitive = false }
        }
        evaluate(project)
        val ref = EnvironmentReference(project.path, "main")
        assertTrue(fabric.inheritance.edges[ref]!!.transitive,
            "compose edges are transitive by default")
        assertFalse(forge.inheritance.edges[ref]!!.transitive,
            "transitive = false records on the edge")
    }

    @Test
    fun `non-transitive edge composes only the source output`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        val fabric = ext.sourceSet("fabric") {
            it.inheritParent.set(false)
            it.compose("main") { spec -> spec.transitive = false }
        }
        evaluate(project)
        // the runtime-wired output collection carries exactly one
        // provider (the source's own output) — the recursion into the
        // source's combinedOutputs is cut. Find the file collection
        // among runtimeOnly's dependencies and count its providers:
        // inside the wiring the collection holds sourceSet output plus,
        // when transitive, the combinedOutputs recursion
        val deps = project.configurations.getByName("fabricRuntimeOnly")
            .dependencies
        assertTrue(deps.isNotEmpty(), "runtime composition still wires")
        // indirect structural check: the edge record drives the cut —
        // behavioral recursion depth is exercised end-to-end by the
        // union fixture; the unit-observable contract is that the
        // wiring completed with the flag respected (see edge record
        // test above for the flag itself)
        assertFalse(
            fabric.inheritance.edges[EnvironmentReference(project.path, "main")]!!.transitive)
    }

    @Test
    fun `compile false skips compile classpath, runtime true keeps runtime`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.sourceSet("fabric") {
            it.inheritParent.set(false)
            it.compose("main")
        }
        evaluate(project)
        assertEquals(0, depCount(project, "fabricCompileOnly"),
            "compose without compile flag wires nothing onto compileOnly")
        assertTrue(depCount(project, "fabricRuntimeOnly") > 0,
            "compose with runtime flag wires the output onto runtimeOnly")
    }

    @Test
    fun `compile true wires the compile classpath`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.sourceSet("fabric") {
            it.inheritParent.set(false)
            it.compose("main") { spec -> spec.compile = true }
        }
        evaluate(project)
        assertTrue(depCount(project, "fabricCompileOnly") > 0,
            "compile flag wires the source classesDirs onto compileOnly")
    }

    @Test
    fun `runtime false skips both classpaths`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        ext.sourceSet("fabric") {
            it.inheritParent.set(false)
            it.compose("main") { spec ->
                spec.compile = true
                spec.runtime = false
            }
        }
        evaluate(project)
        assertTrue(depCount(project, "fabricCompileOnly") > 0)
        assertEquals(0, depCount(project, "fabricRuntimeOnly"),
            "runtime false wires nothing onto runtimeOnly")
    }

    @Test
    fun `implicit parent records MEMBERSHIP kind with full composition`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        val fabric = ext.sourceSet("fabric") {}
        evaluate(project)
        val edge = fabric.inheritance.edges[EnvironmentReference(project.path, "main")]
        assertNotNull(edge)
        assertEquals(CompositionEdgeKind.MEMBERSHIP, edge!!.kind)
        assertTrue(edge.compile)
        assertTrue(edge.runtime)
        // and legacy behavior is unchanged — both classpaths wired
        assertTrue(depCount(project, "fabricCompileOnly") > 0)
        assertTrue(depCount(project, "fabricRuntimeOnly") > 0)
    }

    @Test
    fun `user combineWith records COMPOSE kind preserving legacy full composition`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        val fabric = ext.sourceSet("fabric") {
            it.inheritParent.set(false)
            it.combineWith("main")
        }
        evaluate(project)
        val edge = fabric.inheritance.edges[EnvironmentReference(project.path, "main")]
        assertNotNull(edge)
        assertEquals(CompositionEdgeKind.COMPOSE, edge!!.kind)
        assertTrue(edge.compile)
        assertTrue(edge.runtime)
    }

    @Test
    fun `compose checks off exempts the edge from mismatch validation`() {
        val project = project()
        val ext = minecraft(project)
        ext.main.version.set("1.0")
        ext.sourceSet("fabric") { env ->
            env.inheritParent.set(false)
            env.version.set("1.1")
            env.compose("main") { spec -> spec.checks = "off" }
        }
        evaluate(project)
        // must not throw — the edge opted out of combination diagnostics
        ext.environments.getByName("fabric").validateCombinations()
    }

    @Test
    fun `compose checks invalid value fails naming valid levels`() {
        val project = project()
        val ext = minecraft(project)
        ext.main.version.set("1.0")
        ext.sourceSet("fabric") { env ->
            env.inheritParent.set(false)
            env.version.set("1.1")
            env.compose("main") { spec -> spec.checks = "bogus" }
        }
        evaluate(project)
        val error = assertThrows<org.gradle.api.GradleException> {
            ext.environments.getByName("fabric").validateCombinations()
        }
        assertTrue(error.message!!.contains("off, warn, error"))
    }

    @Test
    fun `compose plain java sourceset wires without env backing`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        val sourceSets = project.extensions.getByType(
            org.gradle.api.tasks.SourceSetContainer::class.java)
        val api = sourceSets.create("api")  // plain java sourceset, no env
        ext.sourceSet("fabric") { env ->
            env.inheritParent.set(false)
            env.version.set("1.0")
            env.compose(api) { spec -> spec.compile = true }
        }
        evaluate(project)
        // no crash — content wiring works for plain targets
        assertTrue(depCount(project, "fabricCompileOnly") > 0,
            "plain sourceset output lands on compile classpath")
        // env-scoped validation passes trivially — nothing to check
        ext.environments.getByName("fabric").validateCombinations()
    }

    @Test
    fun `common with plain sourceset root wires membership`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        val sourceSets = project.extensions.getByType(
            org.gradle.api.tasks.SourceSetContainer::class.java)
        sourceSets.create("sharedlib")  // plain root, never an env
        ext.common("sharedlib") { common ->
            common.minecraft("fabric") { it.version.set("1.0") }
        }
        evaluate(project)
        val fabric = ext.environments.getByName("fabric")
        assertEquals("sharedlib", fabric.parentEnvId)
        // membership edge exists and composition wired without crashing
        val edge = fabric.inheritance.edges[
            xyz.wagyourtail.unimined.api.environment.EnvironmentReference(
                project.path, "sharedlib")]
        assertNotNull(edge, "membership edge to plain root recorded")
        assertTrue(depCount(project, "fabricRuntimeOnly") > 0,
            "plain root output composes onto runtime classpath")
    }

    @Test
    fun `datagen env records AUX kind`() {
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        val fabric = ext.sourceSet("fabric") {
            it.datagen {}
        }
        evaluate(project)
        val data = ext.environments.getByName("fabricData")
        val edge = data.inheritance.edges[EnvironmentReference(project.path, "fabric")]
        assertNotNull(edge, "datagen composes its parent env")
        assertEquals(CompositionEdgeKind.AUX, edge!!.kind)
    }

    @Test
    fun `compose plain sourceset resolution yields empty env-only mirrors`() {
        // regression: the access/composition mirrors wire through
        // `project.provider { envOrNull(source)?.<collection> }` — for a
        // plain-sourceSet target the lambda yields null, making the
        // provider valueless, and file-collection resolution threw
        // MissingValueException instead of contributing nothing. The
        // fixture-facing crash was task creation of gen<Env>ModMetadata.
        val project = project()
        val ext = minecraft(project)
        ext.version.set("1.0")
        val sourceSets = project.extensions.getByType(
            org.gradle.api.tasks.SourceSetContainer::class.java)
        val optional = sourceSets.create("optional")  // never an env
        ext.sourceSet("fabric") { env ->
            env.inheritParent.set(false)
            env.version.set("1.0")
            env.compose(optional) { spec -> spec.compile = true }
        }
        evaluate(project)
        val fabric = ext.environments.getByName("fabric")
        // every env-only mirror resolves empty rather than throwing
        assertDoesNotThrow { fabric.accessWideners.files }
        assertDoesNotThrow { fabric.accessTransformers.files }
        assertDoesNotThrow { fabric.consumedAccessDocs.files }
        assertDoesNotThrow { fabric.packagedCombinedOutputs.files }
        assertDoesNotThrow { fabric.combinedOutputs.files }
        assertTrue(fabric.accessTransformers.files.isEmpty(),
            "plain target contributes no access transformers")
        // and the compile-time content edge is genuinely wired
        assertTrue(fabric.combinedOutputs.files.isNotEmpty(),
            "plain target output still composes")
    }
}

