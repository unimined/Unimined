package xyz.wagyourtail.unimined.mod

import groovy.lang.GroovyShell
import org.gradle.api.Action
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension
import xyz.wagyourtail.unimined.mod.internal.EraMergeWiring
import java.nio.file.Path

class EraMergeWiringTest {

    @TempDir
    lateinit var dir: Path

    private fun project(): org.gradle.api.Project {
        val project = ProjectBuilder.builder().withProjectDir(dir.toFile()).build()
        project.plugins.apply("java")
        project.plugins.apply("xyz.wagyourtail.unimined.minecraft")
        project.plugins.apply("xyz.wagyourtail.unimined.mod")
        return project
    }

    private fun environments(project: org.gradle.api.Project) {
        val minecraft = project.extensions.getByType(MinecraftExtension::class.java)
        minecraft.environments.create("fabric112") {
            it.version.set("1.12.2")
            it.loader("fabric", "0.14.0")
        }
        minecraft.environments.create("forge47") {
            it.version.set("1.4.7")
            it.loader("forge", "1.0.0")
        }
        minecraft.environments.create("shared") {
            it.loader("fabric", "0.14.0")
        }
        minecraft.environments.create("datagen") {
            it.version.set("1.12.2")
            it.loader("fabric", "0.14.0")
            it.isAuxEnv.set(true)
        }
        minecraft.environments.create("disabled") {
            it.version.set("1.12.2")
            it.loader("fabric", "0.14.0")
            it.defaultRemapJar.set(false)
        }
    }

    @Test
    fun `compression cascade inherits packaging level and refines per assembly`() {
        val objects = org.gradle.testfixtures.ProjectBuilder.builder().build().objects
        val packaging = objects.newInstance(CompressionSpec::class.java)
        val assembly = objects.newInstance(CompressionSpec::class.java)
        packaging.jsonMinify()
        packaging.nestedEntries(org.gradle.api.Action<CompressionSpec> {
            it.deflate("store")
        })
        val resolved = assembly.resolveOver(packaging)
        assertTrue(resolved.jsonMinify, "assembly inherits packaging jsonMinify")
        assertEquals("deflate", resolved.deflateMethod, "outer defaults to deflate")
        assertNotNull(resolved.nested, "nested scope carries through the cascade")
        assertEquals("store", resolved.nested!!.deflateMethod)
        assertTrue(resolved.nested!!.jsonMinify,
            "nested scope inherits outer effective values")
    }

    @Test
    fun `compression assembly refinement wins over the cascade`() {
        val objects = org.gradle.testfixtures.ProjectBuilder.builder().build().objects
        val packaging = objects.newInstance(CompressionSpec::class.java)
        val assembly = objects.newInstance(CompressionSpec::class.java)
        packaging.nestedEntries(org.gradle.api.Action<CompressionSpec> {
            it.deflate("store")
        })
        assembly.nestedEntries(org.gradle.api.Action<CompressionSpec> {
            it.deflate("deflate")
        })
        val resolved = assembly.resolveOver(packaging)
        assertEquals("deflate", resolved.nested!!.deflateMethod,
            "assembly-nested refinement beats packaging-nested")
    }

    @Test
    fun `compression validate deflate vocabulary`() {
        val objects = org.gradle.testfixtures.ProjectBuilder.builder().build().objects
        val spec = objects.newInstance(CompressionSpec::class.java)
        assertThrows(IllegalArgumentException::class.java) {
            spec.deflate("bogus")
        }
    }

    @Test
    fun `packaging verb registers the chimera assembly task`() {
        // the packaging layer is the assembly declaration home: invoking
        // the verb registers the task — existence IS the declaration
        // signal the prod-run topology routing reads
        val project = project()
        environments(project)
        val packaging = project.extensions.getByType(PackagingExtension::class.java)
        assertNull(project.tasks.findByName("chimeraJar"),
            "assembly tasks must not exist before declaration")
        packaging.chimeraJar(Action {})
        assertNotNull(project.tasks.findByName("chimeraJar"),
            "the verb must register its assembly task")
        assertNull(project.tasks.findByName("mergedEraJar"),
            "other flavors stay undeclared")
    }

