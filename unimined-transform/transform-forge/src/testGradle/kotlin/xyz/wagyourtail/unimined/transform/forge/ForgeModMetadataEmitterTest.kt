package xyz.wagyourtail.unimined.transform.forge

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.wagyourtail.unimined.mod.LoaderSection
import xyz.wagyourtail.unimined.mod.ModMetadata
import xyz.wagyourtail.unimined.mod.spi.ModMetadataEmitter
import xyz.wagyourtail.unimined.transform.forge.internal.ForgeModMetadataEmitter
import xyz.wagyourtail.unimined.transform.forge.internal.NeoforgeModMetadataEmitter
import java.io.ByteArrayInputStream
import java.util.jar.Manifest

/**
 * Era routing for forge-family metadata: `[[mixins]]` in the TOML is
 * NeoForge-only (20.3+); every other forge-family shape declares mixin
 * configs through the jar manifest's `MixinConfigs` attribute, which
 * also carries `FMLModType` and legacy-era `FMLAT`.
 */
class ForgeModMetadataEmitterTest {

    private fun meta(loader: String, block: LoaderSection.() -> Unit = {}) =
        ModMetadata(
            id = "testmod", name = null, version = null,
            description = null, authors = emptyList(), license = null,
            url = null, icon = null, environment = null,
            depends = emptyMap(),
            sections = mapOf(loader to LoaderSection().apply(block))
        )

    private fun ctx(
        loader: String,
        mc: String = "1.20.1",
        loaderVersion: String? = null,
        accessFiles: List<String> = emptyList(),
        manifestAttributes: Map<String, String> = emptyMap(),
        block: LoaderSection.() -> Unit = {}
    ) = ModMetadataEmitter.EmitContext(
        metadata = meta(loader, block),
        mixinFiles = listOf("testmod.mixins.json"),
        environmentId = "main",
        minecraftVersion = mc,
        loaderVersion = loaderVersion,
        manifestAttributes = manifestAttributes,
        accessFiles = accessFiles,
        side = "CLIENT",
        devNamespace = "named",
        prodNamespaces = listOf("official")
    )

    private fun emittedManifest(
        out: Map<String, ByteArray>
    ): Manifest? = out[ModMetadataEmitter.MANIFEST_PATH]
        ?.let { Manifest(ByteArrayInputStream(it)) }

    @Test
    fun `forge declares mixins via manifest attr, never toml table`() {
        val out = ForgeModMetadataEmitter().emit(ctx("forge"))
        val toml = out["META-INF/mods.toml"]!!.toString(Charsets.UTF_8)
        assertFalse(toml.contains("[[mixins]]"),
            "mods.toml must not carry [[mixins]] — Forge ignores it:\n$toml")
        val mf = emittedManifest(out)!!
        assertEquals("testmod.mixins.json",
            mf.mainAttributes.getValue("MixinConfigs"))
        assertNull(mf.mainAttributes.getValue("TweakClass"),
            "ModLauncher-era loaders ignore the LaunchWrapper tweak class")
    }

    @Test
    fun `legacy forge pairs mixin configs with the mixin tweaker`() {
        val out = ForgeModMetadataEmitter().emit(
            ctx("forge", mc = "1.12.2"))
        val mf = emittedManifest(out)!!
        assertEquals("testmod.mixins.json",
            mf.mainAttributes.getValue("MixinConfigs"))
        assertEquals("org.spongepowered.asm.launch.MixinTweaker",
            mf.mainAttributes.getValue("TweakClass"))
    }

    @Test
    fun `legacy era force-loads tweaker-carrying jars as mods`() {
        val out = ForgeModMetadataEmitter().emit(
            ctx("forge", mc = "1.12.2"))
        val mf = emittedManifest(out)!!
        assertEquals("true", mf.mainAttributes.getValue("ForceLoadAsMod"),
            "tweaker-carriers land on the launch classpath where FML skips " +
            "them as known libraries — the mod scan must be forced")
    }

    @Test
    fun `force-load is gated on the legacy era and mixin presence`() {
        val modern = ForgeModMetadataEmitter().emit(ctx("forge", mc = "1.20.1"))
        assertNull(emittedManifest(modern)!!.mainAttributes.getValue("ForceLoadAsMod"),
            "ModLauncher-era loaders ignore the attribute entirely")
        val noMixins = ForgeModMetadataEmitter().emit(
            xyz.wagyourtail.unimined.mod.spi.ModMetadataEmitter.EmitContext(
                metadata = meta("forge"), mixinFiles = emptyList(),
                environmentId = "main", minecraftVersion = "1.12.2",
                side = "CLIENT", devNamespace = "named",
                prodNamespaces = listOf("official")))
        assertNull(noMixins[ModMetadataEmitter.MANIFEST_PATH]
            ?.let { Manifest(ByteArrayInputStream(it)) }
            ?.mainAttributes?.getValue("ForceLoadAsMod"),
            "non-tweaker jars are never pulled onto the launch classpath " +
            "— no force needed")
    }

