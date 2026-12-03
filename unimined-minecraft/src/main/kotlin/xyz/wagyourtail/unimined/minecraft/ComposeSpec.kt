package xyz.wagyourtail.unimined.minecraft

import xyz.wagyourtail.unimined.api.environment.EnvironmentSection

/**
 * One-shot configuration block for the `compose(...) { }` forms —
 * carries the edge's compile/runtime classpath flags plus an optional
 * explicit section selection.
 *
 * Compose edges describe content topology only: artifact assembly is
 * the packaging layer's read of the structure, so unlike
 * [CombineWithSpec] there is deliberately no packaging mode here.
 *
 * Plain value fields only: the spec is consumed within the `compose`
 * call itself and is never retained or serialized.
 */
class ComposeSpec internal constructor(compileDefault: Boolean = false) {

    /**
     * Whether the source's output classes join this environment's
     * compile classpath — as classpath entries, like a dependency jar;
     * source sets always compile their own sources regardless. Defaults
     * false for compose edges: sibling slices are independent
     * implementations compiled in their own environment. The membership
     * holder defaults true — legacy implicit-parent parity, the
     * standard multiloader pattern where loader code references shared
     * classes compiles unchanged.
     */
    var compile: Boolean = compileDefault

    /**
     * Whether the source's output joins this environment's runtime
     * classpath and packaged content — the mod-unit inclusion flag.
     */
    var runtime: Boolean = true

    /**
     * Whether runtime/jar composition recurses through this edge into
     * the source's own composed content — default true (chained grafts
     * and datagen/gametest-through-era shapes inherit the full chain).
     * Set false to compose the source's own output only. Compile access
     * is never transitive either way.
     */
    var transitive: Boolean = true

    /**
     * Per-edge combination-check level — `"off"`/`"warn"`/`"error"`.
     * Unset inherits the global `checks.combination`. Curated cross-era
     * edges set `"off"`: era siblings genuinely differ in version and
     * dev namespace, so the ad-hoc diagnostics are noise there.
     * Validated lazily at the check, never at assignment.
     */
    var checks: String? = null

    private val selectedSections = mutableSetOf<EnvironmentSection>()

    /**
     * Additionally copy exactly the given config sections from the
     * source — the explicit opt-in to config inheritance on a compose
     * edge (missing section handlers hard-error, matching the
     * `combineWith(path, *sections)` form). Compose carries no config
     * sections by default.
     */
    fun sections(vararg sections: EnvironmentSection) {
        selectedSections += sections
    }

    /** The explicit section selection, or null for no config carry. */
    internal val sectionsOrNull: Set<EnvironmentSection>?
        get() = selectedSections.ifEmpty { null }
}
