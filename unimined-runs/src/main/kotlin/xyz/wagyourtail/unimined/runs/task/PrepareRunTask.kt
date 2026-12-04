package xyz.wagyourtail.unimined.runs.task

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.gradle.api.tasks.Classpath

/**
 * Stages the run directory before a [MinecraftRunTask] executes — loader
 * envs contribute staging via `prepareTaskMutators` (dyn-lib copies,
 * mod-dir seeding, metadata files). Named task so staging is visible in
 * the task graph instead of buried in the run task's `doFirst`.
 */
@DisableCachingByDefault(because = "run-dir staging is fast and env-local")
abstract class PrepareRunTask : DefaultTask() {

    /** The run directory this task materializes (mirrors the run task's). */
    @get:OutputDirectory
    abstract val runDirectory: DirectoryProperty

    /**
     * Mod jars to stage into the run directory — the project's own
     * jar (dev: `jar`; prod: `remapJar`) plus the run-namespace mod
     * views. Copied into `runDir/<stageInto>` by [prepare].
     */
    @get:Classpath
    @get:InputFiles
    abstract val modFiles: org.gradle.api.file.ConfigurableFileCollection

    /**
     * Subdirectory under the run dir that receives [modFiles] —
     * loaders that consume a mod folder (FoxLoader's `mods/`) opt in
     * via `prepareTaskMutators`. Unset = no staging.
     */
    @get:Input
    @get:org.gradle.api.tasks.Optional
    abstract val stageInto: org.gradle.api.provider.Property<String>

    /**
     * Dynamic-library jars staged into [dynLibInto] — a separate
     * channel from [modFiles] (FML-era loaders fetch libs from
     * `runDir/lib`, not the mod folder). File names may be rewritten
     * through [dynLibRenames].
     */
    @get:Classpath
    @get:InputFiles
    abstract val dynLibFiles: org.gradle.api.file.ConfigurableFileCollection

    /** Subdirectory receiving [dynLibFiles]. Unset = no staging. */
    @get:Input
    @get:org.gradle.api.tasks.Optional
    abstract val dynLibInto: org.gradle.api.provider.Property<String>

    /** `originalName -> stagedName` for [dynLibFiles] (empty = verbatim). */
    @get:Input
    abstract val dynLibRenames: org.gradle.api.provider.MapProperty<String, String>

    init {
        group = "unimined runs"
        dynLibRenames.convention(emptyMap())
    }

    @TaskAction
    fun prepare() {
        val dir = runDirectory.get().asFile.apply { mkdirs() }
        stageInto.orNull?.let { sub ->
            val target = dir.resolve(sub).apply { mkdirs() }
            stage(target, modFiles, emptyMap(), sub)
        }
        dynLibInto.orNull?.let { sub ->
            stage(target = dir.resolve(sub).apply { mkdirs() },
                files = dynLibFiles, renames = dynLibRenames.get(), sub = sub)
        }
    }

    /**
     * Copy [files] into [target] under their (possibly renamed) names.
     * Duplicate staged names fail the run — two different jars shadowing
     * each other in one loader folder is never the intent. A
     * `.unimined-staged` manifest records what this task placed; entries
     * from the previous run that are no longer staged are deleted, while
     * files the user dropped in manually are left alone.
     */
    private fun stage(
        target: java.io.File,
        files: org.gradle.api.file.ConfigurableFileCollection,
        renames: Map<String, String>,
        sub: String
    ) {
        val inputs = files.filter { it.isFile }
        val stagedNames = inputs.map { renames[it.name] ?: it.name }
        val duplicates = stagedNames.groupingBy { it }.eachCount()
            .filterValues { it > 1 }.keys
        if (duplicates.isNotEmpty()) {
            throw org.gradle.api.GradleException(
                "unimined: $path: duplicate staged names in $sub — " +
                    duplicates.sorted().joinToString() +
                    " (two different inputs would shadow each other)")
        }
        val manifest = target.resolve(".unimined-staged")
        val previously = if (manifest.isFile) {
            manifest.readLines().filter { it.isNotBlank() }.toSet()
        } else emptySet()
        (previously - stagedNames.toSet()).forEach { stale ->
            target.resolve(stale).delete()
        }
        val byStaged = inputs.associateBy { renames[it.name] ?: it.name }
        stagedNames.forEach { name ->
            val source = byStaged.getValue(name)
            val dest = target.resolve(name)
            // skip the copy when the staged file already matches —
            // jar copies are large and the run dir survives builds
            if (!dest.isFile || dest.length() != source.length() ||
                dest.lastModified() != source.lastModified()) {
                source.copyTo(dest, overwrite = true)
                dest.setLastModified(source.lastModified())
            }
        }
        manifest.writeText(stagedNames.sorted().joinToString("\n"))
    }

}
