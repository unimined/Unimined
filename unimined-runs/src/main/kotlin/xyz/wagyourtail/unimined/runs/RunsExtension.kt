package xyz.wagyourtail.unimined.runs

import groovy.lang.Closure
import groovy.lang.DelegatesTo
import groovy.lang.MissingMethodException
import org.gradle.api.Action
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.Project
import org.gradle.api.model.ObjectFactory
import xyz.wagyourtail.unimined.api.util.callDelegate
import xyz.wagyourtail.unimined.api.util.delegatingTo
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension
import javax.inject.Inject

/**
 * The `runs { }` DSL: a container of named run configurations. Loader
 * plugins contribute their run types, and validity-aware post-DSL
 * backfill contributes environment defaults (`client`/`server` and
 * their prod variants where the env can launch them). Users can upsert
 * those defaults or add custom variants (`run` tasks materialize as
 * `run<Name>`).
 */
abstract class RunsExtension @Inject constructor(objects: ObjectFactory) {

    /** Master switch — `runs { enabled.set(false) }` disables every
     *  materialized run/prepare task (1.x task-level `enabled`
     *  parity). Per-run `enabled` conventions to this. */
    abstract val enabled: org.gradle.api.provider.Property<Boolean>

    /** All declared run configurations. */
    /** env a run was registered *for* — recorded eagerly at registration
     *  because `run.environment` conventions resolve in deferred order and
     *  a foreign env's wire pass would otherwise misread the "main"
     *  default as an intended binding. */
    internal val runEnvironments = mutableMapOf<String, String>()

    /** userdev type key a materialized run binds to — recorded eagerly
     *  alongside [runEnvironments] because container-realization
     *  callbacks can fire before a `register`ed run's configure action
     *  applies `type.set(...)`. */
    internal val runDeclaredTypes = mutableMapOf<String, String>()

    /**
     * The environment id a run actually launches through — the
     * `runEnvironments`/property binding, redirected through the
     * bound env's `splitClientEnvironment` marker when set: under
     * [MinecraftExtension.splitEnvironmentSourceSets] `main` carries
     * only the common (client∩server) intersection artifact and
     * cannot launch a client, so client-side runs bound to `main`
     * launch through the split `client` env (full client jar +
     * `main`'s output via the implicit-parent combine). Server-side
     * runs stay bound — the common jar is the server's view.
     * Returns `null` for runs no env has claimed yet. Public — IDE
     * emitters and adapters outside this module need the same
     * redirect to pick the env a run materializes on.
     */
    fun effectiveEnvironment(
        project: Project,
        run: RunConfig
    ): String? {
        val bound = runEnvironments[run.name] ?: run.environment.orNull
            ?: return null
        val minecraft = project.extensions
            .findByType(MinecraftExtension::class.java) ?: return bound
        val splitClient = minecraft.environments.findByName(bound)
            ?.splitClientEnvironment?.orNull ?: return bound
        return if (run.side.get() == RunSide.CLIENT) splitClient else bound
    }

    /**
     * Deferred `configFirst` actions per run name — applied ahead of
     * every other configuration action on the run (1.x `configFirst`
     * parity). Applied in declaration order among themselves.
     */
    internal val configFirstActions =
        mutableMapOf<String, MutableList<Action<RunConfig>>>()

    /** Leading entries of [configFirstActions] already applied to the
     *  realized element — guards against double application when a
     *  `configFirst` is declared after the run realized. */
    internal val configFirstApplied = mutableMapOf<String, Int>()

    /**
     * User upsert actions waiting for the run object they configure.
     * Actions are deliberately not attached to the lazy registration:
     * `runs.all` realizes registrations while the build script is still
     * evaluating, and applying user configuration there would put it
     * before the post-DSL default-run backfill. Draining this queue
     * after that backfill makes `runs { client { } }` observe the same
     * defaults whether it appears before or after `minecraft { }`.
     */
    internal val deferredRunConfigurations =
        mutableMapOf<String, MutableList<Action<RunConfig>>>()

