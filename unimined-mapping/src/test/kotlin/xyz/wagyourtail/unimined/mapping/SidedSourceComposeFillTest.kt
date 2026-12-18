package xyz.wagyourtail.unimined.mapping

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.wagyourtail.commons.core.logger.NullLogger
import xyz.wagyourtail.unimined.api.mapping.MappingComposeRequest
import xyz.wagyourtail.unimined.api.mapping.UmlMappingData
import xyz.wagyourtail.unimined.api.mapping.view
import xyz.wagyourtail.unimined.api.spec.Side
import xyz.wagyourtail.unimined.mapping.internal.RuntimeMappingContext
import xyz.wagyourtail.unimined.mapping.jvms.four.two.one.InternalName

/**
 * Regression coverage for the FG2-era dev-remap failure (zume port
 * stress test): composing a searge-style hop (official->searge, class
 * rows present) with an mcp-csv-style hop (searge->mcp, member rows
 * only, NO class rows) must still leave mcp cells on the class rows
 * (identity fill through the hop chain), or the official->mcp dev
 * remap identity-copies the obfuscated jar. The sided variant pins the
 * base-column pairing: sided sources interleave `ns:env` columns in
 * the namespace list, and pairing a base target with an env parent
 * filled nothing.
 */
class SidedSourceComposeFillTest {

    private fun context(envSide: Side? = null) = RuntimeMappingContext(
        "test-env",
        NullLogger.INSTANCE,
        null,
        null,
        mavenResolver = {
            throw UnsupportedOperationException("no maven resolution in tests")
        },
        envSide = envSide
    )

    private val ctx = context()

    @Test
    fun `mcp csv hop without class rows still yields mcp class cells`() {
        // searge part: official->searge with class + member rows
        val seargePart = UmlMappingData(
            mappingTree("official", "searge") {
                clazz("pa", "net/minecraft/network/rcon/RConThreadMain") {
                    method("a;(I)V", "func_72647_a")
                    field("g;I", "field_72647_g")
                }
            }
        )
        // mcp part: searge->mcp, members only — no class rows at all,
        // exactly what fields.csv/methods.csv carry
        val mcpPart = UmlMappingData(
            mappingTree("searge", "mcp") {
                clazz("net/minecraft/network/rcon/RConThreadMain", "net/minecraft/network/rcon/RConThreadMain") {
                    method("func_72647_a;(I)V", "startThread")
                    field("field_72647_g;I", "rconPort")
                }
            }
        )

        val composed = DefaultMappingComposer().compose(
            MappingComposeRequest(listOf(seargePart, mcpPart)),
            ctx
        )
        val tree = composed.view<MappingTree>()!!

        val cls = tree.getClass(
            Namespace("official"),
            InternalName.unchecked("pa")
        )
        assertNotNull(cls, "class row must exist under official")
        val mcpName = cls!!.names[Namespace("mcp")]
        assertNotNull(
            mcpName,
            "class row must carry an mcp cell after composition " +
                "(have: ${cls.names.keys.map { it.name }})"
        )
        assertEquals(
            "net/minecraft/network/rcon/RConThreadMain",
            mcpName!!.value
        )
    }

    @Test
    fun `side-interleaved namespaces still fill mcp class cells`() {
        // real FG2-era shape: both parts carry side-split columns, so
        // each part's namespace list interleaves base and ns:env entries
        val seargePart = UmlMappingData(
            mappingTree(
                "official", "official:client", "official:server",
                "searge", "searge:client", "searge:server"
            ) {
                clazz(
                    "pa", "pa", "pa",
                    "net/minecraft/network/rcon/RConThreadMain", null, null
                ) {
                    method("a;(I)V", null, null, "func_72647_a", null, null)
                    field("g;I", null, null, "field_72647_g", null, null)
                }
            }
        )
        val mcpPart = UmlMappingData(
            mappingTree(
                "searge", "searge:client", "searge:server",
                "mcp", "mcp:client", "mcp:server"
            ) {
                clazz(
                    "net/minecraft/network/rcon/RConThreadMain", null, null,
                    null, null, null
                ) {
                    method("func_72647_a;(I)V", null, null, "startThread", null, null)
                    field("field_72647_g;I", null, null, "rconPort", null, null)
                }
            }
        )

        val composed = DefaultMappingComposer().compose(
            MappingComposeRequest(listOf(seargePart, mcpPart)),
            ctx
        )
        val tree = composed.view<MappingTree>()!!

        val cls = tree.getClass(
            Namespace("official"),
            InternalName.unchecked("pa")
        )
        assertNotNull(cls, "class row must exist under official")
        val mcpName = cls!!.names[Namespace("mcp")]
        assertNotNull(
            mcpName,
            "class row must carry an mcp cell after composition " +
                "(have: ${cls.names.keys.map { it.name }})"
        )
        assertEquals(
            "net/minecraft/network/rcon/RConThreadMain",
            mcpName!!.value
        )
    }

