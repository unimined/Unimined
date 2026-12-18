package xyz.wagyourtail.unimined.transform.forge.internal.installer

import xyz.wagyourtail.unimined.transform.loader.AccessDiscovery
import xyz.wagyourtail.unimined.transform.loader.LoaderDescriptor
import xyz.wagyourtail.unimined.transform.loader.LoaderDescriptorSource
import xyz.wagyourtail.unimined.transform.loader.LoaderRepo
import xyz.wagyourtail.unimined.transform.loader.LoaderMetadataSpec
import xyz.wagyourtail.unimined.transform.internal.versionAtLeast

/**
 * Forge-family loader products — the 1.x `ForgeLike` product subclasses
 * (`MinecraftForge`/`NeoForged`/`Cleanroom`) as data rows. The packaging
 * era (jar-patches/binpatches/userdev — what 1.x split into FG1/FG2/
 * "FG3") is deliberately *not* here: it's probed from the resolved
 * loader artifact, and `net.neoforged` vs `net.minecraftforge` differ
 * only in coordinates/repo/prodNs, not pipeline.
 */
internal class ForgeLoaderDescriptors : LoaderDescriptorSource {

    /**
     * Forge maven serves forge/mcp artifacts plus forge-specific `_mc`
     * Scala/Akka republishes and cpw.mods launcher modules. Restrict it
     * to those shapes — as a broad proxy it otherwise receives (and can
     * answer) lookups for unrelated project dependencies.
     */
    private val forgeMaven = LoaderRepo.Maven(
        "https://maven.minecraftforge.net/",
        metadata = LoaderRepo.MetadataMode.POM_AND_ARTIFACT,
        includeGroupRegex =
            "net\\.minecraftforge(\\..*)?|de\\.oceanlabs\\.mcp(\\..*)?" +
            "|org\\.scala-lang(\\..*)?|com\\.typesafe(\\..*)?" +
            "|cpw\\.mods(\\..*)?|org\\.spongepowered|net\\.minecraft" +
            // forge's eventbus depends on its own typetools fork —
            // net.jodah:typetools:0.8.x exists only on this maven
            // (upstream typetools on central stops at 0.6.x)
            "|net\\.jodah"
    )

    /**
     * Groups the cleanroom org publishes across its mavens — the loader
     * itself plus its boot runtime (`top.outlands:foundation`) and the
     * author's support libraries (`zone.rong:imaginebreaker` — a
     * foundation transitive). Scoping these out breaks the cleanroom
     * runtime closure for consumers without their own repo declarations.
     */
    private val cleanroomOrgGroups =
        "com\\.cleanroommc(\\..*)?|top\\.outlands(\\..*)?|zone\\.rong(\\..*)?"

    /** MinecraftForge reads `META-INF/jarjar` since 1.18.2-40.1.60
     *  (#8657) and 1.19-41.0.34 (#8715); every later Minecraft version
     *  ships it, every earlier one nests nothing. */
    private val forgeJarInJar: (String, String) -> String? = { mc, v ->
        val forge = v.removePrefix("$mc-")
        val supported = when (mc) {
            "1.18.2" -> versionAtLeast(forge, "40.1.60")
            "1.19" -> versionAtLeast(forge, "41.0.34")
            else -> versionAtLeast(mc, "1.19.1")
        }
        if (supported) "jarjar" else null
    }

