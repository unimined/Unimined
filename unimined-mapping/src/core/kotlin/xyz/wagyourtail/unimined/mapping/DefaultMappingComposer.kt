package xyz.wagyourtail.unimined.mapping

import xyz.wagyourtail.unimined.api.mapping.*
import xyz.wagyourtail.unimined.api.spec.Side
import xyz.wagyourtail.unimined.api.util.Perf
import xyz.wagyourtail.unimined.api.util.uniminedLogger
import xyz.wagyourtail.unimined.api.util.ProgressGate
import xyz.wagyourtail.unimined.mapping.element.MappingElement
import xyz.wagyourtail.unimined.mapping.element.MetadataElement
import xyz.wagyourtail.unimined.mapping.element.mapping.MutableClassMapping
import xyz.wagyourtail.unimined.mapping.element.mapping.MutableFieldMapping
import xyz.wagyourtail.unimined.mapping.element.mapping.MutableLocalVariableMapping
import xyz.wagyourtail.unimined.mapping.element.mapping.MutableMethodMapping
import xyz.wagyourtail.unimined.mapping.element.mapping.MutablePackageMapping
import xyz.wagyourtail.unimined.mapping.element.mapping.MutableParameterMapping
import xyz.wagyourtail.unimined.mapping.element.mapping.MutableWildcardMapping
import xyz.wagyourtail.unimined.mapping.element.metadata.MetadataParent
import xyz.wagyourtail.unimined.mapping.internal.CountingMappingSink
import xyz.wagyourtail.unimined.mapping.sink.emit
import xyz.wagyourtail.unimined.mapping.tree.impl.fillMissingNames
import xyz.wagyourtail.unimined.mapping.tree.impl.renest
import kotlin.reflect.KClass

/**
 * The host fallback composer: merges ordered per-source [MappingData] into
 * one environment MappingData.
 *
 * Every part must expose the canonical UML [MappingTree] view — UML is
 * the mapping model, so there is no longer an adaptation path for
 * alternate tree shapes. Trees merge by emitting each part's tree into
 * one [MutableMappingTree] in declaration order — the same matching-name
 * merge UML's own resolver uses (a part whose base namespace was provided
 * by an earlier part chains onto it). Non-tree view kinds supplied by
 * multiple parts resolve last-declaration-wins, preserving each supported
 * view rather than flattening into rename rows.
 */
class DefaultMappingComposer : MappingComposer {

    override val name = "default"

    override fun supports(spec: MappingComposeRequest): Boolean =
        spec.parts.all { it.viewTypes.contains(MappingTree::class) }

