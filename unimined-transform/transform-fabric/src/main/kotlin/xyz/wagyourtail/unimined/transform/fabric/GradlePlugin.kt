package xyz.wagyourtail.unimined.transform.fabric

import org.gradle.api.Plugin
import org.gradle.api.Project
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension
import xyz.wagyourtail.unimined.transform.fabric.internal.FabricEnvironmentWiring

/**
 * Plugin id `xyz.wagyourtail.unimined.transform.fabric`.
 *
 * Loader-gated reference transform: contributes fabric-family mod-source
 * namespace defaults, then wires each bound environment's loader
 * dependency, intermediary mapping hop, access-widener pipeline steps,
 * and Knot launch main class — only when the environment declares a
 * fabric-family loader. Loader repositories are registered centrally by
 * the core transform plugin for the selected loaders.
 */
class GradlePlugin : Plugin<Project> {

    override fun apply(target: Project) {
        target.pluginManager.withPlugin("xyz.wagyourtail.unimined.minecraft") {
            val minecraft = target.extensions.getByType(MinecraftExtension::class.java)
            // every family descriptor publishes prod jars in its own
            // column (intermediary/legacyIntermediary/babricIntermediary/
            // calamus) — registering them all lets mod-source and
            // source-namespace resolution use the declared prod column
            // rather than the tree-sniffing heuristic
            xyz.wagyourtail.unimined.transform.loader.LoaderRegistry()
                .family("fabric").forEach { descriptor ->
                    minecraft.loaderModSourceNamespaces.putIfAbsent(
                        descriptor.id, listOf(descriptor.prodNamespace)
                    )
                }
            // loader repositories are registered centrally by the core
            // transform plugin after DSL evaluation, scoped to the loaders
            // actually selected by this project's environments
            target.pluginManager.withPlugin("xyz.wagyourtail.unimined.transform") {
                target.pluginManager.withPlugin("xyz.wagyourtail.unimined.remap") {
                    minecraft.onEnvironmentBound { environment, _ ->
                        val spec = target.extensions.getByType(
                        xyz.wagyourtail.unimined.transform.TransformExtension::class.java
                    ).sourceSet(environment.environmentId)
                    spec.installClaimContext(target, {
                        environment.loaderSpec.takeIf { it.isPresent }?.get()
                            ?.let { xyz.wagyourtail.unimined.transform.loader.LoaderRegistry().resolve(it.name) }
                    }, { environment })
                        FabricEnvironmentWiring.wire(target, environment)
                    }
                }
            }
        }
    }

}
