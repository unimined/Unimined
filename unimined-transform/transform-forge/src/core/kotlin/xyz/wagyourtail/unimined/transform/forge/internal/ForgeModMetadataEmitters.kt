package xyz.wagyourtail.unimined.transform.forge.internal

import kotlinx.serialization.json.*
import xyz.wagyourtail.unimined.mod.spi.ModMetadataEmitter

/**
 * Forge-family metadata emitters: `META-INF/mods.toml` (FG3-era 1.13+),
 * `META-INF/neoforge.mods.toml` (NeoForge), and `mcmod.info` for the
 * FG1/FG2-era where mods.toml doesn't exist. Era is decided from the
 * environment's Minecraft version at task execution, so one emitter
 * serves all forge versions.
 */
abstract class ForgeFamilyMetadataEmitter : ModMetadataEmitter {

    /** Forge-family loaders auto-discover `META-INF/accesstransformer.cfg`
     *  — env-declared access files convert to AT there. */
    override val accessFormat = "at"
    override val accessPath = "META-INF/accesstransformer.cfg"

    /** File name for the TOML descriptor — `mods.toml` for forge-family,
     *  `neoforge.mods.toml` for NeoForge. */
    open val tomlFileName = "mods.toml"

    /** Whether this loader ships an mcmod.info for legacy-era MC. */
    open val legacyInfo = true

    /** FG2-era and older: release lines <1.13, or pre-release schemes
     *  (a/b/c/i version prefixes). */
    protected fun legacyEra(mc: String): Boolean {
        if (mc.startsWith("1.")) {
            val minor = mc.removePrefix("1.").substringBefore('.').toIntOrNull()
                ?: return false
            return minor < 13
        }
        return mc.firstOrNull()?.let { it in charArrayOf('a', 'b', 'c', 'i') } == true
    }

    /** Whether this loader's TOML descriptor carries `[[mixins]]` —
     *  a NeoForge-only feature (20.3+); Forge-family loaders ignore the
     *  table entirely and register mixin configs from the jar
     *  manifest's `MixinConfigs` attribute instead. */
    protected open fun tomlMixins(context: ModMetadataEmitter.EmitContext) = false

    override fun emit(context: ModMetadataEmitter.EmitContext): Map<String, ByteArray> {
        val meta = context.metadata
        val out = mutableMapOf<String, ByteArray>()
        val section = meta.sections[loader]
        val mixinRefs = context.mixinFiles + context.discoveredMixinConfigs +
                section?.mixinConfigs.orEmpty()
        val tomlMixins = tomlMixins(context)

        if (!legacyEra(context.minecraftVersion)) {
            out["META-INF/$tomlFileName"] = toml(meta, mixinRefs, context, tomlMixins)
        }
        if (legacyInfo) {
            out["mcmod.info"] = mcmodInfo(meta, context)
        }

        emitManifest(context)?.let {
            out[ModMetadataEmitter.MANIFEST_PATH] = it
        }
        return out
    }

    /**
     * Manifest attrs — `MixinConfigs` is the mixin-config channel on
     * every loader that lacks TOML `[[mixins]]` support (all forge
     * versions, cleanroom, lexforge, and NeoForge <20.3); `FMLAT`
     * names non-canonical access-transformer files on the legacy
     * era; `FMLModType` is the user's jar-classification stamp.
     * Env `manifestAttributes` merge last (user override wins).
     * Env facts + discovered files only — `metadata.id` may be null
     * (manual-metadata projects still need `MixinConfigs`).
     */
    override fun emitManifest(context: ModMetadataEmitter.EmitContext): ByteArray? {
        val meta = context.metadata
        val section = meta.sections[loader]
        val mixinRefs = context.mixinFiles + context.discoveredMixinConfigs +
                section?.mixinConfigs.orEmpty()
        val attrs = linkedMapOf<String, String>()
        if (mixinRefs.isNotEmpty() && !tomlMixins(context)) {
            attrs["MixinConfigs"] = mixinRefs.joinToString(",")
            // LaunchWrapper-era containers are only registered as mixin
            // containers when their manifest declares the MixinTweaker
            // TweakClass — `MixinConfigs` alone is ignored, both for jars
            // and exploded dev dirs. ModLauncher-era loaders ignore the
            // attribute entirely.
            if (legacyEra(context.minecraftVersion)) {
                attrs["TweakClass"] = "org.spongepowered.asm.launch.MixinTweaker"
            }
        }
        section?.fmlModType?.let { attrs["FMLModType"] = it }
        if (legacyEra(context.minecraftVersion)) {
            if (mixinRefs.isNotEmpty()) {
                // LaunchWrapper-era discovery: the MixinTweaker load pulls
                // the jar onto the launch classpath, where FML's folder
                // scan then skips it as a "known library" — the mod never
                // constructs unless the scan is forced. Every tweaker-
                // carrying mod jar on this era needs the force.
                attrs["ForceLoadAsMod"] = "true"
                // Coremod classification: without it the folder scan and
                // the forced classpath scan register the mod twice —
                // 1.7.10's FML duplicate detection then drops the mod
                // entirely (1.12.2 dedups correctly without it). The
                // mixin config's plugin class is the conventional stand-
                // in; if it doesn't implement the era's IFMLLoadingPlugin
                // interface the coremod load error is non-fatal and the
                // mod scan still runs (proven on Omnilook2's lexforge7).
                val plugin = context.mixinConfigPlugins.firstOrNull()
                if (plugin != null) {
                    attrs["FMLCorePlugin"] = plugin
                    attrs["FMLCorePluginContainsFMLMod"] = "true"
                }
            }
            // FG2-era identity attributes — the coremod-mod hybrid
            // convention (`ModId`/`ModName`/… in the manifest). They
            // duplicate what the @Mod annotation/mcmod.info carry but are
            // the era's jar-level identity channel; user-declared
            // manifestAttributes merge after and win.
            meta.id?.let { attrs["ModId"] = it }
            meta.name?.let { attrs["ModName"] = it }
            meta.version?.let { attrs["ModVersion"] = it }
            meta.description?.let { attrs["ModDesc"] = it }
            val canonical = accessPath?.replace("{modid}", meta.id ?: "mod")
            val extra = context.accessFiles.filterNot { it == canonical }
            if (extra.isNotEmpty()) attrs["FMLAT"] = extra.joinToString(" ")
        }
        attrs.putAll(context.manifestAttributes)
        if (attrs.isEmpty()) return null
        val mf = java.util.jar.Manifest()
        mf.mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
        attrs.forEach { (k, v) -> mf.mainAttributes.putValue(k, v) }
        return java.io.ByteArrayOutputStream()
            .also { mf.write(it) }.toByteArray()
    }

