package xyz.wagyourtail.unimined.transform.forge.internal

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.gradle.api.Project
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
import org.gradle.api.file.RegularFile
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import xyz.wagyourtail.unimined.api.access.AccessModel
import xyz.wagyourtail.unimined.api.util.MavenCoords
import xyz.wagyourtail.unimined.api.util.afterDslEval
import xyz.wagyourtail.unimined.api.util.reportProblem
import xyz.wagyourtail.unimined.api.spec.LoaderSpec
import xyz.wagyourtail.unimined.api.spec.Side
import xyz.wagyourtail.unimined.mapping.MappingsSpecImpl
import xyz.wagyourtail.unimined.mapping.sink.emit
import xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension
import org.gradle.api.plugins.ExtensionAware
import xyz.wagyourtail.unimined.remap.AccessRemapStepSpec
import xyz.wagyourtail.unimined.remap.RemapExtension
import xyz.wagyourtail.unimined.remap.spi.DeferredStepContribution
import xyz.wagyourtail.unimined.transform.FunctionalStepSpec
import xyz.wagyourtail.unimined.transform.forge.ForgeEnvExtension
import xyz.wagyourtail.unimined.transform.jarmod.internal.fg1.FG1DynLibWiring
import xyz.wagyourtail.unimined.remap.spi.RemapSurface
import xyz.wagyourtail.unimined.remap.spi.StepScope
import xyz.wagyourtail.unimined.remapper.access.ApplyClassTweakerStepSpec
import xyz.wagyourtail.unimined.remapper.access.ClassTweaker
import xyz.wagyourtail.unimined.remapper.jst.JstStepSpec
import xyz.wagyourtail.unimined.transform.JarProcessorsStepSpec

import xyz.wagyourtail.unimined.transform.forge.internal.mcpconfig.McpConfigRunner
import xyz.wagyourtail.unimined.transform.forge.processor.UserdevInjectProcessor
import xyz.wagyourtail.unimined.transform.forge.processor.UserdevUniversalShadeProcessor
import xyz.wagyourtail.unimined.transform.loader.LoaderDescriptor
import xyz.wagyourtail.unimined.transform.loader.LoaderRegistry
import java.io.File
import java.nio.file.Path
import kotlin.io.path.exists
import xyz.wagyourtail.unimined.transform.forge.internal.binpatch.contributeBinpatchStep
import xyz.wagyourtail.unimined.transform.forge.internal.binpatch.contributeDevFixes
import xyz.wagyourtail.unimined.transform.forge.internal.binpatch.contributeMinecraftModuleName
import xyz.wagyourtail.unimined.transform.TransformExtension
import xyz.wagyourtail.unimined.transform.forge.internal.ForgeProfile
import xyz.wagyourtail.unimined.transform.forge.internal.installer.contributeLoaderResolution
import xyz.wagyourtail.unimined.transform.forge.internal.installer.resolveForgeLoader
import xyz.wagyourtail.unimined.transform.forge.internal.userdev.UserdevSourcesChain

/**
 * Per-environment forge-family wiring — the orchestrator. Gated on the
 * resolved [LoaderDescriptor]'s `family` — never on `loaderSpec.name` —
 * so every registered forge product (forge/lexforge/neoforge/cleanroom)
 * shares this path. Binding callbacks can run before the build script
 * assigns `loader(...)`, so contributions check the spec lazily inside
 * providers.
 *
 * The `contribute*` functions live in sibling files by concern:
 * [ForgeLoaderResolution] (which forge are we on) →
 * [ForgeSourcesWiring] (dev sources/libs) → [ForgeBinpatchWiring]
 * (patch steps) → [ForgeAccessWiring] (AT/AW/CT) →
 * [ForgeMappingsWiring] (mapping hops/exports) → [ForgeRuntimeDeps]
 * (runtime artifacts) → [ForgeRunWiring] (run configs).
 */

internal object ForgeEnvironmentWiring {

