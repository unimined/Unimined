package xyz.wagyourtail.unimined.api.util

import java.io.File
import java.util.zip.ZipFile

/**
 * Compression-aware zip entry writing shared by artifact producers —
 * the merge assemblies apply it inline during emission, production jar
 * tasks apply it as a post-process rewrite. Semantics: `.json` content
 * whitespace-minifies when enabled and strictly parseable (non-strict
 * dialects copy verbatim), and `"store"` rewrites the entry to STORED
 * with size/crc precomputed as the zip format requires.
 */
object ZipCompression {

    /** Write one entry with the compression snapshot applied. */
    fun writeEntry(
        zip: DeflateZipWriter,
        path: String,
        data: ByteArray,
        snapshot: CompressionSnapshot
    ) {
        val normalized = path.replace('\\', '/').removePrefix("/")
        val content = if (snapshot.jsonMinify && normalized.endsWith(".json")) {
            minifyJson(data) ?: data
        } else data
        val method = if (snapshot.deflateMethod == "store")
            DeflateZipWriter.STORED else DeflateZipWriter.DEFLATED
        val level = if (snapshot.deflateMethod == "insane") 9 else -1
        zip.writeEntry(normalized, content, method, level)
    }

    /** Whitespace-only minification — strict-json parse round trip,
     *  null when the content is not strict json (json5/comments). */
    fun minifyJson(data: ByteArray): ByteArray? = try {
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(
            data.toString(Charsets.UTF_8))
        parsed.toString().toByteArray(Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }

    /**
     * Post-process rewrite of a jar in place with the compression
     * snapshot applied to every entry (outer scope — embedded nested
     * jars are treated as opaque entries, not recursed into). No-op
     * when the snapshot is [CompressionSnapshot.DEFAULT]: plain deflate
     * is what zip writers produce anyway, and skipping saves the
     * rewrite pass. Entries re-emit at the writer's fixed deterministic
     * timestamp.
     */
    fun rewriteJarInPlace(file: File, snapshot: CompressionSnapshot) {
        if (snapshot == CompressionSnapshot.DEFAULT) return
        val entries = mutableListOf<Pair<String, ByteArray>>()
        ZipFile(file).use { z ->
            z.entries().asSequence().filter { !it.isDirectory }.forEach { entry ->
                entries += entry.name.replace('\\', '/') to
                    z.getInputStream(entry).use { it.readBytes() }
            }
        }
        val tmp = File(file.parentFile, file.name + ".compress-tmp")
        try {
            DeflateZipWriter.open(tmp).use { zip ->
                for ((path, bytes) in entries) {
                    writeEntry(zip, path, bytes, snapshot)
                }
            }
            if (!file.delete()) {
                throw java.io.IOException("cannot replace ${file} — delete failed")
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } finally {
            tmp.delete()
        }
    }
}
