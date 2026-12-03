package xyz.wagyourtail.unimined.runs.internal

import java.io.File
import java.util.jar.JarFile

/**
 * Static audit of a fully-assembled launch plan — catches wiring
 * bugs a successful exec would surface as launch-time failures
 * (`ClassNotFoundException: KnotClient` when the loader never made
 * the prod classpath). Runs inside `run<Name>` when
 * `-Punimined.run.verify=true` is set; no JVM is forked.
 *
 * Checks:
 * - every classpath entry exists on disk (stale conf wiring)
 * - the resolved main class is present on the classpath
 * - loader-required resources — `mappings/mappings.tiny` when a
 *   `fabric.gameMappingNamespace` sysprop is set (fabric-family
 *   prod/intermediary signal; the loader's `MappingConfiguration`
 *   resolves the runtime namespace through it)
 * - javaagent jars exist
 * - the asset index exists when declared
 * - classpath bytecode does not exceed the launch JVM's class-file
 *   version (era-correct JVM audit — a too-old toolchain pick otherwise
 *   surfaces as `UnsupportedClassVersionError` at class-load)
 */
internal object LaunchVerifier {

    /** One finding; `error = true` fails the task. */
    data class Finding(val error: Boolean, val message: String)

    fun verify(
        mainClass: String?,
        classpath: List<File>,
        jvmArgs: List<String>,
        javaagents: List<File>,
        assetIndex: File?,
        javaVersion: Int? = null,
    ): List<Finding> = buildList {
        if (classpath.isEmpty()) {
            add(Finding(true, "launch classpath is empty"))
        }
        classpath.filter { !it.exists() }.forEach {
            add(Finding(true, "classpath entry missing on disk: ${it.absolutePath}"))
        }
        if (mainClass.isNullOrBlank()) {
            add(Finding(true, "no main class resolved"))
        } else {
            val entry = mainClass.replace('.', '/') + ".class"
            if (!classpathHas(classpath, entry)) {
                add(Finding(true,
                    "main class '$mainClass' not found on the classpath " +
                            "(${classpath.size} entries)"))
            }
        }
        // fabric-family prod: the runtime-namespace flag requires the
        // relabeled mappings jar — its absence fails at loader init,
        // not as a CNFE, but the check is identical in shape
        if (jvmArgs.any { it.startsWith("-Dfabric.gameMappingNamespace=") } &&
            !classpathHas(classpath, "mappings/mappings.tiny")) {
            add(Finding(true,
                "fabric.gameMappingNamespace is set but no classpath " +
                        "entry carries mappings/mappings.tiny"))
        }
        javaagents.filter { !it.isFile }.forEach {
            add(Finding(true, "javaagent missing on disk: ${it.absolutePath}"))
        }
        if (assetIndex != null && !assetIndex.isFile) {
            add(Finding(true, "asset index missing on disk: ${assetIndex.absolutePath}"))
        }
        // era-correct JVM audit — any class file whose major version
        // exceeds the launch JVM's is a guaranteed
        // `UnsupportedClassVersionError` at class-load. Multi-release
        // `META-INF/versions/` entries are exempt: the runtime only
        // loads them when it already satisfies their floor.
        if (javaVersion != null) {
            val expectedMajor = 44 + javaVersion
            val offenders = classpath.filter { it.exists() }.mapNotNull { file ->
                maxBytecodeMajor(file)?.takeIf { it > expectedMajor }
                    ?.let { file to it }
            }
            if (offenders.isNotEmpty()) {
                val worst = offenders.sortedByDescending { it.second }
                add(Finding(true,
                    "classpath bytecode exceeds the launch JVM " +
                            "(Java $javaVersion) on ${offenders.size} " +
                            "entr${if (offenders.size == 1) "y" else "ies"}: " +
                            worst.take(3).joinToString {
                                "${it.first.name} needs Java ${it.second - 44}"
                            } + (if (worst.size > 3)
                        " (+${worst.size - 3} more)" else "")))
            }
        }
    }

    /** Highest class-file major version in [file] (jar or exploded
     *  classes dir), skipping multi-release versioned entries and
     *  non-class/truncated content; `null` when no valid class is
     *  found. Java N emits major N+44 since 1.2 (45..65+). */
    private fun maxBytecodeMajor(file: File): Int? {
        var max: Int? = null
        fun consider(name: String, open: () -> java.io.InputStream) {
            if (!name.endsWith(".class") ||
                name.startsWith("META-INF/versions/")) return
            runCatching {
                open().use { stream ->
                    val header = ByteArray(8)
                    var read = 0
                    while (read < 8) {
                        val n = stream.read(header, read, 8 - read)
                        if (n < 0) break
                        read += n
                    }
                    if (read == 8 &&
                        header[0] == 0xCA.toByte() &&
                        header[1] == 0xFE.toByte() &&
                        header[2] == 0xBA.toByte() &&
                        header[3] == 0xBE.toByte()
                    ) {
                        val major =
                            ((header[6].toInt() and 0xFF) shl 8) or
                                    (header[7].toInt() and 0xFF)
                        if (max == null || major > max!!) max = major
                    }
                }
            }
        }
        if (file.isDirectory) {
            file.walkTopDown().filter { it.isFile }.forEach { member ->
                consider(member.name) { member.inputStream() }
            }
        } else if (file.isFile) {
            runCatching {
                java.util.zip.ZipFile(file).use { zip ->
                    zip.entries().asSequence()
                        .filter { !it.isDirectory }
                        .forEach { entry ->
                            consider(entry.name) { zip.getInputStream(entry) }
                        }
                }
            }
        }
        return max
    }

    /** True when any classpath entry — jar or directory — carries
     *  the slash-separated [entry] path. */
    private fun classpathHas(classpath: List<File>, entry: String): Boolean =
        classpath.any { file ->
            if (file.isDirectory) {
                file.resolve(entry).isFile
            } else if (file.isFile) {
                runCatching {
                    JarFile(file).use { it.getJarEntry(entry) != null }
                }.getOrDefault(false)
            } else false
        }
}
