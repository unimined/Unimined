package xyz.wagyourtail.unimined.mod.internal

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Regression coverage for resource-copy identity behind content filters. */
class ModPackagingWiringTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `copy source file resolves when filtering is active`() {
        // Gradle's public FileCopyDetails.file throws once any content
        // filter is configured. Merged manual metadata is recorded as an
        // absolute source path, so the packaging exclusion still needs
        // the original file identity in exactly that situation.
        val src = dir.resolve("src")
        val dest = dir.resolve("dest")
        Files.createDirectories(src)
        val manual = src.resolve("fabric.mod.json")
        Files.writeString(manual, "{\"id\":\"test\"}")

        val project = ProjectBuilder.builder()
            .withProjectDir(dir.resolve("project").toFile())
            .build()
        var resolved: File? = null
        var seen = false
        var detailDescription = ""
        project.copy { copy ->
            copy.from(src.toFile())
            copy.into(dest.toFile())
            copy.filteringCharset = "UTF-8"
            copy.expand(mapOf("unused" to "filtering-enabled"))
            copy.eachFile { details ->
                if (!details.isDirectory) {
                    seen = true
                    detailDescription = details.javaClass.name + ":" + details.sourcePath
                    resolved = ModPackagingWiring.copySourceFile(details)
                }
            }
        }

        assertTrue(seen, "copy eachFile did not run")
        assertTrue(Files.isRegularFile(dest.resolve("fabric.mod.json")), "copy did not execute")
        assertEquals(manual.toFile().absoluteFile, resolved?.absoluteFile,
            "detail was $detailDescription")
    }
}
