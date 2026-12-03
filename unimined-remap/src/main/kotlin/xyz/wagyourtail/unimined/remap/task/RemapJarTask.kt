package xyz.wagyourtail.unimined.remap.task

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.work.DisableCachingByDefault
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.tasks.Jar
import xyz.wagyourtail.unimined.api.access.AccessModel
import xyz.wagyourtail.unimined.api.mapping.MappingBundle
import xyz.wagyourtail.unimined.api.mapping.MappingData
import xyz.wagyourtail.unimined.api.mapping.SerializedMappingData
import xyz.wagyourtail.unimined.api.task.ProducesArtifacts
import xyz.wagyourtail.unimined.api.util.MavenCoords
import xyz.wagyourtail.unimined.api.util.reportProblem
import xyz.wagyourtail.unimined.remap.NestedJarEntrySpec
import xyz.wagyourtail.unimined.remap.internal.steps.NestedJarsAppender
import xyz.wagyourtail.unimined.remap.internal.pipeline.PipelineRunner
import xyz.wagyourtail.unimined.remap.internal.pipeline.RuntimeRemapSpec
import xyz.wagyourtail.unimined.remap.spi.RemapSurface
import xyz.wagyourtail.unimined.remap.spi.StepSpec

/**
 * Builds the production artifact directly: the task *is* a [Jar] whose
 * spec mirrors the development jar's (`rootSpec.with(jar.rootSpec)` +
 * `manifest.from(jar.manifest)` — wired by the registration site), so it
 * depends on the jar's **inputs** (classes, resources) rather than on
 * the `jar` task's output the way 1.x `remapJar` did.
 *
 * [copy] assembles the mirrored contents to a scratch jar, then runs
 * the declared [RemapSurface.JAR] step pipeline dev→prod over it into
 * [archiveFile].
 */
@DisableCachingByDefault
abstract class RemapJarTask : Jar(), ProducesArtifacts {

    /** Service injection — problem reporting at execution must not
     *  touch `project` (configuration-cache contract). */
    @get:javax.inject.Inject
    abstract val objects: org.gradle.api.model.ObjectFactory

    /** The surface whose pipeline this task runs — JAR for binaries,
     *  SOURCES for `remapSourcesJar`. */
    @get:Input
    abstract val surface: Property<RemapSurface>

    /** The declared pipeline steps — wire via `remap.pipelineSteps(env, JAR)`. */
    @get:Nested
    abstract val stepSpecs: ListProperty<StepSpec>

    @get:Input
    abstract val sourceNamespace: Property<String>

    @get:Input
    abstract val targetNamespace: Property<String>

    /** Classpath entries for steps that declare
     *  [xyz.wagyourtail.unimined.remap.spi.RemapStepType.needsClasspath]. */
    @get:InputFiles
    @get:Classpath
    abstract val remapClasspath: ConfigurableFileCollection

    /**
     * Serialized mapping bundle input — the configuration-cache-safe way
     * to feed resolved mappings to `needsMappingTree` steps. Accepts either
     * a [SerializedMappingData] zip or a legacy row [MappingBundle].
     * Mutually exclusive with [mappingData]; the file wins when both are set.
     */
    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mappingFile: RegularFileProperty

    /**
     * Resolved mapping data as a live object — programmatic alternative to
     * [mappingFile]. `@Internal`: arbitrary `MappingData` impls are not
     * configuration-cache serializable, so prefer [mappingFile].
     */
    @get:Internal
    abstract val mappingData: Property<MappingData>

    /**
     * Serialized [AccessModel] — the merged AW/AT/CT rules of the remap
     * batch, fed to `needsAccessModel` steps as the analysis overlay.
     * Text input keeps the fingerprint content-addressed without a task
     * dependency; absent means no overlay.
     */
    @get:Optional
    @get:Input
    abstract val accessModel: Property<String>

    /** Post-remap packaging lint of the emitted production jar —
     *  dangling AW/mixin/nested-jar/icon paths, missing
     *  entrypoint/main classes, wrong namespace marker. Conventions to
     *  `remap.checks.jarLint` at the wiring site; unset means
     *  [xyz.wagyourtail.unimined.api.spec.CheckLevel.ERROR]. */
    @get:Optional
    @get:Input
    abstract val jarLint: Property<xyz.wagyourtail.unimined.api.spec.CheckLevel>

    /**
     * Resolved `include`-bucket jars bound for the production artifact —
     * embedded after the pipeline, before lint, so packaging checks
     * validate the appended entries. Build-dep tracked via the wiring
     * site's [ConfigurableFileCollection] projection; per-jar
     * coordinates/metadata live on [nestedJarEntries].
     */
    @get:InputFiles
    @get:Classpath
    abstract val nestedJars: ConfigurableFileCollection

