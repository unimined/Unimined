package xyz.wagyourtail.unimined.minecraft

import xyz.wagyourtail.unimined.api.util.failProblem
import xyz.wagyourtail.unimined.api.environment.EnvironmentCopyHandler
import xyz.wagyourtail.unimined.api.environment.EnvironmentCopyRequest
import xyz.wagyourtail.unimined.api.environment.EnvironmentSection

/** Copies Minecraft-owned sections between environments. */
internal class MinecraftEnvironmentCopyHandler(
    private val extension: MinecraftExtension
) : EnvironmentCopyHandler {

    override val sections: Set<EnvironmentSection> = setOf(
        EnvironmentSection.VERSION,
        EnvironmentSection.SIDE,
        EnvironmentSection.PROVIDER,
        EnvironmentSection.LOADER,
        EnvironmentSection.MAPPINGS,
        EnvironmentSection.DEPENDENCIES
    )

    override fun registerCopy(request: EnvironmentCopyRequest) {
        val requested = request.sections.intersect(sections)
        if (requested.isEmpty()) return
        val target = extension.sourceSet(request.target.environmentId)

        if (EnvironmentSection.VERSION in requested) {
            val sourceVersion = extension.project.provider {
                source(request).version.orNull
            }
            target.version.convention(sourceVersion)
            // inherit-from must not silently span mc versions: when the
            // target pinned its own version it has to agree with the
            // source's — checked once this project is configured
        }
        if (EnvironmentSection.SIDE in requested) {
            target.side.convention(extension.project.provider {
                source(request).side.orNull
            })
        }
        if (EnvironmentSection.PROVIDER in requested) {
            target.provider.convention(extension.project.provider {
                source(request).provider.orNull
            })
        }
        if (EnvironmentSection.LOADER in requested) {
            target.loaderSpec.convention(extension.project.provider {
                source(request).loaderSpec.orNull
            })
            // merged-env secondaries propagate with the primary: an
            // env combining/copying a multi-loader source sees its
            // non-primary loaders as compile-classpath secondaries
            // too. The ref is stored and resolved lazily in
            // `loaderSpecs` — the source's own loader(...) calls may
            // not have run at copy-registration time.
            target.inheritedLoaderSources += request.source
        }
        if (EnvironmentSection.MAPPINGS in requested) {
            // compile-independent edges skip mappings inheritance:
            // mapping sources determine the compile namespace, and
            // inheritSources *appends* — a union root's mapping stack
            // leaking into era members corrupts their namespace rather
            // than augmenting it (mapping stacks are atomic — the
            // baritone-validated rule). Compile independence includes
            // namespace independence.
            if (request.compile) {
                target.mappingsSpec.inheritSources { visiting ->
                    source(request).mappingsSpec.effectiveSources(visiting)
                }
            }
        }
        if (EnvironmentSection.DEPENDENCIES in requested) {
            wireDependencies(request, target)
        }
    }

    private fun wireDependencies(
        request: EnvironmentCopyRequest,
        target: MinecraftEnvironment
    ) {
        if (request.source.projectPath != request.target.projectPath) {
            if (!request.explicitSections) {
                // DEPENDENCIES rode the default copy/combine section
                // set across a project boundary — a documented no-op:
                // configurations cannot extend each other across
                // projects, so cross-project dependency sharing rides
                // ordinary project dependencies instead. Only an
                // *explicit* section selection is a user error worth
                // failing (below) — failing the default would break
                // every cross-project combine.
                return
            }
            extension.project.failProblem(
                "env/cross-project-copy",
                "Cannot copy dependency buckets across projects for " +
                        "'${request.target.projectPath}:${request.target.environmentId}' " +
                        "from '${request.source.projectPath}:${request.source.environmentId}'",
                "combine source output or declare a project dependency " +
                    "instead"
            )
        }
        val source = extension.environment(request.source)
        extension.ensureModConfigurations(source)
        // compile-independent edges inherit runtime-pure buckets only:
        // api/implementation straddle both classpaths — their compile
        // visibility is exactly the corruption channel — and the
        // compile-scoped buckets are compile by definition. The cost
        // (root implementation deps don't reach member runtimes) is
        // accepted: compile-independent members declare their own
        // dependency surface — the union-validated shape.
        val runtimePureOnly = !request.compile
        val modPairs = listOf(
            source.modApiConfigurationName to target.modApiConfigurationName,
            source.modImplementationConfigurationName to target.modImplementationConfigurationName,
            source.modCompileOnlyConfigurationName to target.modCompileOnlyConfigurationName,
            source.modCompileOnlyApiConfigurationName to target.modCompileOnlyApiConfigurationName,
            source.modRuntimeOnlyConfigurationName to target.modRuntimeOnlyConfigurationName,
            source.modLocalRuntimeConfigurationName to target.modLocalRuntimeConfigurationName
        ).let { pairs ->
            if (runtimePureOnly) pairs.filter {
                it.first == source.modRuntimeOnlyConfigurationName ||
                    it.first == source.modLocalRuntimeConfigurationName
            } else pairs
        }
        val sourceModBuckets = modPairs.map {
            extension.project.configurations.getByName(it.first)
        }
        val targetModBucketNames = modPairs.map { it.second }

        sourceModBuckets.zip(targetModBucketNames).forEach { (sourceBucket, targetName) ->
            extension.project.configurations.matching {
                it.name == targetName
            }.all { targetConfiguration ->
                if (sourceBucket !in targetConfiguration.extendsFrom) {
                    targetConfiguration.extendsFrom(sourceBucket)
                }
            }
        }

        // plain sourceSet buckets alongside the mod buckets —
        // DEPENDENCIES means the env's whole dependency surface, not
        // only mod-scoped configurations; aux envs (gametest/datagen)
        // rely on this for parent library deps like project(":core").
        // Java-plugin naming: `main` uses the global buckets, other
        // envs use `<envId><Suffix>`; matching().all stays lazy-safe
        // since the source env's source set may not be bound yet.
        val plainSuffixes = if (runtimePureOnly) {
            listOf("RuntimeOnly")
        } else {
            listOf("Api", "Implementation", "CompileOnly", "RuntimeOnly")
        }
        for (suffix in plainSuffixes) {
            val sourceName = dependencyBucketName(source.environmentId, suffix)
            val targetName = dependencyBucketName(target.environmentId, suffix)
            extension.project.configurations.matching { it.name == targetName }
                .all { targetConfiguration ->
                    extension.project.configurations.matching { it.name == sourceName }
                        .all { sourceConfiguration ->
                            if (sourceConfiguration !in targetConfiguration.extendsFrom) {
                                targetConfiguration.extendsFrom(sourceConfiguration)
                            }
                        }
                }
        }
    }

    private fun dependencyBucketName(environmentId: String, suffix: String): String =
        if (environmentId == "main") suffix.replaceFirstChar(Char::lowercaseChar)
        else "$environmentId$suffix"

    private fun source(request: EnvironmentCopyRequest): MinecraftEnvironment =
        extension.environment(request.source)

}