    /** Configure [run] with [actions], then fold an explicit
     *  environment change into the eager binding map. Comparing before
     *  and after the whole action queue avoids mistaking the default
     *  convention for user intent; if the final value differs from the
     *  value the action started with, the difference came from the
     *  user's configuration. */
    private fun executeUserConfigurations(
        name: String,
        run: RunConfig,
        actions: List<Action<RunConfig>>
    ) {
        val before = run.environment.orNull
        var index = 0
        while (index < actions.size) {
            actions[index++].execute(run)
        }
        val after = run.environment.orNull
        if (after != before) {
            if (after == null) runEnvironments.remove(name)
            else runEnvironments[name] = after
        }
    }

    /**
     * Configure-or-declare implementation behind `named` and the named
     * run verbs. Existing runs configure immediately; absent runs are
     * registered lazily and their actions drain in declaration order
     * from [applyDeferredRunConfigurations], after default registrations
     * have supplied their conventions.
     */
    internal fun configureOrDeclare(name: String, action: Action<RunConfig>) {
        deferredRunConfigurations[name]?.let { pending ->
            pending += action
            return
        }
        val existing = runs.findByName(name)
        if (existing != null) {
            executeUserConfigurations(name, existing, listOf(action))
        } else {
            deferredRunConfigurations[name] = mutableListOf(action)
            // no configuration action here — see deferredRunConfigurations
            runs.register(name)
        }
    }

    /** Apply every queued upsert action in declaration order. Called
     *  once defaults have been backfilled at the end of DSL evaluation. */
    internal fun applyDeferredRunConfigurations() {
        // A user action may itself upsert another run; keep draining so
        // causally-discovered actions are not stranded on their lazy
        // registrations.
        while (deferredRunConfigurations.isNotEmpty()) {
            for (name in deferredRunConfigurations.keys.toList()) {
                val actions = deferredRunConfigurations.remove(name) ?: continue
                val run = runs.findByName(name) ?: continue
                executeUserConfigurations(name, run, actions)
            }
        }
    }

    /**
     * Default auth for every run — `runs { auth { microsoft() } }`
     * applies to all runs unless the run sets its own. Explicit
     * `run.auth`/`run.username` values always win; the env-level spec
     * is only a convention layer.
     */
    val auth: AuthSpec = objects.newInstance(AuthSpec::class.java)

    /** Configure the default [auth] applied to all runs. */
    fun auth(action: Action<AuthSpec>) = action.execute(auth)

