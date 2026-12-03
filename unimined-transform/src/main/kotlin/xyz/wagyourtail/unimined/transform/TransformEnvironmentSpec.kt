package xyz.wagyourtail.unimined.transform

import xyz.wagyourtail.unimined.api.util.NoGroovyTwin
import xyz.wagyourtail.unimined.api.util.afterDslEval

import groovy.lang.Closure
import groovy.lang.DelegatesTo
import org.gradle.api.Action
import org.gradle.api.logging.Logging
import xyz.wagyourtail.unimined.api.util.UniminedProblems
import xyz.wagyourtail.unimined.api.util.delegatingTo
import org.gradle.api.model.ObjectFactory
import xyz.wagyourtail.unimined.transform.step.StepTypeRegistry
import xyz.wagyourtail.unimined.transform.feature.FeatureRegistry
import xyz.wagyourtail.unimined.transform.step.PipelineStepSpec
import xyz.wagyourtail.unimined.api.environment.EnvironmentReference
import xyz.wagyourtail.unimined.api.spec.RunConfigSpec
import xyz.wagyourtail.unimined.transform.processor.JarProcessor
import xyz.wagyourtail.unimined.transform.spi.MinecraftTransformer
import xyz.wagyourtail.unimined.transform.spi.TransformerClaim
import xyz.wagyourtail.unimined.transform.spi.TransformerRegistry
import xyz.wagyourtail.unimined.transform.spi.TransformDecorator
import xyz.wagyourtail.unimined.remap.RemapExtension
import xyz.wagyourtail.unimined.remap.spi.DeferredStepContribution
import java.nio.file.Path

/**
 * The ordered transformer and decorator registrations for one Minecraft
 * source-set environment.
 */
