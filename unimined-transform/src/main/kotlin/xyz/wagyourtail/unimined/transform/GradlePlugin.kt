package xyz.wagyourtail.unimined.transform

import org.gradle.api.Plugin
import org.gradle.api.Project
import xyz.wagyourtail.unimined.api.util.afterDslEval
import xyz.wagyourtail.unimined.api.util.uniminedAdopt
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension
import xyz.wagyourtail.unimined.transform.internal.wiring.EnvironmentClasspathWiring
import xyz.wagyourtail.unimined.transform.loader.LoaderDescriptor
import xyz.wagyourtail.unimined.transform.loader.LoaderRegistry
import xyz.wagyourtail.unimined.api.util.Perf

/**
 * Plugin id `xyz.wagyourtail.unimined.transform`.
 */
class GradlePlugin : Plugin<Project> {

    override fun apply(target: Project) {
        Perf.syncFrom(target)
        target.extensions.create("uniminedTransform", TransformExtension::class.java, target)
        target.uniminedAdopt("transform", TransformExtension::class.java)
        target.pluginManager.withPlugin("xyz.wagyourtail.unimined") {
            target.uniminedAdopt("transform", TransformExtension::class.java)
        }

        target.pluginManager.withPlugin("xyz.wagyourtail.unimined.minecraft") {
            target.pluginManager.withPlugin("xyz.wagyourtail.unimined.remap") {
                val minecraft = target.extensions.getByType(MinecraftExtension::class.java)
                minecraft.onEnvironmentBound { environment, sourceSet ->
                    val spec = target.extensions
                        .getByType(TransformExtension::class.java)
                        .sourceSet(environment.environmentId)
                    // attach the env's transform spec as a named
                    // extension — Groovy `minecraft { transform { } }`
                    // delegates to it; Kotlin gets the `transform`
                    // extension fn (LoaderEnvDsl)
                    if (environment.extensions.findByName("transform") == null) {
                        environment.extensions.add("transform", spec)
                    }
                    // loader attribution for run-contribution
                    // inheritance — reads lazily, so `loader(...)`
                    // declarations and LOADER-section conventions
                    // resolve by the time runs materialize
                    spec.runContributionLoaderProbe = {
                        environment.loaderSpec.orNull?.name
                    }
                    EnvironmentClasspathWiring.wire(target, environment, sourceSet)
                }
                // lazy per-loader transform apply — the loader's
                // `LoaderDescriptor.transformPlugin` declares the family
                // transform (e.g. forge); the frontend only stacks the
                // core hosts, so the family plugin must be applied once
                // an env declares the loader. `loaderSpec` isn't set
                // until the `minecraft {}` DSL runs, so evaluate after
                // the project configures — the applied plugin's own
                // `onEnvironmentBound` replays bound environments.
                target.afterDslEval {
                    val selectedDescriptors =
                        linkedMapOf<String, LoaderDescriptor>()
                    for (environment in minecraft.environments) {
                        // loaderSpecs carries merged multi-loader envs'
                        // secondaries too — every declared loader's
                        // family transform applies (deduped by
                        // pluginManager), not just the primary's
                        for (spec in environment.loaderSpecs) {
                            val descriptor = LoaderRegistry.resolveBuiltin(spec.name)
                                ?: throw org.gradle.api.GradleException(
                                    "unimined: unknown loader '${spec.name}' in " +
                                    "environment '${environment.environmentId}' — " +
                                    "check the loader(...) name spelling"
                                )
                            val product = environment.product.get()
                            if (!descriptor.supportsProduct(product)) {
                                throw org.gradle.api.GradleException(
                                    "unimined: loader '${spec.name}' does not " +
                                            "support product '$product' " +
                                            "(env '${environment.environmentId}') — " +
                                            "supported: " +
                                            (descriptor.supportedProducts
                                                ?.joinToString(", ")
                                                ?: xyz.wagyourtail.unimined.api.spec
                                                    .ProductSpec.PRODUCT_NATIVE)
                                )
                            }
                            selectedDescriptors.putIfAbsent(descriptor.id, descriptor)
                        }
                    }
                    // Register only the repositories owned by loaders the
                    // project actually selected, after the build script's
                    // own `repositories {}` blocks. Family transforms must
                    // not preload their whole loader catalog: unrelated
                    // artifact-only or unreliable feeds otherwise become
                    // part of every resolution and can fail foreign
                    // dependencies before the user's repositories answer.
                    // Registration must precede the family-transform
                    // applies below: applying a plugin replays bound
                    // environments synchronously, and forge/jarmod-era
                    // wiring forces loader-artifact resolution inside
                    // `afterDslEval` — which runs *immediately* when the
                    // project is already evaluated (plugin applied from
                    // this very hook). Repos registered after the apply
                    // would be missing from that first resolution.
                    selectedDescriptors.values.flatMap { it.repos }.toSet()
                        .forEach { repo -> repo.registerOn(target.repositories) }
                    for (descriptor in selectedDescriptors.values) {
                        descriptor.transformPlugin
                            ?.let { target.pluginManager.apply(it) }
                    }
                }
            }
        }
    }

}