    fun wire(project: Project, environment: MinecraftEnvironment) {
        // loaderless envs (e.g. `main` under flat multiloader) carry
        // no loader — contributing loader-gated sources/steps would
        // leave loaderSpec-bound providers unset at resolve time
        // no loaderSpec gate at wire time — envs bind at declaration,
        // before `loader(...)` lands; contributions self-gate on the
        // resolved/loaderSpec providers (empty on non-forge envs)
        // forge transforms layer onto the vanilla jar like fabric's —
        // the installer-era pipelines come later
        environment.provider.convention(
            environment.loaderSpec.map {
                if (LoaderRegistry.resolveBuiltin(it.name)?.family == "forge") "native" else null
            }
        )
        val resolved = contributeLoaderResolution(project, environment)
        // merged-env side markers — 1.x `actualSideMarker`: whichever
        // SideOnly annotation the loader jar itself ships is the era
        // its runtime reads; absent → no stamping (warn, like 1.x).
        // Product behavior follows the resolved runtime coordinate, not
        // the selector id: lexforge is an alias selector for the same
        // net.minecraftforge:forge artifacts as forge. NeoForge `Userdev`
        // is invariant (net.neoforged.api.distmarker.OnlyIn) — no jar
        // scan. MinecraftForge `Userdev` spans both eras: FG2's userdev3
        // jar probes as Userdev too, so scan markerJar (the universal
        // pair) for a shipped FML-era marker first — modern universals
        // ship none, which falls back to FORGE_MODERN. FG1-era artifacts
        // get detected from the runtime jar with a warn-on-empty, like
        // 1.x `actualSideMarker`.
        // `resolved` is absent on non-forge/loaderless envs — `addAll`
        // of an absent provider poisons the whole property (convention
        // AND explicit set values), so the contribution must orElse
        // to a present empty list when the env isn't forge-family
        environment.sideMarkers.addAll(resolved.map { r ->
            r?.let {
                val coords = MavenCoords(it.notation)
                when {
                    it.profile is ForgeProfile.Userdev -> when {
                        coords.group == "net.neoforged" ->
                            listOf(xyz.wagyourtail.unimined.minecraft
                                .merge.JarMerger.SideMarker.NEOFORGE)
                        coords.group == "net.minecraftforge" &&
                                coords.artifact == "forge" -> listOf(
                            xyz.wagyourtail.unimined.minecraft.merge
                                .JarMerger.SideMarker
                                .detectSideMarker(it.markerJar) { }
                                ?: xyz.wagyourtail.unimined.minecraft
                                    .merge.JarMerger.SideMarker
                                    .FORGE_MODERN)
                        else -> emptyList()
                    }
                    else -> xyz.wagyourtail.unimined.minecraft.merge
                        .JarMerger.SideMarker
                        .detectSideMarker(it.markerJar) { msg ->
                            project.reportProblem(
                                "forge/side-marker", "unimined: $msg")
                        }?.let(::listOf) ?: emptyList()
                }
            } ?: emptyList()
        }.orElse(emptyList()))
        // forge-era probe — `select("era")` pins resolve against the
        // probed packaging profile (preset names: "forge-userdev",
        // "forge-binpatches"); declared pins override per plan
        project.extensions
            .findByType(TransformExtension::class.java)
            ?.sourceSet(environment.environmentId)
            ?.probeResolver = { key ->
            if (key == "era") resolved.get()?.profile?.let {
                when (it) {
                    is ForgeProfile.Userdev -> "forge-userdev"
                    is ForgeProfile.Binpatches -> "forge-binpatches"
                    is ForgeProfile.ZipPatches -> "forge-zipPatches"
                    else -> null
                }
            } else null
        }
        // `jarmod:merge` env binding: FG1's zip-patches jars and
        // FG2's universal jar both shadow loader classes into the
        // product — the binpatch pack only carries MC-class patches;
        // fml/forge binaries come from the jar merge (1.x merged the
        // universal whole). Bound lazily so resolution stays inside
        // provider evaluation
        project.extensions.findByType(TransformExtension::class.java)
            ?.sourceSet(environment.environmentId)
            ?.let { envSpec ->
                envSpec.envArtifactBindings["jarmod:merge"] = {
                    val r = resolved.get()
                    when (val p = r.profile) {
                        is ForgeProfile.ZipPatches -> r.mergeJars
                        is ForgeProfile.Binpatches -> listOfNotNull(
                            r.universalJar ?: r.jar.takeIf {
                                p.devPackage == null
                            }
                        )

                        else -> emptyList()
                    }
                }
                // obf→named package relocation turns formerly
                // package-legal protected/package-private accesses into
                // cross-package violations. UML's remap-time package
                // access pass runs before forge's ATs widen private
                // members to protected, so it cannot see those later
                // protected accesses; the post-remap processor can.
                envSpec.jarProcessors += xyz.wagyourtail.unimined
                    .transform.jarmod.internal.AccessWideningProcessor()
                // the binding is inert without a processor consuming
                // it — JarModMergeProcessor overlays the jars onto
                // the flowing artifact pre-remap, META-INF stripped.
                // Runtime patch packs (binpatches.pack.lzma) must not
                // land in the product — FML's ClassPatchManager reads
                // them at launch and NPEs when the obf-named class
                // bytes they index aren't present in a dev-mapped jar
                // (1.x fixForge stripped them)
                envSpec.jarProcessors += xyz.wagyourtail.unimined
                    .transform.jarmod.internal.JarModMergeProcessor(
                        deleteMetaInf = { false },
                        excludeEntries = setOf(
                            "(.+/)?binpatches\\.pack\\.lzma",
                            "(.+/)?devbinpatches\\.pack\\.lzma"
                        ))
            }
        // `forge:jsCoremodRemap` — default-on for FG3-era
        // (userdev) envs: forge's universal ships coremod js that
        // lands via the loader merge, and mod jars carry .js
        // coremods; the csv naming service has no class channel,
        // so resources are rewritten src->dst directly. FG1/FG2
        // coremods are Java classes handled by the class remapper.
        // Deferred so `env.forge { jsCoremodRemap.set(false) }`
        // opts out before realization.
        project.extensions.getByType(RemapExtension::class.java)
            .sourceSet(environment.environmentId)
            .contributeDeferredSteps(
                project.provider {
                    val ext = (environment as ExtensionAware)
                        .extensions
                        .findByType(ForgeEnvExtension::class.java)
                    if (resolved.orNull?.profile !is ForgeProfile.Userdev ||
                        ext?.jsCoremodRemap?.get() == false) emptyList()
                    else listOf(
                        DeferredStepContribution(
                            RemapSurface.JAR,
                            FunctionalStepSpec(
                                "forge:jsCoremodRemap",
                                CoremodRemapTransformStep
                            ),
                            scope = StepScope.ALL_ARTIFACTS
                        )
                    )
                }
            )
        // FML's userdev launch handler probes the classpath for
        // `<artifact>-<version>` (FileUtils.matchFileName =
        // `contains`) — name the dev jar after the loader coords
        // (`forge-1.20.1-47.3.0-merged.jar`, 1.x's forge-named
        // MinecraftJar) so downstream `-merged`/`-<ns>` suffixes keep
        // the needle
        environment.artifactBaseName.convention(
            // convention() replaces, so repeat the baseline fallback —
            // on non-forge envs `resolved` is empty and the transform
            // param must never resolve unset
            resolved.map { r ->
                val coords = r.descriptor.loaderCoords(
                    environment.version.get(),
                    environment.loaderSpec.get().version
                ).split(":")
                "${coords[1]}-${coords[2]}"
            }.orElse(environment.version.map {
                "minecraft-${environment.environmentId}-$it"
            })
        )
        // Loader-scoped wiring that cannot be inertly self-gated. In
        // particular, installing an absent `resolved.map` convention on
        // a fabric/loaderless env would replace that env's real
        // namespace convention, and registering `genForgeSources` on a
        // loaderless `main` collides with the ordinary source task of
        // an env literally named `forge`. Bind-time wiring runs before
        // `loader(...)`, so install once the effective primary is
        // known; the post-DSL fallback covers LOADER-section inherited
        // primaries, while the declaration hook installs direct
        // primaries before source-generation wiring reads `devSources`.
        var loaderScopedWiringInstalled = false
        fun installLoaderScopedWiring() {
            if (loaderScopedWiringInstalled) return
            val loaderName = environment.loaderSpec.orNull?.name ?: return
            if (LoaderRegistry.resolveBuiltin(loaderName)?.family != "forge") return
            loaderScopedWiringInstalled = true

            // mod dependencies publish at the loader's production
            // namespace (`searge` for userdev-era, `mojmap` for neoform
            // products) — remapped views read them into devNamespace
            environment.modSourceNamespaces.convention(
                resolved.map { r ->
                    // unobf'd products (26.x) dev == prod == mojmap —
                    // identity remap. Otherwise the era-correct obf
                    // namespace: searge for mcp_config-era userdev and the
                    // binpatch eras, mojmap for neoform-family and modern
                    // LexForge (MC >= 1.20.6 / Forge 50.x). `obfNamespace`
                    // is the patch input side — `official` on notchObf and
                    // `searge` even on neoform userdev — never the
                    // production column.
                    if (!environment.obfuscated.get()) listOf("mojmap")
                    else listOf(
                        when (val profile = r.profile) {
                            is ForgeProfile.Userdev -> when {
                                profile.config.mcp.contains("neoform") -> "mojmap"
                                xyz.wagyourtail.unimined.mapping.internal
                                    .MinecraftVersions.compare(
                                        environment.version.get(), "1.20.6"
                                    ) >= 0 -> "mojmap"
                                else -> "searge"
                            }
                            else -> r.descriptor.prodNamespace
                        }
                    )
                }
            )
            contributeDevSources(project, environment, resolved)
        }
        environment.onPrimaryLoaderDeclared {
            installLoaderScopedWiring()
        }
        project.afterDslEval {
            installLoaderScopedWiring()
        }
        // FG1 zip-patches era: provision FML's runtime dyn-libs — the
        // same CoreFMLLibraries scan/forgeDeps/staging/checksum-patch
        // the jarmod-family path applies, shared via FG1DynLibWiring.
        // Deferred to afterDslEval (jarmod parity): `resolved` runs a
        // detached resolution that must land after the env DSL body
        project.afterDslEval {
            val r = resolved.orNull
            // FG2-era production runs launch like an installed
            // pack: the pristine Mojang side jar + the compiled
            // universal (`cpw/mods/fml` + `binpatches.pack.lzma`)
            // under FML's runtime deobf — the prod view's
            // pre-mapped jar is dev/analysis material, and the
            // merged raw artifact already carries merge-side
            // patches that fail `ClassPatchManager`'s binpatch
            // input checksums, so neither rides the prod
            // classpath. The universal is side-independent and
            // lives on this dedicated view conf; the per-run
            // side jar is contributed in ForgeRunWiring. The dev
            // package (`r.notation`) ships sources only —
            // `universalJar` (or `r.jar` where it *is* the
            // universal) is the FML-carrying artifact. The conf
            // extends nothing, so its srg-namespace FML classes
            // can't leak onto compile classpaths
            if (environment.obfuscated.get() &&
                r?.profile.isFmlRuntimeDeobfEra()) {
                // merged multi-era artifacts are structurally unconsumable
                // here — FML's runtime deobf serves one input namespace and
                // the era has no jar-in-jar; the era jar is the only correct
                // production artifact shape
                environment.supportsMergedProductionArtifacts.set(false)
                val prodRuntime = project.configurations.create(
                    "forgeProdRuntime" + environment.environmentId
                        .replaceFirstChar(Char::uppercase)
                ) {
                    it.isCanBeConsumed = false
                    it.isCanBeResolved = true
                }
                prodRuntime.dependencies.add(
                    project.dependencies.create(project.files(
                        resolved.map {
                            (it.universalJar ?: it.jar).toFile()
                        }))
                )
                environment.prodRunViewName = prodRuntime.name
            }
            // installer-era (FG3+ userdev, 1.13+) production: the dev
            // classpath is dev-shaped by construction — transformed
            // jars, userdev launch targets, the legacy classpath file.
            // Production runs instead ride a real installation: the
            // installer artifact (same GAV, `:installer` classifier)
            // forks its own processor chain in
            // `installForgeProduction<Env>` and the prod view resolves
            // the installed `libraries/` tree parsed out of the
            // installed version json — the artifact set a production
            // launcher uses. The launch-shape replacement (main class,
            // arguments, ignoreList) is the run-mutator half in
            // ForgeRunWiring; this block owns only installation +
            // classpath. FG2-era envs take the universal+side-jar path
            // above instead — the gates are mutually exclusive by
            // profile shape.
            if (environment.obfuscated.get() &&
                r?.profile is ForgeProfile.Userdev) {
                val envCap = environment.environmentId
                    .replaceFirstChar(Char::uppercase)
                // task-name convention: `main` elides the env infix
                val envInfix = if (environment.environmentId == "main")
                    "" else envCap
                // notation is `g:a:v[:classifier][@ext]` — the installer
                // shares the base GAV with a fixed classifier
                val base = r.notation.removeSuffix("@zip")
                    .removeSuffix("@jar").split(":")
                val installerCoord =
                    "${base[0]}:${base[1]}:${base[2]}:installer"
                // lazy detached resolution — the classifier may not
                // exist for every userdev-family coordinate, so
                // failure surfaces at execution with the coordinate
                // named, never at configuration
                val installerFile = project.provider {
                    project.configurations.detachedConfiguration(
                        project.dependencies.create(installerCoord)
                    ).apply { isTransitive = false }.files.single()
                }
                val installDir = project.layout.buildDirectory
                    .dir("unimined/forgeInstall${envInfix}Client")
                val install = project.tasks.register(
                    "installForge${envInfix}ProductionClient",
                    xyz.wagyourtail.unimined.transform.forge.internal
                        .installer.ForgeProductionInstallTask::class.java
                ) { t ->
                    t.group = "unimined"
                    t.description = "Runs the forge installer to produce " +
                        "the production installation for env '" +
                        environment.environmentId + "'"
                    t.installerJar.fileProvider(installerFile)
                    t.side.set("client")
                    t.installDir.set(installDir)
                }
                val prodRuntime = project.configurations.create(
                    "forgeInstalledRuntime$envCap"
                ) {
                    it.isCanBeConsumed = false
                    it.isCanBeResolved = true
                }
                prodRuntime.dependencies.add(
                    project.dependencies.create(project.files(
                        install.flatMap { it.installDir }.map { dir ->
                            // execution-time read: the install task has
                            // run by the time anything resolves this —
                            // parse every installed version json's
                            // libraries into the libraries-tree files
                            val libsDir = dir.asFile.resolve("libraries")
                            xyz.wagyourtail.unimined.transform.forge
                                .internal.installer
                                .ForgeProductionInstallTask
                                .installedVersionJsons(dir.asFile)
                                .flatMap { json ->
                                    xyz.wagyourtail.unimined.transform
                                        .forge.internal.installer
                                        .InstalledVersionJson
                                        .libraryPaths(json.toPath())
                                }
                                .map { libsDir.resolve(it) }
                                .plus(
                                    // the json library list carries only
                                    // support libraries — the patched
                                    // game itself (the installer's
                                    // binpatch output) lives at the
                                    // loader's own maven path with a
                                    // `-client` classifier, validated
                                    // against real neoforge output:
                                    // libraries/net/neoforged/neoforge/
                                    // <ver>/neoforge-<ver>-client.jar.
                                    // Without it the launch has zero
                                    // game content and bootstraplauncher's
                                    // service scan finds nothing
                                    listOf(
                                        libsDir.resolve(
                                            "${base[0].replace('.', '/')}/" +
                                            "${base[1]}/${base[2]}/" +
                                            "${base[1]}-${base[2]}-client.jar")
                                    )
                                )
                                .filter { it.exists() }
                        })))
                environment.prodRunViewName = prodRuntime.name
                environment.prodInstallTaskName = install.name
            }
            // cleanroom replaces vanilla 1.12.2's platform libs with
            // modern forks (lwjgl3, netty 4.2, oshi-ffm, icu4j, jna 5)
            // declared in its userdev `libraries` — the vanilla copies
            // must not reach the classpath alongside them
            // (1.x `CleanroomMinecraftTransformer.vanillaExcludesSet`)
            if (r?.descriptor?.id == "cleanroom") {
                val dropPrefixes = listOf(
                    "com.mojang:patchy:",
                    "oshi-project:oshi-core:",
                    "com.ibm.icu:icu4j-core-mojang:",
                    "net.java.jutils:",
                    "org.lwjgl.lwjgl:",
                    "io.netty:netty-all:",
                    "net.java.dev.jna:platform:",
                )
                environment.libraryFilters += { dep ->
                    val coord = "${dep.group}:${dep.name}:${dep.version}"
                    dropPrefixes.none { coord.startsWith(it) } &&
                        !(coord.startsWith("org.lwjgl") &&
                                (dep.version ?: "").startsWith("2"))
                }
                // the keep-filter only covers *direct* version-JSON
                // entries — `com.paulscode:librarylwjglopenal` (kept
                // for sound) drags `org.lwjgl.lwjgl:lwjgl:2.8.3` back
                // in transitively. With original org.lwjgl bytes on
                // the runtime classpath, cleanroom's LWJGLTransformer
                // *merges* instead of substituting the lwjglx shim —
                // 2.8.3's `<clinit>` loads the lwjgl2 native, which
                // SIGSEGVs modern JVMs inside JNI_OnLoad. Cleanroom's
                // own pom excludes both coords from every dependency;
                // mirror that here — runtime only, compile keeps the
                // lwjgl2 API surface mod code references
                // (`org.lwjgl.input.Keyboard`).
                project.configurations.named(
                    environment.environmentId +
                            "RuntimeClasspath"
                ) { conf ->
                    conf.exclude(
                        mapOf("group" to "org.lwjgl.lwjgl")
                    )
                    conf.exclude(
                        mapOf(
                            "group" to "com.ibm.icu",
                            "module" to "icu4j-core-mojang"
                        )
                    )
                }
            }
            if (r?.profile is ForgeProfile.ZipPatches) {
                project.extensions.getByType(TransformExtension::class.java)
                    .sourceSet(environment.environmentId)
                    ?.let { envSpec ->
                        FG1DynLibWiring.wire(
                            project, environment, envSpec,
                            project.provider {
                                r.mergeJars.map { it.toFile() }.toSet()
                            },
                            // asm-5.2 substitution — matches jarmod's
                            // default (FG1-era FML discovery can't
                            // parse Java 8 classfiles under asm-4.x);
                            // a forge-side opt-out knob can land with
                            // the ForgeEnvExtension pass
                            useAsm52 = true,
                            // the merge rides the declared pipeline
                            // (`jarmod:merge` step), so the checksum
                            // patch must run after it to see the
                            // merged CoreFMLLibraries
                            checksumPatchSink = {
                                envSpec.postPipelineJarProcessors += it
                            },
                        )
                    }
            }
        }
        contributeLoaderDependency(project, environment, resolved)
        contributeMergedLoaderDependency(project, environment)
        contributeUserdevLibraries(project, environment, resolved)
        contributeClientExtra(project, environment, resolved)
        contributeSrgToMcp(project, environment, resolved)
        contributeDevManifestJar(project, environment, resolved)
        contributeMappingHop(project, environment, resolved)
        // binpatch leads the pre-remap steps: it substitutes the
        // patched clean jar wholesale, so byte-mutating merges
        // (inject, universal shade) must follow it, not precede
        contributeBinpatchStep(project, environment, resolved)
        contributeAccessSteps(project, environment, resolved)
        contributeDevFixes(project, environment, resolved)
        contributeMinecraftModuleName(project, environment, resolved)
        contributeRunMutators(project, environment, resolved)
        val remapExt = project.extensions.getByType(RemapExtension::class.java)
        // LaunchWrapper-era forge coremods implement IClassTransformer
        // and hardcode descriptors they later hand to ASM — without the
        // transformer-scoped ldc rewrite those artifacts boot-crash, so
        // this is a correctness pre-seed: it applies even when the user
        // declared `modArtifacts {}` for unrelated reasons, but a
        // deliberate `disableLaunchwrapperTransformerLdcRemap()` opt-out
        // is respected. Arbitrary mod strings stay untouched
        // (NilLoader's runtime protocol hazard).
        remapExt.sourceSet(environment.environmentId)
            .modArtifactsCorrectnessConventions += org.gradle.api.Action { spec ->
                spec.preseedLaunchwrapperTransformerLdcRemap()
            }
        // neoforge >1.20.1 (real neoforge): prod runs at mojmap — the
        // searge-era refmap is dead weight. 1.x forced
        // `disableRefmap()` on the remap task; here it lands as a
        // convenience convention on the auto-appended
        // ModArtifactsStepSpec — an explicit `modArtifacts {}`
        // declaration takes full control of it
        remapExt.sourceSet(environment.environmentId)
            .modArtifactsConventions += org.gradle.api.Action { spec ->
                val r = resolved.orNull ?: return@Action
                if (r.descriptor.id == "neoforge" &&
                    environment.version.get() != "1.20.1") {
                    spec.emitRefmap = false
                }
            }
    }

