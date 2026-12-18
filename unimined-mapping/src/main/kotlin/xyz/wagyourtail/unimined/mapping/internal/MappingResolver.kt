package xyz.wagyourtail.unimined.mapping.internal

import xyz.wagyourtail.commons.core.logger.Logger
import xyz.wagyourtail.commonskt.utils.toHex
import xyz.wagyourtail.unimined.api.mapping.*
import xyz.wagyourtail.unimined.api.util.Perf
import xyz.wagyourtail.unimined.api.util.uniminedLogger
import xyz.wagyourtail.unimined.mapping.*
import java.nio.file.Path
import xyz.wagyourtail.unimined.api.mapping.FileMappingSource
import xyz.wagyourtail.unimined.api.mapping.MaterializedMappingSource
import xyz.wagyourtail.unimined.api.mapping.MappingSource
import xyz.wagyourtail.unimined.api.mapping.SerializedMappingData
import xyz.wagyourtail.unimined.api.spec.Side
import xyz.wagyourtail.unimined.mapping.sink.emit
import xyz.wagyourtail.unimined.mapping.tree.impl.dollarInnerClassNames
import java.security.MessageDigest
import java.nio.file.Files

/**
 * The mapping resolution pipeline: materialize each declared source
 * through a [MappingSourceProviderRegistry]-selected source provider,
 * read each materialized source through a selected [MappingProviderRegistry]
 * provider, then merge the ordered parts through a selected
 * [MappingComposerRegistry] composer. Composed data then runs through
 * the [MappingPostProcessorRegistry] stages before being returned.
 */
internal object MappingResolver {

    /**
     * Drops the wrong side's `client.srg`/`server.srg` era document —
     * `mcp_legacy` zips ship BOTH, and pre-1.3 client/server obf
     * namespaces are independent, so composing the wrong side's rows
     * renames classes through a foreign namespace (same obf name,
     * different target) and permutes class contents. Only fires when
     * the pair is actually present; `null`/`MERGED` keeps everything.
     */
    private fun filterSideDocs(files: List<Path>, side: Side?): List<Path> {
        if (side == null || side == Side.MERGED || side == Side.COMMON)
            return files
        val other = if (side == Side.CLIENT) "server" else "client"
        val names = files.map { it.fileName.toString() }
        if (!names.any { it.equals("client.srg", true) } ||
            !names.any { it.equals("server.srg", true) }
        ) return files
        return files.filter { !it.fileName.toString().equals("$other.srg", true) }
    }

