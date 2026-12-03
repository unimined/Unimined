package xyz.wagyourtail.unimined.remap.task

import org.gradle.work.DisableCachingByDefault
import org.gradle.api.DefaultTask

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import xyz.wagyourtail.unimined.api.access.AccessModel
import xyz.wagyourtail.unimined.api.util.failProblem
import xyz.wagyourtail.unimined.api.mapping.MappingBundle
import xyz.wagyourtail.unimined.api.mapping.MappingData
import xyz.wagyourtail.unimined.api.mapping.SerializedMappingData
import xyz.wagyourtail.unimined.remap.internal.NamespaceDetect
import xyz.wagyourtail.unimined.remap.internal.pipeline.PipelineRunner
import xyz.wagyourtail.unimined.remap.internal.pipeline.RuntimeRemapSpec
import xyz.wagyourtail.unimined.remap.spi.RemapSurface
import xyz.wagyourtail.unimined.remap.spi.StepSpec

/**
 * Runs one [RemapSurface]'s declared step pipeline over an artifact.
 *
 * The task captures *specs*, not engine impls: [stepSpecs] carries the
 * declared [StepSpec]s (serializable into the configuration cache), and a
 * fresh `RemapStepRegistry` rediscovers the impls via `ServiceLoader` at
 * execution time. The pipeline runs in the task action; engine-classpath
 * isolation (worker action) is a planned optimization, not a requirement.
 */
@DisableCachingByDefault
abstract class AbstractRemapTask : DefaultTask() {

    /** Service injection — problem reporting at execution must not
     *  touch `project` (configuration-cache contract). */
    @get:javax.inject.Inject
    abstract val objects: org.gradle.api.model.ObjectFactory

    /** The artifact to run the pipeline over. */
    @get:InputFile
    @get:Classpath
    abstract val inputArtifact: RegularFileProperty

    /** Where the final artifact is written. */
    @get:OutputFile
    abstract val outputArtifact: RegularFileProperty

    /** The surface whose pipeline this task runs — fixed per subclass. */
    @get:Input
    abstract val surface: Property<RemapSurface>

    /** The declared pipeline steps — wire via `remap.stepSpecs(surface)`. */
    @get:Nested
    abstract val stepSpecs: ListProperty<StepSpec>

    /**
     * Source namespace. Optional only for standalone artifact remaps —
     * when unset it is autodetected at execution from the input jar's
     * class names against the mapping tree (requires [mappingFile]/
     * [mappingData] carrying a `MappingTree` view).
     */
    @get:Optional
    @get:Input
    abstract val sourceNamespace: Property<String>

    /**
     * Target namespace. Optional only for standalone artifact remaps —
     * when unset it resolves to the single namespace remaining after the
     * source; ambiguity fails with an actionable error.
     */
    @get:Optional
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
     * [mappingFile] for callers that already hold one (e.g. in-build
     * orchestration). `@Internal`: arbitrary `MappingData` impls are not
     * configuration-cache serializable, so prefer [mappingFile].
     */
    /** Post-remap packaging lint of the emitted production jar —
     *  dangling AW/mixin/nested-jar/icon paths, missing
     *  entrypoint/main classes, wrong namespace marker. Unset means
     *  [xyz.wagyourtail.unimined.api.spec.CheckLevel.ERROR]. */
    @get:Optional
    @get:Input
    abstract val jarLint: Property<xyz.wagyourtail.unimined.api.spec.CheckLevel>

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

    @TaskAction
    fun runPipeline() {
        val mappings = mappingFile.orNull
            ?.let { SerializedMappingData.readEither(it.asFile.toPath()) }
            ?: mappingData.orNull

        var srcNs = sourceNamespace.orNull
        var tgtNs = targetNamespace.orNull
        if (srcNs == null || tgtNs == null) {
            // standalone remap: autodetect against the mapping tree
            val tree = mappings?.view(xyz.wagyourtail.unimined.mapping.MappingTree::class.java)
                ?: xyz.wagyourtail.unimined.api.util.UniminedProblems.fail(
                    logger, objects,
                    "remap/namespaces",
                    "unimined: $path: sourceNamespace/targetNamespace " +
                    "are required",
                    "the supplied mapping data has no MappingTree to " +
                    "autodetect namespaces from"
                )
            val detected = NamespaceDetect.detect(
                inputArtifact.get().asFile.toPath(), tree, srcNs, tgtNs
            )
            srcNs = detected.first
            tgtNs = detected.second
        }

        PipelineRunner.run(
            input = inputArtifact.get().asFile.toPath(),
            output = outputArtifact.get().asFile.toPath(),
            surface = surface.get(),
            stepSpecs = stepSpecs.get(),
            spec = RuntimeRemapSpec(
                srcNs,
                tgtNs,
                remapClasspath.files.map({ it.toPath() })
            ),
            mappings = mappings,
            classpath = remapClasspath.files.map { it.toPath() },
            workDir = temporaryDir.toPath(),
            logger = xyz.wagyourtail.unimined.api.util.uniminedLogger(logger),
            host = path,
            accessModel = accessModel.orNull?.let(AccessModel::parse)
        )

        val outPath = outputArtifact.get().asFile.toPath()
        if (surface.get() == RemapSurface.JAR) {
            stampAndLintProductionJar(
                outPath, tgtNs,
                jarLint.getOrElse(
                    xyz.wagyourtail.unimined.api.spec.CheckLevel.ERROR
                ),
                objects, logger, path
            )
        } else {
            xyz.wagyourtail.unimined.remap.internal.JarLint
                .stampNamespace(outPath, tgtNs)
        }
    }

}