    override fun descriptors(): List<LoaderDescriptor> = listOf(
        LoaderDescriptor(
            id = "forge",
            family = "forge",
            // merged-env secondaries resolve through the era probe —
            // bare `loaderCoords` jars don't exist for FG2-era forge
            mergedClasspathSelfManaged = true,
            transformPlugin = "xyz.wagyourtail.unimined.transform.forge",
            repos = listOf(
                // FG1-era forge artifacts are pom-less dir listings —
                // `:$side`/`universal@zip` zips exist at this maven's
                // root but no `.pom` does, so module metadata alone
                // can't resolve them
                forgeMaven
            ),
            loaderCoords = { mc, v ->
                // version may arrive mc-prefixed (`26.3-66.1.5`
                // from `latest` resolution) or bare (`47.3.0`)
                if (v.startsWith("$mc-")) "net.minecraftforge:forge:$v"
                else "net.minecraftforge:forge:$mc-$v"
            },
            prodNamespace = "searge",
            capabilities = mapOf(
                "atTool" to "8.2.2",
                // userdev `config.json` run keys beyond client/server —
                // materialized as runs; profiles lacking a key no-op
                "runTypes" to "data,clientData,serverData," +
                        "gameTestServer,junit",
                // FML junit bootstrap reads program args from the
                // args-file in this sysprop (NG isJUnit parity)
                "gametestJunit" to "fml.junit.argsfile",
                // named mods{} groups append `id%%dir` entries
                // to this env var (Loom mods{}/NFRT parity)
                "modGroupsEnv" to "MOD_CLASSES",
                // FML folder-scans `gameDir/mods` — extra jars a run
                // needs folder-discovered (a ModLauncher
                // `ITransformationService` carrier like mixin-engine
                // coremods, which can't ride `-cp`) stage there via
                // `run.modFolderFiles`; the project jar + classpath
                // mod views stay out — ClasspathLocator/MOD_CLASSES
                // already registers them, a folder copy doubles
                "modsDir" to "mods"
            ),
            metadata = LoaderMetadataSpec(
                fileName = "META-INF/mods.toml",
                accessDiscovery = setOf(
                    AccessDiscovery.META_INF_ACCESSTRANSFORMER,
                    AccessDiscovery.FMLAT_MANIFEST
                ),
                nestedJarsFormat = forgeJarInJar
            )
        ),
        LoaderDescriptor(
            id = "lexforge",
            family = "forge",
            mergedClasspathSelfManaged = true,
            transformPlugin = "xyz.wagyourtail.unimined.transform.forge",
            repos = listOf(
                // same pom-less FG1-era feed as `forge`
                forgeMaven
            ),
            loaderCoords = { mc, v ->
                // version may arrive mc-prefixed (`26.3-66.1.5`
                // from `latest` resolution) or bare (`47.3.0`)
                if (v.startsWith("$mc-")) "net.minecraftforge:forge:$v"
                else "net.minecraftforge:forge:$mc-$v"
            },
            prodNamespace = "searge",
            capabilities = mapOf(
                "atTool" to "8.2.2",
                "runTypes" to "data,clientData,serverData," +
                        "gameTestServer,junit",
                "gametestJunit" to "fml.junit.argsfile",
                // named mods{} groups append `id%%dir` entries
                // to this env var (Loom mods{}/NFRT parity)
                "modGroupsEnv" to "MOD_CLASSES",
                // FML folder-scans `gameDir/mods` — see `forge`
                "modsDir" to "mods"
            ),
            metadata = LoaderMetadataSpec(
                fileName = "META-INF/mods.toml",
                accessDiscovery = setOf(
                    AccessDiscovery.META_INF_ACCESSTRANSFORMER,
                    AccessDiscovery.FMLAT_MANIFEST
                ),
                nestedJarsFormat = forgeJarInJar
            )
        ),
        LoaderDescriptor(
            id = "neoforge",
            family = "forge",
            mergedClasspathSelfManaged = true,
            transformPlugin = "xyz.wagyourtail.unimined.transform.forge",
            repos = listOf(
                LoaderRepo.Maven(
                    "https://maven.neoforged.net/releases",
                    includeGroupRegex =
                        "net\\.neoforged(\\..*)?|cpw\\.mods(\\..*)?" +
                        "|net\\.fabricmc|io\\.github\\.llamalad7" +
                        "|net\\.minecrell|org\\.spongepowered|net\\.minecraft"
                )
            ),
            // 1.x: `forge:$mc-$v` on 1.20.1; later `neoforge:<mc-minus-1.>.$v`.
            // Pad mc to 3 segments BEFORE stripping `1.` — `1.21`→`21.0`
            // (published `21.0.*`), `26.3`→`26.3.0` (published `26.3.0.*`).
            // 1.x stripped first (`26.3`→`26.3`), but every two-part mc
            // then started with `1.`; the pad-first order is required by
            // the 26.x scheme's real `26.x.0` neoforge series — verified
            // against maven.neoforged.net (`26.1.0.*`, `26.3.0.*`).
            loaderCoords = { mc, v ->
                if (mc == "1.20.1") "net.neoforged:forge:$mc-$v"
                else {
                    val base = if (mc.count { it == '.' } < 2) {
                        "$mc.0"
                    } else {
                        mc
                    }.removePrefix("1.")
                    // published neoforge versions are complete
                    // (`21.1.265`, `26.1.2.126`) — only bare build tails
                    // like `265` need the mc-derived base prepended
                    val full = if (v.startsWith("$base.") ||
                        v.count { it == '.' } >= 2) v else "$base.$v"
                    "net.neoforged:neoforge:$full"
                }
            },
            prodNamespace = "mojmap",
            // NeoForge's own floor — 1.20.1's `net.neoforged:forge`
            // artifact is JDK-21 bytecode; ≥1.20.2 neoforge is built on
            // 21 too. securejarhandler 3.x tolerates newer class files,
            // but the bundled sponge-mixin's ASM cannot parse JDK-25's
            // major-69 JDK classes during target scanning — floor 25
            // crashes every dev launch (`Unsupported class file major
            // version 69`), so the floor stays 21 for all eras.
            javaVersion = { _, _ -> 21 },
            capabilities = mapOf(
                "atTool" to "8.2.2",
                // neoforge datagen is the dev launch with a data
                // launchTarget — mod hooks GatherDataEvent itself
                "datagenArgs" to "--launchTarget data",
                "runTypes" to "data,clientData,serverData," +
                        "gameTestServer,junit",
                "gametestJunit" to "fml.junit.argsfile",
                // named mods{} groups append `id%%dir` entries
                // to this env var (Loom mods{}/NFRT parity)
                "modGroupsEnv" to "MOD_CLASSES",
                // FML folder-scans `gameDir/mods` — see `forge`
                "modsDir" to "mods"
            ),
            metadata = LoaderMetadataSpec(
                fileName = "META-INF/neoforge.mods.toml",
                accessDiscovery = setOf(
                    AccessDiscovery.META_INF_ACCESSTRANSFORMER,
                    AccessDiscovery.FMLAT_MANIFEST
                ),
                // every neoforge release (1.20.1's `net.neoforged:forge`
                // included) forked from a JarJar-era Forge
                nestedJarsFormat = { _, _ -> "jarjar" }
            )
        ),
        LoaderDescriptor(
            id = "cleanroom",
            family = "forge",
            mergedClasspathSelfManaged = true,
            transformPlugin = "xyz.wagyourtail.unimined.transform.forge",
            repos = listOf(
                LoaderRepo.Maven(
                    "https://repo.cleanroommc.com/releases",
                    includeGroupRegex = cleanroomOrgGroups
                ),
                LoaderRepo.Maven(
                    "https://repo.cleanroommc.com/snapshots",
                    includeGroupRegex = cleanroomOrgGroups
                ),
                LoaderRepo.Maven(
                    "https://maven.arcseekers.com/releases",
                    // arcseekers is the cleanroom toolchain's fork host,
                    // not just the cleanroom-org groups: userdev pins a
                    // forked de.oceanlabs.mcp:mcp_config (timestamped
                    // versions absent from forge maven) that exists only
                    // here
                    includeGroupRegex =
                        cleanroomOrgGroups + "|de\\.oceanlabs\\.mcp(\\..*)?"
                ),
                forgeMaven
            ),
            loaderCoords = { _, v -> "com.cleanroommc:cleanroom:$v" },
            prodNamespace = "searge",
            // published artifacts (incl. 0.5.0-alpha userdev) carry
            // org.gradle.jvm.version=25 — variant check fails lower
            javaVersion = { _, _ -> 25 },
            capabilities = mapOf(
                "atTool" to "8.1.6",
                // Cleanroom's FMLDeobfuscatingRemapper reads TSRG, not
                // forge's SRG — 1.x exported `srg2mcp.tsrg`
                "mcpToSrgFormat" to "tsrg",
                // dev.json only declares client/server today, but a
                // profile may add data/test runs — materialization is
                // key-absence tolerant
                "runTypes" to "data,clientData,serverData," +
                        "gameTestServer,junit",
                "gametestJunit" to "fml.junit.argsfile",
                // named mods{} groups append `id%%dir` entries
                // to this env var (Loom mods{}/NFRT parity)
                "modGroupsEnv" to "MOD_CLASSES",
                // FML folder-scans `gameDir/mods` — see `forge`
                "modsDir" to "mods"
            ),
            metadata = LoaderMetadataSpec(
                fileName = "mcmod.info",
                accessDiscovery = setOf(
                    AccessDiscovery.META_INF_ACCESSTRANSFORMER,
                    AccessDiscovery.FMLAT_MANIFEST
                )
            )
        ),
    )

}