    /** Resolve [spec]'s declared sources into environment-level [MappingData]. */
    fun resolve(
        spec: MappingsSpecImpl,
        ctx: MappingContext,
        sourceProviders: MappingSourceProviderRegistry = MappingSourceProviderRegistry(),
        providers: MappingProviderRegistry = MappingProviderRegistry(),
        composers: MappingComposerRegistry = MappingComposerRegistry(),
        postProcessors: MappingPostProcessorRegistry = MappingPostProcessorRegistry()
    ): MappingData {
        val sources = spec.effectiveSources()
        val slog = uniminedLogger(ctx.environmentId, ctx.logger).subLogger("mappings")
        slog.lifecycle(
            "resolving mappings (${sources.size} sources)"
        )
        val tResolve = System.nanoTime()
        // named namespaces, in declaration order — each source's flagged
        // names plus the `"named"` document-column convention (1.x's
        // `outputs(ns, named)` tracking). The environment's dev namespace
        // defaults to the first entry present in the composed tree.
        val named = LinkedHashSet<String>()
        // materialize first — the materialized file set keys the
        // merged-output cache, and cheap materialization is shared by
        // hit and miss paths alike
        val mats = sources.mapNotNull { src ->
            var m = Perf.span("mappings.materialize",
                "env" to ctx.environmentId, "src" to src.toString().take(80)) {
                sourceProviders.select(src).materialize(src, ctx)
            }
            val filtered = filterSideDocs(m.files, ctx.envSide)
            if (filtered !== m.files) {
                m = RuntimeMaterializedMappingSource(
                    m.declaration, filtered, m.formatHint,
                    m.nsMap, m.namedNamespaces,
                    m.dollarInnerClassNamespaces, m.attachments, m.trusted
                )
            }
            if (m.files.isEmpty()) {
                // lazily-empty declarations (e.g. a conditional loader hop)
                // contribute no part — reading them would emit a tree with
                // no namespaces
                slog.debug(
                    "source $src materialized no files; skipping"
                )
                return@mapNotNull null
            }
            named += m.namedNamespaces
            src to m
        }
        val cacheFile = mergedMaterializedCacheFile(ctx, mats.map { it.second })
        val cachedData = cacheFile?.takeIf { Files.exists(it) }?.let { f ->
            runCatching {
                SerializedMappingData.readEither(f).also {
                    slog.lifecycle("merged mappings cache hit (${f.fileName})")
                }
            }.onFailure {
                slog.info("merged mappings cache read failed: ${it.message}")
            }.getOrNull()
        }
        var data = cachedData ?: run {
            // reads stay serial — measured: 3 parallel parses of the
            // ~500k-row sources took ~17 s each on a contended daemon
            // (CPU-bound parsing + GC, not IO), ~3× worse than the
            // ~8 s serial total. Parallelizing the merge/compose is
            // where the remaining serial budget actually sits.
            val parts = resolveParts(mats.map { it.second }, ctx, providers)
            val request = MappingComposeRequest(
                Perf.span("mappings.envCollapse", "env" to ctx.environmentId) {
                    envCollapse(parts, ctx)
                }
            )
            Perf.span("mappings.compose", "env" to ctx.environmentId,
                "parts" to request.parts.size) {
                composers.select(request).compose(request, ctx)
            }.also { composed ->
                cacheFile?.let { f ->
                    runCatching {
                        Files.createDirectories(f.parent)
                        Perf.span("mappings.bundleWrite", "env" to ctx.environmentId) {
                            SerializedMappingData.write(composed, f)
                        }
                    }.onFailure {
                        slog.info("merged mappings cache write failed: ${it.message}")
                    }
                }
            }
        }
        data.view<MappingTree>()?.namespaces
            ?.filter { it.name == "named" }
            ?.forEach { named += it.name }
        data = Perf.span("mappings.postProcess", "env" to ctx.environmentId) {
            postProcessors.process(data, ctx)
        }
        if (named.isNotEmpty()) {
            data = object : MappingData by data {
                override val properties = data.properties +
                        (NAMED_NAMESPACES_KEY to named.joinToString(","))
            }
        }
        // spec-scoped enrichments (transform wiring — e.g. jar-processor
        // mapping mutations) run after the global registry
        for (postProcessor in spec.postProcessors) {
            data = Perf.span("mappings.specPost", "env" to ctx.environmentId,
                "pp" to postProcessor.javaClass.simpleName) {
                postProcessor.process(data, ctx)
            }
        }
        spec.namespaces = data.view<MappingTree>()?.namespaces?.map { it.name }
            ?: emptyList()
        Perf.emit("mappings.resolve", "env" to ctx.environmentId,
            "ms" to (System.nanoTime() - tResolve) / 1_000_000,
            "cacheHit" to (cachedData != null), "sources" to sources.size)
        return data
    }

