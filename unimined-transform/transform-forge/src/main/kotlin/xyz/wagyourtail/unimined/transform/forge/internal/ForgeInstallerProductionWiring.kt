package xyz.wagyourtail.unimined.transform.forge.internal

import org.gradle.api.Project
import org.gradle.api.provider.Provider
import xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment
import xyz.wagyourtail.unimined.transform.forge.internal.installer.ForgeProductionInstallTask
import xyz.wagyourtail.unimined.transform.forge.internal.installer.InstalledVersionJson
import xyz.wagyourtail.unimined.transform.forge.internal.installer.ResolvedForge

/** Installer-era production installation/classpath wiring. */
internal object ForgeInstallerProductionWiring {

    /**
     * Ensure the installer-era production installation and installed-library
     * view exist for [environment].
     *
     * Returns whether this environment uses the installer-production launch
     * path. The function is idempotent because validity-aware run
     * registration can materialize a prod run before the environment-wide
     * `afterDslEval` hook that historically owned this registration; run
     * contributions must therefore be able to establish the same state
     * whichever post-DSL hook fires first.
     */
    fun wire(
        project: Project,
        environment: MinecraftEnvironment,
        resolved: Provider<ResolvedForge>
    ): Boolean {
        val r = resolved.orNull ?: return false
        if (!environment.obfuscated.get() ||
            r.profile !is ForgeProfile.Userdev) return false
        // FML runtime-deobf era (FG2, ≤1.12.x — cleanroom included)
        // takes the universal+side-jar production path in
        // ForgeEnvironmentWiring instead: its binpatches verify input
        // checksums per side at runtime, so the launch must be
        // side-shaped — the client-only installation this task
        // produces (`--installClient`, client version json) launches
        // FML in client mode even on prodServer, and client patch
        // checksums then fail against the pristine server jar. The
        // era's real artifacts ship no `:installer` classifier
        // anyway (vanilla FG2), so this path only ever misfired on
        // cleanroom's modern-shaped packaging
        if (r.profile.isFmlRuntimeDeobfEra()) return false
        if (environment.prodInstallTaskName != null) return true

        val envCap = environment.environmentId
            .replaceFirstChar(Char::uppercase)
        // task-name convention: `main` elides the env infix
        val envInfix = if (environment.environmentId == "main") "" else envCap
        // notation is `g:a:v[:classifier][@ext]` — the installer
        // shares the base GAV with a fixed classifier
        val base = r.notation.removeSuffix("@zip")
            .removeSuffix("@jar").split(":")
        val installerCoord = "${base[0]}:${base[1]}:${base[2]}:installer"
        // lazy detached resolution — the classifier may not exist for
        // every userdev-family coordinate, so failure surfaces at
        // execution with the coordinate named, never at configuration
        val installerFile = project.provider {
            project.configurations.detachedConfiguration(
                project.dependencies.create(installerCoord)
            ).apply { isTransitive = false }.files.single()
        }
        val installDir = project.layout.buildDirectory
            .dir("unimined/forgeInstall${envInfix}Client")
        val install = project.tasks.register(
            "installForge${envInfix}ProductionClient",
            ForgeProductionInstallTask::class.java
        ) { t ->
            t.group = "unimined"
            t.description = "Runs the forge installer to produce the " +
                "production installation for env '" +
                environment.environmentId + "'"
            t.installerJar.fileProvider(installerFile)
            t.side.set("client")
            t.installDir.set(installDir)
        }
        val prodRuntime = project.configurations.create(
            "forgeInstalledRuntime$envCap"
        ) {
            it.isCanBeConsumed = false
            it.isCanBeResolved = true
        }
        prodRuntime.dependencies.add(
            project.dependencies.create(project.files(
                install.flatMap { it.installDir }.map { dir ->
                    // execution-time read: the install task has run by
                    // the time anything resolves this — parse every
                    // installed version json's libraries into the
                    // libraries-tree files
                    val libsDir = dir.asFile.resolve("libraries")
                    ForgeProductionInstallTask
                        .installedVersionJsons(dir.asFile)
                        .flatMap { json ->
                            InstalledVersionJson.libraryPaths(json.toPath())
                        }
                        .map { libsDir.resolve(it) }
                        .plus(
                            // the json library list carries only support
                            // libraries — the patched game itself (the
                            // installer's binpatch output) lives at the
                            // loader's own maven path with a `-client`
                            // classifier, validated against real neoforge
                            // output: libraries/net/neoforged/neoforge/
                            // <ver>/neoforge-<ver>-client.jar. Without it
                            // the launch has zero game content and
                            // bootstraplauncher's service scan finds nothing
                            listOf(
                                libsDir.resolve(
                                    "${base[0].replace('.', '/')}/" +
                                        "${base[1]}/${base[2]}/" +
                                        "${base[1]}-${base[2]}-client.jar")
                            )
                        )
                        .filter { it.exists() }
                })))
        environment.prodRunViewName = prodRuntime.name
        environment.prodInstallTaskName = install.name
        return true
    }
}
