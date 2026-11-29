package xyz.wagyourtail.unimined.mapping.uml

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.buffer
import okio.source
import org.gradle.api.GradleException
import xyz.wagyourtail.commonskt.reader.StringCharReader
import xyz.wagyourtail.unimined.api.mapping.*
import xyz.wagyourtail.unimined.api.util.Perf
import xyz.wagyourtail.unimined.api.util.ProgressGate
import xyz.wagyourtail.unimined.api.util.uniminedLogger
import xyz.wagyourtail.unimined.mapping.internal.CountingMappingSink
import xyz.wagyourtail.unimined.mapping.internal.detectUmlFormat
import xyz.wagyourtail.unimined.mapping.MappingTree
import xyz.wagyourtail.unimined.mapping.MutableMappingTree
import xyz.wagyourtail.unimined.mapping.Namespace
import xyz.wagyourtail.unimined.mapping.formats.FormatProvider
import xyz.wagyourtail.unimined.mapping.formats.FormatReaderSettings
import xyz.wagyourtail.unimined.mapping.formats.FormatRegistry
import xyz.wagyourtail.unimined.mapping.formats.umf.UMFB
import xyz.wagyourtail.unimined.mapping.formats.unpick.UnpickReader
import xyz.wagyourtail.unimined.mapping.jvms.four.two.one.InternalName
import xyz.wagyourtail.unimined.mapping.processors.SignatureFixesPostProcessor
import xyz.wagyourtail.unimined.mapping.sink.emit
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * UML-backed mapping reader — claims any materialized source whose files
 * UML's [FormatRegistry] can read (or whose `formatHint` names a UML
 * format). Multiple inner files merge into one tree.
 */
class UmlMappingProvider : MappingProvider {

    override val name = "uml"

    override fun supports(spec: MaterializedMappingSource): Boolean =
        spec.formatHint?.let { FormatRegistry.byName[it] != null }
            ?: spec.files.all { detect(it) != null }

    override fun resolve(
        source: MaterializedMappingSource,
        ctx: MappingContext
    ): MappingData = resolve(source, ctx, null)

    override fun resolve(
        source: MaterializedMappingSource,
        ctx: MappingContext,
        context: MappingTree?
    ): MappingData {
        val hint = source.formatHint?.let {
            FormatRegistry.byName[it]
                ?: throw GradleException("unknown UML mapping format '$it'")
        }
        val nsMap = source.nsMap
        // context formats (the MCP csv readers) mutate searge-keyed rows
        // on an existing tree — they must run after the base documents
        // and see the accumulating tree, not a null context
        val detected = source.files.associateWith { detect(it) }
        val files = source.files.sortedBy {
            (detected[it]?.mustBeAfter?.isNotEmpty() == true).compareTo(false)
        }
        // csv-only archives (mcp_snapshot/mcp_stable ship no base doc)
        // get their context from sibling sources — seed the accumulator
        // so their overlay readers still see the rows they rewrite
        val seedContext = context != null &&
                files.any { detected[it]?.mustBeAfter?.isNotEmpty() == true }
        // single-file sources with no namespace renaming can parse
        // straight into the result tree — the staging→emit second pass
        // would be a pure copy into an empty tree (~half the read cost
        // on the forge searge umf: 7.3 s emit for a 7.7 s parse).
        // never direct with a seeded context: a lone context format
        // would emit the seed back into the tree it iterates
        val direct = files.size == 1 && nsMap.isEmpty() && !seedContext
        // a trusted materialization is tree output — its rows are pairwise
        // non-mergeable, so the direct load can skip merge trials. Only on
        // the direct path: multi-file sources merge across file boundaries.
        val tree = if (source.trusted && direct)
            MutableMappingTree.canonical() else MutableMappingTree()
        if (seedContext) {
            context!!.emit(tree)
        }
        for (file in files) {
            val staged = Perf.span("mappings.read.parse",
                "env" to ctx.environmentId, "file" to file.name) {
                readTree(file, hint, ctx, tree, if (direct) tree else null, source.trusted)
            }
            if (!direct) {
                Perf.span("mappings.read.emit",
                    "env" to ctx.environmentId, "file" to file.name) {
                    staged.emit(
                        CountingMappingSink(tree, composeGate(file.name, ctx)),
                        nsRenamer = { ns -> nsMap[ns.name]?.let { Namespace(it) } ?: ns }
                    )
                }
            }
        }
        Perf.span("mappings.read.sigfix", "env" to ctx.environmentId) {
            applySignatureFixes(tree, source)
        }
        Perf.span("mappings.read.unpick", "env" to ctx.environmentId) {
            applyUnpickDefinitions(tree, source, ctx)
        }
        return UmlMappingData(tree, declarationMetadata(source))
    }

