package xyz.wagyourtail.unimined.minecraft.internal.env

import org.gradle.api.tasks.SourceSet
import xyz.wagyourtail.unimined.api.util.afterDslEval
import xyz.wagyourtail.unimined.api.util.failProblem
import xyz.wagyourtail.unimined.api.environment.CompositionEdge
import xyz.wagyourtail.unimined.api.environment.CompositionEdgeKind
import xyz.wagyourtail.unimined.api.environment.EnvironmentReference
import xyz.wagyourtail.unimined.api.environment.EnvironmentSection
import xyz.wagyourtail.unimined.minecraft.CombinePackaging
import xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension
import xyz.wagyourtail.unimined.api.environment.EnvironmentCopyRegistry
import xyz.wagyourtail.unimined.api.environment.EnvironmentCopyRequest

/**
 * Env-inheritance sink for [MinecraftEnvironment] — owns the
 * `copyFrom`/`combineWith` bookkeeping (which refs were declared,
 * which sourceSet outputs are already wired) plus the composition
 * wiring that lands a source env's output on this env's classpaths.
 * The public DSL verbs stay on the environment as thin delegates.
 */
internal class EnvironmentInheritance(private val env: MinecraftEnvironment) {

    private val project = env.project

    /** Environments whose source-set output is composed into this one. */
    val references = linkedSetOf<EnvironmentReference>()
    private val wiredOutputReferences = mutableSetOf<EnvironmentReference>()

    /** Typed composition edges — parallel to [references] while the
     *  read paths migrate. Keyed by source reference; the first
     *  declared kind wins (a user explicit compose edge the implicit
     *  parent then skips stays COMPOSE — taking manual control means
     *  exactly that), sections union across repeat declarations,
     *  packaging mode last-wins mirroring [packagingModes]. */
    val edges = linkedMapOf<EnvironmentReference, CompositionEdge>()

    /** Raw DSL packaging-mode strings per combine edge — absent means
     *  the shadow default. Kept as strings so validation stays lazy:
     *  the parse (and its valid-values/not-implemented failures) fires
     *  at the point of use — the post-DSL validation pass and the
     *  packaged-output resolution — never at assignment. */
    val packagingModes = linkedMapOf<EnvironmentReference, String>()

    /** Post-DSL validation pass installs once per env — it reads the
     *  final mode map after every combineWith declaration has run. */
    private var packagingValidationInstalled = false

    /** Sources this env copied VERSION from — checked at bind so
     *  pinned-mismatching envs error instead of silently inheriting
     *  version-sensitive sections. */
    val versionCopySources = linkedSetOf<EnvironmentReference>()

    /** Set by [MinecraftEnvironment.bindSourceSet] — sources declared
     *  after bind wire immediately instead of waiting for the bind-time
     *  sweep. */
    var boundSourceSet: SourceSet? = null

    fun copySections(
        source: EnvironmentReference,
        sections: Set<EnvironmentSection>,
        requireHandlers: Boolean,
        compile: Boolean = true
    ) {
        checkSelfReference(source)
        // Plain-source-set composition is content-only: config sections
        // are environment concepts (a plain java sourceset has no
        // version/loader/mappings/remap surface), and config sharing
        // across plain content rides ordinary build conventions — the
        // baritone-validated separation. A sourceset that exists with
        // no env backing skips section copying entirely; references
        // resolving to nothing at all keep the downstream failures.
        val sourceProject = if (source.projectPath == project.path) {
            project
        } else {
            project.project(source.projectPath)
        }
        val plainTarget = sourceProject.extensions
            .findByType(org.gradle.api.tasks.SourceSetContainer::class.java)
            ?.findByName(source.environmentId) != null && envOrNull(source) == null
        if (plainTarget) return
        if (EnvironmentSection.VERSION in sections)
            versionCopySources.add(source)
        EnvironmentCopyRegistry.record(
            project,
            EnvironmentCopyRequest(
                source = source,
                target = EnvironmentReference(project.path, env.environmentId),
                sections = sections,
                explicitSections = requireHandlers,
                compile = compile
            ),
            requireHandlers
        )
    }

    fun combineWith(
        source: EnvironmentReference,
        sections: Set<EnvironmentSection>,
        requireHandlers: Boolean,
        packaging: String? = null,
        kind: CompositionEdgeKind = CompositionEdgeKind.COMPOSE,
        compile: Boolean = true,
        runtime: Boolean = true
    ) {
        checkSelfReference(source)
        copySections(source, sections, requireHandlers, compile)
        if (packaging != null) {
            // last explicit declaration wins — the wiring reads the
            // map lazily, so even a post-bind redeclare lands; a
            // redeclare carrying no mode leaves the existing one alone
            packagingModes[source] = packaging
            installPackagingValidation()
        }
        recordEdge(source, kind, compile = compile, runtime = runtime,
            sections = sections, packaging = packaging)
    }

