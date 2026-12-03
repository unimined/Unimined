package xyz.wagyourtail.unimined.remapper.access

import org.gradle.api.GradleException
import xyz.wagyourtail.unimined.api.mapping.view
import xyz.wagyourtail.unimined.api.spec.RemapSpec
import xyz.wagyourtail.unimined.mapping.MappingTree
import xyz.wagyourtail.unimined.mapping.Namespace
import xyz.wagyourtail.unimined.mapping.element.AddRemove
import xyz.wagyourtail.unimined.mapping.element.metadata.AccessElement
import xyz.wagyourtail.unimined.mapping.element.metadata.InterfaceElement
import xyz.wagyourtail.unimined.mapping.jvms.ext.FieldNameAndDescriptor
import xyz.wagyourtail.unimined.mapping.jvms.ext.MethodNameAndDescriptor
import xyz.wagyourtail.unimined.mapping.jvms.ext.condition.AccessConditions
import xyz.wagyourtail.unimined.mapping.jvms.four.seven.nine.one.reference.ClassTypeSignature
import xyz.wagyourtail.unimined.mapping.jvms.four.three.three.MethodDescriptor
import xyz.wagyourtail.unimined.mapping.jvms.four.two.one.InternalName
import xyz.wagyourtail.unimined.mapping.jvms.four.two.two.UnqualifiedName
import xyz.wagyourtail.unimined.mapping.remapper.source.SourceOptions
import xyz.wagyourtail.unimined.mapping.remapper.source.SourceRemapper
import xyz.wagyourtail.unimined.mapping.remapper.source.psi.AccessSourceExtension
import xyz.wagyourtail.unimined.mapping.remapper.source.psi.InterfaceInjectionExtension
import xyz.wagyourtail.unimined.mapping.tree.impl.DeltaMappingTree
import xyz.wagyourtail.unimined.remap.spi.ArtifactStep
import xyz.wagyourtail.unimined.remap.spi.RemapStepType
import xyz.wagyourtail.unimined.remap.spi.RemapSurface
import xyz.wagyourtail.unimined.remap.spi.StepContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.reflect.KClass

/**
 * SOURCES-surface counterpart of [ApplyClassTweakerStepType].
 *
 * The step parses the same AW/CT/AT documents through [ClassTweaker], rebases
 * them onto the pipeline target namespace, and decorates a private
 * [DeltaMappingTree] overlay with the resulting UML [AccessElement] and
 * [InterfaceElement] metadata. UML's PSI source engine then applies that
 * metadata through [AccessSourceExtension] and [InterfaceInjectionExtension],
 * keeping generated sources in sync with the widened dev bytecode without
 * mutating the daemon-shared mapping tree.
 *
 * This is deliberately a separate step rather than part of the namespace
 * `remap` step: access-document parsing belongs with the access engine, while
 * the UML source remapper remains a namespace engine. Running after the core
 * source remap also means the input text is already in target-namespace names,
 * which is the namespace model UML's metadata source extensions are written
 * for.
 */
class ApplyClassTweakerSourceStepType : RemapStepType<ApplyClassTweakerStepSpec> {

    override val name = "access"
    override val stepName = "apply-class-tweaker"
    override val specType: KClass<ApplyClassTweakerStepSpec> = ApplyClassTweakerStepSpec::class
    override val surfaces: Set<RemapSurface> = setOf(RemapSurface.SOURCES)

    override val needsMappingTree = true
    override val needsClasspath = true

    override fun supports(spec: RemapSpec) = true

    override fun create(spec: ApplyClassTweakerStepSpec, ctx: StepContext): ArtifactStep =
        ArtifactStep { input, c ->
            val files = spec.classTweakerFiles.files.filter { it.isFile }
            val depFiles = spec.dependencyClassTweakerFiles.files.filter { it.isFile }
            if (files.isEmpty() && depFiles.isEmpty()) return@ArtifactStep input

            val tree = c.mappings?.view<MappingTree>()
                ?: throw GradleException(
                    "apply-class-tweaker (sources) requires mapping data exposing a UML MappingTree view"
                )
            val targetNamespace = c.spec.targetNamespace
            val nsMapping = spec.headerlessNamespace.orNull
                ?.let { mapOf("source" to it) } ?: emptyMap()
            val tweakers = files.map {
                ClassTweaker.parse(it.name, it.readText(), nsMapping)
            }
            val depTweakers = depFiles.map {
                ClassTweaker.parse(it.name, it.readText(), nsMapping)
            }
            val (translated, depTranslated) = ApplyClassTweakerStepType().translate(
                tweakers, depTweakers, tree, targetNamespace,
                spec.namespaceAliases.getOrElse(emptyMap())
            )

            val overlay = DeltaMappingTree(tree)
            val ns = Namespace(targetNamespace)
            for (tweaker in translated) decorate(overlay, ns, tweaker, transitiveOnly = false)
            for (tweaker in depTranslated) decorate(overlay, ns, tweaker, transitiveOnly = true)

            val out = Files.createTempDirectory(c.workDir, "access-src")
                .resolve(input.fileName.toString())
            c.log.subLogger("access:sources").info(
                "applying ${translated.size + depTranslated.size} access document(s) " +
                        "to sources ${input.fileName}"
            )
            SourceRemapper.remap(
                input,
                out,
                overlay,
                ns,
                ns,
                classpath = c.classpath.filter { it.exists() },
                options = SourceOptions(
                    extensions = listOf(
                        AccessSourceExtension(ns),
                        InterfaceInjectionExtension(ns),
                    )
                )
            )
            out
        }

