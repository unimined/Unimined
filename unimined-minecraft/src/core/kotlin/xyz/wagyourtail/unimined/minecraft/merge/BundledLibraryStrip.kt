package xyz.wagyourtail.unimined.minecraft.merge

import xyz.wagyourtail.commonskt.jvm.moveAtomicTo
import xyz.wagyourtail.commonskt.jvm.tempSibling
import kotlin.io.path.inputStream
import kotlin.io.path.outputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Bundled-library membership strip — drop jar entries that exist
 * inside a resolved library jar. The rule [JarMerger] applies to
 * bundled server libraries during merge, shared here as a standalone
 * jar→jar operation (e.g. stripping a conversion dist's shaded libs
 * pre-merge, or a sided artifact whose copies are declared as real
 * dependencies and ride the classpath instead).
 */
object BundledLibraryStrip {

    /**
     * Rewrite [input] to [out] without entries that exist inside
     * [libraryJars]. Directory entries are re-synthesized from the
     * survivors (legacy `getResource("dir/")` enumeration needs
     * them) — emptied directories are dropped with their contents.
     *
     * `META-INF/services/` registrations get a provider-aware rule:
     * a registration whose provider classes all stripped out as
     * library content is itself library content — shaded in verbatim
     * with the classes — and the library jar's own copy keeps the
     * registration live on the classpath. Keeping it would be worse
     * than redundant: automatic modules synthesize `provides`
     * directives from these files, so the survivor names a class the
     * module no longer contains and modular service binding fails the
     * whole `ServiceLoader` scan (`ServiceConfigurationError: Provider
     * X not found` — observed on the bta production launch, whose
     * dist shades log4j). A registration naming even one provider
     * that survives in the output is input-owned and stays.
     */
    fun strip(input: Path, libraryJars: List<Path>, out: Path) {
        val names = entryNames(libraryJars)
        val libServices = serviceFileNames(libraryJars)
        val tmp = out.tempSibling()
        try {
            ZipInputStream(input.inputStream()).use { zin ->
                var entries = mutableListOf<Pair<String, ByteArray>>()
                var e = zin.nextEntry
                while (e != null) {
                    if (!e.isDirectory && e.name !in names) {
                        entries.add(e.name to zin.readBytes())
                    }
                    e = zin.nextEntry
                }
                // provider-aware services strip — see the KDoc. All
                // three conditions must hold: the registration also
                // exists in a library jar (the classpath keeps it),
                // every provider it names is library content (never
                // input-owned — anything else is a pre-existing
                // registration the strip has no business in), and no
                // provider survives in the output (a survivor means
                // the input genuinely registers its own provider).
                val surviving = entries.mapTo(HashSet()) { it.first }
                entries = entries.filterNot { (name, bytes) ->
                    if (!name.startsWith("META-INF/services/") ||
                        name !in libServices) return@filterNot false
                    val named = providers(bytes)
                    named.isNotEmpty() &&
                            named.all {
                                it.replace('.', '/') + ".class" in names
                            } &&
                            named.none {
                                it.replace('.', '/') + ".class" in surviving
                            }
                }.toMutableList()
                val dirs = java.util.TreeSet<String>()
                for ((name, _) in entries) {
                    var i = name.indexOf('/')
                    while (i > 0) {
                        dirs.add(name.substring(0, i + 1))
                        i = name.indexOf('/', i + 1)
                    }
                }
                ZipOutputStream(tmp.outputStream()).use { zout ->
                    // fixed DOS-epoch stamps — the stripped jar feeds
                    // merge/transform inputs; wall-clock times would
                    // make every run's output hash differ and break
                    // downstream artifact-transform caching
                    fun zipEntry(name: String) =
                        java.util.zip.ZipEntry(name).apply { time = 0 }
                    for (d in dirs) {
                        zout.putNextEntry(zipEntry(d))
                        zout.closeEntry()
                    }
                    for ((name, bytes) in entries) {
                        zout.putNextEntry(zipEntry(name))
                        zout.write(bytes)
                        zout.closeEntry()
                    }
                }
            }
            tmp.moveAtomicTo(out)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** Union of `META-INF/services/` entry names across [jars] —
     *  central-directory read only. Membership here is what licenses
     *  dropping the input's copy of a registration whose providers
     *  stripped out: the library jar carries the same registration,
     *  so the classpath keeps it. */
    private fun serviceFileNames(jars: List<Path>): Set<String> {
        val names = HashSet<String>()
        for (jar in jars) {
            ZipFile(jar.toFile()).use { zf ->
                zf.entries().asSequence()
                    .filter {
                        it.name.startsWith("META-INF/services/") &&
                                !it.isDirectory
                    }
                    .forEach { names.add(it.name) }
            }
        }
        return names
    }

    /** Provider class names a `META-INF/services/` file registers —
     *  one per line, `#` comments and blanks skipped. */
    private fun providers(bytes: ByteArray): List<String> =
        bytes.toString(Charsets.UTF_8).lines().mapNotNull {
            val line = it.substringBefore('#').trim()
            line.ifBlank { null }
        }

    /** Union of entry names across [jars] — central-directory read
     *  only. `META-INF/MANIFEST.MF` and `META-INF/services/`
     *  entries are excluded: the manifest exists in every jar
     *  (matching it would strip the input's own manifest), and
     *  service files are
     *  registrations, not library code — a service file in the input
     *  may name providers that only exist there, and a registration
     *  that *does* point at a bundled provider still resolves because
     *  the real library jar carries the class on the classpath. */
    fun entryNames(jars: List<Path>): Set<String> {
        val names = HashSet<String>()
        for (jar in jars) {
            ZipFile(jar.toFile()).use { zf ->
                zf.entries().asSequence()
                    .filterNot {
                        it.name.equals("META-INF/MANIFEST.MF",
                                ignoreCase = true) ||
                                it.name.startsWith("META-INF/services/",
                                        ignoreCase = true)
                    }
                    .forEach { names.add(it.name) }
            }
        }
        return names
    }
}
