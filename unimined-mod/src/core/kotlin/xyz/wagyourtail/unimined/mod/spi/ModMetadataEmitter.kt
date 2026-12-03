package xyz.wagyourtail.unimined.mod.spi

import xyz.wagyourtail.unimined.mod.LoaderSection
import xyz.wagyourtail.unimined.mod.ModMetadata
import java.io.Serializable

/**
 * Loader metadata emitter — discovered through `META-INF/services`. One
 * emitter per loader name; the loader transform plugin (e.g.
 * `unimined-transform-fabric`) provides the implementation so the host
 * stays loader-agnostic.
 */
interface ModMetadataEmitter {

    /** Environment loader name this emitter serves (`"fabric"`, ...). */
    val loader: String

    /**
     * Binary name of the interface marking a gametest class for this
     * loader (e.g. `net.fabricmc.fabric.api.gametest.v1.FabricGameTest`).
     * When set, the metadata task scans the environment's compiled
     * classes for implementors and passes them to [EmitContext] as
     * [EmitContext.gametestEntrypoints]; `null` disables the scan.
     */
    val gametestInterface: String? get() = null

    /**
     * Binary name of the interface marking a *client-side* gametest
     * class for this loader (e.g.
     * `net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest`).
     * Scanned and emitted exactly like [gametestInterface] but under
     * the loader's client-gametest entrypoint key; `null` disables.
     */
    val clientGametestInterface: String? get() = null

    /**
     * Binary name of a *method-level* annotation marking gametest
     * methods for this loader (e.g.
     * `net.fabricmc.fabric.api.gametest.v1.GameTest` — the 1.20-era
     * fabric API replaced the [gametestInterface] marker with it).
     * A class carrying the annotation on any method is emitted as a
     * gametest entrypoint alongside [gametestInterface] implementors;
     * `null` disables.
     */
    val gametestAnnotation: String? get() = null

    /**
     * Binary name of the loader base class whose subclasses are mod
     * entrypoints for this loader (foxloader's
     * `com.fox2code.foxloader.loader.Mod`). When set, the metadata task
     * scans compiled classes for descendants and passes them to
     * [EmitContext.scannedCommonEntrypoints] — emitters use them as
     * fallback when the `mod {}` model declares no entrypoints; `null`
     * disables the scan.
     */
    val entrypointSuperclass: String? get() = null

    /**
     * Binary name of the interface marking a *client-side* mod
     * entrypoint for this loader — scanned like [entrypointSuperclass]
     * into [EmitContext.scannedClientEntrypoints]; `null` disables.
     */
    val clientEntrypointInterface: String? get() = null

    /**
     * Binary name of the interface marking a *server-side* mod
     * entrypoint for this loader — scanned into
     * [EmitContext.scannedServerEntrypoints]; `null` disables.
     */
    val serverEntrypointInterface: String? get() = null

    /**
     * Access-file format this loader's runtime consumes from mod jars —
     * `"aw"` (fabric-family access wideners), `"at"` (forge-family
     * access transformers), `"legacy_at"` (pre-1.8 forge ATs), or
     * `null` when the loader has no mod-jar access-file convention.
     * When set alongside [accessPath], env-declared access files
     * (`environment.accessWideners`/`accessTransformers`) are converted
     * into this format and packaged at the canonical path — so a mod
     * authored AW ships as a forge `accesstransformer.cfg` on forge
     * environments.
     */
    val accessFormat: String? get() = null

    /**
     * Canonical jar path for the loader's access file when the host
     * converts and emits env-declared access files — `{modid}` expands
     * to the declared mod id (e.g. `"{modid}.accesswidener"`).
     * `null` disables canonical emission.
     */
    val accessPath: String? get() = null

    /**
     * Jar path of the loader's metadata document (`fabric.mod.json`,
     * `META-INF/mods.toml`) — lets the host read a hand-authored
     * document's mod id when the `mod { }` DSL declares none, so
     * machinery-owned references (the access-file declaration) can
     * still merge into manual metadata. `null` opt-out.
     */
    val descriptorFileName: String? get() = null

    /**
     * Whether the canonical access doc emitted at [accessPath] may
     * carry `classTweaker` directives (`inject-interface`,
     * `extend-enum`) at this loader version — i.e. the loader parses
     * CT-format content through its access-file declaration. Fabric
     * loader does so from `0.18.0` (the singular `accessWidener` field
     * accepts CT docs); `false` keeps the canonical doc AW-only and
     * CT-only rules drop with a warning (interface injections still
     * ride `loom:injected_interfaces`-style metadata where the
     * emitter writes one). */
    fun accessDocCtCapable(loaderVersion: String?): Boolean = false

    /**
     * The DSL section created for `loader("<name>") { }` — subclass
     * [LoaderSection] for loader-specific fields, or return the base for
     * the shared bag only. Invoked at configuration time; the returned
     * object must stay [Serializable] for task input capture.
     */
    fun createSection(): LoaderSection = LoaderSection()

    /**
     * Emit this loader's metadata files — `path -> contents`. Called at
     * task execution. Return an empty map when the model carries nothing
     * this loader needs.
     *
     * The reserved path [MANIFEST_PATH] is special: loaders whose mod
     * descriptor IS the jar manifest (manifest-attribute conventions
     * like foxloader's `ModId`/`ModMain`) emit a complete manifest body
     * under it. The task strips that entry from the generated resources
     * and writes it to its manifest-merge output, which the packaging
     * wiring folds into the environment jar's real manifest via
     * `manifest.from(...)`.
     */
    fun emit(context: EmitContext): Map<String, ByteArray>

