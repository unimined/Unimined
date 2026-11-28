package xyz.wagyourtail.unimined.minecraft.internal.env

import xyz.wagyourtail.unimined.api.spec.CheckLevel
import xyz.wagyourtail.unimined.api.util.failProblem
import xyz.wagyourtail.unimined.api.util.strictCheck
import xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension

/**
 * Cross-environment `combineWith` validation for [MinecraftExtension] —
 * version, loader, and dev-namespace compatibility between a combined
 * environment and its sources, plus cycle rejection. Lives on the
 * extension (not the environment) because the checks span project
 * boundaries: a source reference can point at another project's env.
 */
internal class CombinationValidation(private val ext: MinecraftExtension) {

    private val project = ext.project

    /** Reentrancy guard — validation can recurse through source refs
     *  that resolve a target env's spec chain; a target already
     *  mid-validation contributes no new constraints. */
    private val validatingCombinations = ThreadLocal<MutableSet<String>>()

    /** Validate version, loader, and dev-namespace compatibility for
     *  combined outputs. The mismatch checks ride
     *  [MinecraftChecksSpec.combination] (1.x `footgunChecks`' scope);
     *  cycle rejection is unconditional — a cyclic chain can't
     *  resolve at all. */
    fun validate(environment: MinecraftEnvironment) {
        if (environment.combinedWith.isEmpty()) return
        val targetKey = "${project.path}:${environment.environmentId}"
        val validating = validatingCombinations.get() ?: mutableSetOf<String>().also {
            validatingCombinations.set(it)
        }
        if (!validating.add(targetKey)) return
        try {
            rejectCombinationCycles(environment, linkedSetOf(targetKey))
            // OFF skips the mismatch checks without resolving either
            // side's version/namespace — the namespace probe can
            // compose mapping trees
            val level = ext.checks.combination.get()
            if (level == CheckLevel.OFF) return
            for (sourceReference in environment.combinedWith) {
                // Mismatch checks apply to ad-hoc composition only.
                // MEMBERSHIP/AUX edges are structural: a `common` unit
                // stitching eras intends its members' versions, loaders,
                // and namespaces to differ — that is the union-mod shape,
                // not a mistake. Membership version flow is convention-
                // based, so a mismatch requires the member to pin its own
                // version explicitly — intentional by construction.
                val edge = environment.inheritance.edges[sourceReference]
                val kind = edge?.kind
                    ?: xyz.wagyourtail.unimined.api.environment.CompositionEdgeKind.COMPOSE
                if (kind != xyz.wagyourtail.unimined.api.environment.CompositionEdgeKind.COMPOSE) {
                    // compile-stitching membership across versions is the
                    // shape that broke era compiles in the Omnilook2 tracer:
                    // DEPENDENCIES-section inheritance leaks the root's
                    // dependency surface onto era compile classpaths, where
                    // classpath-order shadowing corrupts era-mapped symbol
                    // resolution. Same-version families (client/server,
                    // datagen splits) stitch identical content and are fine
                    // — only an explicitly pinned version divergence is
                    // suspect, and only when compile stitching is live
                    if (kind == xyz.wagyourtail.unimined.api.environment.CompositionEdgeKind.MEMBERSHIP &&
                        edge?.compile != false) {
                        val memberSource = envOrNull(sourceReference)
                        val memberVersion = memberSource?.version?.orNull
                        val unitVersion = environment.version.orNull
                        if (memberVersion != null && unitVersion != null &&
                            memberVersion != unitVersion) {
                            project.strictCheck(
                                CheckLevel.WARN,
                                "env/membership-compile-span",
                                "unimined: environment '${project.path}:${environment.environmentId}' " +
                                        "compile-stitches '${sourceReference.projectPath}:${sourceReference.environmentId}' " +
                                        "across Minecraft versions ($unitVersion != $memberVersion) — " +
                                        "dependency-surface leakage can shadow era-mapped symbols"
                            )
                        }
                    }
                    continue
                }
                // per-edge checks override the global level — curated
                // cross-era composition opts out here because era
                // siblings genuinely differ; a bad string fails naming
                // the valid values
                val edgeLevel = edge?.checks?.let { raw ->
                    try {
                        CheckLevel.valueOf(raw.uppercase())
                    } catch (e: IllegalArgumentException) {
                        project.failProblem(
                            "env/compose-checks",
                            "unimined: environment '${environment.environmentId}' — " +
                                "unknown compose checks level \"$raw\" for " +
                                "'${sourceReference.projectPath}:${sourceReference.environmentId}'",
                            "expected one of: off, warn, error"
                        )
                    }
                } ?: level
                if (edgeLevel == CheckLevel.OFF) continue
                // plain-source-set composition targets carry no
                // version/loader/namespace semantics — the checks are
                // environment concepts and don't apply
                val source = envOrNull(sourceReference) ?: continue
                // unset on either side = no constraint — an implicit
                // parent (often unconfigured `main`) must not hard-fail
                // the check; matches checkVersionConflicts + the loader
                // guard below
                val sourceVersion = source.version.orNull
                val targetVersion = environment.version.orNull
                if (sourceVersion != null && targetVersion != null &&
                    sourceVersion != targetVersion) {
                    project.strictCheck(
                        edgeLevel,
                        "env/combination-version",
                        "Cannot combine '${project.path}:${environment.environmentId}' " +
                                "with '${sourceReference.projectPath}:${sourceReference.environmentId}': " +
                                "Minecraft versions differ ($targetVersion != $sourceVersion)"
                    )
                }

                val targetLoader = environment.loaderSpec.orNull?.name
                // merged multi-loader sources declare several loaders —
                // a per-loader env may combine from them when its own
                // loader is among the source's
                val sourceLoaders = source.loaderSpecs.map { it.name }
                if (targetLoader != null && sourceLoaders.isNotEmpty() &&
                    targetLoader !in sourceLoaders) {
                    project.strictCheck(
                        edgeLevel,
                        "env/combination-loader",
                        "Cannot combine '${project.path}:${environment.environmentId}' " +
                                "with '${sourceReference.projectPath}:${sourceReference.environmentId}': " +
                                "loaders differ ('$targetLoader' is not among the " +
                                "source's loaders $sourceLoaders)"
                    )
                }

                val targetNamespace = devNamespace(project.path, environment.environmentId)
                val sourceNamespace = devNamespace(
                    sourceReference.projectPath,
                    sourceReference.environmentId
                )
                if (targetNamespace != null && sourceNamespace != null &&
                    targetNamespace != sourceNamespace
                ) {
                    project.strictCheck(
                        edgeLevel,
                        "env/combination-namespace",
                        "Cannot combine '${project.path}:${environment.environmentId}' " +
                                "with '${sourceReference.projectPath}:${sourceReference.environmentId}': " +
                                "dev namespaces differ ($targetNamespace != $sourceNamespace)",
                        "set the same devNamespace on both environments, " +
                                "or leave it unset to inherit the loader " +
                                "default"
                    )
                }
            }
        } finally {
            validating.remove(targetKey)
        }
    }