    /**
     * `Userdev` profile: `genSources` consumes the mcpconfig sources
     * chain instead of decompiling. Registers `forgeSources<Env>` —
     * the runner + [UserdevSourcesChain] splice-ins producing
     * `forgePatch` — and points [MinecraftEnvironment.devSources] at
     * it. Tool/classpath resolution is expressed as lazy task inputs
     * (detached configs inside providers, matching
     * [contributeLoaderResolution]).
     */

}

    /** `forgeLoader<Env>` — the loader's API artifact on the env's
     *  compile+runtime classpath (fabric's `contributeLoaderDependency`
     *  parity). Neoform-era loaders ship the API jar separately from
     *  the patched product; userdev-era forge classes merge into the
     *  product via binpatch, but the extra jar is harmless there too —
     *  `withDependencies` gates on forge-family so non-forge envs get
     *  nothing. */
    private fun contributeLoaderDependency(
        project: Project,
        environment: MinecraftEnvironment,
        resolved: Provider<xyz.wagyourtail.unimined.transform.forge.internal.installer.ResolvedForge>
    ) {
        val loaderSpec = environment.loaderSpec
        val loader = project.configurations.create(
            "forgeLoader${environment.environmentId.replaceFirstChar { it.uppercaseChar() }}"
        ) { conf ->
            conf.isCanBeConsumed = false
            conf.isCanBeResolved = true
            conf.isTransitive = true
            // loader poms may declare `net.minecraft:*` placeholders
            // (cleanroom userdev: client extra + mappings_stable zip)
            // — the env supplies both itself; resolving them would
            // 404 on every public maven. Artifact-scoped: the same poms
            // legitimately declare `net.minecraft:launchwrapper` and
            // other real libs the run classpath needs
            for (artifact in listOf("client", "server", "merged",
                "mappings_stable", "mappings_snapshot")) {
                conf.exclude(mapOf("group" to "net.minecraft", "module" to artifact))
            }
            conf.withDependencies { deps ->
                val spec = loaderSpec.orNull
                val descriptor = spec?.name?.let { LoaderRegistry.resolveBuiltin(it) }
                    ?.takeIf { it.family == "forge" }
                if (descriptor != null) {
                    // era-correct classifier — bare `g:a:v` jars don't
                    // exist for FG2-era Forge (universal/userdev only).
                    // FG1 zip-patches artifacts merge into the MC jar —
                    // the raw zip must not ride the classpath: its
                    // unpatched CoreFMLLibraries would shadow the
                    // checksum-patched copy in the merged jar
                    resolved.orNull?.let { r ->
                        if (r.profile !is ForgeProfile.ZipPatches) {
                            val userdev = r.profile as? ForgeProfile.Userdev
                            val separateUniversal = userdev?.config?.universal
                                ?.takeIf {
                                    userdevUniversalLinkage(environment.version.get()) ==
                                            UserdevUniversalLinkage.SEPARATE
                                }
                            // FML 12 discovers NeoForge from the universal
                            // jar's manifest as its own classpath root — the
                            // metadata-only userdev artifact is not loader API
                            val notation: String = separateUniversal ?: r.notation
                            val dependency = project.dependencies.create(notation)
                            if (separateUniversal != null && dependency is
                                    org.gradle.api.artifacts.ExternalModuleDependency) {
                                // the neoforge module pom is a dependency
                                // aggregate (including neoform itself); MDG's
                                // separate-universal shape wants the loader jar
                                // only — userdev `libraries` supply the rest
                                dependency.isTransitive = false
                            }
                            deps.add(dependency)
                        }
                    }
                }
            }
        }
        val sourceSet = project.extensions
            .getByType(org.gradle.api.plugins.JavaPluginExtension::class.java)
            .sourceSets.findByName(environment.environmentId) ?: return
        listOf(
            sourceSet.compileClasspathConfigurationName,
            sourceSet.runtimeClasspathConfigurationName,
        ).forEach { name ->
            project.configurations.named(name) { conf ->
                conf.extendsFrom(loader)
            }
        }
    }

    /** `forgeMergedLoader<Env>` — the merged multi-loader counterpart of
     *  [contributeLoaderDependency]: every *secondary* (non-primary)
     *  forge-family spec probes its era artifact and rides the env's
     *  compile classpath, so one source set can compile against forge
     *  alongside another loader (1.x `merged { forge; … }` parity).
     *  Compile-only — prod/remap/metadata/run semantics stay with the
     *  primary loader; the descriptor's `mergedClasspathSelfManaged`
     *  keeps these specs out of the generic `mergedLoader` bucket. */
    private fun contributeMergedLoaderDependency(
        project: Project,
        environment: MinecraftEnvironment
    ) {
        val loader = project.configurations.create(
            "forgeMergedLoader${environment.environmentId.replaceFirstChar { it.uppercaseChar() }}"
        ) { conf ->
            conf.isCanBeConsumed = false
            conf.isCanBeResolved = true
            conf.isTransitive = true
            // same placeholder-pom carve-out as `forgeLoader` — the
            // env supplies its own `net.minecraft:*` artifacts
            for (artifact in listOf("client", "server", "merged",
                "mappings_stable", "mappings_snapshot")) {
                conf.exclude(mapOf("group" to "net.minecraft", "module" to artifact))
            }
            conf.withDependencies { deps ->
                environment.loaderSpecs.drop(1).forEach { spec ->
                    val descriptor = LoaderRegistry.resolveBuiltin(spec.name)
                        ?.takeIf { it.family == "forge" }
                        ?: return@forEach
                    // era-probed classifier artifact, same cascade as the
                    // primary's — ZipPatches raw zips still merge into
                    // the MC jar rather than riding the classpath
                    val r = resolveForgeLoader(
                        project, environment, spec, descriptor
                    )
                    if (r.profile !is ForgeProfile.ZipPatches)
                        deps.add(project.dependencies.create(r.notation))
                }
            }
        }
        val sourceSet = project.extensions
            .getByType(org.gradle.api.plugins.JavaPluginExtension::class.java)
            .sourceSets.findByName(environment.environmentId) ?: return
        project.configurations.named(
            sourceSet.compileClasspathConfigurationName
        ) { conf ->
            conf.extendsFrom(loader)
        }
    }
