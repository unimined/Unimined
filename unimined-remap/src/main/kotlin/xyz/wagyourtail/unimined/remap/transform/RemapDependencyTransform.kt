package xyz.wagyourtail.unimined.remap.transform

import org.gradle.api.artifacts.transform.*
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.*
import xyz.wagyourtail.unimined.api.util.Perf
import xyz.wagyourtail.unimined.api.util.uniminedLogger
import xyz.wagyourtail.unimined.api.access.AccessModel
import xyz.wagyourtail.unimined.api.mapping.BundleMappingData
import xyz.wagyourtail.unimined.api.mapping.MappingBundle
import xyz.wagyourtail.unimined.api.mapping.MappingData
import xyz.wagyourtail.unimined.api.mapping.SerializedMappingData
import xyz.wagyourtail.unimined.api.spec.ClasspathScanAlias
import xyz.wagyourtail.unimined.api.spec.Side
import xyz.wagyourtail.unimined.remap.internal.ModMarkerScan
import xyz.wagyourtail.unimined.remap.internal.pipeline.PipelineRunner
import xyz.wagyourtail.unimined.remap.internal.pipeline.RuntimeRemapSpec
import xyz.wagyourtail.unimined.remap.spi.RemapSurface
import xyz.wagyourtail.unimined.remap.spi.StepSpec
import xyz.wagyourtail.commonskt.jvm.moveAtomicTo
import xyz.wagyourtail.commonskt.jvm.tempSibling
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-dependency remap: converts a `jar` artifact into one carrying
 * `unimined.namespace=<target>` by running the declared step pipeline.
 *
 * Runs inside Gradle's transform execution — cacheable, parallel, and
 * fired by any artifact resolution including IDE sync. Step impls are
 * rediscovered via `ServiceLoader` on the transform's classloader; mapping
 * data arrives through the serialized [MappingBundle] interchange.
 */
@CacheableTransform
abstract class RemapDependencyTransform : TransformAction<RemapDependencyTransform.Params> {

    interface Params : TransformParameters {

        @get:Input
        val sourceNamespace: Property<String>

        @get:Input
        val targetNamespace: Property<String>

        /**
         * Identity tag for logs — env + view context
         * (`envId`/`dev`, `envId`/`modImplementation`, …) so
         * parallel transforms from multi-sourceset projects are
         * distinguishable. Optional: absent labels fall back to the
         * input artifact name.
         */
        @get:Optional
        @get:Input
        val label: Property<String>

        /**
         * Mod indicators — when non-empty, artifacts without a marker
         * ([xyz.wagyourtail.unimined.remap.internal.ModMarkerScan])
         * pass through unmapped. Set only on mod views; environment
         * dev-artifact transforms leave it empty so the Minecraft jar
         * (unmarked by definition) is never skipped.
         */
        @get:Optional
        @get:Input
        val modMarkers: ListProperty<String>

        /**
         * Artifacts the view's `forceRemap` filters matched — the
         * user-side equivalent of `Fabric-Loom-Remap:true`. Membership
         * forces remap regardless of the marker scan (deps too plain
         * to self-describe but still referencing mapped classes).
         */
        @get:Optional
        @get:InputFiles
        @get:Classpath
        val forceRemapJars: ConfigurableFileCollection

        @get:Optional
        @get:InputFile
        @get:PathSensitive(PathSensitivity.NONE)
        val mappingFile: RegularFileProperty

        /** Serialized [MappingBundle] content — preferred over
         *  [mappingFile] since a string input carries no task dependency
         *  (transforms execute outside the task graph). */
        @get:Optional
        @get:Input
        val mappingBundleJson: Property<String>

        @get:InputFiles
        @get:Classpath
        val classpath: ConfigurableFileCollection

        /**
         * Jars whose classes live in a foreign namespace — scanned and
         * name-translated into [sourceNamespace] by the remap engine
         * rather than remapped as artifacts
         * ([xyz.wagyourtail.unimined.api.spec.RemapSpec.scanAliases]).
         */
        @get:Optional
        @get:InputFiles
        @get:Classpath
        val scanAliasJars: ConfigurableFileCollection

        @get:Optional
        @get:Input
        val scanAliasFromNs: Property<String>

