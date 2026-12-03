package xyz.wagyourtail.unimined.mod

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Small manual-input smoke test proving the wiring is configuration-cache clean. */
class EraMergeFunctionalTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `manual chimera input merges and configuration cache is reused`() {
        Files.createDirectories(dir.resolve("input/com/example"))
        Files.writeString(dir.resolve("input/com/example/Manual.class"), "manual")
        Files.writeString(dir.resolve("settings.gradle.kts"), "rootProject.name = \"era-merge-test\"\n")
        Files.writeString(
            dir.resolve("build.gradle.kts"),
            """
            import org.gradle.jvm.tasks.Jar

            plugins {
                java
                id("xyz.wagyourtail.unimined.mod")
            }

            val manualInput by tasks.registering(Jar::class) {
                archiveBaseName.set("manual")
                archiveClassifier.set("input")
                destinationDirectory.set(layout.buildDirectory.dir("inputs"))
                from("input")
            }

            uniminedMod {
                chimeraJar {
                    eras("manual")
                    era("manual") {
                        jar.set(manualInput.flatMap { it.archiveFile })
                        loader.set("forge")
                    }
                    overlapValidation.set("off")
                    manifest {
                        attribute("MixinConfigs", "manual.mixins.json")
                    }
                }
            }
            """.trimIndent()
        )

        fun run() = GradleRunner.create()
            .withProjectDir(dir.toFile())
            .withPluginClasspath()
            .withArguments("chimeraJar", "--configuration-cache", "--stacktrace")
            .build()