    /** Decorate [tree] with every rule in [tweaker], expanding exact and wildcard targets. */
    private fun decorate(
        tree: DeltaMappingTree,
        ns: Namespace,
        tweaker: ClassTweaker,
        transitiveOnly: Boolean
    ) {
        val targets = if (transitiveOnly) tweaker.transitiveAccessTargets else tweaker.accessTargets
        for (target in targets) {
            val elements = sourceOrder(tweaker.changes(target, transitiveOnly))
            if (elements.isEmpty()) continue
            val cls = tree.clazz(mapOf(ns to InternalName.unchecked(target.owner)))
            when (target) {
                is ClassTweaker.ClassTarget ->
                    elements.forEach(cls::addMetadata)

                is ClassTweaker.MethodTarget ->
                    decorateMethods(tree, cls, ns, target.name, target.desc, elements)

                is ClassTweaker.FieldTarget ->
                    decorateFields(tree, cls, ns, target.name, target.desc, elements)

                is ClassTweaker.MethodWildcardTarget ->
                    cls.methods.filter {
                        target.desc.isEmpty() || it.descs[ns]?.toString() == target.desc
                    }.forEach { row ->
                        val mutable = cls.method(row.entries)
                        elements.forEach(mutable::addMetadata)
                    }

                is ClassTweaker.FieldWildcardTarget ->
                    cls.fields.filter {
                        target.desc.isEmpty() || it.descs[ns]?.toString() == target.desc
                    }.forEach { row ->
                        val mutable = cls.field(row.entries)
                        elements.forEach(mutable::addMetadata)
                    }
            }
        }

        val injections = tweaker.interfaces.filter { !transitiveOnly || it.second }
        for ((injection, _) in injections) {
            val cls = tree.clazz(mapOf(ns to InternalName.unchecked(injection.owner)))
            cls.addMetadata(
                InterfaceElement(
                    AddRemove.ADD,
                    classTypeSignature(injection.signature),
                    ns
                )
            )
        }
    }

    private fun decorateMethods(
        tree: DeltaMappingTree,
        cls: xyz.wagyourtail.unimined.mapping.element.mapping.MutableClassMapping,
        ns: Namespace,
        name: String,
        desc: String,
        elements: List<AccessElement>
    ) {
        val uname = UnqualifiedName.unchecked(name)
        val rows = if (desc.isEmpty()) {
            cls.methods.filter { it.names[ns] == uname }
        } else {
            with(tree) {
                cls.getMethod(ns, uname, MethodDescriptor.unchecked(desc))
            }?.let(::listOf).orEmpty()
        }
        if (rows.isEmpty()) {
            val entry = MethodNameAndDescriptor.unchecked(
                if (desc.isEmpty()) name else "$name;$desc"
            )
            val row = cls.method(mapOf(ns to entry))
            elements.forEach(row::addMetadata)
            return
        }
        for (row in rows) {
            val mutable = cls.method(row.entries)
            elements.forEach(mutable::addMetadata)
        }
    }

    private fun decorateFields(
        tree: DeltaMappingTree,
        cls: xyz.wagyourtail.unimined.mapping.element.mapping.MutableClassMapping,
        ns: Namespace,
        name: String,
        desc: String,
        elements: List<AccessElement>
    ) {
        val uname = UnqualifiedName.unchecked(name)
        val rows = if (desc.isEmpty()) {
            cls.fields.filter { it.names[ns] == uname }
        } else {
            with(tree) {
                cls.getField(ns, uname, xyz.wagyourtail.unimined.mapping.jvms.four.three.two.FieldDescriptor.unchecked(desc))
            }?.let(::listOf).orEmpty()
        }
        if (rows.isEmpty()) {
            val entry = FieldNameAndDescriptor.unchecked(
                if (desc.isEmpty()) name else "$name;$desc"
            )
            val row = cls.field(mapOf(ns to entry))
            elements.forEach(row::addMetadata)
            return
        }
        for (row in rows) {
            val mutable = cls.field(row.entries)
            elements.forEach(mutable::addMetadata)
        }
    }

    /**
     * UML's source extension evaluates conditions against the evolving flag
     * set, while the bytecode-side contract evaluates them against the original
     * member flags. Applying conditional elements first preserves the important
     * AW forms (`accessible`'s private-method FINAL marker and wildcard
     * visibility floors) in that model; unconditional elements are idempotent
     * under the visibility widening floor.
     */
    private fun sourceOrder(elements: List<AccessElement>): List<AccessElement> =
        elements.filter { it.condition != AccessConditions.ALL } +
                elements.filter { it.condition == AccessConditions.ALL }

    /** CT accepts both `foo/Bar` and `Lfoo/Bar;` spellings; UML metadata carries the latter. */
    private fun classTypeSignature(signature: String): ClassTypeSignature {
        var wrapped = signature
        if (!wrapped.startsWith("L")) wrapped = "L$wrapped"
        if (!wrapped.endsWith(";")) wrapped = "$wrapped;"
        return ClassTypeSignature.unchecked(wrapped)
    }

}