    /** Per-jar JiJ rows (file + coords + version range) — resolved from
     *  the env's `include` configuration. */
    @get:Nested
    abstract val nestedJarEntries: ListProperty<NestedJarEntrySpec>

    /** `fabric`|`jarjar` — absent when the env's loader nests no jars;
     *  any [nestedJarEntries] then fail the task. */
    @get:Optional
    @get:Input
    abstract val nestedJarsFormat: Property<String>

    /** Rewrite embedded jars (STORED inner for `fabric`, epoch +
     *  sorted); `false` copies them verbatim. */
    @get:Optional
    @get:Input
    abstract val nestedJarsRecompress: Property<Boolean>

    /** Compression snapshot applied to the output jar in a post-pipeline
     *  rewrite — the packaging layer cascades its project-wide spec onto
     *  the environment channel and production wiring forwards it here;
     *  the default (plain deflate) skips the rewrite pass entirely. */
    @get:Optional
    @get:Input
    abstract val compression: Property<xyz.wagyourtail.unimined.api.util.CompressionSnapshot>

    /** Loader metadata filename carrying the nested-jar list
     *  (`fabric.mod.json`/`quilt.mod.json`); absent skips metadata
     *  updates. */
    @get:Optional
    @get:Input
    abstract val nestedJarsMetadataFile: Property<String>

    /** The metadata key listing embedded jars (`jars`,
     *  `quilt_loader.jars`). */
    @get:Optional
    @get:Input
    abstract val nestedJarsKey: Property<String>

    override val artifacts: Map<String, Provider<RegularFile>>
        get() = mapOf("jar" to archiveFile)

    @TaskAction
    public override fun copy() {
        val jarFile = archiveFile.get()
        // assemble the mirrored spec straight into the archive, then
        // remap it in place — steps already support input == output
        // (the dev pipeline does the same for the MC artifact)
        super.copy()

        val mappings = mappingFile.orNull
            ?.let { SerializedMappingData.readEither(it.asFile.toPath()) }
            ?: mappingData.orNull

        PipelineRunner.run(
            input = jarFile.asFile.toPath(),
            output = jarFile.asFile.toPath(),
            surface = surface.get(),
            stepSpecs = stepSpecs.get(),
            spec = RuntimeRemapSpec(
                sourceNamespace.get(),
                targetNamespace.get(),
                remapClasspath.files.map({ it.toPath() })
            ),
            mappings = mappings,
            classpath = remapClasspath.files.map { it.toPath() },
            workDir = temporaryDir.toPath(),
            logger = xyz.wagyourtail.unimined.api.util.uniminedLogger(logger),
            host = path,
            accessModel = accessModel.orNull?.let(AccessModel::parse)
        )

        val jarPath = jarFile.asFile.toPath()
        if (surface.get() == RemapSurface.JAR) {
            // JiJ embed — post-pipeline so embedded jars ride the
            // namespace the pipeline just produced; pre-lint so the
            // packaging checks see the appended entries. Identity
            // environments never reach here (remapJar is skipped) —
            // ProductionJarWiring hangs the same appender off the
            // plain `Jar` task there instead.
            NestedJarsAppender.append(
                    jarPath,
                    nestedJarEntries.getOrElse(emptyList()).map { s ->
                        NestedJarsAppender.Input(
                            s.jar.get().asFile.toPath(),
                            s.coords.orNull?.let(::MavenCoords),
                            s.versionRange.orNull,
                            s.fmlModType.orNull,
                            s.obfuscated.orNull
                        )
                    },
                    nestedJarsFormat.orNull,
                    nestedJarsRecompress.getOrElse(true),
                    nestedJarsMetadataFile.orNull,
                    nestedJarsKey.orNull,
                    targetNamespace.get()
                )
                .forEach {
                    xyz.wagyourtail.unimined.api.util.UniminedProblems.report(
                        logger, objects, "nested-jars", it)
                }
            stampAndLintProductionJar(
                jarPath, targetNamespace.get(),
                jarLint.getOrElse(
                    xyz.wagyourtail.unimined.api.spec.CheckLevel.ERROR
                ),
                objects, logger, path
            )
            // packaging-cascade compression — post-everything rewrite so
            // lint sees the pre-compression layout and JiJ embedding has
            // already appended its entries
            compression.orNull?.let {
                xyz.wagyourtail.unimined.api.util.ZipCompression
                    .rewriteJarInPlace(jarPath.toFile(), it)
            }
        } else {
            // sources/other surfaces: still self-describing via the
            // marker, but metadata/class checks don't apply
            xyz.wagyourtail.unimined.remap.internal.JarLint
                .stampNamespace(jarPath, targetNamespace.get())
        }
    }

}