        val first = run()
        assertNotNull(first.task(":chimeraJar"))
        val second = run()
        assertNotNull(second.task(":chimeraJar"))
        assertTrue(
            second.output.contains("Reusing configuration cache") ||
                second.output.contains("Configuration cache entry reused"),
            second.output
        )
        assertTrue(Files.exists(dir.resolve("build/libs/era-merge-test-unspecified-chimera.jar")))
    }
    @Test
    fun `compression nested store and json minify apply to the merge output`() {
        Files.createDirectories(dir.resolve("input/com/example"))
        Files.writeString(dir.resolve("input/com/example/Manual.class"), "manual")
        Files.writeString(dir.resolve("input/data.json"), "{  \"a\": 1,  \"b\": [ 1, 2 ] }")
        Files.writeString(dir.resolve("input/broken.json"), "{ not json5, just text")
        Files.createDirectories(dir.resolve("nestinput/com/example"))
        Files.writeString(dir.resolve("nestinput/com/example/Nested.class"), "nested")
        Files.writeString(dir.resolve("settings.gradle.kts"), "rootProject.name = \"era-merge-test\"\n")
        Files.writeString(
            dir.resolve("build.gradle.kts"),
            """
            import org.gradle.jvm.tasks.Jar

            plugins {
                java
                id("xyz.wagyourtail.unimined.mod")
            }

            fun inputJar(name: String, dir: String) = tasks.register(name, Jar::class) {
                archiveBaseName.set(name)
                destinationDirectory.set(layout.buildDirectory.dir("inputs"))
                from(dir)
            }
            val manualInput = inputJar("manualjar", "input")
            val nestedInput = inputJar("nestedjar", "nestinput")

            uniminedPackaging {
                compression {
                    jsonMinify()
                    nestedEntries {
                        deflate("store")
                    }
                }
                chimeraJar {
                    eras("manual", "nested")
                    era("manual") {
                        jar.set(manualInput.flatMap { it.archiveFile })
                        loader.set("forge")
                    }
                    era("nested") {
                        jar.set(nestedInput.flatMap { it.archiveFile })
                        partition.set("nest")
                    }
                    overlapValidation.set("off")
                }
            }
            """.trimIndent()
        )

        fun run() = GradleRunner.create()
            .withProjectDir(dir.toFile())
            .withPluginClasspath()
            .withArguments("chimeraJar", "--configuration-cache", "--stacktrace")
            .build()

        run()
        val second = run()
        assertTrue(
            second.output.contains("Reusing configuration cache") ||
                second.output.contains("Configuration cache entry reused"),
            "compression snapshot providers must stay CC-clean: ${second.output}"
        )

        val output = dir.resolve("build/libs/era-merge-test-unspecified-chimera.jar")
        assertTrue(Files.exists(output))
        java.util.zip.ZipFile(output.toFile()).use { zip ->
            val json = zip.getEntry("data.json")
            assertNotNull(json, "flatten era content lands in the outer jar")
            val text = zip.getInputStream(json).readBytes().toString(Charsets.UTF_8)
            assertTrue(!text.contains("  "), "strict json should be minified, was: $text")
            val broken = zip.getInputStream(zip.getEntry("broken.json"))
                .readBytes().toString(Charsets.UTF_8)
            assertTrue(broken.contains("not json5"), "non-strict json copies verbatim")
            val nestedEntry = zip.entries().asSequence()
                .firstOrNull { it.name.startsWith("META-INF/jars/") }
            assertNotNull(nestedEntry, "nested jar entry expected")
            val nestedBytes = zip.getInputStream(nestedEntry).readBytes()
            val tempNested = java.io.File.createTempFile("nested", ".jar")
            tempNested.writeBytes(nestedBytes)
            java.util.zip.ZipFile(tempNested).use { nested ->
                val inner = nested.getEntry("com/example/Nested.class")
                assertNotNull(inner, "nested era content lands in the nested jar")
                assertTrue(inner.method == java.util.zip.ZipEntry.STORED,
                    "nested scope deflate('store') must rewrite nested entries to STORED")
                assertTrue(inner.size == inner.compressedSize,
                    "STORED entries carry uncompressed size")
            }
        }
    }
    @Test
    fun `compression insane deflate produces valid smaller archives`() {
        Files.createDirectories(dir.resolve("input/com/example"))
        // repetitive content compresses — the level difference is measurable
        Files.writeString(dir.resolve("input/com/example/Manual.class"),
            "manual".repeat(2000))
        Files.writeString(dir.resolve("settings.gradle.kts"), "rootProject.name = \"era-merge-test\"\n")
        Files.writeString(
            dir.resolve("build.gradle.kts"),
            """
            import org.gradle.jvm.tasks.Jar

            plugins {
                java
                id("xyz.wagyourtail.unimined.mod")
            }

            val manualInput by tasks.registering(Jar::class) {
                archiveBaseName.set("manual")
                archiveClassifier.set("input")
                destinationDirectory.set(layout.buildDirectory.dir("inputs"))
                from("input")
            }

            uniminedPackaging {
                compression {
                    deflate("insane")
                }
                chimeraJar {
                    eras("manual")
                    era("manual") {
                        jar.set(manualInput.flatMap { it.archiveFile })
                        loader.set("forge")
                    }
                    overlapValidation.set("off")
                }
            }
            """.trimIndent()
        )

        GradleRunner.create()
            .withProjectDir(dir.toFile())
            .withPluginClasspath()
            .withArguments("chimeraJar", "--stacktrace")
            .build()

        val output = dir.resolve("build/libs/era-merge-test-unspecified-chimera.jar")
        assertTrue(Files.exists(output))
        // the archive round-trips through the JDK reader: spec compliance
        java.util.zip.ZipFile(output.toFile()).use { zip ->
            val entry = zip.getEntry("com/example/Manual.class")
            assertNotNull(entry)
            assertTrue(entry.method == java.util.zip.ZipEntry.DEFLATED,
                "insane stays DEFLATED-method, level is internal")
            val content = zip.getInputStream(entry).readBytes().toString(Charsets.UTF_8)
            assertTrue(content.startsWith("manualmanual"),
                "entry content round-trips byte-exact through the JDK reader")
            assertTrue(entry.compressedSize < entry.size / 4,
                "repetitive content compresses hard: ${entry.compressedSize} vs ${entry.size}")
        }
    }

    @Test
    fun `outer fabric mod json gains nested linkage and preserves authored entries`() {
        Files.createDirectories(dir.resolve("input/com/example"))
        Files.writeString(dir.resolve("input/com/example/Manual.class"), "manual")
        // authored jars entry must survive; the generated nested reference appends
        Files.writeString(
            dir.resolve("input/fabric.mod.json"),
            "{\"schemaVersion\":1,\"id\":\"outer\",\"version\":\"1.0\"," +
                "\"jars\":[{\"file\":\"META-INF/jars/authored-lib.jar\"}]}"
        )
        Files.createDirectories(dir.resolve("nestinput/com/example"))
        Files.writeString(dir.resolve("nestinput/com/example/Nested.class"), "nested")
        Files.writeString(dir.resolve("settings.gradle.kts"), "rootProject.name = \"era-merge-test\"\n")
        Files.writeString(
            dir.resolve("build.gradle.kts"),
            """
            import org.gradle.jvm.tasks.Jar

            plugins {
                java
                id("xyz.wagyourtail.unimined.mod")
            }

            fun inputJar(name: String, dir: String) = tasks.register(name, Jar::class) {
                archiveBaseName.set(name)
                destinationDirectory.set(layout.buildDirectory.dir("inputs"))
                from(dir)
            }
            val manualInput = inputJar("manualjar", "input")
            val nestedInput = inputJar("nestedjar", "nestinput")

            uniminedPackaging {
                chimeraJar {
                    eras("manual", "nested")
                    era("manual") {
                        jar.set(manualInput.flatMap { it.archiveFile })
                        loader.set("forge")
                    }
                    era("nested") {
                        jar.set(nestedInput.flatMap { it.archiveFile })
                        partition.set("nest")
                    }
                    overlapValidation.set("off")
                }
            }
            """.trimIndent()
        )

        GradleRunner.create()
            .withProjectDir(dir.toFile())
            .withPluginClasspath()
            .withArguments("chimeraJar", "--stacktrace")
            .build()

        val out = dir.resolve("build/libs").toFile().listFiles()!!
            .first { it.name.endsWith("-chimera.jar") }
        java.util.zip.ZipFile(out).use { zip ->
            val nestedEntries = zip.entries().asSequence()
                .map { it.name }
                .filter { it.startsWith("META-INF/jars/") && it.endsWith(".jar") }
                .toList()
            assertTrue(nestedEntries.isNotEmpty(), "chimera must carry a nested jar")
            val fmj = zip.getInputStream(zip.getEntry("fabric.mod.json"))
                .use { it.readBytes().toString(Charsets.UTF_8) }
            for (nested in nestedEntries) {
                assertTrue(
                    fmj.contains("\"file\":\"$nested\"") ||
                        fmj.contains("\"file\": \"$nested\""),
                    "outer fabric.mod.json must reference nested entry $nested — got: $fmj"
                )
            }
            assertTrue(
                fmj.contains("META-INF/jars/authored-lib.jar"),
                "hand-authored jars entries must be preserved — got: $fmj"
            )
        }
    }

}