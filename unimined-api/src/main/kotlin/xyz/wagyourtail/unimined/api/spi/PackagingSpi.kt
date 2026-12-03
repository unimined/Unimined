package xyz.wagyourtail.unimined.api.spi

import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import xyz.wagyourtail.unimined.api.util.CompressionSnapshot

/**
 * A project-level artifact the packaging layer produces — merge
 * assemblies (`chimeraJar`/`mergedEraJar`) and adapter-contributed
 * outputs like the forgix loader-merge. Value type only; behavior
 * stays on the producing tasks.
 *
 * This is configuration-time wiring surface: consumers enumerating
 * outputs for execution-time work (publishing, run staging) must route
 * the artifact providers into task inputs rather than reading the
 * registry inside a task action.
 */
data class PackagingOutput(
    /** Registry key — the environment id for per-env outputs, the
     *  producing task's name for assemblies and adapter outputs. */
    val name: String,
    /** Output kind — one of the `PackagingSpi.KIND_*` constants, or an
     *  adapter-defined value. */
    val kind: String,
    /** The producing environment id, or null for project-level
     *  assemblies/merges spanning environments. */
    val env: String?,
    /** The output artifact file. The provider chain carries the
     *  producing task's build dependency — including the lazy
     *  remap-or-plain selection of identity-collapse environments —
     *  so consumers need no separate task reference. */
    val artifact: Provider<RegularFile>
)

/**
 * The packaging layer's outward SPI surface — implemented by
 * `unimined-mod`'s packaging extension (`uniminedPackaging`) and
 * consumed cross-module so adapters never need a compile dependency
 * on `unimined-mod`.
 *
 * Two things ride this channel:
 * - [outputs]: the complete inventory of shippable artifacts. Every
 *   real environment's production jar auto-registers (kind
 *   [KIND_ENV_JAR], keyed by env id); assembly verbs register at
 *   declaration time; adapters (forgix, future packaging producers)
 *   register their outputs here — so publishing and other downstream
 *   consumers enumerate one uniform surface rather than knowing each
 *   producer type.
 * - [resolveProjectCompression]: the project-wide compression cascade
 *   resolution packaging outputs inherit, so adapter-produced
 *   artifacts compress identically to native assemblies.
 *
 * Look up with `project.extensions.findByType(PackagingSpi::class.java)`
 * inside `pluginManager.withPlugin("xyz.wagyourtail.unimined.mod")` —
 * absent when the mod plugin is not applied, and every consumer must
 * degrade gracefully (uncompressed, unregistered standalone behavior).
 */
interface PackagingSpi {

    /** Live view of declared outputs keyed by name — never cache the
     *  map itself across configuration phases. */
    val outputs: Map<String, PackagingOutput>

    /** Register a packaging output. Registrations on the same key
     *  replace — later, more specific declarations win. */
    fun registerOutput(output: PackagingOutput)

    /** The project-wide compression resolution packaging outputs
     *  ride — `CompressionSnapshot.DEFAULT` when nothing is
     *  configured, which writers treat as a no-op fast path. */
    fun resolveProjectCompression(): CompressionSnapshot

    companion object {
        /** `chimeraJar` — multi-loader nested/flattened assembly. */
        const val KIND_CHIMERA = "chimera"

        /** `mergedEraJar` — single-loader multi-version merge. */
        const val KIND_MERGED_ERA = "merged-era"

        /** adapter-forgix `mergeLoaderJars` — external-engine loader merge. */
        const val KIND_LOADER_MERGE = "loader-merge"

        /** Per-environment production jar — the default shippable
         *  artifact every real environment produces. */
        const val KIND_ENV_JAR = "env-jar"
    }
}
