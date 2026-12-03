package xyz.wagyourtail.unimined.publish

import xyz.wagyourtail.unimined.api.util.callDelegate
import groovy.lang.DelegatesTo
import org.gradle.api.Action
import org.gradle.api.provider.Property

/**
 * `uniminedPublish { }` DSL — controls which source-set/loader
 * environment artifacts become publishable components.
 *
 * ```kotlin
 * uniminedPublish {
 *     javaPublication()        // opt-in ordinary `java` component
 *     environment("main") { coordinate("com.example", "my-mod") }
 * }
 * ```
 */
abstract class PublishExtension @javax.inject.Inject constructor(
    objects: org.gradle.api.model.ObjectFactory
) {

    /**
     * Also publish the ordinary `components.java` component — off by
     * default (plan §11: never auto-publish `components.java`). Only
     * takes effect when [mavenPublications] is enabled.
     */
    abstract val javaPublication: Property<Boolean>

    /** Opt-in the ordinary Java publication. */
    fun javaPublication() = javaPublication.set(true)

    /**
     * Create `MavenPublication`s for the environment components via
     * Gradle's `maven-publish` plugin — on by default. Set false to
     * keep the components without any Maven publication plumbing
     * (e.g. ModPublisher-only builds):
     *
     * ```kotlin
     * uniminedPublish { mavenPublications.set(false) }
     * ```
     */
    abstract val mavenPublications: Property<Boolean>

    /**
     * Upload-platform (ModPublisher-type) artifact selection. Pinned
     * defaults: a declared merge assembly (chimera/mergedEra/forgix
     * loader-merge, enumerated from the packaging inventory) is the
     * upload artifact when one exists; otherwise the per-environment
     * production jars. Maven publishing is unaffected — it always
     * rides per-environment artifacts.
     */
    val uploads: UploadsSpec = objects.newInstance(UploadsSpec::class.java)

    /** Configure upload-platform artifact selection. */
    fun uploads(action: Action<UploadsSpec>) = action.execute(uploads)

    /** Groovy DSL overload for [uploads]. */
    fun uploads(
        @DelegatesTo(value = UploadsSpec::class, strategy = groovy.lang.Closure.DELEGATE_FIRST)
        action: groovy.lang.Closure<*>
    ) {
        uploads(Action<UploadsSpec> {
            action.delegate = it
            action.resolveStrategy = groovy.lang.Closure.DELEGATE_FIRST
            action.callDelegate()
        })
    }

    /**
     * Maven publication selection overrides. The pinned default always
     * stands — maven rides per-environment components and packaging
     * assemblies never reach it — unless individual assemblies are
     * explicitly opted in here:
     *
     * ```kotlin
     * uniminedPublish {
     *     maven {
     *         assembly("chimeraJar") {
     *             artifactId = "example-chimera"
     *         }
     *     }
     * }
     * ```
     */
    val maven: MavenSpec = objects.newInstance(MavenSpec::class.java)

    /** Configure maven publication selection. */
    fun maven(action: Action<MavenSpec>) = action.execute(maven)

    /** Groovy DSL overload for [maven]. */
    fun maven(
        @DelegatesTo(value = MavenSpec::class, strategy = groovy.lang.Closure.DELEGATE_FIRST)
        action: groovy.lang.Closure<*>
    ) {
        maven(Action<MavenSpec> {
            action.delegate = it
            action.resolveStrategy = groovy.lang.Closure.DELEGATE_FIRST
            action.callDelegate()
        })
    }

    /** Maven selection settings — assembly opt-ins keyed by packaging
     *  output name (`chimeraJar`, `mergedEraJar`, `mergeLoaderJars`). */
    abstract class MavenSpec {
        /** Opted-in assemblies, keyed by packaging output name. */
        val assemblies = linkedMapOf<String, AssemblyPublication>()

        /** Opt a packaging assembly into maven publication. */
        fun assembly(name: String, action: Action<AssemblyPublication>) {
            assemblies.getOrPut(name) { AssemblyPublication(name) }
                .also { action.execute(it) }
        }

        /** Groovy DSL overload. */
        fun assembly(
            name: String,
            @DelegatesTo(AssemblyPublication::class) action: groovy.lang.Closure<*>
        ) {
            assembly(name, Action {
                action.delegate = it
                action.resolveStrategy = groovy.lang.Closure.DELEGATE_FIRST
                action.callDelegate()
            })
        }

        /** Per-assembly publication coordinates — nulls default to the
         *  project group/version and `<project>-<kind>` artifactId. */
        class AssemblyPublication(val name: String) {
            var groupId: String? = null
            var artifactId: String? = null
            var version: String? = null
        }
    }

    /** Upload-platform selection settings. */
    abstract class UploadsSpec {
        /** Upload merge assemblies when declared (default true). Set
         *  false to upload per-environment production jars even when
         *  an assembly exists. */
        abstract val useAssemblies: Property<Boolean>
    }

    /**
     * Per-environment publication settings — artifactId/groupId and
     * adapter-specific options accumulate here; adapters read them at
     * `afterEvaluate`/execution.
     */
    fun environment(name: String, action: Action<EnvironmentPublication>) {
        environments.getOrPut(name) { EnvironmentPublication(name) }
            .also { action.execute(it) }
    }

    /** Per-environment publication settings, keyed by environment id. */
    val environments =
        linkedMapOf<String, EnvironmentPublication>()

    /** Groovy DSL overload. */
    fun environment(
        name: String,
        @DelegatesTo(EnvironmentPublication::class) action: groovy.lang.Closure<*>
    ) {
        environment(name, Action {
            action.delegate = it
            action.resolveStrategy = groovy.lang.Closure.DELEGATE_FIRST
            action.callDelegate()
        })
    }

    /**
     * Publication settings for one environment — coordinates plus the
     * publishable-variant selection (dev, production, data files).
     */
    class EnvironmentPublication(val name: String) {
        var groupId: String? = null
        var artifactId: String? = null
        var version: String? = null

        /** Publish the environment's dev (mapped) jar as a variant. */
        var publishDev: Boolean = true

        /** Publish the environment's production (remapped) jar. */
        var publishProduction: Boolean = true

        /** Publish mod-support data files (AW/AT/II/mapping exports). */
        var publishDataFiles: Boolean = true
    }

}