    override fun compose(request: MappingComposeRequest, ctx: MappingContext): MappingData {
        if (request.parts.isEmpty()) return ViewMapMappingData(emptyMap())
        // a lone tree-less part passes through verbatim; a lone tree
        // still needs the renest+fill pipeline below — its own hop
        // chain (e.g. official→searge→mcp inside one mcp_legacy zip)
        // carries gaps the fill propagates
        if (request.parts.size == 1 &&
            request.parts.single().view<MappingTree>() == null
        ) return request.parts.single()

        val trees = request.parts.mapIndexed { index, part ->
            part.view<MappingTree>() ?: throw IllegalStateException(
                "cannot compose mapping source ${index + 1} of " +
                        "${request.parts.size} in '${ctx.environmentId}': it does " +
                        "not expose a UML MappingTree view — declare a source the " +
                        "UML MappingProvider can resolve or supply a custom " +
                        "MappingComposer"
            )
        }

        val composed = MutableMappingTree()
        // merge pass can take tens of seconds on real bundles — count rows
        // so the log shows progress instead of stalling. total counts every
        // element emit() pushes: contents subtrees + attached metadata
        // (inner classes etc. are pushed as MetadataElement rows)
        fun metaCount(m: MetadataElement): Long =
            1L + ((m as? MetadataParent)?.metadata ?: emptyList()).sumOf(::metaCount)
        fun elCount(e: MappingElement): Long =
            1L + e.contents.sumOf(::elCount) +
                ((e as? MetadataParent)?.metadata ?: emptyList()).sumOf(::metaCount)
        val total = Perf.span("mappings.compose.count",
            "env" to ctx.environmentId) {
            trees.sumOf { tree ->
                tree.packages.sumOf(::elCount) + tree.classes.sumOf(::elCount) +
                    tree.constantGroups.sumOf(::elCount)
            }
        }
        val slog = uniminedLogger(ctx.environmentId, ctx.logger).subLogger("mappings")
        val gate = ProgressGate { elapsed, done ->
            slog.info {
                "composing: $done/$total rows (${done * 100 / total.coerceAtLeast(1)}%) in ${elapsed}ms"
            }
        }
        slog.lifecycle(
            "composing ${trees.size} mapping parts ($total rows)"
        )
        val counted = CountingMappingSink(composed, gate)
        Perf.span("mappings.compose.emit", "env" to ctx.environmentId) {
            for (tree in trees) tree.emit(counted)
        }

        // relocate inner classes their source namespace left unmapped under
        // the mapped parent (Outer$1 -> mapped/Outer$1) — verbatim name fill
        // would strand them in the source package and break javac nests
        Perf.span("mappings.compose.renest", "env" to ctx.environmentId) {
            for (tree in trees) {
                val srcNs = tree.namespaces.firstOrNull() ?: continue
                composed.renest(srcNs, tree.namespaces.drop(1).toSet())
            }
        }

        // merged/common environments consume the union of both physical
        // distributions. Row-env emit keeps sided cells in `ns:client` /
        // `ns:server` (leaving the base column to genuinely joined rows),
        // which is the right side-presence model but starves the merged
        // domain: MCP's client-only `getMinecraft` never materializes in
        // base `mcp`, so an official -> mcp remap keeps `func_*`. Union
        // sided cells into their missing base cells after row merging —
        // doing it post-merge augments rows without cross-merging the
        // disjoint split-official client/server row sets. Joined/base
        // cells win; otherwise client beats server. The env columns stay
        // on the rows for per-side views and split-official pre-merge
        // remaps.
        if (ctx.envSide == Side.MERGED || ctx.envSide == Side.COMMON) {
            Perf.span("mappings.compose.envUnion", "env" to ctx.environmentId) {
                composed.unionEnvColumns()
            }
        }

        // fill missing namespace names along each part's hop chain —
        // a member unmapped by a later source keeps its parent hop's name
        // (yarn-unmapped members stay `field_*`, not `official`; srg-era
        // class names in `searge` propagate to `mcp`, not `official`).
        // Each target namespace is filled by the first part providing it.
        Perf.span("mappings.compose.fill", "env" to ctx.environmentId) {
            val filled = mutableSetOf<Namespace>()
            val toFill = mutableListOf<Pair<Namespace, Set<Namespace>>>()
            for (tree in trees) {
                // pair base columns only — env-suffixed side columns
                // (`official:client`, …) interleave with the base chain
                // in sided sources, and zipWithNext over the raw list
                // pairs a base target with an env parent whose cells
                // joined rows never carry (searge:server -> mcp filled
                // nothing, identity-copying FG2-era dev remaps). Env
                // columns are side-presence markers — never fill
                // parents nor targets — so the hop chain is the base
                // subsequence
                val baseChain = tree.namespaces.filter {
                    it.splitEnv().second == null
                }
                for ((parent, target) in baseChain.zipWithNext()) {
                    if (target !in filled) {
                        toFill += parent to setOf(target)
                        filled += target
                    }
                }
            }
            composed.fillMissingNames(*toFill.toTypedArray())
        }

        // Tree emission materializes desc-less member cells eagerly. On
        // sided MCP rows that happens before the merged-env union has
        // supplied base class cells, so the mcp cell can inherit the
        // official descriptor verbatim (`()Lbao;`) instead of its class-
        // remapped form (`()Lnet/minecraft/client/Minecraft;`). Now that
        // composition, renesting, sided union, and hop fill have produced
        // the complete class domain, repair exactly those absent/verbatim
        // copies. Genuinely distinct explicit descriptors are left alone.
        Perf.span("mappings.compose.memberDescs", "env" to ctx.environmentId) {
            composed.repairCopiedMemberDescriptors()
        }

        val views = linkedMapOf<KClass<*>, Any>(
            MappingTree::class to composed
        )
        for (part in request.parts) {
            for (type in part.viewTypes) {
                if (type == MappingTree::class) continue
                val previous = views.put(type, part.view(type.java)!!)
                if (previous != null) {
                    uniminedLogger(ctx.environmentId, ctx.logger).subLogger("mappings").info(
                        "view ${type.simpleName} supplied by " +
                                "multiple sources; using the last declaration"
                    )
                }
            }
        }
        // metadata merges property-wise rather than last-wins, so every
        // source's version/channel keys survive composition
        val properties = request.parts.fold(emptyMap<String, String>()) { acc, part ->
            acc + part.properties
        }
        return ViewMapMappingData(views, properties)
    }

}


/** Repair member descriptors copied verbatim across namespaces before the
 * composed class mapping domain was complete. Only absent descriptors and
 * cells byte-identical to their donor are rewritten; a distinct explicit
 * target descriptor is authoritative and must not be recomputed. */