    private fun toml(
        meta: xyz.wagyourtail.unimined.mod.ModMetadata,
        mixinRefs: List<String>,
        context: ModMetadataEmitter.EmitContext,
        tomlMixins: Boolean
    ): ByteArray = buildString {
        appendLine("modLoader=\"javafml\"")
        appendLine("loaderVersion=\"[1,)\"")
        appendLine("license=\"${meta.license ?: "All Rights Reserved"}\"")
        meta.url?.let { appendLine("displayURL=\"$it\"") }
        meta.icon?.let { appendLine("logoFile=\"$it\"") }
        if (meta.authors.isNotEmpty()) {
            appendLine("authors=\"${meta.authors.joinToString(", ")}\"")
        }
        meta.description?.let { appendLine("description='''${it}'''") }
        appendLine()
        appendLine("[[mods]]")
        appendLine("modId=\"${meta.id!!}\"")
        appendLine("version=\"${meta.version ?: "0.0.0"}\"")
        meta.name?.let { appendLine("displayName=\"$it\"") }
        appendLine()
        if (tomlMixins) {
            for (ref in mixinRefs) {
                appendLine("[[mixins]]")
                appendLine("config=\"$ref\"")
                appendLine()
            }
        }
        for ((dep, range) in meta.depends) {
            appendLine("[[dependencies.${meta.id}]]")
            appendLine("modId=\"$dep\"")
            appendLine("mandatory=true")
            appendLine("versionRange=\"${range.ifEmpty { "[0,)" }}\"")
            appendLine("ordering=\"NONE\"")
            appendLine("side=\"BOTH\"")
            appendLine()
        }
    }.toByteArray()

    private fun mcmodInfo(
        meta: xyz.wagyourtail.unimined.mod.ModMetadata,
        context: ModMetadataEmitter.EmitContext
    ): ByteArray = buildJsonArray {
        add(buildJsonObject {
            put("modid", meta.id!!)
            meta.name?.let { put("name", it) }
            meta.description?.let { put("description", it) }
            put("version", meta.version ?: "0.0.0")
            put("mcversion", context.minecraftVersion)
            meta.url?.let { put("url", it) }
            meta.icon?.let { put("logoFile", it) }
            if (meta.authors.isNotEmpty()) {
                putJsonArray("authorList") {
                    meta.authors.forEach { add(JsonPrimitive(it)) }
                }
            }
            if (meta.depends.isNotEmpty()) {
                putJsonArray("dependencies") {
                    meta.depends.keys.forEach { add(JsonPrimitive(it)) }
                }
            }
        })
    }.toString().toByteArray()
}

/** `loader("forge")` — mods.toml / mcmod.info. */
class ForgeModMetadataEmitter : ForgeFamilyMetadataEmitter() {
    override val loader = "forge"
}

/** `loader("lexforge")` — same files as forge. */
class LexforgeModMetadataEmitter : ForgeFamilyMetadataEmitter() {
    override val loader = "lexforge"
}

/** `loader("neoforge")` — `META-INF/neoforge.mods.toml`, no mcmod.info
 *  (NeoForge never ran on pre-1.13 MC). `[[mixins]]` in the toml is
 *  supported since NeoForge 20.3; earlier versions (20.2, MC 1.20.2)
 *  still register via the `MixinConfigs` manifest attribute. */
class NeoforgeModMetadataEmitter : ForgeFamilyMetadataEmitter() {
    override val loader = "neoforge"
    override val tomlFileName = "neoforge.mods.toml"
    override val legacyInfo = false

    override fun tomlMixins(context: ModMetadataEmitter.EmitContext): Boolean {
        val v = context.loaderVersion ?: return false
        val parts = v.split('.', '-', '+')
        val major = parts.getOrNull(0)?.toIntOrNull() ?: return false
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: return false
        return major > 20 || (major == 20 && minor >= 3)
    }
}

/** `loader("cleanroom")` — same files as forge. */
class CleanroomModMetadataEmitter : ForgeFamilyMetadataEmitter() {
    override val loader = "cleanroom"
}
