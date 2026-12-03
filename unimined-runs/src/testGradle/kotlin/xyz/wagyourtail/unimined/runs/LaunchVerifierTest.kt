package xyz.wagyourtail.unimined.runs

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.wagyourtail.unimined.runs.internal.LaunchVerifier
import java.io.File
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.outputStream

/**
 * `LaunchVerifier` — the `-Punimined.run.verify=true` audit must catch the
 * wiring failures a real launch surfaces at class-load: the resolved
 * main class absent from the classpath (the `runFabricProdClient`
 * `KnotClient` CNFE), missing classpath entries, and the
 * `mappings/mappings.tiny` jar a `fabric.gameMappingNamespace` flag
 * requires.
 */
class LaunchVerifierTest {

    private fun jar(path: Path, vararg entries: String): File =
        path.toFile().also { f ->
            f.parentFile?.mkdirs()
            JarOutputStream(f.outputStream()).use { jos ->
                for (e in entries) {
                    jos.putNextEntry(JarEntry(e))
                    jos.write(0)
                    jos.closeEntry()
                }
            }
        }

    @Test
    fun `main class present in a classpath jar passes`() {
        val loader = jar(dir.resolve("loader.jar"),
            "net/fabricmc/loader/impl/launch/knot/KnotClient.class")
        val findings = LaunchVerifier.verify(
            mainClass = "net.fabricmc.loader.impl.launch.knot.KnotClient",
            classpath = listOf(loader),
            jvmArgs = emptyList(),
            javaagents = emptyList(),
            assetIndex = null,
        )
        assertTrue(findings.isEmpty(), "clean plan must pass: $findings")
    }

    @Test
    fun `main class absent from classpath fails — the prod KnotClient case`() {
        val libs = jar(dir.resolve("some-lib.jar"), "com/example/Lib.class")
        val findings = LaunchVerifier.verify(
            mainClass = "net.fabricmc.loader.impl.launch.knot.KnotClient",
            classpath = listOf(libs),
            jvmArgs = emptyList(),
            javaagents = emptyList(),
            assetIndex = null,
        )
        assertTrue(findings.any {
            it.error && "KnotClient" in it.message
        }, "missing main class must fail: $findings")
    }

    @Test
    fun `main class on a directory classpath entry passes`() {
        val classes = dir.resolve("classes").toFile()
        classes.resolve("com/example/Main.class").apply {
            parentFile.mkdirs(); writeText("x")
        }
        val findings = LaunchVerifier.verify(
            mainClass = "com.example.Main",
            classpath = listOf(classes),
            jvmArgs = emptyList(),
            javaagents = emptyList(),
            assetIndex = null,
        )
        assertTrue(findings.isEmpty())
    }

    @Test
    fun `gameMappingNamespace flag without mappings jar fails`() {
        val loader = jar(dir.resolve("loader.jar"),
            "net/fabricmc/loader/impl/launch/knot/KnotClient.class")
        val findings = LaunchVerifier.verify(
            mainClass = "net.fabricmc.loader.impl.launch.knot.KnotClient",
            classpath = listOf(loader),
            jvmArgs = listOf("-Dfabric.gameMappingNamespace=intermediary"),
            javaagents = emptyList(),
            assetIndex = null,
        )
        assertTrue(findings.any {
            it.error && "mappings.tiny" in it.message
        }, "prod-namespace flag without mappings jar must fail: $findings")

        val withMappings = jar(dir.resolve("mappings.jar"),
            "mappings/mappings.tiny")
        val ok = LaunchVerifier.verify(
            mainClass = "net.fabricmc.loader.impl.launch.knot.KnotClient",
            classpath = listOf(loader, withMappings),
            jvmArgs = listOf("-Dfabric.gameMappingNamespace=intermediary"),
            javaagents = emptyList(),
            assetIndex = null,
        )
        assertTrue(ok.isEmpty(), "mappings jar present must pass: $ok")
    }