    /**
     * Progress for the file→tree merge emit — rows pushed into the merged
     * tree after the file's own parse (the second of the two merge passes
     * per source file).
     */
    private fun mlog(ctx: MappingContext) =
        uniminedLogger(ctx.environmentId, ctx.logger).subLogger("mappings")

    private fun composeGate(fileName: String, ctx: MappingContext) =
        ProgressGate { elapsed, done ->
            mlog(ctx).info { "$fileName: merged $done rows…" }
        }

    /**
     * Stamp archive extras (`extras/record_signatures.json`, the yarn
     * v2 signature-fix table) onto the resolved tree as
     * [xyz.wagyourtail.unimined.mapping.element.metadata.SignatureElement]
     * metadata. Keys are dst-side class names, so namespaces are tried
     * last-first; unmatched keys are ignored.
     */
    private fun applySignatureFixes(
        tree: MutableMappingTree,
        source: MaterializedMappingSource
    ) {
        val file = source.attachments["extras/record_signatures.json"] ?: return
        val fixes = Json.parseToJsonElement(file.readText()).jsonObject
            .mapValues { it.value.jsonPrimitive.content }
        var remaining = fixes
        for (ns in tree.namespaces.reversed()) {
            val hit = remaining.filterKeys {
                tree.getClass(ns, InternalName.unchecked(it)) != null
            }
            if (hit.isNotEmpty()) {
                SignatureFixesPostProcessor.applyFixes(tree, ns, hit)
                remaining = remaining - hit.keys
            }
            if (remaining.isEmpty()) break
        }
    }

    /**
     * Merge archive-shipped unpick definitions (`extras/definitions.unpick`
     * + `extras/unpick.json` — yarn, nostalgia, and any source following
     * the fabric-ecosystem extras convention) into the resolved tree as
     * constant groups, so the bytecode/source remap emitters unininline
     * magic numbers without the user wiring an unpick step by hand
     * (loom's long-standing behavior for yarn).
     *
     * The defs key their constants on the namespace `unpick.json`
     * declares (`intermediary` in practice) — relabeled through the
     * source's own namespace map, so nostalgia's calamus-carrying
     * `intermediary` column resolves to `calamus`/`calamusGen<N>`
     * exactly like the rows do. When no tree namespace matches (e.g.
     * the hop was renamed away by user composition) the defs are
     * dropped with a log note rather than mis-keyed.
     */
    private fun applyUnpickDefinitions(
        tree: MutableMappingTree,
        source: MaterializedMappingSource,
        ctx: MappingContext
    ) {
        val file = source.attachments["extras/definitions.unpick"] ?: return
        val declaredNs = source.attachments["extras/unpick.json"]?.let {
            runCatching {
                Json.parseToJsonElement(it.readText()).jsonObject["namespace"]
                    ?.jsonPrimitive?.content
            }.getOrNull()
        } ?: "intermediary"
        // the defs' key namespace is whatever unpick.json declares
        // (or the ecosystem-default `intermediary`), relabeled through
        // the source's own nsTransform — standalone artifacts whose
        // keys live elsewhere (paperweight's unobf-era zips key on
        // mojang names) declare that relabeling on their spec verb,
        // exactly like mapping rows do
        val base = Namespace(source.nsMap[declaredNs] ?: declaredNs)
        // metadata-only sources (standalone unpick archives — no mapping
        // rows of their own) yield an empty tree with no namespaces to
        // validate against; the relabeled keys land in composition
        if (tree.namespaces.any() && tree.namespaces.none { it.name == base.name }) {
            uniminedLogger(ctx.environmentId, ctx.logger).subLogger("mappings").info(
                "unpick definitions declare namespace '$declaredNs' (as '$base'), " +
                    "absent from the composed tree ${tree.namespaces.map { it.name }} — skipping"
            )
            return
        }
        val defs = runBlocking { UnpickReader.read(file.source().buffer()) }
        var count = 0
        for (group in defs.constantGroups) {
            val merged = tree.constantGroup(group.type, group.name, base)
            group.metadata.forEach(merged::addMetadata)
            count++
        }
        if (count > 0) {
            uniminedLogger(ctx.environmentId, ctx.logger).subLogger("mappings").info(
                "merged $count unpick constant groups from ${file.name} (ns '$base')"
            )
        }
    }

