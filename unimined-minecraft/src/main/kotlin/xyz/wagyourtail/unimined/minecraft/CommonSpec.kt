package xyz.wagyourtail.unimined.minecraft

import groovy.lang.Closure
import groovy.lang.DelegatesTo
import org.gradle.api.Action
import xyz.wagyourtail.unimined.api.util.callDelegate

/**
 * Structural declaration of a mod unit: a group of member environments
 * stitched around a shared root source set.
 *
 * `common` is purely structural — it carries no Minecraft version,
 * mappings, or loader of its own (a block that did would be an
 * environment, not a composition declaration). Membership wires the
 * root content into each member: compile classpath, dev-runtime mod
 * unit, jar slices. Multi-version membership is structurally valid —
 * stitching across eras is the point of the block.
 *
 * Members compose the root through MEMBERSHIP edges (the same
 * composition semantics simple projects get implicitly); the block
 * additionally records the declared topology so validation, mod-group
 * derivation, and packaging scoping can read structure rather than
 * infer it.
 */
class CommonSpec internal constructor(
    /** Name of the shared root source set members stitch around. */
    val sourceSet: String,
    private val extension: MinecraftExtension
) {

    /** Ids of environments declared as members of this unit, in
     *  declaration order. */
    val members: List<String> get() = memberList.toList()
    private val memberList = mutableListOf<String>()

    /** Declare a member environment stitched around the root source
     *  set. The env is created in the project environment container and
     *  parented to this unit's root — for `sourceSet = "main"` this is
     *  exactly the inheritance simple projects get implicitly, now
     *  declared as structure. */
    fun minecraft(name: String, action: Action<MinecraftEnvironment>): MinecraftEnvironment =
        extension.sourceSetInternal(name, sourceSet, action).also {
            memberList += name
        }

    /** Groovy DSL overload of the member verb. */
    fun minecraft(
        name: String,
        @DelegatesTo(value = MinecraftEnvironment::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ): MinecraftEnvironment {
        val env = extension.sourceSet(name)
        env.parentEnvId = sourceSet
        memberList += name
        action.delegate = env
        action.resolveStrategy = Closure.DELEGATE_FIRST
        action.callDelegate()
        return env
    }
}