    /**
     * Environment-fact manifest body — emitted for every loader
     * environment whether or not the project declares `mod {}`
     * metadata (hand-written metadata stays authoritative for
     * [emit]'s documents, but attrs like `Fabric-Mapping-Namespace`
     * and `MixinConfigs` describe the environment, not the mod's
     * identity, and must not be skipped on manual-metadata projects).
     * Implementations must not read `context.metadata.id` — it is
     * null when `mod {}` is unconfigured.
     */
    fun emitManifest(context: EmitContext): ByteArray? = null

    companion object {
        /** Reserved [emit] key — manifest merge content, not a file. */
        const val MANIFEST_PATH = "META-INF/MANIFEST.MF"
    }

    /** Everything an emitter needs about one environment. */
    class EmitContext(
        /** Loader-neutral mod model snapshot. */
        val metadata: ModMetadata,
        /** Generated mixin config files for this environment (already
         *  emitted by the host — reference them from loader metadata). */
        val mixinFiles: List<String>,
        /** `*.mixins.json` files found in the environment's resources —
         *  discovered, not generated; emitters list them alongside
         *  [mixinFiles] so hand-written configs are referenced too. */
        val discoveredMixinConfigs: List<String> = emptyList(),
        /** `plugin` classes declared by the environment's mixin configs —
         *  generated (`mixins { plugin }`) and discovered (`*.mixins.json`
         *  in resources) alike. LaunchWrapper-era forge emitters re-use the
         *  first as the `FMLCorePlugin` coremod classification. */
        val mixinConfigPlugins: List<String> = emptyList(),
        /** Classes implementing [ModMetadataEmitter.gametestInterface],
         *  discovered by scanning the environment's compiled classes. */
        val gametestEntrypoints: List<String> = emptyList(),
        /** Classes implementing [ModMetadataEmitter.clientGametestInterface],
         *  discovered by the same class scan as [gametestEntrypoints]. */
        val clientGametestEntrypoints: List<String> = emptyList(),
        /** Classes extending [ModMetadataEmitter.entrypointSuperclass]
         *  without a sided marker, discovered by the compiled-class scan —
         *  fallback entrypoints when the `mod {}` model declares none. */
        val scannedCommonEntrypoints: List<String> = emptyList(),
        /** Classes implementing [ModMetadataEmitter.clientEntrypointInterface],
         *  discovered by the same scan. */
        val scannedClientEntrypoints: List<String> = emptyList(),
        /** Classes implementing [ModMetadataEmitter.serverEntrypointInterface],
         *  discovered by the same scan. */
        val scannedServerEntrypoints: List<String> = emptyList(),
        /**
         * Interface injections declared for the environment —
         * `access { injectInterface(...) }` rules plus, when the env's
         * `interfaceInjectionScan` flag is on, injections derived from
         * compiled mixin classes. Target internal name → implemented
         * interface internal names, in the dev namespace. Emitters may
         * declare them in loader metadata (e.g.
         * `loom:injected_interfaces`); on CT-capable loaders the rules
         * also merge into the canonical access doc itself.
         */
        val interfaceInjections: Map<String, List<String>> = emptyMap(),
        /**
         * Jar-relative path of the environment's converted access file
         * when the host emitted one ([accessFormat]/[accessPath]) —
         * emitters declare it in loader metadata where the loader
         * doesn't auto-discover the canonical path (fabric's
         * `accessWidener` field). `null` when no access file was
         * emitted.
         */
        val accessFile: String? = null,
        /** Jar-relative paths of EVERY converted access file the host
         *  emitted for this environment — canonical + custom-output
         *  overrides. Manifest-attribute emitters list them where the
         *  loader's convention requires it (legacy `FMLAT`). */
        val accessFiles: List<String> = emptyList(),
        /** Owning environment id (the source-set name). */
        val environmentId: String,
        /** Environment's Minecraft version. */
        val minecraftVersion: String,
        /** Resolved loader version (`loaderSpec.version`) — emitters
         *  write it into manifest attrs where the loader's convention
         *  wants it (`Fabric-Loader-Version`). `null` when the env
         *  declares no loader. */
        val loaderVersion: String? = null,
        /** Loader-contributed manifest attributes (from the env's
         *  `manifestAttributes` channel — e.g. ornithe's
         *  `Calamus-Generation`) — emitters merge them verbatim into a
         *  [MANIFEST_PATH] body when they produce one. */
        val manifestAttributes: Map<String, String> = emptyMap(),
        /** Environment side (`CLIENT`/`SERVER`/`MERGED`). */
        val side: String,
        /** Dev namespace the environment compiles/runs against. */
        val devNamespace: String,
        /** Production namespaces the environment's artifacts remap to. */
        val prodNamespaces: List<String>,
        /** The resolved *named* namespaces of the environment's mapping
         *  data — loaders emitting canonical namespace declarations
         *  (`Fabric-Mapping-Namespace`) use this to classify prod
         *  namespaces by role. The dev namespace itself is named-role
         *  even when unflagged, so treat it as a member too. */
        val namedNamespaces: Set<String> = emptySet(),
        /** The project's maven group (`project.group`) — emitters for
         *  loaders whose metadata requires a maven coordinate
         *  (qmj's mandatory `quilt_loader.group`) use it. `null` when
         *  the host doesn't supply one. */
        val mavenGroup: String? = null
    ) : Serializable

}
