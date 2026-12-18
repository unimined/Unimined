package xyz.wagyourtail.unimined.transform.conversion

import xyz.wagyourtail.unimined.transform.loader.LoaderDescriptor
import xyz.wagyourtail.unimined.transform.loader.LoaderDescriptorSource
import xyz.wagyourtail.unimined.transform.loader.LoaderMetadataSpec
import xyz.wagyourtail.unimined.transform.loader.LoaderRepo

/**
 * Total-conversion dist products — the 1.x
 * `AbstractTotalConversionMinecraftProvider` trio expressed as data
 * rows. The dist jar IS the complete Minecraft jar: `prodNamespace`
 * is `official` and these products carry no upstream mapping channel
 * (no remap — their classes already ride the vanilla obf shape).
 * The env's MC artifact comes from the dist's own declared source
 * (maven/URL), so the vanilla-class check loaders perform passes
 * naturally — the jar contains the full vanilla class set.
 */
internal class ConversionLoaderDescriptors : LoaderDescriptorSource {

    /** Conversion loaders can depend on upstream fabric-library artifacts:
     *  bta-babric's `<version>.json` declares ASM/MixinExtras and
     *  FoxLoader poms depend on `net.fabricmc:sponge-mixin`. Register
     *  fabric maven with the same content boundary instead of letting a
     *  loader host answer arbitrary groups. */
    private val fabricMaven = LoaderRepo.Maven(
        "https://maven.fabricmc.net/",
        includeGroupRegex =
            "net\\.fabricmc(\\..*)?|org\\.ow2\\.asm|io\\.github\\.llamalad7",
        includeModules = setOf("com.google.jimfs" to "jimfs")
    )

    override fun descriptors(): List<LoaderDescriptor> = listOf(
        // loaders targeting conversion dists — the dists themselves
        // (reindev/bta/nsss) are provider-side `ConversionProduct`
        // rows selected via provider("conversion"), NOT loader
        // products
        LoaderDescriptor(
            id = "foxloader",
            family = "conversion",
            transformPlugin = "xyz.wagyourtail.unimined.transform.conversion",
            repos = listOf(
                LoaderRepo.Maven(
                    "https://cdn.fox2code.com/maven",
                    includeGroupRegex =
                        "com\\.fox2code(\\..*)?|com\\.bawnorton(\\..*)?"
                ),
                // Una's maven — hosts `com.unascribed:ears-*` the
                // loader artifact's pom transitively requires
                // (redirects to repo.sleeping.town)
                LoaderRepo.Maven(
                    "https://repo.unascribed.com",
                    includeGroupRegex = "com\\.unascribed(\\..*)?"
                ),
                LoaderRepo.Maven(
                    "https://api.modrinth.com/maven",
                    includeGroupRegex = "maven\\.modrinth"
                ),
                LoaderRepo.Maven(
                    "https://jitpack.io",
                    includeGroupRegex = "com\\.github(\\..*)?|io\\.github(\\..*)?"
                ),
                // FoxLoader poms depend on net.fabricmc:sponge-mixin;
                // versions before central publication only exist on
                // fabric maven
                fabricMaven,
            ),
            // post-2.9 unified `loader` artifact is the primary
            // coordinate; pre-2.9 (`!canCombine`, non-joined sides)
            // splits into `common` + `<side>` artifacts — the
            // supplemental deps ride `sidedArtifacts`/`invoker`
            // capabilities for the env wiring to expand, same
            // split as 1.x `FoxLoaderMinecraftTransformer.loader()`
            loaderCoords = { _, v -> "com.fox2code.FoxLoader:loader:$v" },
            supportedProducts = setOf("minecraft:reindev"),
            capabilities = mapOf(
                "modsDir" to "mods",
                "invoker" to "com.fox2code:FoxLoaderInvoker:1.1.0",
                "sidedArtifacts" to
                    "com.fox2code.FoxLoader:common,com.fox2code.FoxLoader:<side>",
            ),
            prodNamespace = "official",
            metadata = LoaderMetadataSpec(
                // foxloader mods carry no metadata file — identity and
                // entrypoints are jar-manifest attributes
                fileName = "META-INF/MANIFEST.MF",
            )
        ),
        LoaderDescriptor(
            id = "bta-babric",
            family = "conversion",
            transformPlugin = "xyz.wagyourtail.unimined.transform.conversion",
            repos = listOf(
                // Turnip-Labs' toolchain maven — hosts the bta-fork
                // fabric-loader (`*-bta.N` versions)
                LoaderRepo.Maven(
                    "https://maven.thesignalumproject.net/infrastructure",
                    includeGroupRegex = "net\\.fabricmc"
                ),
                // glass-launcher babric maven — hosts the
                // `*-babric.N` lwjgl fork the bta loader deps on
                LoaderRepo.Maven(
                    "https://maven.glass-launcher.net/babric",
                    includeGroupRegex = "org\\.lwjgl\\.lwjgl|babric"
                ),
                // hosts the patched Paulscode-SoundSystem fork
                // (com.paulscode:*) the bta product's extraLibraries
                // resolve from — scoped so it can't shadow real groups
                LoaderRepo.Maven(
                    "https://maven.wagyourtail.xyz/snapshots",
                    includeGroupRegex = "com\\.paulscode(\\..*)?"
                ),
                fabricMaven,
            ),
            // BTA uses a fabric-loader fork published as
            // `net.fabricmc:fabric-loader:x.y.z-bta.N` (e.g.
            // `0.18.4-bta.11`) — verified resolving on signalum
            // infrastructure maven. The BTA FoxLoader fork has no
            // maven artifact — it ships via GitHub releases
            // (github.com/Better-than-Adventure), an ivy feed the
            // descriptor model doesn't cover yet
            loaderCoords = { _, v -> "net.fabricmc:fabric-loader:$v" },
            supportedProducts = setOf("minecraft:bta"),
            // fabric-loader fork — consumes a standard `mods/` dir in
            // production and fabric-loader's dev classpath discovery in
            // development. The fork is upstream enough to implement
            // fabric-loader #585 (`fabric.classPathGroups`) unchanged —
            // verified against the published 0.18.4-bta.11 sources.
            capabilities = mapOf(
                "modsDir" to "mods",
                "classpathGroups" to "fabric.classPathGroups",
                // a fabric-loader jar — launches via knot, not the
                // version doc's legacy launchwrapper/VanillaTweaker
                "launcher" to "knot",
            ),
            prodNamespace = "official",
            metadata = LoaderMetadataSpec(
                fileName = "fabric.mod.json",
                // bta-babric is a fabric-loader fork; FMJ `jars[]` nesting
                // is valid and era-merge partitioning keys off this fact
                nestedJarsKey = "jars"
            )
        ),
    )

}
