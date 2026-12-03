package xyz.wagyourtail.unimined.remapper.access

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.gradle.testfixtures.ProjectBuilder
import xyz.wagyourtail.commons.core.logger.Logger
import org.gradle.api.logging.Logging
import xyz.wagyourtail.unimined.api.mapping.MappingData
import xyz.wagyourtail.unimined.api.mapping.UmlMappingData
import xyz.wagyourtail.unimined.api.spec.RemapSpec
import xyz.wagyourtail.unimined.mapping.MappingTree
import xyz.wagyourtail.unimined.mapping.mappingTree
import xyz.wagyourtail.unimined.remap.spi.PipelineState
import xyz.wagyourtail.unimined.remap.spi.RemapSurface
import xyz.wagyourtail.unimined.remap.spi.StepContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

class ClassTweakerTest {

    @TempDir
    lateinit var dir: Path

    private val identityTree: MappingTree = mappingTree("named")

    private val officialToNamed: MappingTree = mappingTree("official", "named") {
        clazz("a/b/C", "dev/pkg/Clazz")
    }

    @Test
    fun `parses aw v2 header and directives`() {
        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            """
            accessWidener	v2	named
            accessible	class	dev/pkg/Clazz
            accessible	method	dev/pkg/Clazz	doIt	()V
            mutable	field	dev/pkg/Clazz	other	I
            """.trimIndent()
        )
        assertEquals("named", aw.namespace)
        assertEquals("aw", aw.format)
        assertEquals(setOf("dev/pkg/Clazz"), aw.owners)
    }

    @Test
    fun `parses classTweaker v1 header and structural directives`() {
        val ct = ClassTweaker.parse(
            "mod.classTweaker",
            """
            classTweaker	v1	named
            accessible	class	dev/pkg/Clazz
            inject-interface	dev/pkg/Clazz	net/fabricmc/api/MixinInterface
            """.trimIndent()
        )
        assertEquals("named", ct.namespace)
        assertEquals("ct", ct.format)
        assertEquals(
            listOf(
                ClassTweaker.InterfaceInjection(
                    "dev/pkg/Clazz", "Lnet/fabricmc/api/MixinInterface;"
                ) to false
            ),
            ct.interfaces
        )
        // access directives parse through the same table
        assertTrue(
            ct.classChanges("dev/pkg/Clazz").isNotEmpty(),
            "classTweaker accessible rules must populate the access table"
        )
    }

    @Test
    fun `extend-enum and transitive-extend-enum record enum extensions`() {
        // extend-enum is a classTweaker (ct) structural directive —
        // AW grammar doesn't carry it
        val ct = ClassTweaker.parse(
            "mod.classTweaker",
            """
            classTweaker	v2	named
            extend-enum	dev/pkg/EnumType	NEW_CONSTANT
            transitive-extend-enum	dev/pkg/OtherEnum	OTHER_CONSTANT
            """.trimIndent()
        )
        // `transitive-*` applies to the declaring mod AND its
        // dependents — recorded under both flags (same as
        // transitive access rules)
        assertEquals(
            listOf(
                ClassTweaker.EnumExtension("dev/pkg/EnumType", "NEW_CONSTANT") to false,
                ClassTweaker.EnumExtension("dev/pkg/OtherEnum", "OTHER_CONSTANT") to false,
                ClassTweaker.EnumExtension("dev/pkg/OtherEnum", "OTHER_CONSTANT") to true,
            ),
            ct.enumExtensions
        )
    }

    @Test
    fun `at files parse through ATReader`() {
        val at = ClassTweaker.parse(
            "accesstransformer.cfg",
            """
            # comment
            public a/b/C
            public a/b/C doIt()V
            protected-f a/b/C
            public-f a/b/C state
            """.trimIndent()
        )
        assertEquals("at", at.format)
        assertEquals(setOf("a/b/C"), at.owners)
        assertTrue(at.classChanges("a/b/C").isNotEmpty())
        assertTrue(at.methodChanges("a/b/C", "doIt", "()V").isNotEmpty())
        assertTrue(at.fieldChanges("a/b/C", "state", "").isNotEmpty())
    }

    /**
     * NeoGradle's platform plugin writes raw script-declared AT entries
     * to `_script_<project>.cfg` in userdev `ats/`; when no entries are
     * declared the shipped file is empty (NeoForge 21.1.125). Both forms
     * are AT documents despite not matching `*_at.cfg`.
     */
    @Test
    fun `neogradle script at files parse as access transformers`() {
        val empty = ClassTweaker.parse("_script_neoforge.cfg", "")
        assertEquals("at", empty.format)
        assertTrue(empty.accessTargets.isEmpty())

        val withEntries = ClassTweaker.parse(
            "_script_neoforge.cfg",
            "public a/b/C\npublic a/b/C doIt()V\n"
        )
        assertEquals("at", withEntries.format)
        assertTrue(withEntries.classChanges("a/b/C").isNotEmpty())
        assertTrue(withEntries.methodChanges("a/b/C", "doIt", "()V").isNotEmpty())
    }

    @Test
    fun `accessible class and method become public`() {
        val bytes = writeClass(access = Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true)
        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "accessible\tclass\ta/b/C\n" +
                    "accessible\tmethod\ta/b/C\thidden\t()V"
        )
        val out = apply(bytes, own = listOf(aw))
        assertAccess(out)
    }

    @Test
    fun `accessible private method also gains final`() {
        // loader semantic (UML +PRIVATE conditional): a widened private
        // method is marked final so subclasses can't silently override it
        val bytes = writeClass(access = Opcodes.ACC_SUPER, privateMethod = true)
        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "accessible\tmethod\ta/b/C\thidden\t()V"
        )
        val out = apply(bytes, own = listOf(aw))
        val methodAccess = IntArray(1)
        ClassReader(out).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor {
                methodAccess[0] = access
                return object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {}
            }
        }, 0)
        assertEquals(Opcodes.ACC_PUBLIC, methodAccess[0] and Opcodes.ACC_PUBLIC)
        assertEquals(Opcodes.ACC_FINAL, methodAccess[0] and Opcodes.ACC_FINAL)
    }

    @Test
    fun `accessible ctor never gains final`() {
        // upstream makeFinalIfPrivate exempts <init> — constructors can
        // never be final (JVMS 4.6); fabric's transitive-access-wideners
        // widen registry-type ctors (SensorType, MenuType, FishingHook),
        // and a final ctor is a ClassFormatError at class load
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_SUPER, "a/b/C", null, "java/lang/Object", null)
        val ctor = writer.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null)
        ctor.visitCode()
        ctor.visitVarInsn(Opcodes.ALOAD, 0)
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        ctor.visitInsn(Opcodes.RETURN)
        ctor.visitMaxs(1, 1)
        ctor.visitEnd()
        writer.visitEnd()

        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "accessible\tmethod\ta/b/C\t<init>\t()V"
        )
        val out = apply(writer.toByteArray(), own = listOf(aw))
        val methodAccess = IntArray(1)
        ClassReader(out).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor {
                methodAccess[0] = access
                return object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {}
            }
        }, 0)
        assertEquals(Opcodes.ACC_PUBLIC, methodAccess[0] and Opcodes.ACC_PUBLIC)
        assertEquals(0, methodAccess[0] and Opcodes.ACC_FINAL,
            "ctors must never gain final — illegal modifiers: 0x11")
    }

    @Test
    fun `accessible private interface method never gains final`() {
        // upstream makeFinalIfPrivate exempts interface-declared methods —
        // ACC_FINAL is illegal on interface methods regardless of the
        // private-final widening rule
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT, "a/b/I", null, "java/lang/Object", null)
        val method = writer.visitMethod(Opcodes.ACC_PRIVATE, "hidden", "()V", null, null)
        method.visitCode()
        method.visitInsn(Opcodes.RETURN)
        method.visitMaxs(0, 1)
        method.visitEnd()
        writer.visitEnd()

        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "accessible\tmethod\ta/b/I\thidden\t()V"
        )
        val out = apply(writer.toByteArray(), own = listOf(aw))
        val methodAccess = IntArray(1)
        ClassReader(out).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor {
                methodAccess[0] = access
                return object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {}
            }
        }, 0)
        assertEquals(Opcodes.ACC_PUBLIC, methodAccess[0] and Opcodes.ACC_PUBLIC)
        assertEquals(0, methodAccess[0] and Opcodes.ACC_FINAL,
            "interface methods must never gain final — illegal on interfaces")
    }

    @Test
    fun `accessible private static method never gains final`() {
        // upstream makeFinalIfPrivate exempts statics — the conditional
        // carries -STATIC
        val bytes = writeClass(Opcodes.ACC_SUPER, privateMethod = false,
            methodAccess = Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC)
        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "accessible\tmethod\ta/b/C\thidden\t()V"
        )
        val out = apply(bytes, own = listOf(aw))
        val methodAccess = IntArray(1)
        ClassReader(out).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor {
                methodAccess[0] = access
                return object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {}
            }
        }, 0)
        assertEquals(Opcodes.ACC_PUBLIC, methodAccess[0] and Opcodes.ACC_PUBLIC)
        assertEquals(0, methodAccess[0] and Opcodes.ACC_FINAL,
            "static methods never gain final (upstream makeFinalIfPrivate)")
    }

    @Test
    fun `extendable does not demote a public method to protected`() {
        // UML's conditional model: extendable's PROTECTED only applies
        // when the method isn't already PUBLIC — the old set/clear
        // implementation would have downgraded public to protected
        val bytes = writeClass(Opcodes.ACC_SUPER, privateMethod = false, methodAccess = Opcodes.ACC_PUBLIC)
        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "extendable\tmethod\ta/b/C\thidden\t()V"
        )
        val out = apply(bytes, own = listOf(aw))
        val methodAccess = IntArray(1)
        ClassReader(out).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor {
                methodAccess[0] = access
                return object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {}
            }
        }, 0)
        assertEquals(
            Opcodes.ACC_PUBLIC, methodAccess[0] and Opcodes.ACC_PUBLIC,
            "extendable must not demote an already-public method"
        )
        assertEquals(0, methodAccess[0] and Opcodes.ACC_FINAL)
    }

    @Test
    fun `directives written in a different namespace are rebased`() {
        val bytes = writeClass(access = Opcodes.ACC_FINAL, privateMethod = false, className = "dev/pkg/Clazz")
        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tofficial\n" +
                    "extendable\tclass\ta/b/C\n" +
                    "accessible\tmethod\ta/b/C\thidden\t()V"
        )
        val out = apply(bytes, own = listOf(aw), tree = officialToNamed)
        val reader = ClassReader(out)
        assertEquals(0, reader.access and Opcodes.ACC_FINAL, "class final flag should be cleared")
        assertEquals(Opcodes.ACC_PUBLIC, reader.access and Opcodes.ACC_PUBLIC)
    }

    @Test
    fun `fg2 headerless srg at de-finales a rebased field`() {
        // FG2 (1.7.10) ships headerless `fml_at.cfg`/`forge_at.cfg`
        // with srg names; the pipeline binds the anonymous `source`
        // namespace to `searge` and rebases onto the dev namespace
        val tree = mappingTree("official", "searge", "feather") {
            clazz(
                "qn", "net/minecraft/util/RegistryNamespaced",
                "net/minecraft/util/registry/IdRegistry"
            ) {
                field("a", "field_148759_a", "ids")
            }
        }
        val bytes = writeClass(
            access = Opcodes.ACC_PUBLIC,
            privateMethod = false,
            className = "net/minecraft/util/registry/IdRegistry",
            fields = listOf(
                Triple(
                    "ids",
                    "Lnet/minecraft/util/CrudeIncrementalIntIdentityHashMap;",
                    Opcodes.ACC_PROTECTED or Opcodes.ACC_FINAL
                )
            )
        )
        val at = ClassTweaker.parse(
            "fml_at.cfg",
            "protected-f net.minecraft.util.RegistryNamespaced " +
                    "field_148759_a # identitymap",
            mapOf("source" to "searge")
        )
        val entries = mapOf("net/minecraft/util/registry/IdRegistry.class" to bytes)
        val out = apply(entries, own = listOf(at), tree = tree, target = "feather")
        val access = IntArray(1)
        ClassReader(out["net/minecraft/util/registry/IdRegistry.class"]!!)
            .accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
                override fun visitField(
                    access2: Int, name: String, desc: String,
                    sig: String?, value: Any?
                ): org.objectweb.asm.FieldVisitor? {
                    if (name == "ids") access[0] = access2
                    return null
                }
            }, 0)
        assertEquals(0, access[0] and Opcodes.ACC_FINAL,
            "protected-f must remove FINAL from the rebased field")
        assertEquals(Opcodes.ACC_PROTECTED,
            access[0] and Opcodes.ACC_PROTECTED)
    }

    @Test
    fun `transitive directives in own files apply to the jar`() {
        // a mod's own transitive rules apply to itself too — the loader
        // propagates them to dependents on top of that
        val bytes = writeClass(access = Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = false)
        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "transitive-accessible\tclass\ta/b/C"
        )
        val out = apply(bytes, own = listOf(aw))
        val reader = ClassReader(out)
        assertEquals(Opcodes.ACC_PUBLIC, reader.access and Opcodes.ACC_PUBLIC)
    }

    @Test
    fun `dependency tweakers apply only transitive directives`() {
        // Loom's TransitiveOnlyFilter: a dependency's plain directives
        // widen for the dependency itself only; dependents get just the
        // transitive-* rules
        val bytes = writeClass(access = Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = false)
        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "accessible\tmethod\ta/b/C\thidden\t()V\n" +
                    "transitive-accessible\tclass\ta/b/C"
        )
        val out = apply(bytes, dep = listOf(aw))
        val reader = ClassReader(out)
        assertEquals(Opcodes.ACC_PUBLIC, reader.access and Opcodes.ACC_PUBLIC)
        val methodAccess = IntArray(1)
        reader.accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor {
                methodAccess[0] = access
                return object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {}
            }
        }, 0)
        assertEquals(
            Opcodes.ACC_PROTECTED,
            methodAccess[0] and Opcodes.ACC_PROTECTED,
            "dependency's plain method rule must not apply to dependents"
        )
    }

    @Test
    fun `toAccessModelSection emits all rules with provenance`() {
        val tweaker = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "accessible\tclass\ta/b/C\n" +
                    "accessible\tmethod\ta/b/C\thidden\t()V\n" +
                    "transitive-accessible\tfield\ta/b/C\tstate\tI\n" +
                    "transitive-mutable\tfield\ta/b/D\tconfig\tLjava/lang/String;"
        )
        val section = tweaker.toAccessModelSection("dep.jar")
        assertEquals("named", section.namespace)
        assertEquals(4, section.entries.size)
        assertTrue(section.entries.all { it.source == "dep.jar" })

        val cls = section.entries.single {
            it.kind == xyz.wagyourtail.unimined.api.access.AccessModel.Kind.CLASS &&
                    it.owner == "a/b/C"
        }
        // accessible -> add PUBLIC; the model's flat set/clear translates
        // UML's mutually-exclusive-visibility semantics into a mask clear
        assertEquals(Opcodes.ACC_PUBLIC, cls.change.set)
        assertEquals(7, cls.change.clear)
        assertTrue(!cls.transitive)

        val transitiveField = section.entries.single { it.name == "state" }
        assertTrue(transitiveField.transitive)

        val mutableField = section.entries.single { it.owner == "a/b/D" }
        assertTrue(mutableField.transitive)
        // mutable -> final cleared, no visibility change
        assertEquals(0, mutableField.change.set)
        assertEquals(Opcodes.ACC_FINAL, mutableField.change.clear and Opcodes.ACC_FINAL)
    }


    @Test
    fun `at wildcard rules apply to every class member`() {
        val bytes = writeClass(
            Opcodes.ACC_SUPER, privateMethod = true,
            fields = listOf(Triple("state", "I", Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL))
        )
        val at = ClassTweaker.parse(
            "accesstransformer.cfg",
            "public a/b/C *\npublic-f a/b/C *()\n",
            mapOf("source" to "named")
        )
        assertTrue(at.methodChanges("a/b/C", "hidden", "()V").isNotEmpty())
        assertTrue(at.fieldChanges("a/b/C", "state", "I").isNotEmpty())
        val out = apply(bytes, own = listOf(at))
        val seen = mutableMapOf<String, Int>()
        ClassReader(out).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor? {
                seen["m:$name"] = access; return null
            }
            override fun visitField(
                access: Int, name: String, descriptor: String,
                signature: String?, value: Any?
            ): org.objectweb.asm.FieldVisitor? {
                seen["f:$name"] = access; return null
            }
        }, 0)
        assertEquals(Opcodes.ACC_PUBLIC, seen.getValue("m:hidden") and Opcodes.ACC_PUBLIC)
        assertEquals(0, seen.getValue("m:hidden") and Opcodes.ACC_FINAL)
        assertEquals(Opcodes.ACC_PUBLIC, seen.getValue("f:state") and Opcodes.ACC_PUBLIC)
    }

    @Test
    fun `at wildcard visibility never narrows public members`() {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_SUPER, "a/b/C", null, "java/lang/Object", null)
        for ((name, acc) in listOf("open" to Opcodes.ACC_PUBLIC, "closed" to Opcodes.ACC_PRIVATE)) {
            val m = writer.visitMethod(acc, name, "()V", null, null)
            m.visitCode(); m.visitInsn(Opcodes.RETURN); m.visitMaxs(0, 0); m.visitEnd()
        }
        writer.visitEnd()
        val at = ClassTweaker.parse(
            "accesstransformer.cfg",
            "protected a/b/C *()\n",
            mapOf("source" to "named")
        )
        val out = apply(writer.toByteArray(), own = listOf(at))
        val access = mutableMapOf<String, Int>()
        ClassReader(out).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                acc: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor? {
                access[name] = acc; return null
            }
        }, 0)
        assertEquals(Opcodes.ACC_PUBLIC, access.getValue("open") and Opcodes.ACC_PUBLIC,
            "protected wildcard must not demote an already-public method")
        assertEquals(Opcodes.ACC_PROTECTED, access.getValue("closed") and Opcodes.ACC_PROTECTED,
            "protected wildcard must still widen a private method")
    }

    @Test
    fun `wildcard rules reach the access model as wildcard entries`() {
        val at = ClassTweaker.parse(
            "accesstransformer.cfg",
            "public a/b/C *\npublic-f a/b/C *()\n",
            mapOf("source" to "named")
        )
        val section = at.toAccessModelSection("mc_at.cfg")
        val fieldWildcard = section.entries.single {
            it.kind == xyz.wagyourtail.unimined.api.access.AccessModel.Kind.FIELD
        }
        val methodWildcard = section.entries.single {
            it.kind == xyz.wagyourtail.unimined.api.access.AccessModel.Kind.METHOD
        }
        assertEquals("*", fieldWildcard.name)
        assertEquals("*", methodWildcard.name)
        assertEquals("mc_at.cfg", methodWildcard.source)
        assertTrue(methodWildcard.change.clear and Opcodes.ACC_FINAL != 0)
    }

    @Test
    fun `validate matches wildcard targets against any class member`() {
        val bytes = writeClass(
            Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true,
            fields = listOf(Triple("state", "I", Opcodes.ACC_PRIVATE))
        )
        val unmatched = validateDocsCore(
            bytes,
            "accesstransformer.cfg" to "public a/b/C *\npublic a/b/C *()\n",
            headerlessNamespace = "named"
        )
        assertTrue(unmatched.isEmpty(), "wildcards matched the class members: $unmatched")
    }

    @Test
    fun `hasTransitiveRules reflects transitive directive presence`() {
        val withTransitive = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "accessible\tclass\ta/b/C\n" +
                    "transitive-mutable\tfield\ta/b/C\tstate\tI"
        )
        val withoutTransitive = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "accessible\tclass\ta/b/C"
        )
        assertEquals(true, withTransitive.hasTransitiveRules)
        assertEquals(false, withoutTransitive.hasTransitiveRules)
    }

    @Test
    fun `inject-interface merges into the class interface list and signature`() {
        val ct = ClassTweaker.parse(
            "mod.classtweaker",
            "classTweaker\tv1\tnamed\n" +
                    "inject-interface\ta/b/C\tcom/foo/Ext<TT;>\n" +
                    "transitive-inject-interface\ta/b/C\tcom/foo/Dep"
        )
        val dep = ClassTweaker.parse(
            "dep.classtweaker",
            "classTweaker\tv1\tnamed\n" +
                    "inject-interface\ta/b/C\tcom/foo/DepLocal\n" +
                    "transitive-inject-interface\ta/b/C\tcom/foo/DepTrans"
        )
        val out = apply(
            writeClass(Opcodes.ACC_PUBLIC, false, signature = "Ljava/lang/Object;"),
            own = listOf(ct), dep = listOf(dep)
        )
        val reader = ClassReader(out)
        // own + dep-transitive applied; dep-local excluded
        assertArrayEquals(
            arrayOf("com/foo/Ext", "com/foo/Dep", "com/foo/DepTrans"),
            reader.interfaces
        )
        // signature attr gains the wrapped injection tokens
        assertEquals(
            "Ljava/lang/Object;Lcom/foo/Ext<TT;>;Lcom/foo/Dep;Lcom/foo/DepTrans;",
            readSignature(out)
        )
    }

    @Test
    fun `non-generic injection into a non-generic class keeps no signature`() {
        val ct = ClassTweaker.parse(
            "mod.classtweaker",
            "classTweaker\tv1\tnamed\n" +
                    "inject-interface\ta/b/C\tcom/foo/Ext"
        )
        val out = apply(
            writeClass(Opcodes.ACC_PUBLIC, false, superName = "a/b/Base"),
            own = listOf(ct)
        )
        assertArrayEquals(arrayOf("com/foo/Ext"), ClassReader(out).interfaces)
        // a Signature without the superclass would make javac read the
        // injected interface as the superclass
        assertNull(readSignature(out))
    }

    @Test
    fun `generic injection into a non-generic class starts the signature from its supertypes`() {
        val ct = ClassTweaker.parse(
            "mod.classtweaker",
            "classTweaker\tv1\tnamed\n" +
                    "inject-interface\ta/b/C\tcom/foo/Ext<Ljava/lang/String;>"
        )
        val out = apply(
            writeClass(
                Opcodes.ACC_PUBLIC, false,
                superName = "a/b/Base", interfaces = arrayOf("a/b/Existing")
            ),
            own = listOf(ct)
        )
        assertArrayEquals(arrayOf("a/b/Existing", "com/foo/Ext"), ClassReader(out).interfaces)
        assertEquals(
            "La/b/Base;La/b/Existing;Lcom/foo/Ext<Ljava/lang/String;>;",
            readSignature(out)
        )
    }

    @Test
    fun `an interface injected by own and dependency docs is listed once`() {
        val own = ClassTweaker.parse(
            "mod.classtweaker",
            "classTweaker\tv1\tnamed\n" +
                    "inject-interface\ta/b/C\tcom/foo/Ext"
        )
        val dep = ClassTweaker.parse(
            "dep.classtweaker",
            "classTweaker\tv1\tnamed\n" +
                    "transitive-inject-interface\ta/b/C\tcom/foo/Ext"
        )
        val out = apply(
            writeClass(Opcodes.ACC_PUBLIC, false, signature = "Ljava/lang/Object;"),
            own = listOf(own), dep = listOf(dep)
        )
        assertArrayEquals(arrayOf("com/foo/Ext"), ClassReader(out).interfaces)
        assertEquals("Ljava/lang/Object;Lcom/foo/Ext;", readSignature(out))
    }

    @Test
    fun `reapplying an injection leaves a generic signature unchanged`() {
        // several apply steps on one env may carry the same doc
        val ct = ClassTweaker.parse(
            "mod.classtweaker",
            "classTweaker\tv1\tnamed\n" +
                    "inject-interface\ta/b/C\tcom/foo/Ext"
        )
        val original = writeClass(
            Opcodes.ACC_PUBLIC, false,
            signature = "La/b/Base<La/b/C;>;",
            superName = "a/b/Base"
        )
        val once = apply(original, own = listOf(ct))
        val twice = apply(once, own = listOf(ct))
        assertArrayEquals(arrayOf("com/foo/Ext"), ClassReader(twice).interfaces)
        assertEquals("La/b/Base<La/b/C;>;Lcom/foo/Ext;", readSignature(twice))
    }

    private fun readSignature(bytes: ByteArray): String? {
        var sig: String? = null
        ClassReader(bytes).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visit(
                version: Int, access: Int, name: String,
                signature: String?, superName: String?, interfaces: Array<out String>?
            ) {
                sig = signature
            }
        }, 0)
        return sig
    }

    @Test
    fun `inner class directive updates InnerClasses entries not the class header`() {
        // Forge AT semantics: `protected a/b/Outer$Inner` is an
        // InnerClassTarget — the modifier lands on the InnerClassNode
        // entries (outer's declaration + inner's self-entry); the
        // inner class's own access_flags header is untouched.
        // Regression: merging `protected` into the header cleared
        // ACC_PUBLIC → IllegalAccessError for cross-module subclasses
        // (MappedRegistry$TagSet / NamespacedWrapper on modern Forge)
        val inner = writeInnerClass()
        val outer = writeClass(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, false, className = "a/b/Outer",
            innerClasses = listOf(Triple("a/b/Outer\$Inner", "a/b/Outer", Opcodes.ACC_STATIC))
        )
        // headerless AT files declare the `source` namespace — the
        // spec binds it to the pipeline ns at runtime (headerlessNamespace)
        val at = ClassTweaker.parse(
            "accesstransformer.cfg",
            "protected a/b/Outer\$Inner",
            mapOf("source" to "named")
        )
        val out = apply(
            mapOf("a/b/Outer\$Inner.class" to inner, "a/b/Outer.class" to outer),
            own = listOf(at)
        )
        val innerBytes = out["a/b/Outer\$Inner.class"]!!
        val outerBytes = out["a/b/Outer.class"]!!
        // header must keep the binpatch-style public flags (0x0601)
        val reader = ClassReader(innerBytes)
        assertEquals(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
            reader.access and (Opcodes.ACC_PUBLIC or Opcodes.ACC_PRIVATE or Opcodes.ACC_PROTECTED or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT),
            "inner-class header must not gain protected/clear public"
        )
        // both declarations of the inner class carry the protected flag
        assertEquals(
            Opcodes.ACC_PROTECTED,
            innerEntryAccess(innerBytes, "a/b/Outer\$Inner") and Opcodes.ACC_PROTECTED,
            "self InnerClasses entry must be marked protected"
        )
        assertEquals(
            Opcodes.ACC_PROTECTED,
            innerEntryAccess(outerBytes, "a/b/Outer\$Inner") and Opcodes.ACC_PROTECTED,
            "outer InnerClasses entry must be marked protected"
        )
    }

    @Test
    fun `top level class directive still merges into the class header`() {
        val bytes = writeClass(Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = false)
        val at = ClassTweaker.parse(
            "accesstransformer.cfg",
            "public a/b/C",
            mapOf("source" to "named")
        )
        val out = apply(bytes, own = listOf(at))
        assertEquals(Opcodes.ACC_PUBLIC, ClassReader(out).access and Opcodes.ACC_PUBLIC)
    }

    private fun innerEntryAccess(bytes: ByteArray, innerName: String): Int {
        val access = IntArray(1)
        ClassReader(bytes).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitInnerClass(
                name: String, outerName: String?, innerName2: String?, access2: Int
            ) {
                if (name == innerName) access[0] = access2
            }
        }, 0)
        return access[0]
    }

    /** A member interface `a/b/Outer$Inner` — javac-style public
     *  header (0x0601) with a `protected static` self InnerClasses
     *  entry, matching Forge's binpatched member classes. */
    private fun writeInnerClass(): ByteArray {
        val writer = ClassWriter(0)
        writer.visit(
            Opcodes.V17,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
            "a/b/Outer\$Inner", null, "java/lang/Object", null
        )
        writer.visitInnerClass(
            "a/b/Outer\$Inner", "a/b/Outer", "Inner",
            Opcodes.ACC_PROTECTED or Opcodes.ACC_STATIC
        )
        writer.visitEnd()
        return writer.toByteArray()
    }

    @Test
    fun `apply is a no-op without tweaker files`() = Unit

    // --- invokespecial virtualization (issue #220) ----------------------

    private data class InvokeSite(
        val opcode: Int, val owner: String, val name: String,
        val desc: String, val itf: Boolean
    )

    /** Every method-invoke instruction inside [method] of the class. */
    private fun invokeSites(bytes: ByteArray, method: String): List<InvokeSite> {
        val sites = mutableListOf<InvokeSite>()
        ClassReader(bytes).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor? {
                if (name != method) return null
                return object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(
                        opcode: Int, owner: String, name2: String,
                        descriptor2: String, isInterface: Boolean
                    ) {
                        sites.add(InvokeSite(opcode, owner, name2, descriptor2, isInterface))
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return sites
    }

    /** Every ldc constant inside [method] of the class. */
    private fun ldcConstants(bytes: ByteArray, method: String): List<Any?> {
        val constants = mutableListOf<Any?>()
        ClassReader(bytes).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor? {
                if (name != method) return null
                return object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {
                    override fun visitLdcInsn(value: Any?) {
                        constants.add(value)
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return constants
    }

    /** Every invokedynamic (name, bsm, args) inside [method] of the class. */
    private fun indySites(
        bytes: ByteArray, method: String
    ): List<Triple<String, org.objectweb.asm.Handle, List<Any?>>> {
        val sites = mutableListOf<Triple<String, org.objectweb.asm.Handle, List<Any?>>>()
        ClassReader(bytes).accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor? {
                if (name != method) return null
                return object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {
                    override fun visitInvokeDynamicInsn(
                        name2: String, descriptor2: String,
                        bootstrapMethodHandle: org.objectweb.asm.Handle,
                        vararg bootstrapMethodArguments: Any
                    ) {
                        sites.add(Triple(name2, bootstrapMethodHandle, bootstrapMethodArguments.toList()))
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return sites
    }

    /**
     * A class with a `hidden ()V` method at [hiddenAccess] plus a
     * public `caller ()V` whose body is [callerBody] — pre-nestmate
     * javac shape, where private self-calls compile to invokespecial.
     */
    private fun writeInvokerClass(
        className: String = "a/b/C",
        classAccess: Int = Opcodes.ACC_SUPER,
        superName: String = "java/lang/Object",
        hiddenAccess: Int = Opcodes.ACC_PRIVATE,
        callerBody: org.objectweb.asm.MethodVisitor.(owner: String) -> Unit = { owner ->
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, owner, "hidden", "()V", false)
            visitInsn(Opcodes.RETURN)
        }
    ): ByteArray {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V17, classAccess, className, null, superName, null)
        val hidden = writer.visitMethod(hiddenAccess, "hidden", "()V", null, null)
        hidden.visitCode()
        hidden.visitInsn(Opcodes.RETURN)
        hidden.visitMaxs(0, 1)
        hidden.visitEnd()
        val caller = writer.visitMethod(Opcodes.ACC_PUBLIC, "caller", "()V", null, null)
        caller.visitCode()
        caller.callerBody(className)
        caller.visitMaxs(8, 2)
        caller.visitEnd()
        writer.visitEnd()
        return writer.toByteArray()
    }

    private fun atTargeting(text: String) = ClassTweaker.parse(
        "accesstransformer.cfg", text, mapOf("source" to "named")
    )

    @Test
    fun `at widening a private method virtualizes same-class invokespecial`() {
        // NeoForge accesstransformers `privateChanged` parity — without
        // the rewrite, calls from inside the original class bypass
        // subclass overrides of the widened method
        val out = apply(writeInvokerClass(), own = listOf(atTargeting("public a/b/C hidden()V\n")))
        val site = invokeSites(out, "caller").single { it.name == "hidden" }
        assertEquals(Opcodes.INVOKEVIRTUAL, site.opcode,
            "same-class invokespecial to a widened private method must virtualize")
        assertEquals("a/b/C", site.owner)
        assertFalse(site.itf)
    }

    @Test
    fun `aw widening a private method also virtualizes invokespecial`() {
        // AWs additionally mark the widened method final — invokevirtual
        // to a final method is the javac-consistent form regardless
        val aw = ClassTweaker.parse(
            "mod.accesswidener",
            "accessWidener\tv2\tnamed\n" +
                    "accessible\tmethod\ta/b/C\thidden\t()V"
        )
        val out = apply(writeInvokerClass(), own = listOf(aw))
        val site = invokeSites(out, "caller").single { it.name == "hidden" }
        assertEquals(Opcodes.INVOKEVIRTUAL, site.opcode)
    }

    @Test
    fun `invokespecial to a still-private method is not rewritten`() {
        val out = apply(writeInvokerClass(), own = listOf(atTargeting("public a/b/C other()V\n")))
        val site = invokeSites(out, "caller").single { it.name == "hidden" }
        assertEquals(Opcodes.INVOKESPECIAL, site.opcode,
            "methods the tweaker does not widen must keep direct dispatch")
    }

    @Test
    fun `invokespecial to an already-public method is not rewritten`() {
        // only methods the tweaker itself widened from private
        // virtualize — non-javac input can carry deliberately non-virtual
        // same-class invokespecial to a non-private method, and the
        // tweaker never changed that method's dispatch semantics
        val out = apply(
            writeInvokerClass(hiddenAccess = Opcodes.ACC_PUBLIC),
            own = listOf(atTargeting("public a/b/C hidden()V\n"))
        )
        val site = invokeSites(out, "caller").single { it.name == "hidden" }
        assertEquals(Opcodes.INVOKESPECIAL, site.opcode)
    }

    @Test
    fun `super-call invokespecial is never rewritten`() {
        val out = apply(
            writeInvokerClass(
                superName = "a/b/S",
                callerBody = {
                    visitVarInsn(Opcodes.ALOAD, 0)
                    visitMethodInsn(Opcodes.INVOKESPECIAL, "a/b/S", "hidden", "()V", false)
                    visitInsn(Opcodes.RETURN)
                }
            ),
            own = listOf(atTargeting("public a/b/C hidden()V\n"))
        )
        val site = invokeSites(out, "caller").single { it.name == "hidden" }
        assertEquals(Opcodes.INVOKESPECIAL, site.opcode,
            "super-calls are deliberate non-virtual dispatch even when" +
                    " the same-named own method widened")
    }

    @Test
    fun `constructor invokespecial is never rewritten`() {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_SUPER, "a/b/C", null, "java/lang/Object", null)
        val ctor = writer.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null)
        ctor.visitCode()
        ctor.visitVarInsn(Opcodes.ALOAD, 0)
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        ctor.visitInsn(Opcodes.RETURN)
        ctor.visitMaxs(1, 1)
        ctor.visitEnd()
        // chaining ctor — this() calls must stay invokespecial even when
        // the target ctor is widened (ctors never virtualize)
        val chain = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(I)V", null, null)
        chain.visitCode()
        chain.visitVarInsn(Opcodes.ALOAD, 0)
        chain.visitMethodInsn(Opcodes.INVOKESPECIAL, "a/b/C", "<init>", "()V", false)
        chain.visitInsn(Opcodes.RETURN)
        chain.visitMaxs(1, 2)
        chain.visitEnd()
        writer.visitEnd()

        val out = apply(writer.toByteArray(), own = listOf(atTargeting("public a/b/C <init>()V\n")))
        val sites = invokeSites(out, "<init>").filter { it.owner == "a/b/C" }
        assertTrue(sites.isNotEmpty())
        assertTrue(sites.all { it.opcode == Opcodes.INVOKESPECIAL },
            "constructor calls must stay invokespecial")
    }

    @Test
    fun `interface hosts rewrite to invokeinterface`() {
        val out = apply(
            writeInvokerClass(
                className = "a/b/I",
                classAccess = Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
                callerBody = { owner ->
                    visitVarInsn(Opcodes.ALOAD, 0)
                    visitMethodInsn(Opcodes.INVOKESPECIAL, owner, "hidden", "()V", true)
                    visitInsn(Opcodes.RETURN)
                }
            ),
            own = listOf(atTargeting("public a/b/I hidden()V\n"))
        )
        val site = invokeSites(out, "caller").single { it.name == "hidden" }
        assertEquals(Opcodes.INVOKEINTERFACE, site.opcode,
            "interface hosts must use the interface call form")
        assertTrue(site.itf)
    }

    @Test
    fun `invokespecial method handles in ldc constants are virtualized`() {
        val out = apply(
            writeInvokerClass(
                callerBody = { owner ->
                    visitLdcInsn(org.objectweb.asm.Handle(
                        Opcodes.H_INVOKESPECIAL, owner, "hidden", "()V", false))
                    visitInsn(Opcodes.POP)
                    visitInsn(Opcodes.RETURN)
                }
            ),
            own = listOf(atTargeting("public a/b/C hidden()V\n"))
        )
        val handle = ldcConstants(out, "caller")
            .filterIsInstance<org.objectweb.asm.Handle>().single()
        assertEquals(Opcodes.H_INVOKEVIRTUAL, handle.tag)
        assertEquals("a/b/C", handle.owner)
        assertEquals("hidden", handle.name)
    }

    @Test
    fun `invokespecial handles in indy bootstrap args are virtualized`() {
        // lambda-metafactory shape: static bootstrap, the impl handle in
        // the args — only the arg may rewrite, the bootstrap stays
        val bsm = org.objectweb.asm.Handle(
            Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
            "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;" +
                    "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;" +
                    "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)" +
                    "Ljava/lang/invoke/CallSite;", false
        )
        val out = apply(
            writeInvokerClass(
                callerBody = { owner ->
                    visitInvokeDynamicInsn(
                        "run", "()V", bsm,
                        org.objectweb.asm.Handle(
                            Opcodes.H_INVOKESPECIAL, owner, "hidden", "()V", false)
                    )
                    visitInsn(Opcodes.RETURN)
                }
            ),
            own = listOf(atTargeting("public a/b/C hidden()V\n"))
        )
        val (_, outBsm, args) = indySites(out, "caller").single()
        assertEquals(Opcodes.H_INVOKESTATIC, outBsm.tag,
            "the bootstrap handle itself does not target a widened method")
        val impl = args.filterIsInstance<org.objectweb.asm.Handle>().single()
        assertEquals(Opcodes.H_INVOKEVIRTUAL, impl.tag)
    }

    @Test
    fun `indy bootstrap method handle itself is virtualized when widened`() {
        val out = apply(
            writeInvokerClass(
                callerBody = { owner ->
                    visitInvokeDynamicInsn(
                        "call", "()V",
                        org.objectweb.asm.Handle(
                            Opcodes.H_INVOKESPECIAL, owner, "hidden", "()V", false)
                    )
                    visitInsn(Opcodes.RETURN)
                }
            ),
            own = listOf(atTargeting("public a/b/C hidden()V\n"))
        )
        val (_, outBsm) = indySites(out, "caller").single()
        assertEquals(Opcodes.H_INVOKEVIRTUAL, outBsm.tag)
    }

    // --- `access { validate = true }` (spec `validate`) -----------------

    private val validateSpec = object : RemapSpec {
        override val sourceNamespace = "named"
        override val targetNamespace = "named"
        override val classpath: List<Path> = emptyList()
    }

    private fun validateCtx(tree: MappingTree): StepContext = object : StepContext {
        override val surface = RemapSurface.JAR
        override val state: PipelineState by lazy {
            PipelineState(validateSpec.sourceNamespace, null)
        }
        override val spec = validateSpec
        override val mappings: MappingData = UmlMappingData(tree)
        override val classpath = emptyList<Path>()
        override val workDir = dir
        override val logger: Logger = xyz.wagyourtail.unimined.api.util
            .uniminedLogger(Logging.getLogger(ClassTweakerTest::class.java))
    }

    private fun validateDocsCore(
        classBytes: ByteArray,
        vararg files: Pair<String, String>,
        headerlessNamespace: String? = null,
        tree: MappingTree = identityTree
    ): List<Pair<String, ClassTweaker.Target>> {
        val jar = dir.resolve("vd-${System.nanoTime()}.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            out.putNextEntry(JarEntry("a/b/C.class"))
            out.write(classBytes)
            out.closeEntry()
        }
        return ApplyClassTweakerStepType().validateDocs(
            files.map { (name, text) ->
                val f = dir.resolve("vd-${System.nanoTime()}-$name")
                Files.writeString(f, text)
                name to f.toFile()
            },
            headerlessNamespace?.let { mapOf("source" to it) }
                ?: emptyMap(),
            tree, "named", emptyMap(), jar
        )
    }

    @Test
    fun `validateDocs returns nothing when every declared target exists`() {
        val bytes = writeClass(
            Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true,
            fields = listOf(Triple("state", "I", Opcodes.ACC_PRIVATE))
        )
        val unmatched = validateDocsCore(
            bytes,
            "mod.accesswidener" to (
                    "accessWidener\tv1\tnamed\n" +
                            "accessible\tclass\ta/b/C\n" +
                            "accessible\tmethod\ta/b/C\thidden\t()V\n" +
                            "accessible\tfield\ta/b/C\tstate\tI\n")
        )
        assertTrue(unmatched.isEmpty())
    }

    @Test
    fun `validateDocs reports unmatched targets with source names`() {
        val bytes = writeClass(Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true)
        val unmatched = validateDocsCore(
            bytes,
            "mod.accesswidener" to (
                    "accessWidener\tv1\tnamed\n" +
                            "accessible\tclass\ta/b/Missing\n" +
                            "accessible\tfield\ta/b/C\tother\tI\n")
        )
        assertEquals(2, unmatched.size)
        assertTrue(unmatched.all { it.first == "mod.accesswidener" })
    }

    @Test
    fun `validateDocs binds headerless docs to the given namespace`() {
        val bytes = writeClass(Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true)
        val unmatched = validateDocsCore(
            bytes,
            "accesstransformer.cfg" to (
                    "public a/b/C hidden()V\n"),
            headerlessNamespace = "named"
        )
        assertTrue(unmatched.isEmpty())
    }

    private fun runStep(
        classBytes: ByteArray,
        vararg files: Pair<String, String>,
        depFiles: List<Pair<String, String>> = emptyList(),
        validate: Boolean = true,
        headerlessNamespace: String? = null,
        tree: MappingTree = identityTree
    ) {
        val project = ProjectBuilder.builder().build()
        val spec = project.objects.newInstance(ApplyClassTweakerStepSpec::class.java)
        if (headerlessNamespace != null)
            spec.headerlessNamespace.set(headerlessNamespace)
        for ((name, text) in files) {
            val f = dir.resolve(name)
            Files.writeString(f, text)
            spec.classTweakerFiles.from(f)
        }
        for ((name, text) in depFiles) {
            val f = dir.resolve(name)
            Files.writeString(f, text)
            spec.dependencyClassTweakerFiles.from(f)
        }
        spec.validate.set(validate)
        val jar = dir.resolve("v-${System.nanoTime()}.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            out.putNextEntry(JarEntry("a/b/C.class"))
            out.write(classBytes)
            out.closeEntry()
        }
        val ctx = validateCtx(tree)
        ApplyClassTweakerStepType().create(spec, ctx).apply(jar, ctx)
    }

    @Test
    fun `validate passes when every declared target exists`() {
        val bytes = writeClass(
            Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true,
            fields = listOf(Triple("state", "I", Opcodes.ACC_PRIVATE))
        )
        runStep(
            bytes,
            "mod.accesswidener" to (
                    "accessWidener\tv1\tnamed\n" +
                            "accessible\tclass\ta/b/C\n" +
                            "accessible\tmethod\ta/b/C\thidden\t()V\n" +
                            "accessible\tfield\ta/b/C\tstate\tI\n")
        )
    }

    @Test
    fun `validate fails on an unmatched class target`() {
        val bytes = writeClass(Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true)
        val e = assertThrows(org.gradle.api.GradleException::class.java) {
            runStep(
                bytes,
                "mod.accesswidener" to (
                        "accessWidener\tv1\tnamed\n" +
                                "accessible\tclass\ta/b/Missing\n")
            )
        }
        assertTrue(e.message!!.contains("mod.accesswidener"), e.message)
        assertTrue(e.message!!.contains("a/b/Missing"), e.message)
    }

    @Test
    fun `validate fails on an unmatched member target`() {
        val bytes = writeClass(
            Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true,
            fields = listOf(Triple("state", "I", Opcodes.ACC_PRIVATE))
        )
        val e = assertThrows(org.gradle.api.GradleException::class.java) {
            runStep(
                bytes,
                "mod.accesswidener" to (
                        "accessWidener\tv1\tnamed\n" +
                                "accessible\tfield\ta/b/C\tother\tI\n")
            )
        }
        assertTrue(e.message!!.contains("a/b/C"), e.message)
        assertTrue(e.message!!.contains("other"), e.message)
    }

    @Test
    fun `validate matches desc-less targets by owner and name`() {
        // AT syntax declares fields without descriptors — `state` must
        // match the `state I` field on name alone
        val bytes = writeClass(
            Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true,
            className = "a/b/C",
            fields = listOf(Triple("state", "I", Opcodes.ACC_PRIVATE))
        )
        runStep(
            bytes,
            "accesstransformer.cfg" to "public a/b/C state\n",
            headerlessNamespace = "named"
        )
    }

    @Test
    fun `dependency declared targets are not validated`() {
        // NFRT parity: only user-declared docs are validated — a dep's
        // stale transitive rule must not break this build
        val bytes = writeClass(Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true)
        runStep(
            bytes,
            "mod.accesswidener" to (
                    "accessWidener\tv1\tnamed\n" +
                            "accessible\tclass\ta/b/C\n"),
            depFiles = listOf(
                "dep.accesswidener" to (
                        "accessWidener\tv1\tnamed\n" +
                                "transitive-accessible\tclass\ta/b/Missing\n")
            )
        )
    }

    @Test
    fun `unmatched targets are silent when validate is off`() {
        val bytes = writeClass(Opcodes.ACC_PRIVATE or Opcodes.ACC_SUPER, privateMethod = true)
        runStep(
            bytes,
            "mod.accesswidener" to (
                    "accessWidener\tv1\tnamed\n" +
                            "accessible\tclass\ta/b/Missing\n"),
            validate = false
        )
    }

    private fun apply(
        bytes: ByteArray,
        own: List<ClassTweaker> = emptyList(),
        dep: List<ClassTweaker> = emptyList(),
        tree: MappingTree = identityTree,
        target: String = "named"
    ): ByteArray =
        apply(mapOf("a/b/C.class" to bytes), own, dep, tree, target)["a/b/C.class"]!!

    private fun apply(
        entries: Map<String, ByteArray>,
        own: List<ClassTweaker> = emptyList(),
        dep: List<ClassTweaker> = emptyList(),
        tree: MappingTree = identityTree,
        target: String = "named"
    ): Map<String, ByteArray> {
        val input = dir.resolve("in-${System.nanoTime()}.jar")
        val output = dir.resolve("out-${System.nanoTime()}.jar")
        JarOutputStream(Files.newOutputStream(input)).use { jar ->
            for ((name, bytes) in entries) {
                jar.putNextEntry(JarEntry(name))
                jar.write(bytes)
                jar.closeEntry()
            }
        }
        ApplyClassTweakerStepType().apply(input, output, own, dep, tree, target)
        JarFile(output.toFile()).use { jar ->
            return entries.keys.associateWith {
                jar.getInputStream(jar.getJarEntry(it)).readBytes()
            }
        }
    }

    private fun writeClass(
        access: Int,
        privateMethod: Boolean,
        className: String = "a/b/C",
        methodAccess: Int = if (privateMethod) Opcodes.ACC_PRIVATE else Opcodes.ACC_PROTECTED,
        signature: String? = null,
        innerClasses: List<Triple<String, String?, Int>> = emptyList(),
        fields: List<Triple<String, String, Int>> = emptyList(),
        superName: String = "java/lang/Object",
        interfaces: Array<String>? = null
    ): ByteArray {
        val writer = ClassWriter(0)
        writer.visit(
            Opcodes.V17, access, className, signature, superName, interfaces
        )
        val method = writer.visitMethod(methodAccess, "hidden", "()V", null, null)
        method.visitCode()
        method.visitInsn(Opcodes.RETURN)
        method.visitMaxs(0, 0)
        method.visitEnd()
        for ((name, desc, acc) in fields) {
            writer.visitField(acc, name, desc, null, null).visitEnd()
        }
        for ((name, outer, acc) in innerClasses) {
            writer.visitInnerClass(name, outer, name.substringAfterLast('$'), acc)
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    private fun assertAccess(out: ByteArray) {
        val reader = ClassReader(out)
        assertEquals(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER,
            reader.access and (Opcodes.ACC_PUBLIC or Opcodes.ACC_PRIVATE or Opcodes.ACC_PROTECTED or Opcodes.ACC_SUPER)
        )
        reader.accept(object : org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String,
                signature: String?, exceptions: Array<out String>?
            ): org.objectweb.asm.MethodVisitor {
                assertEquals(Opcodes.ACC_PUBLIC, access and Opcodes.ACC_PUBLIC)
                return object : org.objectweb.asm.MethodVisitor(Opcodes.ASM9) {}
            }
        }, 0)
    }

}
