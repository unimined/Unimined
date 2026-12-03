package xyz.wagyourtail.unimined.api.util

import java.io.Serializable

/**
 * Immutable serializable resolution of a compression spec tree — the
 * task-input shape for compression-aware artifact writers (specs
 * serialize per the config-cache contract). Pure size operations only:
 * entry storage methods and JSON whitespace minification.
 *
 * [nested] carries the scope applying inside nested jars — the size-
 * optimal jar-in-jar arrangement stores nested internals uncompressed
 * so the outer pass compresses that content exactly once.
 */
data class CompressionSnapshot(
    /** `"deflate"`, `"insane"` (maximum standard deflate, level 9), or
     *  `"store"`. */
    val deflateMethod: String,
    /** Whether `.json` entries whitespace-minify when strictly parseable. */
    val jsonMinify: Boolean,
    /** Recursive scope inside nested jars, or null to ride outer values. */
    val nested: CompressionSnapshot?
) : Serializable {
    companion object {
        /** Plain deflate, no minification — writer-default behavior. */
        val DEFAULT = CompressionSnapshot("deflate", false, null)

        val VOCABULARY = setOf("deflate", "insane", "store")
    }
}
