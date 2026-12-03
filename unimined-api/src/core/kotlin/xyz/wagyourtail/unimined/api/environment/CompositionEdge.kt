package xyz.wagyourtail.unimined.api.environment

/**
 * The structural role a composition edge plays between two environments.
 *
 * Edges replace the undifferentiated reference set that implicit parent,
 * `combineWith`, and aux-env composition historically shared: the kind
 * records *why* content flows so validation, packaging, and dev-runtime
 * wiring can treat structural membership differently from ad-hoc
 * composition.
 */
enum class CompositionEdgeKind {
    /**
     * Root-to-member composition inside a `common` block (or the implicit
     * common block that simple `unimined.minecraft { }` projects desugar
     * to). Membership stitches the shared root content into the member:
     * compile classpath, dev-runtime mod unit, access-spec sharing.
     * Multi-version membership is structurally valid — a union mod is
     * the point of `common`, not an exception.
     */
    MEMBERSHIP,

    /**
     * Explicit user-declared composition that is not root stitching:
     * sibling binary slices, cross-project shared content. Carries
     * explicit `compile`/`runtime` flags and, eventually, an optional
     * remap pipeline. Never chain-transitive: edges do not compose
     * through other edges.
     */
    COMPOSE,

    /**
     * Auxiliary membership — datagen and gametest source sets. Everything
     * membership carries, plus the aux convention mirror set (loader and
     * dependency inheritance, access-spec accumulation, run-oriented
     * property conventions).
     */
    AUX
}

/**
 * A typed content-composition edge from one environment to another.
 *
 * The edge describes content topology only: what appears on compile and
 * runtime classpaths and how dev-runtime mod units group. Artifact
 * assembly (what lands in which jar) is the packaging layer's read of
 * this structure, never an edge property — thin-dev/fat-prod policy and
 * compile-only relationships both depend on that separation.
 *
 * @property source the environment or plain source set content flows from
 * @property kind structural role of the edge, see [CompositionEdgeKind]
 * @property compile whether the source's output classes join the target's
 *   compile classpath. Default differs by kind: membership shares compile
 *   content (the root is the shared implementation); compose edges default
 *   to no compile sharing because sibling slices are independent
 *   implementations of the same mod surface
 * @property runtime whether the source's output joins the target's
 *   dev-runtime mod unit
 * @property sections config-inheritance sections carried by this edge, or
 *   null for the kind's default. Config inheritance is convention-based:
 *   the target's explicitly declared values always win
 * @property packaging transitional shim for the legacy per-edge packaging
 *   mode (`shadow`/`none`). Dies when the packaging layer lands; new code
 *   must not read it
 * @property checks per-edge override of the global combination-check
 *   level (`"off"`/`"warn"`/`"error"`, case-insensitive), or null to
 *   inherit. Curated cross-era composition opts out here: era siblings
 *   genuinely differ in version and namespace, so the ad-hoc-composition
 *   diagnostics are noise the structure already accounts for. Kept as a
 *   string so validation stays lazy — the parse fires at the check, not
 *   at assignment
 */
data class CompositionEdge(
    val source: EnvironmentReference,
    val kind: CompositionEdgeKind,
    val compile: Boolean,
    val runtime: Boolean,
    val sections: Set<EnvironmentSection>? = null,
    val packaging: String? = null,
    val checks: String? = null,
    /**
     * Whether runtime/jar composition recurses through this edge into
     * the source's own composed content — decided transitive-by-default
     * (2026-11-30): a gametest/datagen env composing its parent era must
     * see the shared root the era itself composes. `false` composes the
     * source's own output only. Compile access never recurses either
     * way.
     */
    val transitive: Boolean = true
) {

    companion object {
        /**
         * The membership edge a `common` member carries to its root
         * source set: full compile/runtime stitching with the inherited
         * config sections today's implicit parent provides (all copy
         * sections except loader, side, and provider — the latter two
         * ride lazy property conventions instead).
         */
        @JvmStatic
        fun membership(source: EnvironmentReference): CompositionEdge = CompositionEdge(
            source = source,
            kind = CompositionEdgeKind.MEMBERSHIP,
            compile = true,
            runtime = true,
            sections = EnvironmentSection.COMBINE_DEFAULT - EnvironmentSection.SIDE - EnvironmentSection.PROVIDER
        )

        /**
         * An explicit compose edge: no compile sharing by default (sibling
         * slices are independent implementations), runtime inclusion on,
         * no config inheritance unless the user asks for sections.
         */
        @JvmStatic
        fun compose(
            source: EnvironmentReference,
            compile: Boolean = false,
            runtime: Boolean = true,
            sections: Set<EnvironmentSection>? = null,
            transitive: Boolean = true
        ): CompositionEdge = CompositionEdge(
            source = source,
            kind = CompositionEdgeKind.COMPOSE,
            compile = compile,
            runtime = runtime,
            sections = sections,
            transitive = transitive
        )
    }
}
