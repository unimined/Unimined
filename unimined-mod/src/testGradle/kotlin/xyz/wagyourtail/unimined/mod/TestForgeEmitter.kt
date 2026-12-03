package xyz.wagyourtail.unimined.mod

import xyz.wagyourtail.unimined.mod.spi.ModMetadataEmitter

/**
 * Test-only emitter registered via `src/testGradle/resources/META-INF/services`
 * — exercises the AT-family access conversion path without pulling
 * transform-forge onto the test classpath.
 */
class TestForgeEmitter : ModMetadataEmitter {
    override val loader = "testforge"
    override val accessFormat = "at"
    override val accessPath = "META-INF/accesstransformer.cfg"
    override val entrypointSuperclass = "com/example/loaderscan/Mod"

    override fun emit(
        context: ModMetadataEmitter.EmitContext
    ): Map<String, ByteArray> = emptyMap()

    override fun emitManifest(context: ModMetadataEmitter.EmitContext): ByteArray? {
        if (context.scannedCommonEntrypoints.isEmpty()) return null
        val mf = java.util.jar.Manifest()
        mf.mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
        mf.mainAttributes.putValue("ScannedEntrypoints",
            context.scannedCommonEntrypoints.joinToString(","))
        return java.io.ByteArrayOutputStream().also { mf.write(it) }.toByteArray()
    }
}