    @Test
    fun `packaging and legacy mod verbs share one spec model`() {
        // writes through either path land in the same EraMergeSpec —
        // the deprecated mod{} verbs delegate rather than duplicate
        val project = project()
        environments(project)
        val mod = project.extensions.getByType(ModExtension::class.java)
        val packaging = project.extensions.getByType(PackagingExtension::class.java)
        packaging.chimeraJar(Action { spec -> spec.eras("forge47") })
        val plan = EraMergeWiring.select(mod.chimeraJarSpec, mod.eraMergeEnvironments)
        assertEquals(listOf("forge47"), plan.map { it.name },
            "packaging-path writes must be visible through the mod-owned spec")
    }

    @Test
    fun `default selection keeps output-producing versioned non-auxiliary environments`() {
        val project = project()
        environments(project)
        val mod = project.extensions.getByType(ModExtension::class.java)
        val plan = EraMergeWiring.select(mod.chimeraJarSpec, mod.eraMergeEnvironments)
        assertEquals(listOf("fabric112", "forge47"), plan.map { it.name })
    }

    @Test
    fun `explicit era list replaces automatic selection exactly`() {
        val project = project()
        environments(project)
        val mod = project.extensions.getByType(ModExtension::class.java)
        mod.chimeraJarSpec.eras("forge47")
        val plan = EraMergeWiring.select(mod.chimeraJarSpec, mod.eraMergeEnvironments)
        assertEquals(listOf("forge47"), plan.map { it.name })
    }

    @Test
    fun `capability partition nests fabric-family loaders and flattens others`() {
        assertEquals("nest", EraMergeWiring.effectivePartition(null, "fabric"))
        assertEquals("nest", EraMergeWiring.effectivePartition(null, "legacyfabric"))
        assertEquals("flatten", EraMergeWiring.effectivePartition(null, "forge"))
        val project = ProjectBuilder.builder().build()
        val override = project.objects.newInstance(EraInputSpec::class.java)
        override.partition.set("flatten")
        assertEquals("flatten", EraMergeWiring.effectivePartition(override, "fabric"))
    }

    @Test
    fun `kotlin and groovy dsl configure era merge model and task exists`() {
        val project = project()
        val mod = project.extensions.getByType(ModExtension::class.java)
        mod.chimeraJar(Action {
            it.eras("fabric112")
            it.era("fabric112") { era -> era.partition.set("flatten") }
            it.nested { nested ->
                nested.id.set("example-inner")
                nested.nestedEntry("META-INF/mm.jar")
            }
            it.manifest { manifest -> manifest.attribute("MixinConfigs", "example.mixins.json") }
        })
        assertTrue(project.tasks.findByName("chimeraJar") != null)
        assertEquals(listOf("fabric112"), mod.chimeraJarSpec.eraNames.get())
        assertEquals("flatten", mod.chimeraJarSpec.eraOverrides["fabric112"]!!.partition.get())
        assertEquals("example-inner", mod.chimeraJarSpec.nestedJar.id.get())
        assertEquals("example.mixins.json", mod.chimeraJarSpec.manifestSpec.attributes.get()["MixinConfigs"])

        GroovyShell(javaClass.classLoader).apply {
            setVariable("mod", mod)
            evaluate("""
                mod.mergedEraJar {
                    eras('fabric112')
                    era('fabric112') { partition.set('nest') }
                    nested { id.set('groovy-inner') }
                    manifest { attribute('FMLCorePluginContainsFMLMod', true) }
                }
            """.trimIndent())
        }
        assertEquals("nest", mod.mergedEraJarSpec.eraOverrides["fabric112"]!!.partition.get())
        assertEquals("groovy-inner", mod.mergedEraJarSpec.nestedJar.id.get())
        assertEquals(
            "true",
            mod.mergedEraJarSpec.manifestSpec.attributes.get()["FMLCorePluginContainsFMLMod"]
        )
    }

