package xyz.wagyourtail.unimined.ide

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.wagyourtail.unimined.ide.internal.IdeModelResolver
import xyz.wagyourtail.unimined.ide.task.GenerateIdeRunsTask
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension
import xyz.wagyourtail.unimined.runs.RunsExtension
import xyz.wagyourtail.unimined.transform.TransformExtension
import java.nio.file.Path

/**
 * Blank/incomplete projects must not fail IDE sync: an env with no
 * launch capability (no loader, no Minecraft version — e.g.
 * `minecraft { }` with nothing inside) exposes no launch metadata,
 * so the gen tasks skip it with a warning instead of throwing
 * "exposes no launch metadata". The `run<Name>` execution path keeps
 * its hard failure — this covers only the IDE emission degrade.
 */
class IdeLaunchlessEnvTest {

    @TempDir
    lateinit var dir: Path

    private fun project() = ProjectBuilder.builder()
        .withProjectDir(dir.toFile())
        .build()
        .also { project ->
            project.plugins.apply("java")
            project.plugins.apply("xyz.wagyourtail.unimined.remap")
            project.plugins.apply("xyz.wagyourtail.unimined.minecraft")
            project.plugins.apply("xyz.wagyourtail.unimined.transform")
            project.plugins.apply("xyz.wagyourtail.unimined.runs")
            project.plugins.apply("xyz.wagyourtail.unimined.ide")
        }

    private fun evaluate(project: org.gradle.api.Project) {
        (project as org.gradle.api.internal.project.ProjectInternal)
            .evaluate()
    }

    private fun genTask(project: org.gradle.api.Project, name: String) =
        project.tasks.named(name, GenerateIdeRunsTask::class.java).get()

    @Test
    fun `launchless env emits zero run models without failing`() {
        val project = project()
        // `main` auto-creates with nothing inside — no version, no
        // loader: the blank-project shape from the user report
        project.extensions.getByType(MinecraftExtension::class.java)
            .sourceSet("main")

        // validity-aware defaults do not register on a versionless env;
        // an explicit declaration is what exercises the IDE degrade here
        val runs = project.extensions.getByType(RunsExtension::class.java)
        runs.client { }
        evaluate(project)
        assertTrue(runs.runs.findByName("client") != null)

        for (taskName in listOf("genIdeaRuns", "genEclipseRuns", "genVsCodeRuns")) {
            val task = genTask(project, taskName)
            val models = assertDoesNotThrow<List<IdeRunModel>>({
                task.runModels.get()
            }, "$taskName must not throw for a launchless env")
            assertTrue(models.isEmpty(),
                "$taskName should emit zero run models, got $models")
        }
        // note: the degrade warning itself is emitted through
        // reportProblem (verified in this test's stdout — gradle
        // logging binds the original stream, so it can't be captured
        // programmatically; UniminedProblemsTest covers the
        // reportProblem routing)
    }

    @Test
    fun `gen task action completes and writes no run configs for launchless env`() {
        val project = project()
        project.extensions.getByType(MinecraftExtension::class.java)
            .sourceSet("main")
        evaluate(project)

        val task = genTask(project, "genIdeaRuns")
        assertDoesNotThrow({ task.generate() },
            "the emitter action itself must survive a launchless env")
        val out = task.outputDir.get().asFile
        val emitted = out.listFiles()?.filter { it.extension == "xml" }
            ?: emptyList()
        assertTrue(emitted.isEmpty(),
            "no run configuration files should be written: $emitted")
    }

    @Test
    fun `resolveRun degrades to an absent provider for a launchless env`() {
        val project = project()
        val ext = project.extensions.getByType(MinecraftExtension::class.java)
        val env = ext.sourceSet("main")
        val runs = project.extensions.getByType(RunsExtension::class.java)
        runs.client { }
        evaluate(project)

        val run = runs.runs.getByName("client")
        val sourceSet = project.extensions.getByType(
            org.gradle.api.tasks.SourceSetContainer::class.java)
            .getByName("main")
        val provider = IdeModelResolver.resolveRun(
            project, env, run, sourceSet, ext,
            project.extensions.getByType(TransformExtension::class.java)
        )
        assertNull(provider.orNull,
            "resolveRun must resolve absent (skip) rather than throw " +
                "when the env exposes no launch metadata")
    }

    @Test
    fun `env with launch metadata still resolves a present model`() {
        val project = project()
        val ext = project.extensions.getByType(MinecraftExtension::class.java)
        ext.main.version.set("1.20.1")
        ext.main.provider.set("fake")
        val env = ext.sourceSet("main") {
            it.devNamespace.set("named")
            it.modSourceNamespaces.set(listOf("named"))
            it.loader("testfabric", "1.0")
        }
        evaluate(project)

        // positive control for the absent-provider contract: a
        // launch-capable env resolves a real model, so the degrade is
        // scoped to genuinely unlaunchable envs. The idle source set
        // + mod-group trick keeps the classpath free of env product
        // artifact transforms, which ProjectBuilder can't isolate —
        // the same limitation IdeModsGroupsTest works around (which
        // covers the loader-carrying model content end-to-end)
        val idle = project.extensions.getByType(
            org.gradle.api.tasks.SourceSetContainer::class.java)
            .create("idlepositive")
        env.mods { mods ->
            mods.register("ss") { it.sourceSet(idle) }
        }
        val runs = project.extensions.getByType(RunsExtension::class.java)
        val run = runs.runs.getByName("client")
        val model = IdeModelResolver.resolveRun(
            project, env, run, idle, ext,
            project.extensions.getByType(TransformExtension::class.java)
        ).orNull
        assertNotNull(model,
            "a launch-capable env must still resolve its run model")
        assertEquals("main", model!!.environmentId)
        assertEquals("client", model.name)
    }

}