    /**
     * Resolve each materialized source into a part, in declaration
     * order. Context-dependent sources (the MCP csv overlays) rewrite
     * rows streamed from an existing tree, so each part is fed the
     * union of the trees resolved before it — csv-only archives
     * (`mcp_snapshot`/`mcp_stable` ship no base doc) then see the
     * sibling source carrying the rows they key on. Accumulation
     * stops at the last context-dependent part so specs without csv
     * overlays pay nothing.
     */
    private fun resolveParts(
        mats: List<MaterializedMappingSource>,
        ctx: MappingContext,
        providers: MappingProviderRegistry
    ): List<MappingData> {
        val slog = uniminedLogger(ctx.environmentId, ctx.logger).subLogger("mappings")
        val lastContextConsumer = mats.indexOfLast { m ->
            m.files.any {
                detectUmlFormat(it, m.formatHint)?.mustBeAfter?.isNotEmpty() == true
            }
        }
        val overlayContext = MutableMappingTree()
        var contextLive = false
        val parts = ArrayList<MappingData>(mats.size)
        for ((index, m) in mats.withIndex()) {
            val t0 = System.nanoTime()
            val part = Perf.span("mappings.read", "env" to ctx.environmentId,
                "files" to m.files.size) {
                providers.select(m).resolve(
                    m, ctx, if (contextLive) overlayContext else null
                )
            }
            // source-declared `__` inner-class markers normalize to JVM
            // `$` names before the part joins compose — renest, exports
            // and caches then see binary names (1.x's feather insertInto
            // delegator parity)
            if (m.dollarInnerClassNamespaces.isNotEmpty()) {
                (part.view<MappingTree>() as? MutableMappingTree)
                    ?.dollarInnerClassNames(
                        m.dollarInnerClassNamespaces
                            .mapTo(mutableSetOf()) { Namespace(it) }
                    )
            }
            parts += part
            slog.lifecycle(
                "resolved ${m.files.joinToString { it.fileName.toString() }} in ${(System.nanoTime() - t0) / 1_000_000}ms"
            )
            if (index < lastContextConsumer) {
                parts.last().view<MappingTree>()?.let {
                    it.emit(overlayContext)
                    contextLive = true
                }
            }
        }
        return parts
    }

    /** Materialize all effective sources in [spec] — keeps each
     *  declaration's `nsMap`/`formatHint`/`namedNamespaces` so consumers
     *  (e.g. bundle tasks) can re-read the files with the same relabels
     *  the declared pipeline applies. */
    fun materializeSources(
        spec: MappingsSpecImpl,
        ctx: MappingContext,
        sourceProviders: MappingSourceProviderRegistry = MappingSourceProviderRegistry()
    ): List<MaterializedMappingSource> = spec.effectiveSources().mapNotNull { src ->
        val m = sourceProviders.select(src).materialize(src, ctx)
        val filtered = filterSideDocs(m.files, ctx.envSide)
        if (filtered.isEmpty()) return@mapNotNull null
        if (filtered !== m.files) RuntimeMaterializedMappingSource(
            m.declaration, filtered, m.formatHint,
            m.nsMap, m.namedNamespaces,
            m.dollarInnerClassNamespaces, m.attachments, m.trusted
        ) else m
    }

    /**
     * Read materialized sources (files + declaration metadata) through
     * the provider + composer pipeline — the bundle-task path, where
     * the original spec no longer exists but relabels still apply.
     */
    fun readMaterialized(
        mats: List<MaterializedMappingSource>,
        ctx: MappingContext,
        providers: MappingProviderRegistry = MappingProviderRegistry(),
        composers: MappingComposerRegistry = MappingComposerRegistry(),
        postProcessors: MappingPostProcessorRegistry = MappingPostProcessorRegistry()
    ): MappingData {
        val slog = uniminedLogger(ctx.environmentId, ctx.logger).subLogger("mappings")
        val named = LinkedHashSet<String>()
        val resolved = mats.filter { m ->
            if (m.files.isEmpty()) return@filter false
            named += m.namedNamespaces
            true
        }
        // Same composed-data cache as the declared-source path: bundle
        // tasks otherwise re-parse and re-compose every era's sources
        // even though wiring/env resolution just produced the identical
        // merged tree. On multi-version builds that duplicated object
        // graph is a daemon-scale peak, not a small optimization.
        val cacheFile = mergedMaterializedCacheFile(ctx, resolved)
        var data = cacheFile?.takeIf { Files.exists(it) }?.let { f ->
            runCatching {
                SerializedMappingData.readEither(f).also {
                    slog.lifecycle("merged mappings cache hit (${f.fileName})")
                }
            }.onFailure {
                slog.info("merged mappings cache read failed: ${it.message}")
            }.getOrNull()
        }
        if (data == null) {
            val parts = resolveParts(resolved, ctx, providers)
            val request = MappingComposeRequest(envCollapse(parts, ctx))
            data = composers.select(request).compose(request, ctx).also { composed ->
                cacheFile?.let { f ->
                    runCatching {
                        Files.createDirectories(f.parent)
                        SerializedMappingData.write(composed, f)
                    }.onFailure {
                        slog.info("merged mappings cache write failed: ${it.message}")
                    }
                }
            }
        }
        var result = data
        result.view<MappingTree>()?.namespaces
            ?.filter { it.name == "named" }
            ?.forEach { named += it.name }
        if (named.isNotEmpty()) {
            result = object : MappingData by result {
                override val properties = result.properties +
                        (NAMED_NAMESPACES_KEY to named.joinToString(","))
            }
        }
        return postProcessors.process(result, ctx)
    }