    @Test
    fun `nested jar path defaults to sanitized project name and honors override`() {
        val named = ProjectBuilder.builder()
            .withProjectDir(dir.resolve("named").toFile().apply { mkdirs() })
            .withName("My Cool Mod")
            .build()
        named.plugins.apply("java")
        named.plugins.apply("xyz.wagyourtail.unimined.minecraft")
        named.plugins.apply("xyz.wagyourtail.unimined.mod")
        val mod = named.extensions.getByType(ModExtension::class.java)
        val manualInput = named.tasks.register("manualInput", org.gradle.jvm.tasks.Jar::class.java)
        mod.chimeraJar(Action {
            it.eras("manual")
            it.era("manual") { era ->
                era.jar.set(manualInput.flatMap { jar -> jar.archiveFile })
                era.loader.set("forge")
            }
        })
        (named as org.gradle.api.internal.project.ProjectInternal).evaluate()
        val task = named.tasks.named("chimeraJar", xyz.wagyourtail.unimined.mod.task.MergeEraJarsTask::class.java).get()
        assertEquals("META-INF/jars/my-cool-mod-nested.jar", task.nestedPath.get())

        val overridden = ProjectBuilder.builder()
            .withProjectDir(dir.resolve("overridden").toFile().apply { mkdirs() })
            .withName("other")
            .build()
        overridden.plugins.apply("java")
        overridden.plugins.apply("xyz.wagyourtail.unimined.minecraft")
        overridden.plugins.apply("xyz.wagyourtail.unimined.mod")
        val mod2 = overridden.extensions.getByType(ModExtension::class.java)
        val manualInput2 = overridden.tasks.register("manualInput", org.gradle.jvm.tasks.Jar::class.java)
        mod2.chimeraJar(Action {
            it.eras("manual")
            it.era("manual") { era ->
                era.jar.set(manualInput2.flatMap { jar -> jar.archiveFile })
                era.loader.set("forge")
            }
            it.nested { nested -> nested.path.set("META-INF/custom.jar") }
        })
        (overridden as org.gradle.api.internal.project.ProjectInternal).evaluate()
        val task2 = overridden.tasks.named("chimeraJar", xyz.wagyourtail.unimined.mod.task.MergeEraJarsTask::class.java).get()
        assertEquals("META-INF/custom.jar", task2.nestedPath.get())
    }

    @Test
    fun `packaging compression cascades onto the environment channel`() {
        // the project-wide spec resolves onto environment.compression as a
        // convention — production jar wiring forwards the channel, so this
        // binding IS the per-env compression cascade's origin
        val project = project()
        environments(project)
        val packaging = project.extensions.getByType(PackagingExtension::class.java)
        packaging.compression {
            it.deflate("insane")
            it.jsonMinify()
        }
        (project as org.gradle.api.internal.project.ProjectInternal).evaluate()
        val minecraft = project.extensions.getByType(MinecraftExtension::class.java)
        val env = minecraft.environments.getByName("fabric112")
        val resolved = env.compression.get()
        assertEquals("insane", resolved.deflateMethod,
            "packaging-level deflate grade must cascade onto the env channel")
        assertTrue(resolved.jsonMinify,
            "packaging-level jsonMinify must cascade onto the env channel")
    }

    @Test
    fun `per-env compression refinement wins over the packaging cascade`() {
        val project = project()
        environments(project)
        val packaging = project.extensions.getByType(PackagingExtension::class.java)
        packaging.compression {
            it.deflate("insane")
        }
        val minecraft = project.extensions.getByType(MinecraftExtension::class.java)
        val env = minecraft.environments.getByName("fabric112")
        env.compression.set(xyz.wagyourtail.unimined.api.util.CompressionSnapshot(
            "store", jsonMinify = false, nested = null))
        (project as org.gradle.api.internal.project.ProjectInternal).evaluate()
        assertEquals("store", env.compression.get().deflateMethod,
            "an explicit per-env value must beat the packaging-level convention")
    }
}
