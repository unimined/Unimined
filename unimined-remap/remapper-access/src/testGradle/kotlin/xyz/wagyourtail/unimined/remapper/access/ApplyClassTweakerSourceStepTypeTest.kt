package xyz.wagyourtail.unimined.remapper.access

import org.gradle.api.logging.Logging
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.wagyourtail.commons.core.logger.Logger
import xyz.wagyourtail.unimined.api.mapping.MappingData
import xyz.wagyourtail.unimined.api.mapping.UmlMappingData
import xyz.wagyourtail.unimined.api.spec.RemapSpec
import xyz.wagyourtail.unimined.api.util.uniminedLogger
import xyz.wagyourtail.unimined.mapping.MutableMappingTree
import xyz.wagyourtail.unimined.mapping.Namespace
import xyz.wagyourtail.unimined.mapping.jvms.ext.FieldNameAndDescriptor
import xyz.wagyourtail.unimined.mapping.jvms.ext.MethodNameAndDescriptor
import xyz.wagyourtail.unimined.mapping.jvms.four.two.one.InternalName
import xyz.wagyourtail.unimined.remap.RemapStepRegistry
import xyz.wagyourtail.unimined.remap.spi.PipelineState
import xyz.wagyourtail.unimined.remap.spi.RemapSurface
import xyz.wagyourtail.unimined.remap.spi.StepContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider

/** Golden-source coverage for the UML-backed SOURCES access step. */
class ApplyClassTweakerSourceStepTypeTest {

    @TempDir
    lateinit var dir: Path

    private val objects = ProjectBuilder.builder().build().objects
    private val named = Namespace("named")

    private fun spec() = object : RemapSpec {
        override val sourceNamespace = "named"
        override val targetNamespace = "named"
        override val classpath: List<Path> = emptyList()
    }

    private fun ctx(tree: MutableMappingTree, classpath: List<Path>) = object : StepContext {
        override val surface = RemapSurface.SOURCES
        override val state = PipelineState("named", null)
        override val spec = spec()
        override val mappings: MappingData = UmlMappingData(tree)
        override val classpath = classpath
        override val workDir = dir
        override val logger: Logger = uniminedLogger(
            Logging.getLogger(ApplyClassTweakerSourceStepTypeTest::class.java)
        )
    }

    private fun sourceJar(entries: Map<String, String>): Path {
        val jar = dir.resolve("sources-in.jar")
        ZipOutputStream(Files.newOutputStream(jar)).use { out ->
            for ((path, text) in entries) {
                out.putNextEntry(ZipEntry(path))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return jar
    }

    private fun binaryJar(entries: Map<String, String>): Path {
        val srcDir = dir.resolve("java-src")
        val clsDir = dir.resolve("java-classes")
        for ((path, text) in entries) {
            val p = srcDir.resolve(path)
            Files.createDirectories(p.parent)
            Files.writeString(p, text)
        }
        Files.createDirectories(clsDir)
        val rc = ToolProvider.getSystemJavaCompiler().run(
            null, null, null,
            "-d", clsDir.toString(),
            *entries.keys.map { srcDir.resolve(it).toString() }.toTypedArray()
        )
        assertEquals(0, rc)
        val jar = dir.resolve("binary.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            Files.walk(clsDir).filter { Files.isRegularFile(it) }.forEach { f ->
                out.putNextEntry(JarEntry(clsDir.relativize(f).toString().replace('\\', '/')))
                Files.copy(f, out)
                out.closeEntry()
            }
        }
        return jar
    }

    @Test
    fun `registry resolves access apply-class-tweaker on the sources surface`() {
        val spec = objects.newInstance(ApplyClassTweakerStepSpec::class.java)
        val type = RemapStepRegistry().resolve(spec, RemapSurface.SOURCES, spec())
        assertEquals("access", type.name)
        assertEquals("apply-class-tweaker", type.stepName)
    }

    @Test
    fun `access and interface injection rules are visible in generated source text`() {
        val source = """
            package x;
            public class Target {
                private int f;
                private void m() {}
            }
            class Wild {
                public void open() {}
                private void closed() {}
            }
        """.trimIndent()
        val srcJar = sourceJar(mapOf("x/Target.java" to source))
        val binJar = binaryJar(mapOf("x/Target.java" to source))

        val tree = MutableMappingTree(setOf(named))
        val cls = tree.clazz(mapOf(named to InternalName.unchecked("x/Target")))
        cls.method(mapOf(named to MethodNameAndDescriptor.unchecked("m;()V")))
        cls.field(mapOf(named to FieldNameAndDescriptor.unchecked("f;I")))
        val wild = tree.clazz(mapOf(named to InternalName.unchecked("x/Wild")))
        wild.method(mapOf(named to MethodNameAndDescriptor.unchecked("open;()V")))
        wild.method(mapOf(named to MethodNameAndDescriptor.unchecked("closed;()V")))

        val doc = dir.resolve("mod.classtweaker")
        Files.writeString(
            doc,
            "classTweaker\tv1\tnamed\n" +
                    "accessible\tfield\tx/Target\tf\tI\n" +
                    "accessible\tmethod\tx/Target\tm\t()V\n" +
                    "inject-interface\tx/Target\tx/Injected\n"
        )
        val at = dir.resolve("accesstransformer.cfg")
        Files.writeString(at, "protected x/Wild *()\n")
        val stepSpec = objects.newInstance(ApplyClassTweakerStepSpec::class.java)
        stepSpec.classTweakerFiles.from(doc, at)
        stepSpec.headerlessNamespace.set("named")

        val c = ctx(tree, listOf(binJar))
        val out = ApplyClassTweakerSourceStepType().create(stepSpec, c).apply(srcJar, c)
        val text = ZipFile(out.toFile()).use { z ->
            z.getEntry("x/Target.java")?.let {
                z.getInputStream(it).readBytes().decodeToString()
            }
        }

        assertNotNull(text)
        assertTrue(text!!.contains("public int f"), "field widened: $text")
        assertTrue(
            text.contains("public final void m()"),
            "private method widened with AW final-marking preserved: $text"
        )
        assertTrue(text.contains("implements x.Injected"), "interface injected: $text")
        assertTrue(
            text.contains("protected void closed()"),
            "AT method wildcard widened the private method: $text"
        )
        assertTrue(
            text.contains("public void open()") &&
                    !text.contains("protected void open()") &&
                    !text.contains("public final void open()"),
            "AT wildcard visibility floor must neither narrow nor final-mark public methods: $text"
        )
    }

}
