package xyz.wagyourtail.unimined.transform.forge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xyz.wagyourtail.unimined.transform.loader.AccessDiscovery
import xyz.wagyourtail.unimined.transform.loader.LoaderRegistry

/**
 * ServiceLoader discovery + coordinate templates for the forge-family
 * loader products.
 */
class ForgeLoaderDescriptorsTest {

    @Test
    fun `forge products resolve through the service registry`() {
        for (id in listOf("forge", "lexforge", "neoforge", "cleanroom")) {
            val descriptor = LoaderRegistry.resolveBuiltin(id)
            assertNotNull(descriptor, "missing descriptor for $id")
            assertEquals("forge", descriptor!!.family)
        }
    }

    @Test
    fun `forge coordinate templates match 1-x`() {
        // base GAV — era classifiers (:universal/:userdev/@zip) are the
        // profile pipeline's call, not product data
        assertEquals(
            "net.minecraftforge:forge:1.20.1-47.2.0",
            LoaderRegistry.resolveBuiltin("forge")!!.loaderCoords("1.20.1", "47.2.0")
        )
        // 1.x NeoForgedMinecraftTransformer: forge:$mc-$ver on 1.20.1,
        // neoforge:<mc-minus-1.>.$ver afterwards
        assertEquals(
            "net.neoforged:forge:1.20.1-47.1.99",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("1.20.1", "47.1.99")
        )
        assertEquals(
            "net.neoforged:neoforge:21.0.0-beta",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("1.21", "0-beta")
        )
        // 26.x era: mc is directly the neoforge series — the pad lands
        // BEFORE the `1.` strip, so two-part 26.x ids produce the
        // published `26.x.0.*` shape on maven.neoforged.net (1.x
        // stripped first and never saw a non-`1.` two-part mc — its
        // `26.3`→`26.3` output matches no published artifact); a
        // 3-segment mc needs no pad; bare build tails prepend the
        // derived base
        assertEquals(
            "net.neoforged:neoforge:26.3.0.93",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("26.3", "93")
        )
        assertEquals(
            "net.neoforged:neoforge:26.2.0.1-beta",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("26.2", "1-beta")
        )
        assertEquals(
            "net.neoforged:neoforge:26.1.0.0-alpha.1",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("26.1", "0-alpha.1")
        )
        assertEquals(
            "net.neoforged:neoforge:26.1.1.3-beta",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("26.1.1", "3-beta")
        )
        assertEquals(
            "net.neoforged:neoforge:26.1.2.126",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("26.1.2", "126")
        )
        // `1.`-scheme versions strip after the pad — `1.20.4`→`20.4`,
        // `1.21`→`1.21.0`→`21.0`
        assertEquals(
            "net.neoforged:neoforge:20.4.237",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("1.20.4", "237")
        )
        assertEquals(
            "net.neoforged:neoforge:21.0.167",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("1.21", "167")
        )
        assertEquals(
            "net.neoforged:neoforge:21.1.265",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("1.21.1", "265")
        )
        // complete versions pass through verbatim
        assertEquals(
            "net.neoforged:neoforge:21.1.265",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("1.21.1", "21.1.265")
        )
        assertEquals(
            "net.neoforged:neoforge:26.3.0.103",
            LoaderRegistry.resolveBuiltin("neoforge")!!.loaderCoords("26.3", "26.3.0.103")
        )
    }

    @Test
    fun `forge products declare FML access-transformer discovery`() {
        val descriptor = LoaderRegistry.resolveBuiltin("neoforge")!!
        assertEquals(
            setOf(
                AccessDiscovery.META_INF_ACCESSTRANSFORMER,
                AccessDiscovery.FMLAT_MANIFEST
            ),
            descriptor.metadata.accessDiscovery
        )
        assertEquals("META-INF/neoforge.mods.toml", descriptor.metadata.fileName)
    }

    @Test
    fun `forge-family jar-in-jar format follows the JarJar eras`() {
        fun format(id: String, mc: String, version: String) =
            LoaderRegistry.resolveBuiltin(id)!!.metadata.nestedJarsFormat?.invoke(mc, version)
        // MinecraftForge reads META-INF/jarjar since 1.18.2-40.1.60 (#8657)
        // and 1.19-41.0.34 (#8715) — Forge maven changelogs
        assertEquals(null, format("forge", "1.16.5", "36.2.39"))
        assertEquals(null, format("forge", "1.18.1", "39.1.2"))
        assertEquals(null, format("forge", "1.18.2", "40.1.59"))
        assertEquals("jarjar", format("forge", "1.18.2", "40.1.60"))
        assertEquals("jarjar", format("forge", "1.18.2", "1.18.2-40.2.0"))
        assertEquals(null, format("forge", "1.19", "41.0.33"))
        assertEquals("jarjar", format("forge", "1.19", "41.0.34"))
        assertEquals("jarjar", format("forge", "1.20.1", "47.2.0"))
        assertEquals("jarjar", format("lexforge", "26.3", "26.3-66.1.5"))
        assertEquals("jarjar", format("neoforge", "1.20.1", "47.1.99"))
        assertEquals("jarjar", format("neoforge", "26.3", "26.3.0.115"))
        assertEquals(null, format("cleanroom", "1.12.2", "0.5.0-alpha"))
    }