    /**
     * Read pre-materialized files through the provider + composer pipeline —
     * the task/transform path, where declarations no longer exist.
     */
    fun readFiles(
        files: List<Path>,
        ctx: MappingContext,
        providers: MappingProviderRegistry = MappingProviderRegistry(),
        composers: MappingComposerRegistry = MappingComposerRegistry(),
        postProcessors: MappingPostProcessorRegistry = MappingPostProcessorRegistry()
    ): MappingData {
        val slog = uniminedLogger(ctx.environmentId, ctx.logger).subLogger("mappings")
        val tResolve = System.nanoTime()
        val files = filterSideDocs(files, ctx.envSide)
        val cacheFile = mergedCacheFile(ctx, files)
        var data = cacheFile?.takeIf { Files.exists(it) }?.let { f ->
            runCatching {
                SerializedMappingData.readEither(f).also {
                    slog.lifecycle("merged mappings cache hit (${f.fileName})")
                }
            }.onFailure {
                slog.info("merged mappings cache read failed: ${it.message}")
            }.getOrNull()
        }
        val cacheHit = data != null
        if (data == null) {
            val parts = files.map { file ->
                RuntimeMaterializedMappingSource(
                    RawFileSource(file), listOf(file), null
                )
            }.let { resolveParts(it, ctx, providers) }
            val request = MappingComposeRequest(envCollapse(parts, ctx))
            val t1 = System.nanoTime()
            data = composers.select(request).compose(request, ctx).also { composed ->
                cacheFile?.let { f ->
                    runCatching {
                        Files.createDirectories(f.parent)
                        SerializedMappingData.write(composed, f)
                    }.onFailure {
                        slog.info("merged mappings cache write failed: ${it.message}")
                    }
                }
                slog.lifecycle(
                    "composed ${parts.size} parts in ${(System.nanoTime() - t1) / 1_000_000}ms"
                )
            }
        }
        Perf.emit("mappings.readFiles", "env" to ctx.environmentId,
            "ms" to (System.nanoTime() - tResolve) / 1_000_000,
            "cacheHit" to cacheHit,
            "files" to files.size)
        return postProcessors.process(data, ctx)
    }

    /**
     * Sided envs fold the `ns:<side>` columns back into their base
     * `ns` per part ([MappingTree.envView] — sided wins, the other
     * side's rows drop) so compose/fill operate on the env's plain
     * two-namespace domain. `mcp_legacy`-era csvs route member names
     * by their `side` column into `mcp:client`/`mcp:server`; without
     * the fold a `searge -> mcp` remap sees an empty `mcp` layer and
     * emits identity. MERGED/nil sides keep env columns verbatim.
     */
    private fun envCollapse(
        parts: List<MappingData>, ctx: MappingContext
    ): List<MappingData> {
        val env = when (ctx.envSide) {
            Side.CLIENT -> "client"
            Side.SERVER -> "server"
            else -> return parts
        }
        return parts.map { part ->
            val tree = part.view<MappingTree>() ?: return@map part
            if (tree.namespaces.none { it.splitEnv().second == env }) {
                return@map part
            }
            val collapsed = tree.envView(env)
            object : MappingData by part {
                @Suppress("UNCHECKED_CAST")
                override fun <T : Any> view(type: Class<T>): T? =
                    if (type == MappingTree::class.java) collapsed as T
                    else part.view(type)
            }
        }
    }