    /** Record an explicit compose edge. Unlike [combineWith] no config
     *  sections copy by default — compose is content topology; config
     *  inheritance rides membership. Explicitly supplied sections still
     *  copy (with requireHandlers semantics — the user asked for them
     *  by name). */
    fun composeEdge(
        source: EnvironmentReference,
        compile: Boolean,
        runtime: Boolean,
        sections: Set<EnvironmentSection>? = null,
        packaging: String? = null,
        checks: String? = null,
        transitive: Boolean = true
    ) {
        checkSelfReference(source)
        if (!sections.isNullOrEmpty()) copySections(source, sections, true, compile)
        recordEdge(source, CompositionEdgeKind.COMPOSE, compile, runtime,
            sections, packaging, checks, transitive)
    }

    private fun recordEdge(
        source: EnvironmentReference,
        kind: CompositionEdgeKind,
        compile: Boolean,
        runtime: Boolean,
        sections: Set<EnvironmentSection>?,
        packaging: String?,
        checks: String? = null,
        transitive: Boolean = true
    ) {
        edges.merge(source, CompositionEdge(
            source = source,
            kind = kind,
            compile = compile,
            runtime = runtime,
            sections = sections,
            packaging = packaging,
            checks = checks,
            transitive = transitive
        )) { existing, incoming ->
            existing.copy(
                compile = existing.compile || incoming.compile,
                runtime = existing.runtime || incoming.runtime,
                sections = (existing.sections.orEmpty() + incoming.sections.orEmpty())
                    .ifEmpty { null },
                packaging = incoming.packaging ?: existing.packaging,
                checks = incoming.checks ?: existing.checks,
                // an explicit non-transitive redeclare wins over an
                // earlier default — opt-out is meaningful only if it
                // can cut a previously-recorded chain
                transitive = incoming.transitive && existing.transitive
            )
        }
        if (references.add(source)) {
            boundSourceSet?.let { wireSourceOutput(source, it) }
        }
    }

    /** Validate every declared edge mode once the project's DSL is
     *  final — surfaces invalid strings and not-implemented modes at
     *  configuration time even when the artifact never assembles
     *  (e.g. on the `main` env, whose jar never embeds combined
     *  output). Post-evaluation declarations miss this pass but hit
     *  the same validation lazily when the packaged view resolves. */
    private fun installPackagingValidation() {
        if (packagingValidationInstalled) return
        packagingValidationInstalled = true
        project.afterDslEval {
            packagingModes.forEach { (source, raw) ->
                validatePackagingMode(source, raw)
            }
        }
    }

    /** Parse [raw] into its [CombinePackaging] — the single validation
     *  point shared by the post-DSL pass and the lazy packaged-output
     *  resolution. Unknown values fail listing the valid DSL spellings;
     *  [CombinePackaging.JAR_IN_JAR] parses but hard-errors as
     *  unimplemented — there is no valid use of the mode yet. */
    internal fun validatePackagingMode(
        source: EnvironmentReference,
        raw: String
    ): CombinePackaging {
        val parsed = CombinePackaging.parse(raw) ?: project.failProblem(
            "env/combine-packaging",
            "unimined: environment '${env.environmentId}' — unknown " +
                "combineWith packaging mode \"$raw\" for " +
                "'${source.projectPath}:${source.environmentId}'",
            "expected one of: ${CombinePackaging.DSL_NAMES.joinToString()}"
        )
        if (parsed == CombinePackaging.JAR_IN_JAR) project.failProblem(
            "env/combine-packaging-jarinjar",
            "unimined: environment '${env.environmentId}' — combineWith " +
                "packaging mode \"jarinjar\" for " +
                "'${source.projectPath}:${source.environmentId}' is not " +
                "yet implemented",
            "use \"shadow\" (embed flat in the artifact — the default) " +
                "or \"none\" (compose classpaths only); jar-in-jar " +
                "nesting ships in a future release"
        )
        return parsed
    }

    private fun checkSelfReference(source: EnvironmentReference) {
        if (source.projectPath == project.path && source.environmentId == env.environmentId) {
            project.failProblem(
                "env/self-copy",
                "Minecraft environment '${env.environmentId}' cannot " +
                    "copy or combine with itself"
            )
        }
    }

