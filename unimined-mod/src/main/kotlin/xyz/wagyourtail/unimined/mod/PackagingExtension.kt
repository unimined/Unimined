package xyz.wagyourtail.unimined.mod

import groovy.lang.Closure
import groovy.lang.DelegatesTo
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.tasks.TaskProvider
import xyz.wagyourtail.unimined.api.spi.PackagingOutput
import xyz.wagyourtail.unimined.api.spi.PackagingSpi
import xyz.wagyourtail.unimined.api.util.CompressionSnapshot
import xyz.wagyourtail.unimined.api.util.callDelegate
import xyz.wagyourtail.unimined.api.util.delegatingTo
import xyz.wagyourtail.unimined.mod.internal.EraMergeWiring
import xyz.wagyourtail.unimined.mod.task.MergeEraJarsTask
import javax.inject.Inject

/**
 * The `packaging { }` extension (`unimined.packaging { }` on the
 * frontend) — artifact assemblies over environment outputs. Assemblies
 * exist because they are declared here: invoking a verb registers its
 * task, and the prod-run topology routing reads task existence as the
 * declaration signal.
 *
 * The era-merge models — [mergedEraJar] (single-loader multi-version)
 * and [chimeraJar] (multi-loader) — are alternative packaging models;
 * multiple assemblies can coexist in one project. The assembly specs
 * are shared with the legacy `mod { }` verbs, which deprecate-delegate
 * here, so configuration through either path lands in one model.
 *
 * Example:
 * ```
 * packaging {
 *     chimeraJar { }
 * }
 * ```
 */
abstract class PackagingExtension @Inject constructor(
    private val project: Project,
    objects: org.gradle.api.model.ObjectFactory
) : PackagingSpi {

    private val outputsInternal = linkedMapOf<String, PackagingOutput>()

    /** Live immutable view of the declared packaging outputs. */
    override val outputs: Map<String, PackagingOutput>
        get() = outputsInternal.toMap()

    override fun registerOutput(output: PackagingOutput) {
        outputsInternal[output.name] = output
    }

    override fun resolveProjectCompression(): CompressionSnapshot =
        compressionSpec.resolveOver(null)

    private val mod: ModExtension by lazy {
        project.extensions.getByType(ModExtension::class.java)
    }

    internal val compressionSpec: CompressionSpec =
        objects.newInstance(CompressionSpec::class.java)

    /**
     * The project-wide compression cascade — applies to everything the
     * packaging layer produces. Assemblies inherit by default and
     * refine rather than replace; an assembly opts out with
     * `inheritCompression = false`.
     */
    fun compression(action: Action<CompressionSpec>) {
        action.execute(compressionSpec)
    }

    /** Groovy DSL overload for [compression]. */
    fun compression(
        @DelegatesTo(value = CompressionSpec::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) {
        compression(Action<CompressionSpec> { action.delegatingTo(it) })
    }

    /**
     * Configure the single-loader multi-version merge artifact and attach
     * it to `assemble`. Returns the registered task for further
     * archive-property customization.
     */
    fun mergedEraJar(action: Action<EraMergeSpec>): TaskProvider<MergeEraJarsTask> {
        action.execute(mod.mergedEraJarSpec)
        EraMergeWiring.linkAssemble(project, EraMergeWiring.Flavor.MERGED_ERA)
        val task = EraMergeWiring.task(project, EraMergeWiring.Flavor.MERGED_ERA)
        registerOutput(PackagingOutput(
            "mergedEraJar", PackagingSpi.KIND_MERGED_ERA, null,
            task.flatMap(MergeEraJarsTask::archiveFile)
        ))
        return task
    }

    /** Groovy DSL overload for [mergedEraJar]. */
    fun mergedEraJar(
        @DelegatesTo(value = EraMergeSpec::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ): TaskProvider<MergeEraJarsTask> =
        mergedEraJar(Action<EraMergeSpec> { action.delegatingTo(it) })

    /**
     * Configure the multi-loader chimera artifact and attach it to
     * `assemble`. Returns the registered task for further archive-property
     * customization.
     */
    fun chimeraJar(action: Action<EraMergeSpec>): TaskProvider<MergeEraJarsTask> {
        action.execute(mod.chimeraJarSpec)
        EraMergeWiring.linkAssemble(project, EraMergeWiring.Flavor.CHIMERA)
        val task = EraMergeWiring.task(project, EraMergeWiring.Flavor.CHIMERA)
        registerOutput(PackagingOutput(
            "chimeraJar", PackagingSpi.KIND_CHIMERA, null,
            task.flatMap(MergeEraJarsTask::archiveFile)
        ))
        return task
    }

    /** Groovy DSL overload for [chimeraJar]. */
    fun chimeraJar(
        @DelegatesTo(value = EraMergeSpec::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ): TaskProvider<MergeEraJarsTask> =
        chimeraJar(Action<EraMergeSpec> { action.delegatingTo(it) })

}
