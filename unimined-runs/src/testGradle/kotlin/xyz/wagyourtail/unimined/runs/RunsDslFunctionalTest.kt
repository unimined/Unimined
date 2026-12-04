package xyz.wagyourtail.unimined.runs

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * End-user script dispatch for the run upsert DSL. ProjectBuilder tests
 * exercise the model; these compile real Kotlin/Groovy scripts so the
 * user-visible `client { }` and Groovy dynamic-name forms can't regress.
 */
class RunsDslFunctionalTest {

    @TempDir
    lateinit var dir: Path

    private fun runDsl(scriptName: String, script: String) {
        Files.writeString(dir.resolve("settings.gradle"), "rootProject.name = 'runs-dsl-test'\n")
        Files.writeString(dir.resolve(scriptName), script)
        val result = GradleRunner.create()
            .withProjectDir(dir.toFile())
            .withPluginClasspath()
            .withArguments("dslCheck", "--stacktrace")
            .build()
        assertNotNull(result.task(":dslCheck"))
    }

    @Test
    fun `kotlin DSL configures a default run by name verb`() {
        runDsl(
            "build.gradle.kts",
            """
            import xyz.wagyourtail.unimined.runs.RunsExtension

            plugins {
                id("java")
                id("xyz.wagyourtail.unimined.remap")
                id("xyz.wagyourtail.unimined.minecraft")
                id("xyz.wagyourtail.unimined.transform")
                id("xyz.wagyourtail.unimined.runs")
            }

            uniminedRuns {
                client {
                    width.set(854)
                    jvmArgs.add("-Xmx4G")
                }
            }
            uniminedMinecraft.sourceSet("main") {
                version.set("1.20.1")
            }

            tasks.register("dslCheck") {
                doLast {
                    val runs = project.extensions.getByType(RunsExtension::class.java)
                    val client = runs.runs.getByName("client")
                    check(client.width.get() == 854)
                    check(client.jvmArgs.get() == listOf("-Xmx4G"))
                    check(client.environment.get() == "main")
                    check(project.tasks.findByName("runClient") != null)
                }
            }
            """.trimIndent()
        )
    }

    @Test
    fun `groovy DSL upserts env scoped run names dynamically`() {
        runDsl(
            "build.gradle",
            """
            plugins {
                id 'java'
                id 'xyz.wagyourtail.unimined.remap'
                id 'xyz.wagyourtail.unimined.minecraft'
                id 'xyz.wagyourtail.unimined.transform'
                id 'xyz.wagyourtail.unimined.runs'
            }

            uniminedRuns {
                fabricClient {
                    width.set(855)
                }
            }
            uniminedMinecraft.sourceSet('fabric') {
                version.set('1.20.1')
            }

            tasks.register('dslCheck') {
                doLast {
                    def runs = project.extensions.getByType(xyz.wagyourtail.unimined.runs.RunsExtension)
                    def client = runs.runs.getByName('fabricClient')
                    assert client.width.get() == 855
                    assert client.environment.get() == 'fabric'
                    assert client.type.get() == 'client'
                    assert project.tasks.findByName('runFabricClient') != null
                }
            }
            """.trimIndent()
        )
    }
}