        @get:Optional
        @get:InputFile
        @get:PathSensitive(PathSensitivity.NONE)
        val scanAliasMappingFile: RegularFileProperty

        /**
         * Serialized [AccessModel] — the merged AW/AT/CT rules of the
         * whole remap batch, identical across invocations, fed to
         * `needsAccessModel` steps as the analysis overlay. A string
         * input carries no task dependency, like [mappingBundleJson].
         */
        @get:Optional
        @get:Input
        val accessModel: Property<String>

        /**
         * The environment's side (`CLIENT`/`SERVER`/`MERGED`) for
         * env-scoped transforms — carried into [PipelineState] so steps
         * and jar processors can validate side-sensitive inputs.
         * Absent on env-agnostic transforms (mod views, standalone use).
         */
        @get:Optional
        @get:Input
        val envSide: Property<String>

        /**
         * The surface [stepSpecs] resolve against — `JAR` for
         * classpath/dev views, `SOURCES` for source-jar views (the
         * step pipeline selects impls per surface, e.g. UML's binary
         * vs PSI source remapper for `remap`).
         */
        @get:Input
        val surface: Property<RemapSurface>

        @get:Nested
        val stepSpecs: ListProperty<StepSpec>

    }

    @get:InputArtifact
    @get:Classpath
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val t0 = System.nanoTime()
        val input = inputArtifact.get().asFile.toPath()
        // per-jar scan — marker verdict + loom dep-jar manifest
        // contract (`Fabric-Loom-Remap` opt-in/out,
        // `Fabric-Loom-Known-Indy-BSMS`, `Fabric-Mapping-Namespace`).
        // Env-artifact transforms leave markers empty and skip this:
        // the Minecraft jar is always remapped and never scanned.
        val markers = parameters.modMarkers.getOrElse(emptyList())
        val jarInfo = if (markers.isNotEmpty()) {
            ModMarkerScan.scan(input, markers)
        } else null
        val spec = RuntimeRemapSpec(
            parameters.sourceNamespace.get(),
            parameters.targetNamespace.get(),
            parameters.classpath.files.map { it.toPath() },
            knownIndyBsms = jarInfo?.knownIndyBsms.orEmpty(),
            scanAliases = if (parameters.scanAliasFromNs.isPresent) {
                val fromNs = parameters.scanAliasFromNs.get()
                val aliasMappings = parameters.scanAliasMappingFile.get().asFile.toPath()
                parameters.scanAliasJars.files.map {
                    ClasspathScanAlias(it.toPath(), fromNs, aliasMappings)
                }
            } else emptyList()
        )
        val mappings = parameters.mappingBundleJson.orNull
            ?.let { json ->
                cachedMappingData("json-sha256:${json.length}:${sha256(json)}") {
                    decodeMappingData(json)
                }
            }
            ?: parameters.mappingFile.orNull
                ?.let { f ->
                    // key on path+mtime — environment bundles are
                    // content-addressed (immutable), but a user-supplied
                    // file can change under a stable path
                    val path = f.asFile.toPath()
                    val key = "file:$path:${Files.getLastModifiedTime(path).toMillis()}"
                    cachedMappingData(key) {
                        SerializedMappingData.readEither(path)
                    }
                }

