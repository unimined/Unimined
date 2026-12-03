package xyz.wagyourtail.unimined.transform.forge.internal.fg2

import xyz.wagyourtail.unimined.transform.internal.classtransform.ClassTransformJarFix
import java.nio.file.FileSystem
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/**
 * FG2-era dev-environment fixes, ported from 1.x's FixFG2* classes.
 *
 * FG2-era FML (1.7.10–1.12.2) assumes everything is a jar on disk:
 * coremods are discovered by scanning jar files, mod resources come
 * from the mod jar, and classpath entries are invisible to the mod
 * loader. In a dev environment the mod classes live as loose
 * directories on the classpath (MOD_CLASSES) and coremods come from
 * project dependencies, so stock FG2 finds nothing. These fixes
 * teach FG2-era classes to look at the classpath too.
 *
 * Driven by classtransform transformers grouped by runtime flag in
 * `fg2.coremods` / `fg2.resources` / `fg2.deobf` — `@CInline`
 * handlers plus `@CReplaceCallback` (rewrites InjectionCallback to a
 * plain `Object[]`) mean the transformed classes never reference the
 * transformer classes or classtransform at runtime; behavior lives
 * in the spliced [xyz.wagyourtail.unimined.transform.forge.internal.fg2.rt.UniminedFg2].
 * `FolderResourcePackTx` uses a class-level `@CASM` handler for its
 * delegate generation since the overrides carry obf/srg names —
 * resolved from the jar's superclass via the class provider.
 *
 * Every class is `exists`-gated, and each transformer target uses
 * `optional = true` — an unseen variant no-ops rather than corrupting
 * (the original injections were only validated against the latest
 * forge commit per MC range).
 *
 * Runtime kill-switches are read inside `UniminedFg2` so they don't
 * require regenerating the jar:
 * `unimined.fg2.autoCoremods`, `unimined.fg2.modClasses`,
 * `unimined.fg2.runtimeDeobf`.
 */
object FG2DevFixes {

    private const val HELPER_ENTRY =
        "xyz/wagyourtail/unimined/transform/forge/internal/fg2/rt/UniminedFg2.class"
    private const val HELPER_NAME_ENTRY =
        "xyz/wagyourtail/unimined/transform/forge/internal/fg2/rt/UniminedFg2NameTransformer.class"

    /** Transformer classes applied per matching jar entry. */
    private val transformers = mapOf(
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.deobf.DeobfTweakerTx" to listOf(
            "net/minecraftforge/fml/common/launcher/FMLDeobfTweaker.class",
            "cpw/mods/fml/common/launcher/FMLDeobfTweaker.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.launch.FMLTweakerTx" to listOf(
            "net/minecraftforge/fml/common/launcher/FMLTweaker.class",
            "cpw/mods/fml/common/launcher/FMLTweaker.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.deobf.DeobfTransformerTx" to listOf(
            "cpw/mods/fml/common/asm/transformers/DeobfuscationTransformer.class",
            "net/minecraftforge/fml/common/asm/transformers/DeobfuscationTransformer.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.deobf.DeobfRemapperTx" to listOf(
            "cpw/mods/fml/common/asm/transformers/deobf/FMLDeobfuscatingRemapper.class",
            "net/minecraftforge/fml/common/asm/transformers/deobf/FMLDeobfuscatingRemapper.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.coremods.CoreModManagerCpwTx" to listOf(
            "cpw/mods/fml/relauncher/CoreModManager.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.coremods.CoreModManagerForgeTx" to listOf(
            "net/minecraftforge/fml/relauncher/CoreModManager.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.resources.LanguageRegistryCpwTx" to listOf(
            "cpw/mods/fml/common/registry/LanguageRegistry.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.resources.LanguageRegistryForgeTx" to listOf(
            "net/minecraftforge/fml/common/registry/LanguageRegistry.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.resources.DirectoryDiscovererTx" to listOf(
            "cpw/mods/fml/common/discovery/DirectoryDiscoverer.class",
            "net/minecraftforge/fml/common/discovery/DirectoryDiscoverer.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.resources.ITypeDiscovererTx" to listOf(
            "cpw/mods/fml/common/discovery/ITypeDiscoverer.class",
            "net/minecraftforge/fml/common/discovery/ITypeDiscoverer.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.resources.FolderResourcePackTx" to listOf(
            "cpw/mods/fml/client/FMLFolderResourcePack.class",
            "net/minecraftforge/fml/client/FMLFolderResourcePack.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.registry.ObjectHolderRegistryTx" to listOf(
            "cpw/mods/fml/common/registry/ObjectHolderRegistry.class",
            "net/minecraftforge/registries/ObjectHolderRegistry.class",
        ),
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.registry.ObjectHolderRegistryModLauncherTx" to listOf(
            "net/minecraftforge/registries/ObjectHolderRegistry.class",
        ),
    )

    /**
     * `net/minecraftforge/registries/ObjectHolderRegistry` is the one
     * transformer target whose entry exists in *both* eras: 1.12.2
     * ships it in the modern package with an *instance*
     * {@code scanTarget(Map,Map,String,String,String,Z,Z)}, while
     * 1.13+ carries a *static* scanTarget whose signature drifted
     * again in 1.15+ (gained Class/extra String params). The
     * instance-era and static-era transformers can't validly apply on
     * each other's shape — classtransform requires the handler's
     * staticness to match the enclosing method, and a missed combi
     * throws MethodNotFoundException which aborts every handler for
     * the class. Exists-gating can't tell the eras apart (the entry
     * is present either way), so select by the actual scanTarget
     * shape in the jar: instance-shaped jars get only
     * [ObjectHolderRegistryTx], static-shaped jars get only
     * [ObjectHolderRegistryModLauncherTx].
     */
    private const val OHR_ENTRY =
        "net/minecraftforge/registries/ObjectHolderRegistry.class"
    private const val OHR_TX =
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.registry.ObjectHolderRegistryTx"
    private const val OHR_MODLAUNCHER_TX =
        "xyz.wagyourtail.unimined.transform.forge.internal.fg2.registry.ObjectHolderRegistryModLauncherTx"

    fun fix(fs: FileSystem): Unit {
        val selected = transformers.toMutableMap()
        val ohr = fs.getPath(OHR_ENTRY)
        if (ohr.exists()) {
            val node = org.objectweb.asm.tree.ClassNode()
            org.objectweb.asm.ClassReader(ohr.readBytes()).accept(node, 0)
            val scanTarget = node.methods.firstOrNull { it.name == "scanTarget" }
            val staticEra = scanTarget == null ||
                    (scanTarget.access and org.objectweb.asm.Opcodes.ACC_STATIC) != 0
            if (staticEra) {
                // static scanTarget (1.13+) — or, defensively, no
                // scanTarget at all: the instance-era transformer's
                // redirect can't validly apply either way
                selected[OHR_TX] = selected.getValue(OHR_TX) - OHR_ENTRY
            } else {
                // instance scanTarget (1.7.10–1.12.2): the
                // static-handler ModLauncher transformer would clash
                // with the enclosing method's staticness
                selected.remove(OHR_MODLAUNCHER_TX)
            }
        }
        ClassTransformJarFix.fix(fs, selected,
            listOf(HELPER_ENTRY, HELPER_NAME_ENTRY))
    }

}