    @Test
    fun `missing classpath entry and agent are reported`() {
        val main = jar(dir.resolve("m.jar"), "com/example/Main.class")
        val findings = LaunchVerifier.verify(
            mainClass = "com.example.Main",
            classpath = listOf(main, dir.resolve("ghost.jar").toFile()),
            jvmArgs = emptyList(),
            javaagents = listOf(dir.resolve("agent.jar").toFile()),
            assetIndex = null,
        )
        assertTrue(findings.any { it.error && "ghost.jar" in it.message })
        assertTrue(findings.any { it.error && "agent.jar" in it.message })
    }

    @Test
    fun `empty classpath and blank main are findings`() {
        val findings = LaunchVerifier.verify(
            mainClass = null,
            classpath = emptyList(),
            jvmArgs = emptyList(),
            javaagents = emptyList(),
            assetIndex = null,
        )
        assertEquals(2, findings.count { it.error })
    }

    /** Write a minimal valid class-file header carrying [major]
     *  (CAFEBABE + minor 0) — the bytecode scan reads exactly these
     *  8 bytes. */
    private fun classHeader(major: Int) = byteArrayOf(
        0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(),
        0, 0, (major shr 8).toByte(), major.toByte())

    private fun classJar(path: Path, entry: String, major: Int): File =
        path.toFile().also { f ->
            f.parentFile?.mkdirs()
            JarOutputStream(f.outputStream()).use { jos ->
                jos.putNextEntry(JarEntry(entry))
                jos.write(classHeader(major))
                jos.closeEntry()
            }
        }

    @Test
    fun `bytecode above the launch java version fails`() {
        // major 61 = Java 17 bytecode on a Java 8 (52) launch
        val mod = classJar(dir.resolve("modern-mod.jar"), "com/example/Mod.class", 61)
        val main = classJar(dir.resolve("m.jar"), "com/example/Main.class", 52)
        val findings = LaunchVerifier.verify(
            mainClass = "com.example.Main",
            classpath = listOf(main, mod),
            jvmArgs = emptyList(),
            javaagents = emptyList(),
            assetIndex = null,
            javaVersion = 8,
        )
        assertTrue(findings.any {
            it.error && "modern-mod.jar" in it.message && "Java 17" in it.message
        }, "too-new bytecode must fail naming the jar and level: $findings")
    }

    @Test
    fun `bytecode at or below the launch java version passes`() {
        val mod = classJar(dir.resolve("mod.jar"), "com/example/Mod.class", 52)
        val main = classJar(dir.resolve("m2.jar"), "com/example/Main.class", 52)
        val findings = LaunchVerifier.verify(
            mainClass = "com.example.Main",
            classpath = listOf(main, mod),
            jvmArgs = emptyList(),
            javaagents = emptyList(),
            assetIndex = null,
            javaVersion = 8,
        )
        assertTrue(findings.none { "bytecode" in it.message },
            "matching bytecode must not flag: $findings")
    }

    @Test
    fun `multi-release versioned entries are exempt`() {
        val f = dir.resolve("mr.jar").toFile()
        JarOutputStream(f.outputStream()).use { jos ->
            jos.putNextEntry(JarEntry("com/example/Main.class"))
            jos.write(classHeader(52))
            jos.closeEntry()
            // a Java-21 versioned entry — legal on a Java 8 classpath:
            // the runtime never loads it there
            jos.putNextEntry(JarEntry("META-INF/versions/21/com/example/Main.class"))
            jos.write(classHeader(65))
            jos.closeEntry()
        }
        val findings = LaunchVerifier.verify(
            mainClass = "com.example.Main",
            classpath = listOf(f),
            jvmArgs = emptyList(),
            javaagents = emptyList(),
            assetIndex = null,
            javaVersion = 8,
        )
        assertTrue(findings.none { "bytecode" in it.message },
            "multi-release versioned entries must not flag: $findings")
    }

    @TempDir lateinit var dir: Path
}