    private fun rejectCombinationCycles(
        environment: MinecraftEnvironment,
        path: LinkedHashSet<String>
    ) {
        for (sourceReference in environment.combinedWith) {
            val key = "${sourceReference.projectPath}:${sourceReference.environmentId}"
            if (!path.add(key)) {
                project.failProblem(
                    "env/combination-cycle",
                    "Cyclic Unimined source-set combination involving " +
                            path.joinToString(" -> ") + " -> " + key
                )
            }
            // plain source sets have no outgoing composition edges —
            // a cycle can't route through them
            envOrNull(sourceReference)?.let { rejectCombinationCycles(it, path) }
            path.remove(key)
        }
    }

    /** Null-safe cross-project env resolution — composition targets may
     *  be plain source sets, in which case env-scoped checks simply do
     *  not apply. */
    private fun envOrNull(
        reference: xyz.wagyourtail.unimined.api.environment.EnvironmentReference
    ): MinecraftEnvironment? {
        val sourceProject = if (reference.projectPath == project.path) {
            project
        } else {
            project.project(reference.projectPath)
        }
        return sourceProject.extensions.findByType(MinecraftExtension::class.java)
            ?.environments?.findByName(reference.environmentId)
    }

    private fun devNamespace(projectPath: String, environmentId: String): String? {
        val sourceProject = if (projectPath == project.path) {
            project
        } else {
            project.project(projectPath)
        }
        val extension = sourceProject.extensions.getByType(MinecraftExtension::class.java)
        // Product resolution must not re-enter mapping resolution:
        // `spec()` invokes this validation, while the derived dev
        // namespace's loader/mapping defaults can need product metadata
        // (`obfuscated`, auxiliary downloads). Mid-product-resolution
        // the derived value is unknowable — compare only an explicitly
        // declared value and defer the full derived check to the
        // mapping-resolution validation pass.
        if (extension.resolution.isResolvingProduct(environmentId)) {
            return extension.sourceSet(environmentId).devNamespace.orNull
        }
        // dev-ns resolves the composed mapping tree — when this check
        // runs inside the target env's own resolution (validate lives
        // inside resolvedMappingData), the re-entrant call short-
        // circuits to an empty view and callers fall back to the
        // provider's `official` tree — a false mismatch, not a
        // CircularEvaluationException. Mid-eval = unknown → no
        // constraint, matching the existing contract.
        if (extension.resolution.isResolving(environmentId)) return null
        return try {
            // named-aware dev ns — `namespaces.lastOrNull()` is order-
            // dependent: inherited/default mapping hops can reorder the
            // composed tree so `official` lands last even though the env
            // develops in `named` (gametest/datagen aux envs hit this).
            extension.devNamespace(environmentId).orNull
        } catch (e: org.gradle.internal.evaluation.CircularEvaluationException) {
            // resolving the mapping tree can re-enter this env's
            // provider chain (deferred sources read `obfuscated`,
            // which resolves spec() → validateCombinations → here).
            // Mid-eval = namespace unknown → no constraint; the check
            // still runs on the canonical spec() call path.
            null
        }
    }
}