    /** Groovy DSL overload — `runs { auth { microsoft() } }`. */
    fun auth(
        @DelegatesTo(value = AuthSpec::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = action.delegatingTo(auth)

    val runs: NamedDomainObjectContainer<RunConfig> =
        objects.domainObjectContainer(RunConfig::class.java)

    init {
        enabled.convention(true)
        runs.configureEach { rc ->
            // `configFirst` actions run ahead of all other config —
            // this is the container's first callback (registered in
            // init), so it beats user `configureEach`/`all` blocks
            // and the `named`/`create` action that realized the
            // element; runs already realized get their tail drained
            // in `configFirst` itself
            configFirstActions[rc.name]?.let { queue ->
                val applied = configFirstApplied[rc.name] ?: 0
                for (i in applied until queue.size) queue[i].execute(rc)
                configFirstApplied[rc.name] = queue.size
            }
            rc.enabled.convention(enabled)
            rc.type.convention(rc.name)
            rc.auth.kind.convention(auth.kind)
            // composite preserves the `username` back-compat bridge —
            // run.username > extension auth.username > AuthSpec's "Dev"
            rc.auth.username.convention(rc.username.orElse(auth.username))
            rc.auth.provider.convention(auth.provider)
        }
    }

    /**
     * Configure [name] ahead of all other configuration — 1.x
     * `configFirst` parity (the provider default-setup hook). The
     * action applies when the run realizes, before `named`/`create`
     * actions, user `configureEach`/`all` blocks, and this
     * extension's own conventions, so subsequently-declared
     * configuration can override what it sets. `configFirst` calls
     * run in declaration order among themselves; the run is created
     * if absent.
     *
     * Declare before other configuration of the run — a
     * `configFirst` issued after the run already realized applies
     * immediately (after the actions that already ran); unlike 1.x's
     * fully-deferred model it can't retroactively precede them.
     */
    fun configFirst(name: String, action: Action<RunConfig>) {
        val queue = configFirstActions.getOrPut(name) { mutableListOf() }
        queue.add(action)
        val rc = runs.maybeCreate(name)
        // element already realized → the configureEach drain won't
        // re-fire; apply the un-applied tail now
        val applied = configFirstApplied[name] ?: 0
        for (i in applied until queue.size) queue[i].execute(rc)
        configFirstApplied[name] = queue.size
    }

    /** Groovy DSL overload — `runs { configFirst("client") { ... } }`. */
    fun configFirst(
        name: String,
        @DelegatesTo(value = RunConfig::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = configFirst(name, Action { rc -> action.delegatingTo(rc) })

    /**
     * Configure a run by name — creates a lazy declaration if absent.
     * This is the upsert API: declaration order does not matter with
     * respect to environment default runs. Defaults land as conventions
     * first and the user action drains after them, so explicit values in
     * [action] win in either order. Use [create] for strict creation
     * that fails when the name already exists.
     */
    fun named(name: String, action: Action<RunConfig>) =
        configureOrDeclare(name, action)

    /** Groovy DSL overload — `runs { named("client") { ... } }`. */
    fun named(
        name: String,
        @DelegatesTo(value = RunConfig::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = configureOrDeclare(name, Action<RunConfig> { rc ->
        action.delegatingTo(rc)
    })

    /** Configure or declare the main environment's `client` run. */
    fun client(action: Action<RunConfig>) = named("client", action)

    /** Groovy DSL overload — `runs { client { ... } }`. */
    fun client(
        @DelegatesTo(value = RunConfig::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = named("client", action)

    /** Configure or declare the main environment's `server` run. */
    fun server(action: Action<RunConfig>) = named("server", action)

    /** Groovy DSL overload — `runs { server { ... } }`. */
    fun server(
        @DelegatesTo(value = RunConfig::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = named("server", action)

    /** Configure or declare the main environment's `prodClient` run. */
    fun prodClient(action: Action<RunConfig>) = named("prodClient", action)

    /** Groovy DSL overload — `runs { prodClient { ... } }`. */
    fun prodClient(
        @DelegatesTo(value = RunConfig::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = named("prodClient", action)

    /** Configure or declare the main environment's `prodServer` run. */
    fun prodServer(action: Action<RunConfig>) = named("prodServer", action)

    /** Groovy DSL overload — `runs { prodServer { ... } }`. */
    fun prodServer(
        @DelegatesTo(value = RunConfig::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = named("prodServer", action)

    /**
     * Groovy dynamic run verb — a closure call not resolved to a member
     * (`fabricClient { }`, `ciServer { }`) is the same upsert as
     * `named(name)`. Non-closure calls remain missing-method errors.
     * Kotlin is statically typed, so env-scoped/custom names use
     * `named("fabricClient") { }` there.
     */
    fun methodMissing(name: String, args: Any): Any? {
        val argArray = args as Array<*>
        if (argArray.size == 1 && argArray[0] is Closure<*>) {
            @Suppress("UNCHECKED_CAST")
            return named(name, argArray[0] as Closure<*>)
        }
        throw MissingMethodException(name, javaClass, argArray)
    }

    /** Declare a custom run configuration. */
    fun create(name: String, action: Action<RunConfig>) {
        action.execute(runs.create(name))
    }

    /** Groovy DSL overload — `runs { create("ci") { ... } }`. */
    fun create(
        name: String,
        @DelegatesTo(value = RunConfig::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = action.delegatingTo(runs.create(name))

    /** `runs { named(...) { ... } }` — configure the run container. */
    fun runs(action: Action<NamedDomainObjectContainer<RunConfig>>) =
        action.execute(runs)

    /** Groovy DSL overload — `runs { client { mainClass = 'x' } }`. */
    fun runs(
        @DelegatesTo(value = NamedDomainObjectContainer::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) {
        action.delegate = runs
        action.resolveStrategy = Closure.DELEGATE_FIRST
        action.callDelegate()
    }

}
