package xyz.wagyourtail.unimined.transform.forge.internal.installer

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Property
import org.gradle.work.DisableCachingByDefault
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.util.jar.JarFile
import javax.inject.Inject

/**
 * Runs a forge-family installer (`net.minecraftforge:forge:*:installer`
 * and the neoforge equivalent) to produce a production installation —
 * the layout a real player installation has: `libraries/` tree plus
 * `versions/<id>/<id>.json` carrying the production main class, game
 * arguments, and library list.
 *
 * This is the machinery-owned form of what multi-loader projects used
 * to hand-write (Omnilook's `production.kt`): the installer's own
 * processor chain (binpatch / jarsplitter / FART) runs unmodified in a
 * fork, so production runs launch exactly the artifact set production
 * launchers use — no dev-transformed jars, no userdev launch shape.
 *
 * Scope: the modern 1.13+ installer CLI (`--installClient` /
 * `--installServer`). FG2-era forge (≤1.12.x runtime-deobf) production
 * deliberately does not ride this task — the universal+side-jar
 * classpath path in `ForgeEnvironmentWiring` already models it.
 *
 * Inputs deliberately exclude the vanilla jar: modern installers fetch
 * what they need through Mojang's manifest themselves, and caching the
 * download inside the installer is its own concern.
 *
 * Output purity: installers merge into the target rather than replace
 * it — a version change leaves the prior version's `versions/<id>/`
 * tree (and its json) sitting next to the new one, and the wiring's
 * version-json scan can't tell them apart, so the run silently rides
 * the stale install. The action therefore wipes the output directory
 * before invoking the installer: the installation must be a pure
 * function of the inputs, which is also what Gradle's up-to-date
 * fingerprinting assumes.
 */
@DisableCachingByDefault(because = "installer execution shells out to a forked java process; not worth caching")
abstract class ForgeProductionInstallTask @Inject constructor(
    private val execOps: ExecOperations,
    private val objects: ObjectFactory
) : DefaultTask() {

    /** The installer artifact — `*:installer` classifier jar. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val installerJar: RegularFileProperty

    /** Installation target side: `client` or `server` — selects the
     *  installer's `--installClient`/`--installServer` mode. */
    @get:Input
    abstract val side: Property<String>

    /** The installation root: `libraries/`, `versions/` land here. */
    @get:OutputDirectory
    abstract val installDir: DirectoryProperty

    init {
        side.convention("client")
    }

    @TaskAction
    fun install() {
        val installer = installerJar.get().asFile
        val target = installDir.get().asFile
        // installers merge rather than replace — a prior version's
        // installation would survive next to the new one and corrupt
        // the version-json scan downstream. The directory is this
        // task's exclusive output, so a full wipe is the correct
        // output-purity semantics
        if (target.exists()) {
            target.deleteRecursively()
        }
        target.mkdirs()
        // installers validate the target looks like a launcher
        // directory before writing into it — neoforge hard-fails with
        // "no minecraft launcher profile … you need to run the launcher
        // first" when launcher_profiles.json is absent. The check is
        // existence-only (installer-tools' documented behavior), so the
        // stub every headless install guide carries suffices
        val profileStub = target.resolve("launcher_profiles.json")
        if (!profileStub.exists()) {
            profileStub.writeText(
                """{"profiles": {}, "settings": {}, "version": 3}""")
        }
        val installerSide = when (val s = side.get().lowercase()) {
            "client" -> "--installClient"
            "server" -> "--installServer"
            else -> throw IllegalArgumentException(
                "forge production install side must be client|server, got '$s'")
        }
        // the installer's manifest Main-Class is the CLI entry — the
        // processors it spawns are embedded/derived, so the plain jar
        // is the entire classpath
        val mainClass = JarFile(installer).use { jar ->
            jar.manifest?.mainAttributes?.getValue("Main-Class")
                ?: throw IllegalStateException(
                    "installer jar $installer has no Main-Class manifest attribute")
        }
        val result = execOps.javaexec { spec ->
            spec.classpath = objects.fileCollection().from(installer)
            spec.mainClass.set(mainClass)
            spec.args = listOf(installerSide, target.absolutePath)
            spec.isIgnoreExitValue = true
        }
        if (result.exitValue != 0) {
            throw org.gradle.api.GradleException(
                "forge installer $installerSide failed with exit ${result.exitValue} " +
                "(installer: ${installer.name})")
        }
    }

    companion object {
        /** The installation is complete when the installer has written
         *  the versions tree — the probe the wiring uses to locate the
         *  production version json. */
        fun installedVersionJsons(installDir: java.io.File): List<java.io.File> =
            installDir.resolve("versions")?.listFiles()
                ?.flatMap { it.listFiles()?.toList() ?: emptyList() }
                ?.filter { it.extension == "json" }
                ?: emptyList()
    }
}