    /**
     * Global merged-output cache file for this spec, or `null` when the
     * spec is not globally cacheable. Key = sha1 over each materialized
     * file's content plus per-source parse hints — project-file
     * ("stub") inputs land in isolated keys by content, so they are
     * safe to cache rather than needing 1.x's local-only carve-out.
     */
    private fun mergedMaterializedCacheFile(
        ctx: MappingContext,
        mats: List<MaterializedMappingSource>
    ): Path? {
        val root = ctx.globalCacheDir ?: return null.also {
            uniminedLogger(ctx.environmentId, ctx.logger)
                .subLogger("mappings")
                .info("merged-cache disabled: no globalCacheDir")
        }
        // Content-keying subsumes 1.x's "no stubs -> global" rule: a
        // project file's hash differs across projects, so stubbed specs
        // naturally get isolated keys while identical ones legitimately
        // share. Unhashable (missing/lazy) files just disable the cache.
        val md = MessageDigest.getInstance("SHA-1")
        fun put(s: String) = md.update(s.toByteArray(Charsets.UTF_8))
        put("unimined-merged-v10")
        put(ctx.envSide?.name ?: "unspecified")
        // v10: copied member descriptors are repaired against the completed
        // composed class domain — sided MCP rows no longer serialize official
        // descriptors into base mcp cells.
        // v9: merged/common envs union row-env cells (`mcp:client` et al)
        // into missing base cells after composition — FG2-era member
        // names materialize in the merged dev namespace. envSide is now
        // part of the key because the composed shape depends on it.
        // v8: fill pairs chain base columns only — sided sources
        // interleaving `ns:env` columns no longer parent base targets
        // on env cells joined rows never carry, so FG2-era
        // searge -> mcp class cells fill again
        // v7: source-declared `__` inner-class markers (feather named
        // columns) normalize to `$` at read — composed output differs
        // from v6 which carried raw `__` cells
        // v6: context-dependent parts (MCP csv overlays) now read
        // against the union of prior parts' trees — csv-only archives
        // produce populated member rows instead of empty columns.
        // v5: sided envs env-collapse parts pre-compose (mcp:client
        // folds into mcp) + single-part trees now fill too —
        // both change composed output vs v4
        for (m in mats) {
            put(m.formatHint ?: "")
            put(m.nsMap.toString())
            put(m.namedNamespaces.sorted().toString())
            for (f in m.files) {
                put(f.fileName.toString())
                val bytes = runCatching { Files.readAllBytes(f) }
                    .getOrNull() ?: return null
                md.update(bytes)
            }
        }
        return root.resolve("mappings-merged").resolve(
            md.digest().toHex() + ".json"
        )
    }

    /** File-keyed variant — the spec-less `readFiles` path. */
    private fun mergedCacheFile(
        ctx: MappingContext, files: List<Path>
    ): Path? {
        val root = ctx.globalCacheDir ?: return null
        val md = MessageDigest.getInstance("SHA-1")
        fun put(s: String) = md.update(s.toByteArray(Charsets.UTF_8))
        put("unimined-readfiles-v5")
        put(ctx.envSide?.name ?: "unspecified")
        // v5: same copied-member-descriptor repair as merged-v10.
        // v4: same merged-env union as merged-v9; envSide keys the
        // composed shape.
        // v3: same cross-part overlay context as merged-v6 —
        // csv files read against prior files' trees
        for (f in files) {
            put(f.fileName.toString())
            val bytes = runCatching { Files.readAllBytes(f) }
                .getOrNull() ?: return null
            md.update(bytes)
        }
        return root.resolve("mappings-merged").resolve(
            md.digest().toHex() + ".json"
        )
    }

    fun standaloneContext(
        environmentId: String, logger: Logger, globalCacheDir: Path? = null,
        envSide: Side? = null
    ): MappingContext =
        RuntimeMappingContext(environmentId, logger, null, globalCacheDir, envSide = envSide, mavenResolver = { notation ->
            throw UnsupportedOperationException(
                "maven resolution is not available here; materialize '$notation' " +
                        "through the environment's mapping spec first"
            )
        })

    /** Synthetic declaration for files materialized outside the DSL. */
    internal class RawFileSource(private val file: Path) : MappingSource {
        override fun toString() = "file:$file"
    }

}