    @Test
    fun `legacy era stamps jar-level identity attributes`() {
        val out = ForgeModMetadataEmitter().emit(
            ctx("forge", mc = "1.7.10"))
        val mf = emittedManifest(out)!!
        assertEquals("testmod", mf.mainAttributes.getValue("ModId"),
            "the coremod-mod hybrid convention carries jar-level identity " +
            "on the FG2 era")
    }

    @Test
    fun `legacy era classifies tweaker carriers as coremods for dedup`() {
        val out = ForgeModMetadataEmitter().emit(
            ModMetadataEmitter.EmitContext(
                metadata = meta("forge"),
                mixinFiles = listOf("testmod.mixins.json"),
                mixinConfigPlugins = listOf("com.example.TestMixinPlugin"),
                environmentId = "main", minecraftVersion = "1.12.2",
                side = "CLIENT", devNamespace = "named",
                prodNamespaces = listOf("official")))
        val mf = emittedManifest(out)!!
        assertEquals("com.example.TestMixinPlugin",
            mf.mainAttributes.getValue("FMLCorePlugin"),
            "the mixin config's plugin is the conventional coremod stand-in " +
            "— without the classification 1.7.10 double-registers the mod")
        assertEquals("true",
            mf.mainAttributes.getValue("FMLCorePluginContainsFMLMod"))
    }

    @Test
    fun `coremod classification stays off modern era and pluginless jars`() {
        val modern = ForgeModMetadataEmitter().emit(
            ModMetadataEmitter.EmitContext(
                metadata = meta("forge"),
                mixinFiles = listOf("testmod.mixins.json"),
                mixinConfigPlugins = listOf("com.example.TestMixinPlugin"),
                environmentId = "main", minecraftVersion = "1.20.1",
                side = "CLIENT", devNamespace = "named",
                prodNamespaces = listOf("official")))
        assertNull(emittedManifest(modern)!!.mainAttributes
            .getValue("FMLCorePlugin"))
        val pluginless = ForgeModMetadataEmitter().emit(
            ctx("forge", mc = "1.7.10"))
        assertNull(emittedManifest(pluginless)!!.mainAttributes
            .getValue("FMLCorePlugin"),
            "no plugin declared — nothing to classify")
    }

    @Test
    fun `user manifest attributes override generated fg2 attrs`() {
        val out = ForgeModMetadataEmitter().emit(
            ctx("forge", mc = "1.12.2",
                manifestAttributes = mapOf("ForceLoadAsMod" to "false")))
        val mf = emittedManifest(out)!!
        assertEquals("false", mf.mainAttributes.getValue("ForceLoadAsMod"),
            "env manifestAttributes merge last — user override wins")
    }

    @Test
    fun `neoforge 20_3+ uses toml mixins without the manifest attr`() {
        val out = NeoforgeModMetadataEmitter().emit(
            ctx("neoforge", loaderVersion = "20.4.239"))
        val toml = out["META-INF/neoforge.mods.toml"]!!
            .toString(Charsets.UTF_8)
        assertTrue(toml.contains("[[mixins]]"))
        assertTrue(toml.contains("config=\"testmod.mixins.json\""))
        val mf = emittedManifest(out)
        assertNull(mf?.mainAttributes?.getValue("MixinConfigs"),
            "toml-supported loader must not duplicate MixinConfigs attr")
    }

    @Test
    fun `neoforge before 20_3 falls back to the manifest attr`() {
        val out = NeoforgeModMetadataEmitter().emit(
            ctx("neoforge", loaderVersion = "20.2.43-beta"))
        val toml = out["META-INF/neoforge.mods.toml"]!!
            .toString(Charsets.UTF_8)
        assertFalse(toml.contains("[[mixins]]"))
        val mf = emittedManifest(out)!!
        assertEquals("testmod.mixins.json",
            mf.mainAttributes.getValue("MixinConfigs"))
    }

    @Test
    fun `fmlModType stamps the jar manifest`() {
        val out = ForgeModMetadataEmitter().emit(
            ctx("forge") { fmlModType = "LANGPROVIDER" })
        val mf = emittedManifest(out)!!
        assertEquals("LANGPROVIDER",
            mf.mainAttributes.getValue("FMLModType"))
    }

    @Test
    fun `legacy era lists non-canonical access files under FMLAT`() {
        val out = ForgeModMetadataEmitter().emit(
            ctx("forge", mc = "1.12.2",
                accessFiles = listOf(
                    "META-INF/accesstransformer.cfg",
                    "META-INF/custom_at.cfg")))
        val mf = emittedManifest(out)!!
        val fmlat = mf.mainAttributes.getValue("FMLAT")!!
        assertTrue(fmlat.contains("META-INF/custom_at.cfg"))
        assertFalse(fmlat.contains("accesstransformer.cfg"),
            "canonical path is auto-detected — FMLAT lists extras only")
    }

    @Test
    fun `env manifestAttributes merge into the manifest body`() {
        val out = ForgeModMetadataEmitter().emit(
            ctx("forge",
                manifestAttributes = mapOf("Custom-Attr" to "x")))
        val mf = emittedManifest(out)!!
        assertEquals("x", mf.mainAttributes.getValue("Custom-Attr"))
    }
}