        val output = outputs.file(
            "${input.toFile().nameWithoutExtension}-${spec.targetNamespace}.jar"
        ).toPath()
        // marked-jar filtering (mod views only): jars without a mod
        // indicator pass through unchanged — the pipeline would remap
        // nothing while paying full analysis cost per artifact.
        // `Fabric-Loom-Remap` overrides the marker verdict either way:
        // `true` forces remap of unmarked jars, `false` passes marked
        // jars through (loom's RemapRequirements semantics). The
        // view's `forceRemap` set is the user-side `true` equivalent —
        // deps too plain to self-describe but still mapped.
        val forced = input.toFile() in parameters.forceRemapJars.files
        val shouldRemap = forced || (jarInfo?.let { it.loomRemap ?: it.isMod } ?: true)
        if (markers.isNotEmpty() && !shouldRemap) {
            uniminedLogger(
                parameters.label.orNull ?: "",
                Logging.getLogger(RemapDependencyTransform::class.java)
            ).info(
                if (jarInfo!!.loomRemap == false)
                    "remap — ${input.fileName} declares Fabric-Loom-Remap:false; passing through unmapped"
                else
                    "remap — no mod markers in ${input.fileName}; passing through unmapped"
            )
            // temp + atomic move — a killed copy must not leave a
            // partial jar at the transform output (#78)
            val tmp = output.tempSibling()
            try {
                Files.copy(input, tmp, StandardCopyOption.REPLACE_EXISTING)
                tmp.moveAtomicTo(output)
            } finally {
                Files.deleteIfExists(tmp)
            }
            Perf.emit("transform", "input" to input.fileName.toString(),
                "label" to parameters.label.orNull, "passedThrough" to true,
                "ms" to (System.nanoTime() - t0) / 1_000_000)
            return
        }
        val workDir = Files.createTempDirectory("unimined-remap-")
        try {
            PipelineRunner.run(
                input = input,
                output = output,
                surface = parameters.surface.get(),
                stepSpecs = parameters.stepSpecs.get(),
                spec = spec,
                mappings = mappings,
                classpath = parameters.classpath.files.map { it.toPath() },
                workDir = workDir,
                logger = xyz.wagyourtail.unimined.api.util.uniminedLogger(Logging.getLogger(RemapDependencyTransform::class.java)),
                host = "${parameters.label.orNull?.let { "$it:" } ?: ""}remap ${input.fileName}",
                accessModel = parameters.accessModel.orNull?.let(AccessModel::parse),
                envSide = parameters.envSide.orNull?.let(Side::valueOf)
            )
        } finally {
            workDir.toFile().deleteRecursively()
            Perf.emit("transform", "input" to input.fileName.toString(),
                "label" to parameters.label.orNull, "passedThrough" to false,
                "ms" to (System.nanoTime() - t0) / 1_000_000)
        }
    }

    private companion object {

        /**
         * Decode the [Params.mappingBundleJson] input — `z64:` marks a
         * base64 [SerializedMappingData] zip (rich views incl. mapping
         * element metadata); anything else is a legacy row-only
         * [MappingBundle] JSON.
         */
        private fun decodeMappingData(json: String): MappingData =
            if (json.startsWith("z64:")) {
                val tmp = Files.createTempFile("unimined-mappings", ".zip")
                try {
                    Files.write(tmp, java.util.Base64.getDecoder().decode(json.substring(4)))
                    SerializedMappingData.readEither(tmp)
                } finally {
                    Files.deleteIfExists(tmp)
                }
            } else {
                BundleMappingData(MappingBundle.fromJson(json))
            }

        /**
         * Daemon-lifetime parse-once cache for decoded mapping data —
         * replaces the row-only [MappingBundle] cache; the z64 payload
         * decodes to the full serialized view set. A remap view fires
         * this transform once per dependency artifact, and every
         * invocation would otherwise re-parse the same serialized tree
         * (hundreds of MB live) concurrently.
         *
         * Keys are small digests rather than the z64 payload itself, and
         * values are soft: active remap work pins the tree it uses, but
         * completed multi-version builds must not pin every era's full
         * mapping tree for the daemon's lifetime. Under heap pressure the
         * next artifact reparses instead of the daemon OOMing.
         */
        val dataCache = ConcurrentHashMap<String, java.lang.ref.SoftReference<MappingData>>()

        /** Double-checked soft-ref lookup over [dataCache]; [decode]
         *  runs at most once per key even under concurrent first access. */
        private fun cachedMappingData(key: String, decode: () -> MappingData): MappingData {
            var data = dataCache[key]?.get()
            if (data == null) {
                synchronized(dataCache) {
                    data = dataCache[key]?.get()
                    if (data == null) {
                        data = decode()
                        dataCache[key] = java.lang.ref.SoftReference(data)
                    }
                }
            }
            return data!!
        }

        /** SHA-256 of a potentially very large serialized bundle string,
         *  chunked so the hash itself does not duplicate the payload. */
        private fun sha256(value: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var offset = 0
            while (offset < value.length) {
                val end = minOf(offset + 16 * 1024, value.length)
                digest.update(value.substring(offset, end).toByteArray(Charsets.UTF_8))
                offset = end
            }
            return digest.digest().joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
        }

    }

}
