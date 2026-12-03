package xyz.wagyourtail.unimined.mod

import groovy.lang.Closure
import groovy.lang.DelegatesTo
import org.gradle.api.Action
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Property
import xyz.wagyourtail.unimined.api.util.delegatingTo
import java.io.Serializable
import javax.inject.Inject

/**
 * Compression configuration for artifact packaging — pure size
 * operations only: entry storage methods and JSON whitespace
 * minification. Class-file rewriting (annotation/metadata stripping)
 * is deliberately out of scope: it is a semantic bytecode
 * transformation, not compression.
 *
 * Compression options cascade: the `packaging { }`-level spec is the
 * project-wide default, each assembly refines it, and `nestedEntries`
 * is a recursive scope applying the same DSL one level down — inside
 * nested jars. The size-optimal arrangement for jar-in-jar shapes:
 *
 * ```
 * compression {
 *     deflate("deflate")
 *     jsonMinify()
 *     nestedEntries {
 *         deflate("store")   // nested internals STORED, so the outer
 *                            // pass compresses them exactly once
 *     }
 * }
 * ```
 */
abstract class CompressionSpec @Inject constructor(
    private val objects: ObjectFactory
) {

    /**
     * Entry storage method — `"deflate"` (default), `"insane"`, or
     * `"store"`. Strings per the DSL vocabulary convention. `"insane"`
     * is maximum standard deflate (level 9) — pure size, same format;
     * zopfli-grade recompression is deliberately external taste, not a
     * built-in. `"store"` inside a `nestedEntries` scope rewrites
     * nested jar internals to STORED so the outer pass compresses that
     * content exactly once instead of embedding pre-deflated bytes it
     * cannot squeeze.
     */
    abstract val deflateMethod: Property<String>

    /**
     * Whether `.json` entries are whitespace-minified — a pure size
     * operation. Entries that do not parse as strict JSON (json5
     * dialects, comments) copy verbatim.
     */
    abstract val jsonMinify: Property<Boolean>

    init {
        // deliberately NO conventions: unset means "inherit" at merge
        // time — the cascade distinguishes user refinement from absence
    }

    /** Validate and set the storage method vocabulary. */
    fun deflate(method: String) {
        require(method in VOCABULARY) {
            "unimined: deflate method '$method' is not one of $VOCABULARY"
        }
        deflateMethod.set(method)
    }

    /** Whitespace-minify `.json` entries. */
    fun jsonMinify() {
        jsonMinify.set(true)
    }

    internal var nestedSpec: CompressionSpec? = null

    /**
     * The recursive compression scope applying inside nested jars —
     * the same DSL one level down. No-op where no nested jars exist.
     */
    fun nestedEntries(action: Action<CompressionSpec>) {
        val spec = nestedSpec ?: objects.newInstance(CompressionSpec::class.java)
            .also { nestedSpec = it }
        action.execute(spec)
    }

    /** Groovy DSL overload for [nestedEntries]. */
    fun nestedEntries(
        @DelegatesTo(value = CompressionSpec::class, strategy = Closure.DELEGATE_FIRST)
        action: Closure<*>
    ) = nestedEntries(Action<CompressionSpec> { action.delegatingTo(it) })

    /**
     * Merge this spec over [parent] into an immutable serializable
     * snapshot: values set here win, unset values inherit, and the
     * built-in default is the final fallback. Nested scopes merge
     * recursively — a nested scope present only in one spec carries
     * over whole.
     */
    internal fun resolveOver(parent: CompressionSpec?): xyz.wagyourtail.unimined.api.util.CompressionSnapshot {
        val outerDeflate = deflateMethod.orNull
            ?: parent?.deflateMethod?.orNull ?: "deflate"
        val outerMinify = jsonMinify.orNull
            ?: parent?.jsonMinify?.orNull ?: false
        // nested scopes inherit the OUTER effective values and refine
        // them; explicit nested values merge assembly-over-parent the
        // same way the outer fields do. No nested scope anywhere means
        // nested jar content simply rides the outer effective values
        val nestedDeflate = nestedSpec?.deflateMethod?.orNull
            ?: parent?.nestedSpec?.deflateMethod?.orNull
        val nestedMinify = nestedSpec?.jsonMinify?.orNull
            ?: parent?.nestedSpec?.jsonMinify?.orNull
        val nested = if (nestedDeflate == null && nestedMinify == null) {
            null
        } else {
            xyz.wagyourtail.unimined.api.util.CompressionSnapshot(
                deflateMethod = nestedDeflate ?: outerDeflate,
                jsonMinify = nestedMinify ?: outerMinify,
                nested = null  // deeper recursion (nested-of-nested) is
                               // modeled by the type but not yet applied
            )
        }
        return xyz.wagyourtail.unimined.api.util.CompressionSnapshot(
            deflateMethod = outerDeflate,
            jsonMinify = outerMinify,
            nested = nested
        )
    }

    /** Immutable serializable resolution of a compression spec tree —
     *  alias for the api-level task-input shape so existing spec-side
     *  references keep reading naturally. */
    companion object {
        val VOCABULARY = xyz.wagyourtail.unimined.api.util.CompressionSnapshot.VOCABULARY
    }

}