    @Test
    fun `merged env unions sided csv member cells into base mcp`() {
        // Faithful MCP-v6 overlay shape: a csv row marked client/server
        // env-qualifies EVERY column copied from the context row. The
        // base document row still supplies base official/searge cells in
        // composition; without the merged-env union, fill then copies the
        // searge member name into base mcp and dev jars keep func_*/field_*.
        val seargePart = UmlMappingData(
            mappingTree("official", "searge") {
                clazz("pa", "net/minecraft/client/Minecraft") {
                    method("a;(I)V", "func_72647_a;(I)V")
                    method("b;()Lpa;", "func_71410_x;()Lnet/minecraft/client/Minecraft;")
                    field("g;I", "field_72647_g;I")
                }
            }
        )
        val mcpPart = UmlMappingData(
            mappingTree(
                "official", "official:client", "official:server",
                "searge", "searge:client", "searge:server",
                "mcp", "mcp:client", "mcp:server"
            ) {
                clazz(
                    "pa", null, null,
                    "net/minecraft/client/Minecraft", null, null,
                    null, null, null
                ) {
                    // client-side row: getMinecraft in the real 1.7.10 csvs
                    method(
                        null, "b;()Lpa;", null,
                        null, "func_71410_x;()Lnet/minecraft/client/Minecraft;", null,
                        null, "getMinecraft", null
                    )
                    // server-only rows must union too (client only wins a
                    // genuine both-sides conflict, not single-sided rows)
                    method(
                        null, null, "a;(I)V",
                        null, null, "func_72647_a;(I)V",
                        null, null, "startThread"
                    )
                    field(
                        null, "g;I", null,
                        null, "field_72647_g;I", null,
                        null, "rconPort", null
                    )
                }
            }
        )

        fun compose(envSide: Side?) = DefaultMappingComposer().compose(
            MappingComposeRequest(listOf(seargePart, mcpPart)),
            context(envSide)
        ).view<MappingTree>()!!.getClass(
            Namespace("official"), InternalName.unchecked("pa")
        )!!

        fun memberName(
            cls: xyz.wagyourtail.unimined.mapping.element.mapping.ClassMapping,
            searge: String, ns: String
        ) = cls.methods.single {
            it.entries[Namespace("searge")]?.name?.value == searge
        }.entries[Namespace(ns)]?.name?.value

        val merged = compose(Side.MERGED)
        assertEquals("getMinecraft", memberName(merged, "func_71410_x", "mcp"))
        assertEquals("startThread", memberName(merged, "func_72647_a", "mcp"))
        val getMinecraft = merged.methods.single {
            it.entries[Namespace("mcp")]?.name?.value == "getMinecraft"
        }
        assertEquals(
            "()Lnet/minecraft/client/Minecraft;",
            getMinecraft.entries[Namespace("mcp")]?.descriptor?.value,
            "the merged mcp cell must not inherit the official descriptor verbatim"
        )
        // side columns remain for per-side views and split pre-merge remaps
        assertEquals("getMinecraft", memberName(merged, "func_71410_x", "mcp:client"))
        assertEquals("startThread", memberName(merged, "func_72647_a", "mcp:server"))

        val field = merged.fields.single {
            it.entries[Namespace("searge")]?.name?.value == "field_72647_g"
        }
        assertEquals("rconPort", field.entries[Namespace("mcp")]?.name?.value)

        // Side-less composition preserves the old precise-domain behavior:
        // no union cell is invented, so the hop fill merely echoes searge.
        val sideless = compose(null)
        assertEquals("func_71410_x", memberName(sideless, "func_71410_x", "mcp"))
    }
}
