package xyz.wagyourtail.unimined.transform.forge

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import xyz.wagyourtail.unimined.transform.forge.internal.installer.ForgeProductionInstallTask
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider
import kotlin.io.path.readText

/**
 * `ForgeProductionInstallTask` — the production-installation fork:
 * manifest Main-Class resolution, `--installClient`/`--installServer`
 * arg shaping, exit-code failure. Fake installers are compiled
 * on-the-fly so the exec path is real end-to-end — a class file that
 * records its argv is the only honest probe of what the fork received.
 */
class ForgeProductionInstallTaskTest {

    @TempDir
    lateinit var dir: Path

    /** Compile a single-class java program into a jar with the given
     *  Main-Class manifest — the installer's only contract. */
    private fun fakeInstaller(name: String, javaSource: String, mainClass: String): Path {
        val srcDir = dir.resolve("$name-src").toFile().apply { mkdirs() }
        val srcFile = srcDir.resolve("Probe.java")
        srcFile.writeText(javaSource)
        val compiler = ToolProvider.getSystemJavaCompiler()
        val outDir = dir.resolve("$name-classes").toFile().apply { mkdirs() }
        val rc = compiler.run(null, null, null,
            "-d", outDir.absolutePath, srcFile.absolutePath)
        assertEquals(0, rc, "fake installer compiles")
        val jar = dir.resolve("$name.jar")
        val manifest = Manifest().apply {
            mainAttributes.putValue("Manifest-Version", "1.0")
            mainAttributes.putValue("Main-Class", mainClass)
        }
        JarOutputStream(jar.toFile().outputStream(), manifest).use { out ->
            outDir.walkTopDown().filter { it.isFile }.forEach { f ->
                out.putNextEntry(JarEntry(
                    f.relativeTo(outDir).invariantSeparatorsPath))
                out.write(f.readBytes())
                out.closeEntry()
            }
        }
        return jar
    }

    private fun task(installer: Path, side: String = "client") =
        ProjectBuilder.builder().withProjectDir(dir.toFile()).build()
            .tasks.register("install", ForgeProductionInstallTask::class.java) { t ->
                t.installerJar.set(installer.toFile())
                t.side.set(side)
                t.installDir.set(dir.resolve("install-$side").toFile())
            }.get()

    private val probeSource = """
        import java.nio.file.Files;
        import java.nio.file.Paths;
        public class Probe {
            public static void main(String[] args) throws Exception {
                Files.write(Paths.get("argv.txt"), String.join("|", args).getBytes());
            }
        }
    """.trimIndent()

    @Test
    fun `install forks the installer with installClient and the target dir`() {
        // the probe writes into the process working dir — gradle
        // javaexec defaults to the project dir, so read it there
        val jar = fakeInstaller("client-probe", probeSource, "Probe")
        val t = task(jar, "client")
        t.install()
        val argv = dir.resolve("argv.txt").readText()
        assertTrue(argv.startsWith("--installClient|"),
            "client side maps to --installClient, got: $argv")
        assertTrue(argv.endsWith(dir.resolve("install-client").toFile().absolutePath),
            "the install dir is the trailing arg, got: $argv")
    }

    @Test
    fun `server side maps to installServer`() {
        val jar = fakeInstaller("server-probe", probeSource, "Probe")
        val t = task(jar, "server")
        t.install()
        assertTrue(dir.resolve("argv.txt").readText()
            .startsWith("--installServer|"),
            "server side maps to --installServer")
    }

    @Test
    fun `invalid side fails naming the valid values`() {
        val jar = fakeInstaller("side-probe", probeSource, "Probe")
        val t = task(jar, "bogus")
        val e = assertThrows<IllegalArgumentException> { t.install() }
        assertTrue(e.message!!.contains("client|server"),
            "error names valid sides: ${e.message}")
    }

    @Test
    fun `nonzero installer exit fails the task`() {
        val jar = fakeInstaller("fail-probe", """
            public class Probe {
                public static void main(String[] args) { System.exit(3); }
            }
        """.trimIndent(), "Probe")
        val t = task(jar, "client")
        val e = assertThrows<Exception> { t.install() }
        assertTrue(e.message!!.contains("exit 3"),
            "exit code surfaces in the failure: ${e.message}")
    }

    @Test
    fun `installer without Main-Class manifest entry fails naming the jar`() {
        val jar = dir.resolve("no-main.jar")
        JarOutputStream(jar.toFile().outputStream()).use { it.closeEntry() }
        val t = task(jar, "client")
        val e = assertThrows<IllegalStateException> { t.install() }
        assertTrue(e.message!!.contains("Main-Class"),
            "missing manifest entry diagnosed: ${e.message}")
    }
}