    /**
     * Surface the declaration's stable version metadata as
     * [MappingData.properties] — channel params for builtins
     * (`parchment`'s `mcVersion`/`version`), the notation for maven
     * sources — so post-processors can run compatibility checks.
     */
    private fun declarationMetadata(
        source: MaterializedMappingSource
    ): Map<String, String> = when (val declaration = source.declaration) {
        is BuiltinMappingSource -> {
            val properties = linkedMapOf("channel" to declaration.channel)
            for ((key, value) in declaration.params) {
                runCatching { value() }.getOrNull()?.let {
                    properties[key] = it
                    properties["${declaration.channel}.$key"] = it
                }
            }
            properties
        }

        is MavenMappingSource -> linkedMapOf("coordinate" to declaration.notation)
        else -> emptyMap()
    }

    private fun detect(path: Path): FormatProvider? = detectUmlFormat(path)

    private fun readTree(
        path: Path, hint: FormatProvider?, ctx: MappingContext,
        context: xyz.wagyourtail.unimined.mapping.MappingTree? = null,
        into: MutableMappingTree? = null,
        trusted: Boolean = false
    ) = runBlocking {
        val bytes = Files.readAllBytes(path)
        val binary = bytes.size >= 4 &&
                bytes[0] == 'U'.code.toByte() && bytes[1] == 'M'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'B'.code.toByte()
        val format = if (binary) null else hint ?: FormatRegistry.autodetectFormat(
            path.name, bytes.inputStream().source().buffer()
        ) ?: throw GradleException("unrecognized mapping format: $path")
        val slog = mlog(ctx)
        slog.lifecycle(
            "reading mappings ${path.name} (${format?.name ?: "umfb"} format)"
        )
        // emit into a counted staging tree — the reader's own emit is the
        // parse's hot loop, so each pushed row is real progress
        val gate = ProgressGate { elapsed, done ->
            slog.info { "${path.name}: parsed $done rows (${elapsed}ms)" }
        }
        (into ?: MutableMappingTree()).also { temp ->
            if (binary) {
                // binary payloads are unchecked by construction — the writer
                // only emits well-formed JVMS values
                UMFB.read(bytes, CountingMappingSink(temp, gate))
            } else {
                format!!.reader.readImpl(
                    StringCharReader(bytes.decodeToString().replace("\r", "")),
                    context,
                    CountingMappingSink(temp, gate),
                    emptyMap(),
                    // machine-written files (derived umf cache documents)
                    // skip JVMS revalidation — the writer already emitted
                    // well-formed types
                    if (trusted) FormatReaderSettings(unchecked = true) or format.reader
                    else format.reader
                )
            }
        }
    }

}