class TransformEnvironmentSpec internal constructor(
    /** Stable source-set/environment id. */
    val environmentId: String,
    private val projectPath: String,
    private val objects: ObjectFactory
) {

    private companion object {
        val LOGGER = Logging.getLogger(TransformEnvironmentSpec::class.java)
    }

    private fun failCycle(key: String): Nothing =
        UniminedProblems.fail(LOGGER, objects,
            "transform/inheritance-cycle",
            "cyclic Unimined transform inheritance involving $key")

    /** Declared step pipeline — `pipeline { binpatches { } … }`.
     *  Empty for environments driven by [transformers] (the monolith
     *  path still resolves while modules port to declared steps). */
    val pipeline = objects.newInstance(PipelineSpec::class.java, StepTypeRegistry(), objects, PipelinePresetRegistry())

    /** `pipeline { }` DSL verb. */
    fun pipeline(action: Action<in PipelineSpec>) {
        action.execute(pipeline)
    }

    /** Groovy DSL overload — `pipeline { binpatches { } }`. */
    fun pipeline(
        @DelegatesTo(value = PipelineSpec::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = action.delegatingTo(pipeline)

    /** Jar-in-jar packaging knobs — `nestedJars { recompress.set(false) }`;
     *  the env's `include` dependency bucket feeds it. The embed format
     *  follows the env's loader unless [NestedJarsSpec.format] or a
     *  `features { nestedJars("…") }` binding overrides it. */
    val nestedJars = objects.newInstance(NestedJarsSpec::class.java)

    /** `nestedJars { }` DSL verb. */
    fun nestedJars(action: Action<in NestedJarsSpec>) {
        action.execute(nestedJars)
    }

    /** Groovy DSL overload — `nestedJars { recompress.set(false) }`. */
    fun nestedJars(
        @DelegatesTo(value = NestedJarsSpec::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = action.delegatingTo(nestedJars)

    /** Declare a capability binding — `binding("nestedJars", "jarjar")`;
     *  top-level alias for `features.binding(...)` so env-side
     *  `loader(n, v) { }` closures reach it without a `features { }`
     *  nest. */
    fun binding(key: String, value: String? = null) =
        features.binding(key, value)

    /** Declared capability bindings — `features { nestedJars("jarjar") }`. */
    val features = FeaturesSpec(FeatureRegistry())

    /** `features { }` DSL verb. */
    fun features(action: Action<in FeaturesSpec>) {
        action.execute(features)
    }

    /** Groovy DSL overload — `features { nestedJars("jarjar") }`. */
    fun features(
        @DelegatesTo(value = FeaturesSpec::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = action.delegatingTo(features)

    /** Declared transformers in execution order. */
    val transformers: MutableList<MinecraftTransformer> = mutableListOf()

    /** Cross-cutting decorators in application order. */
    val decorators: MutableList<TransformDecorator> = mutableListOf()

    /**
     * Run-config adjustments applied after all declared transformers —
     * contributed by loader plugins that wire run behavior without a full
     * transform task (e.g. fabric swapping the launch main class).
     */
    val runMutators: MutableList<Action<RunConfigSpec>> = mutableListOf()

    /**
     * Mutators applied to the registered run *task* after spec-level
     * [runMutators] — for actions needing task state (e.g. runDirectory
     * for copying files into the run dir), which the spec cannot see.
     */
    val runTaskMutators: MutableList<Action<org.gradle.api.Task>> = mutableListOf()

    /**
     * Mutators applied to the `prepare<run>` task — staging that must
     * materialize *before* the run task executes (run-dir contents,
     * mod staging, dyn-lib copies). The prepare task carries the same
     * `runDirectory` property, so mutators shape it identically.
     */
    val prepareTaskMutators: MutableList<Action<org.gradle.api.Task>> = mutableListOf()

    /**
     * Run identity + the materialized run/`test*` task provider,
     * handed to [runTaskContributions] once the task registers — the
     * config-time surface for contributions that need run state
     * (name/prod/type) *and* the task (register aux tasks,
     * `dependsOn`), which neither [runMutators] (spec-only,
     * execution-time) nor [runTaskMutators] (task-only, inside the
     * creation context where task registration is forbidden) can
     * express. Mutate the task via `task.configure { }`.
     */
    class RunTaskContext(
        val name: String,
        val prod: Boolean,
        val type: String,
        /** Id of the environment the run belongs to — contributions
         *  inherited across envs compose, so a pass may fire for a run
         *  owned by a different env; ownership-keyed decisions (e.g.
         *  whether the run is an installer-era production launch)
         *  must read this, never the registering env */
        val environmentId: String,
        val task: org.gradle.api.tasks.TaskProvider<out org.gradle.api.Task>,
        private val lazyJvmArgSink:
                (org.gradle.api.provider.Provider<String>) -> Unit,
        private val lazyJvmArgsSink:
                (org.gradle.api.provider.Provider<out Iterable<String>>) -> Unit =
            {},
        private val lazyProgramArgsSink:
                (org.gradle.api.provider.Provider<out Iterable<String>>) -> Unit =
            {}
    ) {

        /**
         * Append a JVM arg whose value resolves at the task's
         * *execution* — unlike `runMutators` spec values, which the
         * `mutated` provider snapshots into the configuration cache at
         * STORE time (so they can't read task-produced files), this
         * provider is stored verbatim and queried when the launch
         * command assembles. It may therefore read outputs of tasks
         * [task] depends on (e.g. forge's `write*RunClasspath` file).
         * Keep the provider serializable — `providers.fileContents` /
         * task-`flatMap` chains; `project.provider { }` lambdas
         * evaluate at store and defeat the point.
         */
        fun lazyJvmArg(arg: org.gradle.api.provider.Provider<String>) =
            lazyJvmArgSink(arg)

        /** List-valued twin of [lazyJvmArg] — one provider carrying
         *  the whole arg list, for execution-time sources whose arity
         *  is unknown at configuration (an installed version json's
         *  jvm args). Same serializability contract. */
        fun lazyJvmArgs(args: org.gradle.api.provider.Provider<out Iterable<String>>) =
            lazyJvmArgsSink(args)

        /** Execution-lazy program args — the [lazyJvmArg] contract
         *  applied to the game's argument list. Exists for launch
         *  shapes materialized by depended-on tasks (forge's
         *  installer-era production json). */
        fun lazyProgramArgs(args: org.gradle.api.provider.Provider<out Iterable<String>>) =
            lazyProgramArgsSink(args)
    }

    /**
     * Contributions fired once per materialized run task
     * (`run<Name>` and the junit `test<Name>` variant) at task
     * registration — e.g. forge's `WriteRunClasspath` writer task.
     * Compose like [runMutators]: inherited before local.
     */
    val runTaskContributions: MutableList<Action<RunTaskContext>> =
        mutableListOf()

    /**
     * [JarProcessor][xyz.wagyourtail.unimined.transform.processor.JarProcessor]
     * declarations in execution order — their specs run over the
     * dev-Minecraft artifact via the `jar-processors` pipeline step, and
     * any `processMappings` halves through the environment's mapping
     * enrichment.
     */
    val jarProcessors: MutableList<JarProcessor> = mutableListOf()

    /**
     * Loader-supplied spec-context factory — fabric installs an
     * fmj-aware [JarProcessor.ModJarInfo] so processors can read
     * `custom` metadata keys. `null` = file-only mod infos.
     */
    @set:NoGroovyTwin("loader-supplied wiring hook — not a DSL verb")
    var jarProcessorSpecContext: ((String, List<Path>) -> JarProcessor.SpecContext)? = null

    /**
     * Embedded-classpath artifacts the contributing transform declares
     * for this env (`BundledResourceChannel.materialize` turns each
     * into a file dep) — provider-facing channel for payload jars
     * with no maven home (FG1's `/fmllibs/` set).
     */
    val bundledResources: MutableList<BundledResource> = mutableListOf()

    private val inheritedEnvironments =
        linkedMapOf<EnvironmentReference, () -> TransformEnvironmentSpec>()

    /**
     * Loader-name probe for run-contribution inheritance filtering —
     * installed by environment binding (the transform plugin's
     * `onEnvironmentBound` hook), returns the env's primary loader
     * name at query time, `null` when the env is loaderless.
     *
     * Loader wirings register their run contributions on their own
     * environment's spec and self-gate on that env's loader, so every
     * contribution is attributed to the registering env's primary
     * loader. When another env inherits the spec chain, an inherited
     * contribution applies only when the launched env's loader is the
     * one that registered it — otherwise a per-loader env combining a
     * multi-loader `main` would also run `main`'s other loaders'
     * shaping (fabric's `-Dfabric.development` on a forge run).
     * Contributions from a *loaderless* origin carry no attribution —
     * they are the cross-cutting/user channel and pass through.
     * `null` probe (uninstalled — detached specs outside a bound
     * project) falls back to the legacy unfiltered composition.
     */
    internal var runContributionLoaderProbe: (() -> String?)? = null

    /** Add a transformer to this environment's pipeline. */
    fun transformer(transformer: MinecraftTransformer) {
        transformers.add(transformer)
    }

    /** Add a decorator to this environment's Minecraft artifact. */
    fun decorator(decorator: TransformDecorator) {
        decorators.add(decorator)
    }

    internal fun inheritFrom(
        source: EnvironmentReference,
        environment: () -> TransformEnvironmentSpec
    ) {
        inheritedEnvironments[source] = environment
    }

    /**
     * The environments this one inherits transforms from — the 2.0
     * `combineWith` analog. Exposed for run mutators that need
     * group attribution (e.g. forge `MOD_CLASSES`).
     */
    fun inheritedEnvironmentReferences(): Set<EnvironmentReference> =
        inheritedEnvironments.keys.toSet()

    /**
     * Transformers are inherited as a section, not appended to an explicitly
     * configured target pipeline. This lets `copyFrom(...)` supply a neutral
     * common pipeline while a later loader transform still replaces it.
     */
    /** Selection-context factory — env wiring installs a
     *  [TransformerClaim.TransformerEnvContext] so a registry claim
     *  (`custom`'s fallback) can build a transform for envs that
     *  declare no explicit transformer. */
    internal var transformerClaimContext:
            (() -> TransformerClaim.TransformerEnvContext)? = null

    /** Registry claims resolve through — plugins may register
     *  additional claims programmatically (ServiceLoader builtins
     *  still apply via [TransformerRegistry.builtins]). */
    val transformerRegistry = TransformerRegistry()

    /**
     * Install the claim context — called by environment wiring that
     * knows the env's loader descriptor (resolved lazily at selection
     * time, so `loader(...)` may be declared after this installs).
     */
    @xyz.wagyourtail.unimined.api.util.NoGroovyTwin(
        "wiring seam — env binding installs the claim context; never " +
                "called from build scripts"
    )
    fun installClaimContext(
        project: org.gradle.api.Project,
        descriptor: () -> xyz.wagyourtail.unimined.transform.loader.LoaderDescriptor?,
        minecraft: () -> xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment? = { null }
    ) {
        transformerClaimContext = {
            object : TransformerClaim.TransformerEnvContext {
                override val project = project
                override val descriptor = descriptor()
                override val env = this@TransformEnvironmentSpec
                override val minecraft = minecraft()
            }
        }
        // a loader-specific context replaces the rowless default —
        // allow the correct claim to contribute even if an earlier
        // context object was installed first. Evaluation is post-DSL:
        // `loader(...)` commonly lands inside the env configuration
        // action after the binding callback installs this context
        contributedClaim = null
        contributedFamily = null
        project.afterDslEval {
            contributeTransformerClaim()
        }
    }

    private var contributedClaim: TransformerClaim? = null
    private var contributedFamily: String? = null

    /**
     * Run the selected claim's production-facing [TransformerClaim.contribute]
     * once per claimed family. The legacy transformer-task pipeline is no
     * longer the only consumer of claim metadata (`nestedJars` feeds
     * production repacking), so environment binding invokes this post-DSL;
     * [effectiveTransformers] and production feature consumers invoke the
     * same path. Family is tracked because post-evaluation env construction
     * can otherwise probe the rowless fallback before `loader(...)` runs.
     */
    internal fun contributeTransformerClaim(): TransformerClaim? {
        val ctx = transformerClaimContext?.invoke() ?: return null
        val family = ctx.descriptor?.family
        if (contributedClaim != null && contributedFamily == family) {
            return contributedClaim
        }
        val claim = transformerRegistry.selectClaim(ctx) ?: return null
        claim.contribute(ctx)
        contributedClaim = claim
        contributedFamily = family
        return claim
    }

    internal fun effectiveTransformers(
        visiting: MutableSet<String> = mutableSetOf()
    ): List<MinecraftTransformer> {
        if (transformers.isNotEmpty()) return transformers
        val key = "$projectPath:$environmentId"
        if (!visiting.add(key)) {
            failCycle(key)
        }
        try {
            for (resolver in inheritedEnvironments.values.reversed()) {
                val inherited = resolver().effectiveTransformers(visiting)
                if (inherited.isNotEmpty()) return inherited
            }
            // no explicit or inherited transform — let registry claims
            // resolve (`custom` wins envs no bundled transform claims).
            // Contribution is idempotent and shared with production
            // environment wiring; transformer instantiation remains
            // confined to this legacy pipeline path
            transformerClaimContext?.invoke()?.let { ctx ->
                contributeTransformerClaim()?.transformer(ctx)
            }?.let { return listOf(it) }
            return emptyList()
        } finally {
            visiting.remove(key)
        }
    }

    /** Decorators compose: inherited decorators run before local decorators. */
    internal fun effectiveDecorators(
        visiting: MutableSet<String> = mutableSetOf()
    ): List<TransformDecorator> {
        val key = "$projectPath:$environmentId"
        if (!visiting.add(key)) {
            failCycle(key)
        }
        try {
            return inheritedEnvironments.values.flatMap { resolver ->
                resolver().effectiveDecorators(visiting)
            } + decorators
        } finally {
            visiting.remove(key)
        }
    }

    /**
     * Whether an inherited run contribution registered on [origin]'s
     * spec applies to this (the launched) environment — see
     * [runContributionLoaderProbe] for the attribution rule: own
     * contributions always apply; inherited ones apply when the
     * origin is loaderless (cross-cutting) or its primary loader
     * matches this env's. The launched env wires its own loader's
     * contributions directly, so filtering inherited mismatches never
     * loses shaping the env actually needs.
     */
    private fun runContributionApplies(origin: TransformEnvironmentSpec): Boolean {
        if (origin === this) return true
        val originProbe = origin.runContributionLoaderProbe
        val ownProbe = runContributionLoaderProbe
        // probes uninstalled on either side (detached specs — tests or
        // projects without the transform wiring) — legacy composition
        if (originProbe == null || ownProbe == null) return true
        val originLoader = originProbe() ?: return true
        return originLoader == ownProbe()
    }

    /** Recursive attribution walk — every contribution paired with the
     *  spec that registered it, inherited-before-local order. */
    private fun <T> attributedRunContributions(
        visiting: MutableSet<String>,
        select: TransformEnvironmentSpec.() -> List<T>
    ): List<Pair<TransformEnvironmentSpec, T>> {
        val key = "$projectPath:$environmentId"
        if (!visiting.add(key)) {
            failCycle(key)
        }
        try {
            return inheritedEnvironments.values.flatMap { resolver ->
                resolver().attributedRunContributions(visiting, select)
            } + select(this).map { this to it }
        } finally {
            visiting.remove(key)
        }
    }

    /** Run-contribution composition shared by the four channels:
     *  inherited-before-local like decorators, with inherited items
     *  filtered by [runContributionApplies]. */
    private fun <T> effectiveRunContributions(
        visiting: MutableSet<String>,
        select: TransformEnvironmentSpec.() -> List<T>
    ): List<T> {
        return inheritedEnvironments.values.flatMap { resolver ->
            resolver().attributedRunContributions(visiting, select)
        }.filter { (origin, _) ->
            runContributionApplies(origin)
        }.map { it.second } + select(this)
    }

    /** Run mutators compose like decorators: inherited before local,
     *  filtered by loader attribution — see [runContributionLoaderProbe]. */
    fun effectiveRunMutators(
        visiting: MutableSet<String> = mutableSetOf()
    ): List<Action<RunConfigSpec>> =
        effectiveRunContributions(visiting) { runMutators }

    /** Run task mutators compose like [effectiveRunMutators]. */
    fun effectiveRunTaskMutators(
        visiting: MutableSet<String> = mutableSetOf()
    ): List<Action<org.gradle.api.Task>> =
        effectiveRunContributions(visiting) { runTaskMutators }

    /** Run task contributions compose like [effectiveRunMutators]. */
    fun effectiveRunTaskContributions(
        visiting: MutableSet<String> = mutableSetOf()
    ): List<Action<RunTaskContext>> =
        effectiveRunContributions(visiting) { runTaskContributions }

    /** Prepare task mutators compose like [effectiveRunTaskMutators]. */
    fun effectivePrepareTaskMutators(
        visiting: MutableSet<String> = mutableSetOf()
    ): List<Action<org.gradle.api.Task>> =
        effectiveRunContributions(visiting) { prepareTaskMutators }

    /** Jar processors compose like decorators: inherited before local,
     *  then declared-pipeline step contributions in realize() order. */
    internal fun effectiveJarProcessors(
        visiting: MutableSet<String> = mutableSetOf()
    ): List<JarProcessor> {
        val key = "$projectPath:$environmentId"
        if (!visiting.add(key)) {
            failCycle(key)
        }
        try {
            return inheritedEnvironments.values.flatMap { resolver ->
                resolver().effectiveJarProcessors(visiting)
            } + jarProcessors + pipelineJarProcessors() +
                    postPipelineJarProcessors
        } finally {
            visiting.remove(key)
        }
    }

    /**
     * Probe resolver for `select(key)` pipeline nodes — env wiring
     * (forge's artifact probe picks the era; a declared pin provides
     * `("era" -> "userdev")`-style results) installs a resolver that
     * maps probe keys to results. Unresolved keys return null —
     * selecting nothing, so a selector with no null-branch fails at
     * realization per [PipelineSpec.SelectorNode.branch].
     */
    @set:NoGroovyTwin("loader-supplied wiring hook — not a DSL verb")
    var probeResolver: ((String) -> String?)? = null

    /**
     * Loader-bound named artifact sets surfaced through
     * `JarProcessor.SpecContext.envArtifacts` — e.g.
     * `"jarmod:merge"` → the loader's resolved merge-input jars.
     * Lambdas evaluate at spec-build time (inside deferred
     * providers), so they may back lazy artifact resolution.
     */
    val envArtifactBindings = mutableMapOf<String, () -> List<Path>>()

    /**
     * Jar processors that run **after** declared-pipeline step
     * contributions — for loader wiring that must patch the merged
     * output (e.g. the FG1 checksum patch needs the forge zip's
     * `CoreFMLLibraries` already merged in). Registered eagerly like
     * [jarProcessors], flattened last in [effectiveJarProcessors].
     */
    val postPipelineJarProcessors = mutableListOf<JarProcessor>()

    private var declaredApplied = false

    /**
     * Push this env's declared `pipeline { }` onto its execution
     * channels — `stepSpecs()`/`transformSteps()` contributions ride
     * the remap env's deferred provider (evaluated at pipeline
     * materialization, so `select()` probes never resolve at
     * configuration time); inline `execute()` glue runs eagerly in
     * declaration order (it is config-time wiring — the widened
     * [PipelineSpec.PipelineExecutionScope] exists precisely for it).
     * Idempotent and claim-agnostic: every path that can consume the
     * declared pipeline (claim selection, env post-wiring) calls
     * this; the first call wins.
     */
    internal fun applyDeclaredPipeline(
        project: org.gradle.api.Project,
        environment: xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment?
    ) {
        if (declaredApplied) return
        declaredApplied = true
        // inline glue first — declaration order; it may mutate the
        // wiring the deferred contributions later read
        val scope = object : PipelineSpec.PipelineExecutionScope {
            override val environmentId = this@TransformEnvironmentSpec.environmentId
            override val project = project
            override val env = this@TransformEnvironmentSpec
            override val minecraft = environment
        }
        pipeline.inlineActions.forEach { it.action.execute(scope) }
        project.extensions
            .findByType(RemapExtension::class.java)
            ?.sourceSet(environmentId)
            ?.contributeDeferredSteps(project.provider {
                pipeline.realizeAll { key -> probeResolver?.invoke(key) }
                    .filterIsInstance<PipelineSpec.DeclaredStep>()
                    .flatMap { step ->
                        val spec = step.spec as? PipelineStepSpec
                            ?: return@flatMap emptyList()
                        spec.stepSpecs().map { c ->
                            DeferredStepContribution(
                                c.surface, c.spec, c.pre, c.scope
                            )
                        } + spec.transformSteps().map { c ->
                            DeferredStepContribution(
                                c.surface,
                                FunctionalStepSpec(
                                    step.id, c.step,
                                    // named env inputs → resolved
                                    // bindings (deferred eval point)
                                    c.inputBindings.mapValues { (_, n) ->
                                        envArtifactBindings[n]
                                            ?.invoke().orEmpty()
                                            .map { it.toFile() }
                                    }
                                ),
                                c.pre, c.scope
                            )
                        }
                    }
            })
    }

    /**
     * Declared `pipeline { }` steps contributing jar processors via
     * [xyz.wagyourtail.unimined.transform.step.PipelineStepSpec], in
     * topological/registration order. Selector keys resolve through
     * [probeResolver].
     */
    private fun pipelineJarProcessors(): List<JarProcessor> =
        pipeline.realize { key -> probeResolver?.invoke(key) }
            .flatMap { (it.spec as? PipelineStepSpec)?.jarProcessors() ?: emptyList() }

    /**
     * The effective spec-context factory — nearest declaration wins,
     * since the loader wiring that installs it also installs the
     * processors consuming its metadata.
     */
    internal fun effectiveJarProcessorSpecContext(
        visiting: MutableSet<String> = mutableSetOf()
    ): ((String, List<Path>) -> JarProcessor.SpecContext)? {
        jarProcessorSpecContext?.let { return it }
        val key = "$projectPath:$environmentId"
        if (!visiting.add(key)) {
            failCycle(key)
        }
        try {
            for (resolver in inheritedEnvironments.values.reversed()) {
                resolver().effectiveJarProcessorSpecContext(visiting)?.let { return it }
            }
            return null
        } finally {
            visiting.remove(key)
        }
    }

}