private fun MutableMappingTree.repairCopiedMemberDescriptors() {
    val baseOrder = namespaces.filter { it.splitEnv().second == null }

    for (cls in classes) {
        for (method in cls.methods) {
            if (method !is MutableMethodMapping) continue
            val donor = baseOrder.asSequence()
                .mapNotNull { ns -> method.entries[ns]?.takeIf { it.descriptor != null }?.let { ns to it } }
                .firstOrNull()
                ?: method.entries.entries.firstOrNull { it.value.descriptor != null }
                    ?.let { it.key to it.value }
                ?: continue
            val donorNs = donor.first.splitEnv().first
            val donorDesc = donor.second.descriptor ?: continue
            val updates = mutableMapOf<Namespace, xyz.wagyourtail.unimined.mapping.jvms.ext.MethodNameAndDescriptor>()
            for ((ns, cell) in method.entries) {
                val targetNs = ns.splitEnv().first
                if (targetNs == donorNs || targetNs !in namespaces) continue
                val mapped = map(donorNs, targetNs, donorDesc)
                val current = cell.descriptor
                if ((current == null || current == donorDesc) && current != mapped) {
                    updates[ns] = cell.name.withMethodDesc(mapped)
                }
            }
            if (updates.isNotEmpty()) method.setEntries(updates)
        }

        for (field in cls.fields) {
            if (field !is MutableFieldMapping) continue
            val donor = baseOrder.asSequence()
                .mapNotNull { ns -> field.entries[ns]?.takeIf { it.descriptor != null }?.let { ns to it } }
                .firstOrNull()
                ?: field.entries.entries.firstOrNull { it.value.descriptor != null }
                    ?.let { it.key to it.value }
                ?: continue
            val donorNs = donor.first.splitEnv().first
            val donorDesc = donor.second.descriptor ?: continue
            val updates = mutableMapOf<Namespace, xyz.wagyourtail.unimined.mapping.jvms.ext.FieldNameAndDescriptor>()
            for ((ns, cell) in field.entries) {
                val targetNs = ns.splitEnv().first
                if (targetNs == donorNs || targetNs !in namespaces) continue
                val mapped = map(donorNs, targetNs, donorDesc)
                val current = cell.descriptor
                if ((current == null || current == donorDesc) && current != mapped) {
                    updates[ns] = cell.name.withFieldDesc(mapped)
                }
            }
            if (updates.isNotEmpty()) field.setEntries(updates)
        }
    }
}

/**
 * Missing base-column cells to add for a merged-environment union.
 * A base cell already on the row is authoritative (it denotes a member
 * genuinely present in both distributions); among sided cells client
 * wins over server, matching the merged-jar resource conflict order.
 */
private fun <V> envUnionAdditions(
    names: Map<Namespace, V>
): Map<Namespace, V> {
    if (names.isEmpty()) return emptyMap()
    val additions = mutableMapOf<Namespace, Pair<Int, V>>()
    for ((ns, value) in names) {
        val (base, env) = ns.splitEnv()
        if (env == null || base in names) continue
        val priority = when (env) {
            "client" -> 0
            "server" -> 1
            else -> 2
        }
        val current = additions[base]
        if (current == null || priority < current.first) {
            additions[base] = priority to value
        }
    }
    return additions.mapValues { it.value.second }
}

/**
 * Materialize the merged-environment union domain in-place: sided
 * `ns:client`/`ns:server` cells also become the base `ns` cell when the
 * row has no joined cell. This is deliberately row-local and runs after
 * the merge pass — split-official rows for the two distributions must
 * remain distinct for their per-side pre-merge remaps.
 */
private fun MutableMappingTree.unionEnvColumns() {
    // headers normally already carry the base columns (the MCP csv
    // readers declare src/dst even when every row is sided), but make
    // the unioned cells valid on sparse hand-written trees too
    addNamespaces(namespaces.map { it.splitEnv().first })
    for (pkg in packages) {
        val additions = envUnionAdditions(pkg.names)
        if (additions.isNotEmpty()) {
            (pkg as? MutablePackageMapping)?.setNames(additions)
        }
    }
    for (cls in classes) {
        if (cls !is MutableClassMapping) continue
        val classAdditions = envUnionAdditions(cls.names)
        if (classAdditions.isNotEmpty()) cls.setNames(classAdditions)
        for (field in cls.fields) {
            if (field !is MutableFieldMapping) continue
            val additions = envUnionAdditions(field.entries)
            if (additions.isNotEmpty()) field.setEntries(additions)
        }
        for (method in cls.methods) {
            if (method !is MutableMethodMapping) continue
            val additions = envUnionAdditions(method.entries)
            if (additions.isNotEmpty()) method.setEntries(additions)
            for (param in method.parameters) {
                val paramAdditions = envUnionAdditions(param.names)
                if (paramAdditions.isNotEmpty()) {
                    (param as? MutableParameterMapping)?.setNames(paramAdditions)
                }
            }
            for (local in method.localVariables) {
                val localAdditions = envUnionAdditions(local.names)
                if (localAdditions.isNotEmpty()) {
                    (local as? MutableLocalVariableMapping)?.setNames(localAdditions)
                }
            }
        }
        for (wildcard in cls.wildcards) {
            val additions = envUnionAdditions(wildcard.descs)
            if (additions.isNotEmpty()) {
                (wildcard as? MutableWildcardMapping)?.setDescriptors(additions)
            }
        }
    }
}