    @Test
    fun `product capabilities surface atTool versions`() {
        assertEquals("8.2.2", LoaderRegistry.resolveBuiltin("forge")!!.capabilities["atTool"])
        assertEquals("8.1.6", LoaderRegistry.resolveBuiltin("cleanroom")!!.capabilities["atTool"])
    }

    @Test
    fun `forge-family maven repos declare content boundaries`() {
        val mavenRepos = listOf("forge", "lexforge", "neoforge", "cleanroom")
            .flatMap { LoaderRegistry.resolveBuiltin(it)!!.repos }
            .filterIsInstance<xyz.wagyourtail.unimined.transform.loader.LoaderRepo.Maven>()
        assertTrue(mavenRepos.isNotEmpty())
        mavenRepos.forEach { repo ->
            assertTrue(
                repo.includeGroups.isNotEmpty() || repo.includeGroupRegex != null ||
                        repo.includeModules.isNotEmpty(),
                "${repo.url} can answer for arbitrary foreign groups"
            )
        }
        val neoforgeRegex = LoaderRegistry.resolveBuiltin("neoforge")!!.repos
            .filterIsInstance<xyz.wagyourtail.unimined.transform.loader.LoaderRepo.Maven>()
            .single { it.url == "https://maven.neoforged.net/releases" }
            .includeGroupRegex.orEmpty()
        // userdev libraries include neoforged-hosted upstream mixin
        // artifacts outside the net.neoforged group
        assertTrue(neoforgeRegex.contains("net\\.fabricmc"))
        assertTrue(neoforgeRegex.contains("io\\.github\\.llamalad7"))
    }

    @Test
    fun `forge maven scope covers forge-hosted typetools fork`() {
        // forge eventbus 5.x depends on net.jodah:typetools:0.8.x —
        // a forge-hosted fork (central typetools stops at 0.6.x); a
        // userdev library resolution must be able to reach it
        val forgeRegex = LoaderRegistry.resolveBuiltin("forge")!!.repos
            .filterIsInstance<xyz.wagyourtail.unimined.transform.loader.LoaderRepo.Maven>()
            .single { it.url == "https://maven.minecraftforge.net/" }
            .includeGroupRegex.orEmpty()
        assertTrue(forgeRegex.contains("net\\.jodah"))
        // and the regex must actually match the group — full-match
        // semantics mean a missing group loses the artifact
        assertTrue(Regex(forgeRegex).matches("net.jodah"))
    }

    @Test
    fun `cleanroom arcseekers scope covers forked mcp_config and foundation`() {
        // cleanroom's userdev config pins a forked
        // de.oceanlabs.mcp:mcp_config (timestamped versions absent from
        // forge maven) and the runtime boots through
        // top.outlands:foundation — both are hosted only on
        // maven.arcseekers.com, so the content filter must admit them
        // or the cleanroom transform chain cannot resolve
        val arcseekersRegex = LoaderRegistry.resolveBuiltin("cleanroom")!!.repos
            .filterIsInstance<xyz.wagyourtail.unimined.transform.loader.LoaderRepo.Maven>()
            .single { it.url == "https://maven.arcseekers.com/releases" }
            .includeGroupRegex.orEmpty()
        val regex = Regex(arcseekersRegex)
        assertTrue(regex.matches("com.cleanroommc"), "cleanroom group must resolve")
        assertTrue(
            regex.matches("de.oceanlabs.mcp"),
            "forked mcp_config group must resolve — userdev pins " +
                "de.oceanlabs.mcp:mcp_config:1.12.2-<fork timestamp>"
        )
        assertTrue(
            regex.matches("top.outlands"),
            "foundation group must resolve — the cleanroom runtime " +
                "boots through top.outlands:foundation"
        )
        assertFalse(
            regex.matches("org.apache.commons"),
            "arcseekers must not answer for foreign central groups"
        )
    }

    @Test
    fun `cleanroom maven scopes cover the full runtime closure`() {
        // the cleanroom 0.5.0-alpha runtime closure reaches
        // top.outlands:foundation (boot) and zone.rong:imaginebreaker
        // (foundation transitive) — both are served by
        // repo.cleanroommc.com, so the org maven filters must admit
        // them or consumers without their own repo declarations cannot
        // resolve the runtime
        for (url in listOf(
            "https://repo.cleanroommc.com/releases",
            "https://repo.cleanroommc.com/snapshots"
        )) {
            val regex = Regex(
                LoaderRegistry.resolveBuiltin("cleanroom")!!.repos
                    .filterIsInstance<xyz.wagyourtail.unimined.transform.loader.LoaderRepo.Maven>()
                    .single { it.url == url }
                    .includeGroupRegex.orEmpty()
            )
            assertTrue(regex.matches("com.cleanroommc"), "$url must serve the loader")
            assertTrue(regex.matches("top.outlands"), "$url must serve foundation")
            assertTrue(regex.matches("zone.rong"), "$url must serve imaginebreaker")
            assertFalse(
                regex.matches("com.google.guava"),
                "$url must not answer for foreign central groups"
            )
        }
    }

}
