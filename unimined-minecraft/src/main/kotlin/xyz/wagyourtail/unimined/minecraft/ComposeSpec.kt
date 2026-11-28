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
class ComposeSpec {

    /**
     * Whether the source's output classes join this environment's
     * compile classpath. Defaults false: compose edges typically union
     * sibling binary slices — independent implementations of the same
     * mod surface compiled in their own environment. Membership inside
     * a `common` block is the compile-sharing case.
     */
    var compile: Boolean = false

    /**
     * Whether the source's output joins this environment's runtime
     * classpath and packaged content — the mod-unit inclusion flag.
     */
    var runtime: Boolean = true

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
