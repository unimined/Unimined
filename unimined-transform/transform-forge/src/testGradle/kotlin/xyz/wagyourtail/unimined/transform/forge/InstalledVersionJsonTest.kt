package xyz.wagyourtail.unimined.transform.forge

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.wagyourtail.unimined.transform.forge.internal.installer.InstalledVersionJson
import java.nio.file.Path

/**
 * `InstalledVersionJson` — the production launch-shape readers:
 * library paths, main class, mojang rule-filtered arguments, launcher
 * placeholder substitution.
 */
class InstalledVersionJsonTest {

    @TempDir
    lateinit var dir: Path

    private fun writeJson(content: String): Path {
        val f = dir.resolve("version.json")
        f.toFile().writeText(content)
        return f
    }

    @Test
    fun `libraryPaths reads downloads artifact paths and skips bare entries`() {
        val p = writeJson("""{
            "libraries": [
                {"downloads": {"artifact": {"path": "net/minecraftforge/forge/1.0/forge-1.0.jar"}}},
                {"downloads": {"artifact": {"path": "cpw/mods/bootstraplauncher/2.0/bl-2.0.jar"}}},
                {"name": "no-downloads-block"}
            ]
        }""")
        assertEquals(
            listOf(
                "net/minecraftforge/forge/1.0/forge-1.0.jar",
                "cpw/mods/bootstraplauncher/2.0/bl-2.0.jar"),
            InstalledVersionJson.libraryPaths(p),
            "bare entries carry no file and drop out")
    }

    @Test
    fun `arguments in modern format split game and jvm lists`() {
        val p = writeJson("""{
            "arguments": {
                "game": ["--launchTarget", "forgeclient", "--fml.forgeVersion", "47.3.0"],
                "jvm": ["-DignoreList=a.jar", "-p", "modules"]
            }
        }""")
        val (game, jvm) = InstalledVersionJson.arguments(p)
        assertEquals(listOf("--launchTarget", "forgeclient",
            "--fml.forgeVersion", "47.3.0"), game)
        assertEquals(listOf("-DignoreList=a.jar", "-p", "modules"), jvm)
    }

    @Test
    fun `legacy minecraftArguments falls back to game args only`() {
        val p = writeJson("""{"minecraftArguments": "--username ${'$'}{auth_player_name} --gameDir ."}""")
        val (game, jvm) = InstalledVersionJson.arguments(p)
        assertEquals(listOf("--username", "\${auth_player_name}",
            "--gameDir", "."), game)
        assertTrue(jvm.isEmpty(), "legacy format carries no jvm list")
    }

    @Test
    fun `rule-gated entries filter by host os`() {
        val p = writeJson("""{
            "arguments": {
                "game": [
                    {"rules": [{"action": "allow", "os": {"name": "linux"}}],
                     "value": "--linux-only"},
                    {"rules": [{"action": "allow", "os": {"name": "windows"}}],
                     "value": ["--windows-only", "x"]},
                    {"rules": [{"action": "disallow", "os": {"name": "linux"}}],
                     "value": "--not-on-linux"},
                    "--always"
                ]
            }
        }""")
        val (linuxArgs, _) = InstalledVersionJson.arguments(p, "linux")
        assertEquals(listOf("--linux-only", "--always"), linuxArgs,
            "linux keeps linux-allowed and unruled entries, drops windows + disallowed")
        val (winArgs, _) = InstalledVersionJson.arguments(p, "windows")
        assertEquals(listOf("--windows-only", "x", "--not-on-linux", "--always"), winArgs,
            "windows keeps its own entries, array values flatten")
    }

    @Test
    fun `substitute replaces launcher placeholders and preserves unknowns`() {
        val out = InstalledVersionJson.substitute(
            listOf(
                "-DignoreList=a.jar+\${classpath}",
                "-Dlibrary=\${library_directory}",
                "-Dsep=\${classpath_separator}",
                "--versionType", "\${version_name}",
                "-Dunknown=\${auth_uuid}"),
            libraryDirectory = "/libs",
            classpathSeparator = ":",
            versionName = "1.20.1")
        assertEquals("-DignoreList=a.jar+", out[0],
            "classpath is structural — placeholder erases to empty")
        assertEquals("-Dlibrary=/libs", out[1])
        assertEquals("-Dsep=:", out[2])
        assertEquals("--versionType", out[3])
        assertEquals("1.20.1", out[4])
        assertEquals("-Dunknown=\${auth_uuid}", out[5],
            "unknown placeholders survive verbatim")
    }

    @Test
    fun `osKey maps host names to mojang rule keys`() {
        assertEquals("windows", InstalledVersionJson.osKey("windows 11"))
        assertEquals("osx", InstalledVersionJson.osKey("mac os x"))
        assertEquals("linux", InstalledVersionJson.osKey("linux"))
    }
}