    fun wireSourceOutput(source: EnvironmentReference, target: SourceSet = boundSourceSet!!) {
        if (!wiredOutputReferences.add(source)) return
        // Edge flags gate which classpaths the composition lands on.
        // Legacy combineWith/implicit-parent edges record true/true —
        // the historical unconditional behavior; compose edges carry
        // explicit flags. An absent edge record means the edge predates
        // typed tracking (impossible in practice) — default to the
        // legacy full composition.
        val edge = edges[source]
        val shareCompile = edge?.compile ?: true
        val shareRuntime = edge?.runtime ?: true
        // the source env's COMBINED output, not just its own
        // sourceSet's — composition is transitive by default (a gametest
        // env combining `fabric` must also see `main`, which `fabric`
        // itself combines) unless the edge opts out with
        // `transitive = false` — then only the source's own output
        // composes. combinedOutputs resolves lazily, so sources wired
        // after this call still land.
        val transitive = edge?.transitive ?: true
        val output = project.files().apply {
            from(project.provider { sourceSet(source).output })
            if (transitive) {
                from(project.provider {
                    // plain source sets compose nothing themselves — no
                    // transitive output exists without an env behind the ref
                    envOrNull(source)?.combinedOutputs ?: project.files()
                })
            }
        }
        // Gradle 9 marks resolvable compile/runtime classpaths non-declarable.
        // Adding the output to compileOnly+runtimeOnly places it on both
        // classpaths without mutating the resolvable configurations directly.
        // Compile gets classesDirs only — resources on the compile
        // classpath would pull processResources (and anything it
        // consumes, e.g. generateModMetadata → aux-env compile tasks)
        // into the compile graph and can cycle; runtime keeps the full
        // output so resources (fmj etc.) still ship.
        if (shareCompile) {
            project.dependencies.add(
                target.compileOnlyConfigurationName,
                project.files(project.provider { sourceSet(source).output.classesDirs })
            )
        }
        if (!shareRuntime) return
        project.dependencies.add(target.runtimeOnlyConfigurationName, output)
        env.combinedOutputs.from(output)
        env.combinedSources.from(project.provider { sourceSet(source).allSource })
        env.combinedSourceDirs.from(project.provider {
            sourceSet(source).allSource.srcDirs
        })

        // Access declarations share the combine edge independently of
        // output packaging. These are live collection links: the source
        // env's resource auto-discovery runs post-DSL, and transitive
        // edges resolve through the source collection as it is populated.
        // Generated docs deliberately do not ride this channel — semantic
        // `access { }` rules are re-emitted by each child in its own
        // consumed format (see effectiveAccessSpecs), so forwarding the
        // parent's generated file would duplicate them.
        // The link providers land unconditionally — they exist for the
        // edge, not because anything was declared — so they are tracked
        // as composition machinery: declaration-state consumers
        // (`validate<Env>Access` registration) must not read the bare
        // provider entries as the env's own access declarations.
        val awLink = project.provider {
            envOrNull(source)?.accessWideners ?: project.files()
        }
        val atLink = project.provider {
            envOrNull(source)?.accessTransformers ?: project.files()
        }
        env.compositionAccessEntries.add(awLink)
        env.compositionAccessEntries.add(atLink)
        env.accessWideners.from(awLink)
        env.accessTransformers.from(atLink)
        env.consumedAccessDocs.from(project.provider {
            envOrNull(source)?.consumedAccessDocs ?: project.files()
        })

        // packaged-artifact view — parallel to the classpath
        // composition above but gated on the edge's packaging mode:
        // shadow edges contribute the source's own output plus the
        // source's OWN packaged view recursively (a mode propagates
        // through combine chains — shadowing an env embeds exactly
        // what that env itself ships); none edges compose the
        // classpaths only. The mode string parses inside the provider
        // so validation fires at resolution — after the final mode
        // map settles — not at the combineWith call. When every edge
        // is shadow (the default) this view resolves identically to
        // combinedOutputs.
        env.packagedCombinedOutputs.from(project.provider {
            when (validatePackagingMode(source, packagingModes[source] ?: "shadow")) {
                CombinePackaging.SHADOW -> project.files().apply {
                    from(project.provider { sourceSet(source).output })
                    if (transitive) {
                        from(project.provider {
                            envOrNull(source)?.packagedCombinedOutputs ?: project.files()
                        })
                    }
                }
                CombinePackaging.NONE -> project.files()
                CombinePackaging.JAR_IN_JAR -> error(
                    "validatePackagingMode hard-errors jarinjar — unreachable")
            }
        })
    }

    /** Null-safe environment resolution — composition targets may be
     *  plain source sets (baritone's `api`/`launch` shape): content
     *  composition still wires, but env-only extras (transitive
     *  composition, access mirrors) simply don't apply. Evaluated
     *  lazily inside providers so envs declared after the edge resolve
     *  correctly at resolution time. */
    internal fun envOrNull(source: EnvironmentReference): MinecraftEnvironment? {
        val sourceProject = if (source.projectPath == project.path) {
            project
        } else {
            project.project(source.projectPath)
        }
        return sourceProject.extensions.findByType(MinecraftExtension::class.java)
            ?.environments?.findByName(source.environmentId)
    }

    private fun sourceSet(source: EnvironmentReference): SourceSet {
        val sourceProject = if (source.projectPath == project.path) {
            project
        } else {
            project.project(source.projectPath)
        }
        val sourceSets = sourceProject.extensions.findByType(
            org.gradle.api.tasks.SourceSetContainer::class.java
        ) ?: project.failProblem(
            "env/source-sets-missing",
            "Cannot combine '${project.path}:${env.environmentId}' with " +
                    "'${source.projectPath}:${source.environmentId}': the source " +
                    "project has no Java source sets"
        )
        return sourceSets.getByName(source.environmentId)
    }
}
