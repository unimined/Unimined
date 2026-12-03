package xyz.wagyourtail.unimined.transform.forge.internal.installer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reads a forge-production installation's version json —
 * `<install>/versions/<id>/<id>.json` in Mojang version format.
 *
 * The installer writes the production launch shape here: the library
 * list production launchers resolve (each `downloads.artifact.path`
 * relative to the installation's `libraries/` tree), the production
 * main class, and the game/jvm argument sets. Dev launches never read
 * this file — it exists only as the production-run input.
 */
internal object InstalledVersionJson {

    private val json = Json { ignoreUnknownKeys = true }

    /** Library artifact paths (relative to the installation's
     *  `libraries/` tree) declared by the version json at [path].
     *  Entries without a `downloads.artifact` block (rare in installer
     *  output) are skipped — they carry no file to resolve. */
    fun libraryPaths(path: Path): List<String> {
        val root = json.parseToJsonElement(Files.readString(path)).jsonObject
        return root["libraries"]?.jsonArray?.mapNotNull { lib ->
            lib.jsonObject["downloads"]
                ?.jsonObject?.get("artifact")
                ?.jsonObject?.get("path")
                ?.jsonPrimitive?.content
        } ?: emptyList()
    }

    /** The parent version id this json inherits from — the loader
     *  json in a production installation always inherits the vanilla
     *  one; the vanilla json carries no such field. Used to
     *  distinguish them when `versions/` holds both. */
    fun inheritsFrom(path: Path): String? =
        json.parseToJsonElement(Files.readString(path)).jsonObject["inheritsFrom"]
            ?.jsonPrimitive?.content

    /** The production main class — `cpw.mods.bootstraplauncher
     *  .BootstrapLauncher` on modern forge, the modlauncher entry on
     *  older userdev-era versions. */
    fun mainClass(path: Path): String? =
        json.parseToJsonElement(Files.readString(path)).jsonObject["mainClass"]
            ?.jsonPrimitive?.content

    /**
     * Production arguments — `arguments.game` / `arguments.jvm` in the
     * modern format, falling back to the legacy flat
     * `minecraftArguments` string for older installer output.
     *
     * Entries are strings or rule-gated objects (`{"rules": [...],
     * "value": "..."|[...]}`); rules are filtered against the current
     * OS per the Mojang launch contract: a rule list applies when
     * every `allow` matches and no `disallow` does, entries without
     * rules always apply. Launcher placeholders (`\${classpath}`,
     * `\${library_directory}`, …) survive verbatim — substitution is
     * the launch wiring's concern, not the parser's.
     *
     * @return `(gameArgs, jvmArgs)` with rule-filtered values flattened
     */
    fun arguments(path: Path, osName: String = osKey()): Pair<List<String>, List<String>> {
        val root = json.parseToJsonElement(Files.readString(path)).jsonObject
        val args = root["arguments"]?.jsonObject
        if (args != null) {
            return readArgList(args, "game", osName) to readArgList(args, "jvm", osName)
        }
        val legacy = root["minecraftArguments"]?.jsonPrimitive?.content
            ?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()
        return legacy to emptyList()
    }

    private fun readArgList(
        args: kotlinx.serialization.json.JsonObject,
        key: String,
        osName: String
    ): List<String> {
        val arr = args[key]?.jsonArray ?: return emptyList()
        return arr.flatMap { el ->
            when (el) {
                is kotlinx.serialization.json.JsonPrimitive -> listOf(el.content)
                is kotlinx.serialization.json.JsonObject -> {
                    val rules = el["rules"]?.jsonArray
                    val allowed = rules == null || rules.any { rule ->
                        val action = rule.jsonObject["action"]
                            ?.jsonPrimitive?.content ?: "allow"
                        val osRule = rule.jsonObject["os"]?.jsonObject
                        val osMatches = osRule == null ||
                            osRule["name"]?.jsonPrimitive?.content == osName
                        if (action == "allow") osMatches else !osMatches
                    }
                    if (!allowed) emptyList()
                    else when (val value = el["value"]) {
                        is kotlinx.serialization.json.JsonPrimitive ->
                            listOf(value.content)
                        is kotlinx.serialization.json.JsonArray ->
                            value.map { it.jsonPrimitive.content }
                        else -> emptyList()
                    }
                }
                else -> emptyList()
            }
        }
    }

    /** The Mojang rule-os key for the running host. */
    fun osKey(
        name: String = System.getProperty("os.name").lowercase()
    ): String = when {
        "win" in name -> "windows"
        "mac" in name || "darwin" in name -> "osx"
        else -> "linux"
    }

    /**
     * Substitute the launcher placeholders production arguments carry.
     * The Mojang launcher contract the installer authors against:
     * `\${classpath}` — ignored here (the launch assembles the real
     * classpath structurally); `\${library_directory}`/`\${classpath_separator}`
     * are used by forge's jvm args to build module/classpath strings;
     * `\${version_name}`/`\${natives_directory}`/`\${launcher_name}`
     * fill informational slots. Unknown placeholders pass through
     * verbatim — dropping them silently would corrupt the launch.
     */
    fun substitute(
        args: List<String>,
        libraryDirectory: String,
        classpathSeparator: String = java.io.File.pathSeparator,
        nativesDirectory: String = "",
        versionName: String = "",
        launcherName: String = "unimined"
    ): List<String> = args.map { arg ->
        arg.replace("\${library_directory}", libraryDirectory)
            .replace("\${classpath_separator}", classpathSeparator)
            .replace("\${natives_directory}", nativesDirectory)
            .replace("\${version_name}", versionName)
            .replace("\${launcher_name}", launcherName)
            .replace("\${launcher_version}", "2.0")
            // classpath is structural — the flag carrying it is the
            // ignoreList construction's concern, not a flat string
            .replace("\${classpath}", "")
    }
}
